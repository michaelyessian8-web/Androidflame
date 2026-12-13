#!/data/data/com.termux/files/usr/bin/sh
# Durable fallback media server: serves the canonical library folder
# /storage/emulated/0/FlameTV on port 8000 (the FlameTV APK also has a
# built-in server on 8100 with mDNS auto-discovery; this one keeps working
# even if the app process is closed). Idempotent.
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
nohup python3 -m http.server 8000 --bind 0.0.0.0 --directory "$LIB" > "$HOME/media_server.log" 2>&1 &
echo $! > "$PIDFILE"
echo "media server started (pid $!), serving $LIB on :8000"
