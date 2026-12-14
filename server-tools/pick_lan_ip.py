#!/usr/bin/env python3
"""Print the phone's LAN (Wi-Fi) IPv4 address, ignoring VPN/VPN tunnels.

``hostname -I`` is often empty on Termux and the default route points at a
VPN tunnel (tun0, 10.x) when one is active - never bind the TV-facing media
server to that. Usage:
  pick_lan_ip.py          # home Wi-Fi, e.g. 192.168.254.211
  pick_lan_ip.py --p2p    # Wi-Fi Direct / SiFi, 192.168.49.x
Exits 1 when nothing suitable is found.

``ifconfig`` is tried first: Android's Termux app context denies the raw
SIOCGIFADDR ioctl that a normal Linux process can use.
"""
import fcntl
import re
import shutil
import socket
import struct
import subprocess
import sys

IFCONFIG_CANDIDATES = (
    "/data/data/com.termux/files/usr/bin/ifconfig",
    "/system/bin/ifconfig",
    "/usr/bin/ifconfig",
    "/sbin/ifconfig",
)


def _run_ifconfig():
    exe = next((p for p in IFCONFIG_CANDIDATES if shutil.os.path.isfile(p)), None)
    if not exe:
        exe = shutil.which("ifconfig")
    if not exe:
        return ""
    try:
        return subprocess.run(
            [exe], capture_output=True, text=True, timeout=5
        ).stdout or ""
    except Exception:  # noqa: BLE001
        return ""


def _parse_ifconfig(text):
    """[(interface, ipv4), ...] from ``ifconfig`` output."""
    found = []
    for block in re.split(r"\n(?=\S)", text.strip()):
        head = block.split(":", 1)[0].strip()
        name = head.split()[0] if head else ""
        match = re.search(r"inet\s+(?:addr:)?(\d{1,3}(?:\.\d{1,3}){3})", block)
        if name and match:
            found.append((name, match.group(1)))
    return found


def _ioctl_addresses():
    def address(name):
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            request = struct.pack("256s", name.encode("utf-8")[:15])
            result = fcntl.ioctl(sock.fileno(), 0x8915, request)  # SIOCGIFADDR
            return socket.inet_ntoa(result[20:24])
        except OSError:
            return ""
        finally:
            sock.close()

    try:
        names = [name for _index, name in socket.if_nameindex()]
    except OSError:
        names = []
    return [(name, address(name)) for name in names if address(name)]


def interfaces():
    found = _parse_ifconfig(_run_ifconfig())
    if not found:
        found = _ioctl_addresses()
    return found


def main():
    want_p2p = "--p2p" in sys.argv[1:]
    found = interfaces()
    if want_p2p:
        for _name, ip in found:
            if ip.startswith("192.168.49."):
                print(ip)
                return 0
        return 1
    wifi = [
        (name, ip) for name, ip in found
        if any(tag in name.lower() for tag in ("wlan", "wifi", "swlan", "ap0"))
    ]
    for group in (wifi, found):
        for _name, ip in group:
            if ip.startswith("192.168.") and not ip.startswith("192.168.49."):
                print(ip)
                return 0
    # NOTE: deliberately no fallback to 192.168.49.x (Wi-Fi Direct/p2p) in
    # default mode - binding the TV-facing server there made it unreachable
    # on the home Wi-Fi. Exiting 1 makes the service retry in a few seconds
    # until wlan0 gets its address, which is the correct behaviour.
    # Last resort: any other private address that is not a tunnel/loopback
    # and not the p2p subnet.
    for name, ip in found:
        if name.startswith(("lo", "tun", "wg", "dummy")):
            continue
        if ip.startswith(("10.", "172.", "127.", "192.168.49.")):
            continue
        print(ip)
        return 0
    return 1


if __name__ == "__main__":
    sys.exit(main())
