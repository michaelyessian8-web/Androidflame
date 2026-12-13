#!/data/data/com.termux/files/usr/bin/sh
# Start the FlameTV download-request worker (idempotent).
# It reads the queue written by the phone app's Discover screen and asks
# Transmission (loopback RPC) to download into the virtual folder.
#
# One-time prerequisites:
#   pkg install transmission
#   transmission-daemon            # or add it to ~/.bashrc / Termux:Boot
#   # optional RSS feeds (no scraping - only feeds you may use):
#   echo '{"rss_feeds":["https://example.test/feed.xml"]}' \
#       > ~/flametv-automation.json
#
# Storage: downloads go directly to the virtual folder. To keep internal
# storage free, export FLAMETV_MEDIA_DIR before starting (SD card or a
# network mount), e.g.:
#   FLAMETV_MEDIA_DIR=/storage/XXXX-XXXX/FlameTV sh start_download_requests.sh

HOME_DIR=/data/data/com.termux/files/home
PIDFILE="$HOME_DIR/download_requests.pid"
SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)

if [ -f "$PIDFILE" ]; then
    OLD=$(cat "$PIDFILE" 2>/dev/null)
    if [ -n "$OLD" ] && kill -0 "$OLD" 2>/dev/null; then
        echo "download-request worker already running (pid $OLD)"
        exit 0
    fi
fi

# Keep the CPU awake so queued requests are picked up promptly.
command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock

WORKER=""
for cand in "$SCRIPT_DIR/download_requests.py" "$HOME_DIR/download_requests.py"; do
    if [ -f "$cand" ]; then WORKER="$cand"; break; fi
done
if [ -z "$WORKER" ]; then
    echo "download_requests.py not found (copy it next to this script or into $HOME_DIR)"
    exit 1
fi

cd "$HOME_DIR" || exit 1
nohup python3 -u "$WORKER" --watch >> "$HOME_DIR/download_requests.log" 2>&1 &
echo "download-request worker started (pid $!)"
echo "queue: ${FLAMETV_QUEUE:-/storage/emulated/0/FlameTV/.requests/queue.jsonl}"
echo "logs: $HOME_DIR/download_requests.log"
