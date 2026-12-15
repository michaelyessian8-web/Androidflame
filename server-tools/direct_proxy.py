#!/data/data/com.termux/files/usr/bin/python3
"""FlameTV direct-link internet proxy (SOCKS5, CONNECT only).

Runs on the phone bound to the Wi-Fi Direct group-owner address
(192.168.49.1:1080; started by media_binds_watcher.py whenever that
interface exists). A TV joined to the direct group has no router, no
gateway and no internet of its own; FlameTV on the TV routes its
internet hosts (TMDB, GitHub updates, poster art) through this proxy,
and the phone egresses them with its normal networking - tun0/VPN
when the VPN is up, so the TV's internet traffic never exposes the
home IP either.

ACL: only clients from the same /24 as the bind address (devices
joined to the direct group) plus loopback-peered phone-self traffic
are served; every other peer is refused. The listener is bound to
the direct address only, so LAN/internet hosts can never reach it.
No username/password: the bind + ACL are the gate.
"""
import argparse
import selectors
import socket
import threading
import time

IDLE_TIMEOUT = 600  # seconds without traffic in either direction


def log(msg):
    print(f"[direct-proxy] {msg}", flush=True)


def recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("peer closed")
        buf += chunk
    return buf


def relay(a, b):
    """Shuttle bytes both ways until both sides are done (half-close aware)."""
    sel = selectors.DefaultSelector()
    a.setblocking(False)
    b.setblocking(False)
    sel.register(a, selectors.EVENT_READ, b)
    sel.register(b, selectors.EVENT_READ, a)
    alive = {a: True, b: True}
    last = time.time()
    try:
        while alive[a] or alive[b]:
            events = sel.select(timeout=30)
            if not events:
                if time.time() - last > IDLE_TIMEOUT:
                    log("relay idle timeout, closing")
                    break
                continue
            for key, _ in events:
                src = key.fileobj
                dst = key.data
                try:
                    data = src.recv(65536)
                except BlockingIOError:
                    continue
                except OSError:
                    data = b""
                if data:
                    last = time.time()
                    try:
                        dst.sendall(data)
                    except OSError:
                        alive[src] = alive[dst] = False
                        break
                else:
                    # EOF from src: half-close the far side, stop reading src.
                    alive[src] = False
                    try:
                        sel.unregister(src)
                    except Exception:
                        pass
                    try:
                        dst.shutdown(socket.SHUT_WR)
                    except OSError:
                        pass
    finally:
        sel.close()


def handle(client, bind_ip):
    peer_ip = client.getpeername()[0]
    bind_prefix = ".".join(bind_ip.split(".")[:3])
    peer_prefix = ".".join(peer_ip.split(".")[:3])
    if peer_prefix != bind_prefix and peer_ip not in ("127.0.0.1", bind_ip):
        log(f"REFUSED peer {peer_ip} (not on the direct subnet)")
        client.close()
        return
    upstream = None
    try:
        client.settimeout(30)
        ver, nmethods = recv_exact(client, 2)
        if ver != 5:
            return
        methods = recv_exact(client, nmethods)
        if 0 not in methods:
            client.sendall(b"\x05\xff")  # no acceptable methods
            return
        client.sendall(b"\x05\x00")  # no authentication
        ver, cmd, _rsv, atyp = recv_exact(client, 4)
        if ver != 5:
            return
        if atyp == 1:
            host = socket.inet_ntoa(recv_exact(client, 4))
        elif atyp == 3:
            ln = recv_exact(client, 1)[0]
            host = recv_exact(client, ln).decode("utf-8", "replace")
        elif atyp == 4:
            host = socket.inet_ntop(socket.AF_INET6, recv_exact(client, 16))
        else:
            client.sendall(b"\x05\x08\x00\x01\x00\x00\x00\x00\x00\x00")
            return
        port = int.from_bytes(recv_exact(client, 2), "big")
        if cmd != 1:  # CONNECT only
            client.sendall(b"\x05\x07\x00\x01\x00\x00\x00\x00\x00\x00")
            log(f"{peer_ip}: command {cmd} refused (CONNECT only)")
            return
        try:
            upstream = socket.create_connection((host, port), timeout=20)
        except OSError as e:
            client.sendall(b"\x05\x05\x00\x01\x00\x00\x00\x00\x00\x00")
            log(f"{peer_ip} -> {host}:{port} connect failed: {e}")
            return
        local = upstream.getsockname()
        if ":" in str(local[0]):
            bound = b"\x05\x00\x00\x04" + socket.inet_pton(socket.AF_INET6, local[0]) \
                + int(local[1]).to_bytes(2, "big")
        else:
            bound = b"\x05\x00\x00\x01" + socket.inet_aton(local[0]) \
                + int(local[1]).to_bytes(2, "big")
        client.sendall(bound)
        log(f"{peer_ip} -> {host}:{port} ok")
        relay(client, upstream)
    except (ConnectionError, OSError) as e:
        log(f"{peer_ip}: session ended ({e})")
    finally:
        for s in (upstream, client):
            if s is not None:
                try:
                    s.close()
                except OSError:
                    pass


def _proxy_answers(ip, port):
    """True if a SOCKS5 proxy handshake answers on ip:port (ourselves,
    from an earlier incarnation that outlived its watcher)."""
    try:
        with socket.create_connection((ip, port), timeout=2) as s:
            s.sendall(b"\x05\x01\x00")
            return s.recv(2) == b"\x05\x00"
    except OSError:
        return False


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--bind", default="192.168.49.1")
    ap.add_argument("--port", type=int, default=1080)
    args = ap.parse_args()

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        srv.bind((args.bind, args.port))
    except OSError as e:
        # A previous incarnation (orphaned by a Termux kill) may still
        # hold the port and be serving fine: exit cleanly instead of
        # traceback-spamming the log the TV user reads.
        if e.errno == 98 and _proxy_answers(args.bind, args.port):
            log(f"another FlameTV proxy already listening on {args.bind}:{args.port} - exiting cleanly")
            raise SystemExit(0)
        log(f"FATAL: cannot bind {args.bind}:{args.port}: {e}")
        raise SystemExit(1)
    srv.listen(64)
    log(f"SOCKS5 proxy listening on {args.bind}:{args.port} (direct-link internet for the TV)")
    while True:
        client, _addr = srv.accept()
        threading.Thread(target=handle, args=(client, args.bind), daemon=True).start()


if __name__ == "__main__":
    main()
