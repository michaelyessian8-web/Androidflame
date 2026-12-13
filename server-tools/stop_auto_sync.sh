#!/data/data/com.termux/files/usr/bin/sh
# Stop the FlameTV automatic torrent sync watcher.
for NAME in auto_sync_torrents media_server media_server_p2p; do
    PIDFILE="$HOME/${NAME}.pid"
    if [ -f "$PIDFILE" ]; then
        PID=$(cat "$PIDFILE" 2>/dev/null)
        if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
            kill "$PID" && echo "stopped $NAME (pid $PID)"
        else
            echo "$NAME not running"
        fi
        rm -f "$PIDFILE"
    else
        echo "$NAME not running"
    fi
done
