#!/usr/bin/env python3
"""FlameTV torrent privacy guard (phone/Termux host side).

Problem
-------
BitTorrent is peer-to-peer: every peer in the swarm - and every tracker -
learns the *public* IP address of the machine that downloads. No app can
invent a different IP; that address comes from your ISP. The only real
ways to hide it are to route the torrent traffic through a VPN or a
SOCKS5 proxy, or to let a debrid service fetch the torrent instead.

What this guard does (always, in every mode)
--------------------------------------------
* Never lets Transmission open a router hole: ``port-forwarding-enabled``
  (UPnP/NAT-PMP) is forced off, and the listen port is randomised on each
  start. A closed port cannot be used to reach this device from the
  internet.
* Disables DHT, PEX and LPD so peers cannot discover/announce this device
  through side channels.
* Verifies Transmission's RPC is loopback-only.
* Reports the current state to ``~/flametv-privacy-status.json``, which the
  app shows in Discover/Server Setup.

Modes (``~/flametv-privacy.json``)
----------------------------------
  "direct"  - hardened, but YOUR ISP IP IS VISIBLE to the swarm.            [default]
  "socks5"  - route peer/tracker traffic through a SOCKS5 proxy.
  "vpn"     - bind Transmission to a VPN interface (e.g. tun0) and act as a
              kill switch: if the VPN drops, all torrents are paused until
              it returns.

Config example:
  {
    "mode": "vpn",
    "vpn_interface": "tun0",
    "block_when_unprotected": true,
    "socks5_host": "127.0.0.1",
    "socks5_port": 9050,
    "socks5_user": "",
    "socks5_pass": ""
  }

Run as a supervisor service (``torrent_privacy_guard.py``) or one-shot with
``--once``. ``--set-mode vpn`` writes the config for you.
"""
import fcntl
import json
import os
import signal
import socket
import struct
import sys
import time
from datetime import datetime

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import download_requests as dr  # noqa: E402

HOME = os.environ.get("FLAMETV_HOME") or "/data/data/com.termux/files/home"
if not os.path.isdir(HOME):
    HOME = os.path.expanduser("~")
CONFIG_PATH = os.path.join(HOME, "flametv-privacy.json")
STATUS_PATH = os.path.join(HOME, "flametv-privacy-status.json")
PIDFILE = os.path.join(HOME, "torrent_privacy_guard.pid")
POLL_SECONDS = 30

DEFAULTS = {
    "mode": "direct",
    "vpn_interface": "tun0",
    # When true, a torrent never runs while the proxy/VPN is unavailable.
    "block_when_unprotected": True,
    "socks5_host": "127.0.0.1",
    "socks5_port": 9050,
    "socks5_user": "",
    "socks5_pass": "",
}
_stop = False
_blocked_hashes = set()


def _handle(_signum, _frame):
    global _stop
    _stop = True


def log(message):
    print(
        "[%s] %s" % (datetime.now().strftime("%Y-%m-%d %H:%M:%S"), message),
        flush=True,
    )


def load_json(path, default):
    try:
        with open(path, encoding="utf-8") as fh:
            value = json.load(fh)
        return value if isinstance(value, dict) else default
    except (OSError, ValueError):
        return default


def save_json(path, data):
    tmp = path + ".tmp"
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(tmp, "w", encoding="utf-8") as fh:
        json.dump(data, fh, ensure_ascii=False, indent=2)
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp, path)


def load_config():
    cfg = dict(DEFAULTS)
    cfg.update(load_json(CONFIG_PATH, {}))
    if not os.path.isfile(CONFIG_PATH):
        save_json(CONFIG_PATH, cfg)
    return cfg


def iface_ipv4(name):
    """IPv4 address of a network interface (no root / no external tools)."""
    if not name:
        return None
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        request = struct.pack("256s", name.encode("utf-8")[:15])
        result = fcntl.ioctl(sock.fileno(), 0x8915, request)  # SIOCGIFADDR
        return socket.inet_ntoa(result[20:24])
    except OSError:
        return None
    finally:
        sock.close()


def all_ipv4():
    found = {}
    try:
        names = [name for _index, name in socket.if_nameindex()]
    except OSError:
        names = []
    for name in names:
        address = iface_ipv4(name)
        if address:
            found[name] = address
    return found


def transmission(_cfg=None):
    """Transmission client, using the automation config's RPC settings."""
    auto, _path = dr.load_config()
    return dr.Transmission(
        auto["transmission_url"],
        auto.get("transmission_user", ""),
        auto.get("transmission_pass", ""),
    )


def _apply(trans, wanted, applied):
    """session-set only the keys that differ; return the changed keys."""
    changed = {}
    for key, value in wanted.items():
        if applied.get(key) != value:
            changed[key] = value
    if changed:
        trans.session_set(changed)
    return changed


def _torrent_ids(trans):
    response = trans._post(
        {"method": "torrent-get", "arguments": {"fields": ["hashString", "status"]}}
    )
    return (response.get("arguments") or {}).get("torrents") or []


def _stop_torrents(trans):
    """Pause every running torrent (kill switch). Returns stopped hashes."""
    global _blocked_hashes
    stopped = set()
    for torrent in _torrent_ids(trans):
        # 0 = stopped, 6 = seeding. Only pause ones actually active.
        if torrent.get("status") in (0, None):
            continue
        stopped.add(torrent.get("hashString"))
    if stopped:
        trans._post({
            "method": "torrent-stop",
            "arguments": {"ids": sorted(stopped)},
        })
        log("kill switch: paused %d torrent(s) - no protected route" % len(stopped))
    _blocked_hashes |= stopped
    return stopped


def _resume_torrents(trans):
    """Resume only the torrents the kill switch paused (not user-paused)."""
    global _blocked_hashes
    if not _blocked_hashes:
        return
    trans._post({
        "method": "torrent-start",
        "arguments": {"ids": sorted(_blocked_hashes)},
    })
    log("kill switch: resumed %d torrent(s)" % len(_blocked_hashes))
    _blocked_hashes.clear()


def evaluate(cfg, trans):
    """Apply settings; return the status payload."""
    args = trans.session_get().get("arguments") or {}
    mode = str(cfg.get("mode") or "direct").lower()
    status = {
        "mode": mode,
        "protected": False,
        "detail": "",
        "vpn_interface": cfg.get("vpn_interface") or "tun0",
        "vpn_ip": None,
        "proxy": "",
        "port_forwarding": False,
        "dht": False,
        "pex": False,
        "lpd": False,
        "rpc": "",
        "updated": int(time.time()),
    }

    # Always-on hardening: no inbound hole, no side-channel discovery.
    harden = {
        "port-forwarding-enabled": False,
        "dht-enabled": False,
        "pex-enabled": False,
        "lpd-enabled": False,
        "peer-port-random-on-start": True,
        "encryption": 1,
        # No IPv6 side channel around a VPN/proxy IPv4 bind.
        "bind-address-ipv6": "::1",
    }
    if mode == "vpn":
        vpn_iface = status["vpn_interface"]
        vpn_ip = iface_ipv4(vpn_iface)
        others = all_ipv4()
        status["vpn_ip"] = vpn_ip
        if vpn_ip:
            harden["bind-address-ipv4"] = vpn_ip
            harden["proxy-type"] = "none"
            status["protected"] = True
            status["detail"] = (
                "VPN active on %s (%s); torrents are bound to it"
                % (vpn_iface, vpn_ip)
            )
        else:
            status["protected"] = False
            status["detail"] = (
                "VPN interface %s is down - torrents are paused "
                "(kill switch)" % vpn_iface
            )
        status["interfaces"] = others
    elif mode == "socks5":
        host = str(cfg.get("socks5_host") or "").strip()
        port = int(cfg.get("socks5_port") or 0)
        reachable = False
        if host and port:
            try:
                with socket.create_connection((host, port), timeout=3):
                    reachable = True
            except OSError:
                reachable = False
        status["proxy"] = "%s:%s" % (host, port)
        if reachable:
            harden.update({
                "proxy-type": "socks5",
                "proxy": host,
                "proxy-port": port,
                "proxy-auth-enabled": bool(
                    cfg.get("socks5_user") or cfg.get("socks5_pass")
                ),
                "proxy-auth-username": cfg.get("socks5_user") or "",
                "proxy-auth-password": cfg.get("socks5_pass") or "",
                "bind-address-ipv4": "0.0.0.0",
            })
            status["protected"] = True
            status["detail"] = (
                "SOCKS5 proxy %s reachable; peer/tracker traffic goes "
                "through it" % status["proxy"]
            )
        else:
            status["protected"] = False
            status["detail"] = (
                "SOCKS5 proxy %s is unreachable - torrents are paused "
                "(kill switch)" % (status["proxy"] or "(not configured)")
            )
    else:
        harden["proxy-type"] = "none"
        harden["bind-address-ipv4"] = "0.0.0.0"
        status["protected"] = False
        status["detail"] = (
            "Direct connection: peers and trackers can see your internet "
            "IP. Add a VPN or SOCKS5 proxy to hide it."
        )

    try:
        changed = _apply(trans, harden, args)
        if changed:
            log("applied: " + ", ".join(sorted(changed)))
            # Refresh so the reported state reflects what is actually live.
            args = trans.session_get().get("arguments") or {}
    except Exception as error:  # noqa: BLE001 - report, never crash the guard
        status["detail"] += " | could not apply settings: %s" % error

    # Verify RPC is not exposed beyond loopback (config default is safe).
    rpc_bind = None
    try:
        settings_path = os.path.join(
            HOME, ".config", "transmission-daemon", "settings.json"
        )
        settings = load_json(settings_path, {})
        rpc_bind = settings.get("rpc-bind-address")
        status["rpc"] = "%s:%s" % (rpc_bind, settings.get("rpc-port"))
        if rpc_bind not in (None, "", "127.0.0.1", "::1", "localhost"):
            status["protected"] = False
            status["detail"] += (
                " | WARNING: Transmission RPC is bound to %s - change "
                "rpc-bind-address to 127.0.0.1" % rpc_bind
            )
    except Exception:  # noqa: BLE001
        pass

    # Kill switch: never download unprotected when a route is configured.
    if not status["protected"] and cfg.get("block_when_unprotected", True):
        if mode in ("vpn", "socks5"):
            _stop_torrents(trans)
    elif status["protected"]:
        _resume_torrents(trans)

    status["port_forwarding"] = bool(args.get("port-forwarding-enabled", False))
    status["dht"] = bool(args.get("dht-enabled", False))
    status["pex"] = bool(args.get("pex-enabled", False))
    status["lpd"] = bool(args.get("lpd-enabled", False))
    save_json(STATUS_PATH, status)
    return status


def apply_once(cfg):
    trans = transmission(cfg)
    status = evaluate(cfg, trans)
    log(
        "mode=%s protected=%s :: %s"
        % (status["mode"], status["protected"], status["detail"])
    )
    return status


def acquire_pidfile():
    if os.path.exists(PIDFILE):
        try:
            with open(PIDFILE, encoding="utf-8") as fh:
                old = int(fh.read().strip())
            os.kill(old, 0)
            log("already running (pid %d)" % old)
            return False
        except (OSError, ValueError):
            pass
    with open(PIDFILE, "w", encoding="utf-8") as fh:
        fh.write(str(os.getpid()))
    return True


def release_pidfile():
    try:
        with open(PIDFILE, encoding="utf-8") as fh:
            if int(fh.read().strip()) == os.getpid():
                os.remove(PIDFILE)
    except (OSError, ValueError):
        pass


def main():
    args = sys.argv[1:]
    cfg = load_config()
    if "--set-mode" in args:
        try:
            mode = args[args.index("--set-mode") + 1].lower()
        except IndexError:
            print("--set-mode needs direct, socks5 or vpn", file=sys.stderr)
            return 2
        if mode not in ("direct", "socks5", "vpn"):
            print("mode must be direct, socks5 or vpn", file=sys.stderr)
            return 2
        cfg["mode"] = mode
        save_json(CONFIG_PATH, cfg)
        log("mode set to %s in %s" % (mode, CONFIG_PATH))
        if mode != "direct":
            log("configure its host/port or vpn_interface in that file")
        return 0
    if "--once" in args:
        apply_once(cfg)
        return 0
    signal.signal(signal.SIGTERM, _handle)
    signal.signal(signal.SIGINT, _handle)
    if not acquire_pidfile():
        return 1
    log("torrent privacy guard started (pid %d)" % os.getpid())
    try:
        while not _stop:
            try:
                apply_once(load_config())
            except Exception as error:  # noqa: BLE001 - keep guarding
                log("pass failed: %s" % error)
            for _ in range(POLL_SECONDS):
                if _stop:
                    break
                time.sleep(1)
    finally:
        release_pidfile()
    log("torrent privacy guard stopped")
    return 0


if __name__ == "__main__":
    sys.exit(main())
