#!/data/data/com.termux/files/usr/bin/python3
"""FlameTV :8000 binder for every transient phone address.

The LAN instance (flametv-media) serves the phone's home Wi-Fi address and
the loopback instance serves 127.0.0.1. This watcher additionally serves
:8000 on EVERY other private IPv4 interface the phone has - Wi-Fi Direct
group-owner (192.168.49.1), phone hotspot / OEM direct variants
(172.29.x.x and friends) - spawning one serve_library.py per address while
it exists and stopping it when the interface goes away. That way a TV that
discovered/saved the phone at any of those addresses always reaches the
FULL server (library incl. incomplete titles, updates, Play-now), never
the app's finished-files-only embedded :8100 fallback.

Never binds: loopback, tun*/VPN interfaces, 10.0.0.0/8 (this phone's VPN
lives there), or the primary LAN address (owned by flametv-media).
Reachable only by devices on those local links - never the internet;
torrent traffic stays bound to the VPN (tun0) regardless of these binds.

The same addresses also host direct_proxy.py (SOCKS5, :1080) so a TV on
Wi-Fi Direct - which has no gateway of its own - gets internet through
the phone. The proxy refuses every peer outside the bind's /24.
"""
import subprocess
import time
import os
import sys

HOME = os.path.expanduser("~")
# $HOME under Termux tooling may be /root-mapped; resolve like the run scripts.
TERMUX_HOME = "/data/data/com.termux/files/home"
if not os.path.isdir(os.path.join(TERMUX_HOME, "serve_library.py")):
    TERMUX_HOME = HOME
PY = "/data/data/com.termux/files/usr/bin/python3"
SERVER = os.path.join(TERMUX_HOME, "serve_library.py")
PROXY = os.path.join(TERMUX_HOME, "direct_proxy.py")
PROXY_PORT = "1080"
ROOT = "/storage/emulated/0/FlameTV"
DBG = os.path.join(TERMUX_HOME, "flametv-media-p2p-debug.log")
LOG = os.path.join(TERMUX_HOME, "media_server.log")
PROXY_LOG = os.path.join(TERMUX_HOME, "direct_proxy.log")
PICK_LAN = os.path.join(TERMUX_HOME, "pick_lan_ip.py")


def log(msg):
    try:
        with open(DBG, "a") as f:
            f.write(f"[media-binds] {msg} {time.strftime('%c')}\n")
    except OSError:
        pass


def is_private_kept(ip):
    parts = ip.split(".")
    if len(parts) != 4:
        return False
    try:
        n = [int(p) for p in parts]
    except ValueError:
        return False
    if n[0] == 192 and n[1] == 168:
        return True
    if n[0] == 172 and 16 <= n[1] <= 31:
        return True
    return False


def current_ips():
    """{iface: [ipv4, ...]} from ifconfig, skipping lo/tun*."""
    try:
        out = subprocess.run(["ifconfig"], capture_output=True, text=True,
                             timeout=10).stdout
    except Exception:
        return {}
    result = {}
    iface = None
    for line in out.splitlines():
        if line and not line.startswith((" ", "\t")):
            iface = line.split(":")[0].strip()
            continue
        stripped = line.strip()
        if iface and stripped.startswith("inet "):
            ip = stripped.split()[1]
            if iface.startswith(("lo", "tun")):
                continue
            result.setdefault(iface, [])
            if ip not in result[iface]:
                result[iface].append(ip)
    return result


def primary_lan():
    try:
        out = subprocess.run([PY, PICK_LAN], capture_output=True, text=True,
                             timeout=10).stdout.strip()
        return out or None
    except Exception:
        return None


def main():
    log(f"watcher starting (server={SERVER})")
    children = {}  # ip -> Popen
    proxy_children = {}  # ip -> Popen (SOCKS5 on the same addresses)
    logf = open(LOG, "ab", buffering=0)
    proxy_logf = open(PROXY_LOG, "ab", buffering=0)
    while True:
        try:
            lan = primary_lan()
            desired = set()
            for iface, ips in current_ips().items():
                for ip in ips:
                    if ip == lan:
                        continue  # owned by flametv-media
                    if is_private_kept(ip):
                        desired.add(ip)
            # Stop vanished addresses / dead children.
            for ip in list(children):
                proc = children[ip]
                if ip not in desired or proc.poll() is not None:
                    if proc.poll() is None:
                        proc.terminate()
                        try:
                            proc.wait(timeout=5)
                        except Exception:
                            proc.kill()
                    log(f"stopped :8000 on {ip} (iface gone or child exited rc={proc.poll()})")
                    del children[ip]
            # Start newly appeared addresses.
            for ip in sorted(desired):
                if ip not in children:
                    proc = subprocess.Popen(
                        [PY, SERVER, "--port", "8000", "--bind", ip,
                         "--directory", ROOT],
                        stdout=logf, stderr=logf, cwd=TERMUX_HOME)
                    children[ip] = proc
                    log(f"serving :8000 on {ip} pid={proc.pid}")
            # SOCKS5 internet proxy on the same direct-link addresses:
            # a TV on Wi-Fi Direct has no gateway, so FlameTV routes its
            # internet hosts (TMDB/updates/posters) through the phone on
            # PROXY_PORT while direct-connected.
            for ip in list(proxy_children):
                proc = proxy_children[ip]
                if ip not in desired or proc.poll() is not None:
                    if proc.poll() is None:
                        proc.terminate()
                        try:
                            proc.wait(timeout=5)
                        except Exception:
                            proc.kill()
                    log(f"stopped proxy :{PROXY_PORT} on {ip} (iface gone or child exited rc={proc.poll()})")
                    del proxy_children[ip]
            for ip in sorted(desired):
                if ip not in proxy_children:
                    proc = subprocess.Popen(
                        [PY, PROXY, "--bind", ip, "--port", PROXY_PORT],
                        stdout=proxy_logf, stderr=proxy_logf, cwd=TERMUX_HOME)
                    proxy_children[ip] = proc
                    log(f"proxy :{PROXY_PORT} socks5 on {ip} pid={proc.pid}")
        except Exception as e:  # never die: retry next cycle
            log(f"cycle error: {e!r}")
        time.sleep(3)


if __name__ == "__main__":
    main()
