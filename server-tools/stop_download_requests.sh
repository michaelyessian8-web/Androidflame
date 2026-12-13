#!/data/data/com.termux/files/usr/bin/sh
# Stop the FlameTV download-request worker (only its own pidfile is used;
# never `pkill -f`, which could match the shell that started it).
HOME_DIR=/data/data/com.termux/files/home
PIDFILE="$HOME_DIR/download_requests.pid"

if [ ! -f "$PIDFILE" ]; then
    echo "download-request worker is not running (no pidfile)"
    exit 0
fi
PID=$(cat "$PIDFILE" 2>/dev/null)
if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
    kill "$PID" 2>/dev/null
    sleep 1
    kill -0 "$PID" 2>/dev/null && kill -9 "$PID" 2>/dev/null
    echo "download-request worker stopped (pid $PID)"
else
    echo "stale pidfile removed"
fi
rm -f "$PIDFILE"
