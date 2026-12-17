#!/data/data/com.termux/files/usr/bin/bash
# Convert ALL videos in the FlameTV media dir to H.264/AAC MP4 and REPLACE
# the original after the new file is verified.
#
# Safe replacement flow:
#   1. Detect files that are NOT already H.264 + AAC audio in an MP4 container.
#   2. Convert to "<name>.compatible.mp4.tmp" next to the original.
#   3. Verify output with ffprobe (duration, valid MP4).
#   4. Atomically replace original with the converted file.
#   5. On failure: keep original untouched, leave .tmp for inspection.
#
# Usage:
#   ./convert_all_to_compatible.sh                   # scan default FlameTV folder
#   ./convert_all_to_compatible.sh /path/to/dir      # scan a specific folder
#   DRY_RUN=1 ./convert_all_to_compatible.sh         # show what would be converted
#
set -u

MEDIA_DIR="${1:-${FLAMETV_MEDIA_DIR:-/storage/emulated/0/FlameTV}}"
DRY_RUN="${DRY_RUN:-0}"
CRF="${CRF:-23}"
PRESET="${PRESET:-veryfast}"
AUDIO_BR="${AUDIO_BR:-160k}"

if ! command -v ffmpeg >/dev/null 2>&1; then
  echo "ffmpeg not found. Install with: pkg install ffmpeg" >&2
  exit 1
fi
if ! command -v ffprobe >/dev/null 2>&1; then
  echo "ffprobe not found. Install with: pkg install ffmpeg" >&2
  exit 1
fi
if [ ! -d "$MEDIA_DIR" ]; then
  echo "Media dir not found: $MEDIA_DIR" >&2
  exit 1
fi

is_compatible() {
  local f="$1"
  local vcodec acodec container
  vcodec=$(ffprobe -v error -select_streams v:0 -show_entries stream=codec_name -of default=nw=1:nk=1 -- "$f" 2>/dev/null | head -n1 | tr '[:upper:]' '[:lower:]')
  acodec=$(ffprobe -v error -select_streams a:0 -show_entries stream=codec_name -of default=nw=1:nk=1 -- "$f" 2>/dev/null | head -n1 | tr '[:upper:]' '[:lower:]')
  container=$(ffprobe -v error -show_entries format=format_name -of default=nw=1:nk=1 -- "$f" 2>/dev/null | head -n1 | tr '[:upper:]' '[:lower:]')

  [ -z "$vcodec" ] && return 1   # no video -> skip
  # H.264 video + AAC audio (or no audio) in MP4 container = already compatible
  [ "$vcodec" = "h264" ] || return 0
  [ -z "$acodec" ] || [ "$acodec" = "aac" ] || [ "$acodec" = "mp3" ] || return 0
  echo "$container" | grep -q 'mp4' && return 1 || return 0
}

is_valid_mp4() {
  local f="$1"
  [ -s "$f" ] || return 1
  ffprobe -v error -show_entries format=duration -of default=nw=1:nk=1 -- "$f" >/dev/null 2>&1
}

log() { echo "$(date '+%H:%M:%S') $*"; }

converted=0
skipped=0
failed=0
would=0

while IFS= read -r -d '' f; do
  base="$(basename "$f")"
  case "$base" in
    *.compatible.mp4|*.compatible.*.part|*.compatible.tmp) skipped=$((skipped+1)); continue ;;
    *.tmp|*.part) skipped=$((skipped+1)); continue ;;
  esac

  dir="$(dirname "$f")"
  stem="${base%.*}"
  tmp="$dir/$stem.compatible.tmp"
  out="$dir/$stem.compatible.mp4"

  # Already compatible -> skip (no conversion needed at all)
  if is_compatible "$f"; then
    echo "SKIP (already compatible): $base"
    skipped=$((skipped+1))
    continue
  fi

  echo "CONVERT: $base"
  echo "  -> $tmp"
  if [ "$DRY_RUN" = "1" ]; then
    would=$((would+1))
    continue
  fi

  rm -f -- "$tmp"
  if nice -n 10 ffmpeg -hide_banner -loglevel error -stats -y \
      -i "$f" \
      -map 0:v:0 -map 0:a? \
      -c:v libx264 -preset "$PRESET" -crf "$CRF" -pix_fmt yuv420p \
      -c:a aac -b:a "$AUDIO_BR" -ac 2 \
      -movflags +faststart \
      -f mp4 "$tmp"; then
    if is_valid_mp4 "$tmp"; then
      # Atomic replace: original stays until tmp is confirmed good.
      mv -f -- "$tmp" "$out"
      # Replace original file name with the compatible MP4:
      # move compatible.mp4 over the original (atomic on same filesystem).
      mv -f -- "$out" "$f"
      echo "OK (replaced): $base"
      converted=$((converted+1))
    else
      echo "FAIL (invalid output, keeping original): $base" >&2
      failed=$((failed+1))
    fi
  else
    echo "FAIL (ffmpeg error, keeping original): $base" >&2
    failed=$((failed+1))
  fi

  # Small pause to reduce thermal pressure on phone.
  sleep 1
done < <(find "$MEDIA_DIR" -maxdepth 2 -type f \( \
  -iname '*.mp4' -o -iname '*.mkv' -o -iname '*.avi' -o -iname '*.mov' -o \
  -iname '*.webm' -o -iname '*.m4v' -o -iname '*.ts' -o -iname '*.m2ts' \
\) -print0 | sort -z)

echo "=== Summary: converted=$converted skipped=$skipped failed=$failed would=$would ==="