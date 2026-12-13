#!/data/data/com.termux/files/usr/bin/sh
# Start the FlameTV automatic torrent sync watcher (idempotent).
# Safe to run any time: refuses to start a second instance.
HOME_DIR=/data/data/com.termux/files/home
PIDFILE="$HOME_DIR/auto_sync_torrents.pid"

if [ -f "$PIDFILE" ]; then
    OLD=$(cat "$PIDFILE" 2>/dev/null)
    if [ -n "$OLD" ] && kill -0 "$OLD" 2>/dev/null; then
        echo "auto-sync already running (pid $OLD)"
        exit 0
    fi
fi

# Keep the CPU awake while polling so downloads finalize promptly
# (no-op if termux-api is not installed).
command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock

cd "$HOME_DIR" || exit 1
nohup python3 -u "$HOME_DIR/auto_sync_torrents.py" --watch >> "$HOME_DIR/auto_sync.log" 2>&1 &
echo "auto-sync started (pid $!)"
