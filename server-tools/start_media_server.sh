#!/data/data/com.termux/files/usr/bin/sh
# Durable fallback media server: serves the canonical library folder
# /storage/emulated/0/FlameTV on port 8000 (the FlameTV APK also has a
# built-in server on 8100 with mDNS auto-discovery; this one keeps working
# even if the app process is closed). Idempotent.
#
# PRIVACY: binds ONLY to this device's Wi-Fi/LAN IPv4 address - never
# 0.0.0.0 - so the library is reachable from your home LAN only, never
# from the internet or other networks. Never port-forward this server.
#
# Uses serve_library.py when available (real HTTP Range 206/416 for
# streaming/seeking; listings stay in the relative-href format the app
# crawler parses). Falls back to python3 -m http.server otherwise.
LIB="/storage/emulated/0/FlameTV"
PIDFILE="$HOME/media_server.pid"
mkdir -p "$LIB"
if [ -f "$PIDFILE" ]; then
    OLD=$(cat "$PIDFILE" 2>/dev/null)
    if [ -n "$OLD" ] && kill -0 "$OLD" 2>/dev/null; then
        echo "media server already running (pid $OLD)"
        exit 0
    fi
fi
command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock
IP=$(ip -4 addr show wlan0 2>/dev/null | awk '/inet /{split($2,a,"/"); print a[1]; exit}')
# Prefer the home Wi-Fi address; skip the Wi-Fi Direct (SiFi, 192.168.49.x)
# address unless it is the only one - the app's built-in server (:8100)
# serves that link, this fallback serves the regular LAN.
[ -n "$IP" ] || IP=$(hostname -I 2>/dev/null | tr ' ' '\n' | grep -E '^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$' | grep -v '^192\.168\.49\.' | head -1)
[ -n "$IP" ] || IP=$(hostname -I 2>/dev/null | tr ' ' '\n' | grep -E '^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$' | head -1)
BIND="${IP:-127.0.0.1}"
SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
SRV_PY=""
for cand in "$SCRIPT_DIR/serve_library.py" "$HOME/serve_library.py"; do
    if [ -f "$cand" ]; then SRV_PY="$cand"; break; fi
done
if [ -n "$SRV_PY" ]; then
    nohup python3 "$SRV_PY" --port 8000 --bind "$BIND" --directory "$LIB" > "$HOME/media_server.log" 2>&1 &
    KIND="serve_library.py"
else
    nohup python3 -m http.server 8000 --bind "$BIND" --directory "$LIB" > "$HOME/media_server.log" 2>&1 &
    KIND="http.server fallback"
fi
echo $! > "$PIDFILE"
echo "media server started (pid $!), serving $LIB on http://$BIND:8000 (home LAN only, $KIND)"
