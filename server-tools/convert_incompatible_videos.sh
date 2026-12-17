#!/data/data/com.termux/files/usr/bin/bash
# Convert only videos that are likely problematic for FlameTV phone playback
# into a compatible MP4 (H.264 video + AAC audio) in the SAME folder.
# Safe mode: keeps the original and writes "<name>.compatible.mp4" next to it.
#
# Usage:
#   ./convert_incompatible_videos.sh                 # scan default FlameTV folder
#   ./convert_incompatible_videos.sh /path/to/dir    # scan a specific folder
#   DRY_RUN=1 ./convert_incompatible_videos.sh       # show what would be converted
#
# Notes:
# - On-demand only (no service). Run manually so Termux is not killed.
# - Skips files that already have a valid .compatible.mp4 output.
# - Skips files already compatible (H.264 video + AAC audio in MP4).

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

tmpdir="${TMPDIR:-/data/data/com.termux/files/usr/tmp}"
mkdir -p "$tmpdir"

needs_convert() {
  local f="$1"
  # Returns 0 if conversion needed, 1 if already compatible.
  local vcodec acodec
  vcodec=$(ffprobe -v error -select_streams v:0 -show_entries stream=codec_name -of default=nw=1:nk=1 -- "$f" 2>/dev/null | head -n1 | tr '[:upper:]' '[:lower:]')
  acodec=$(ffprobe -v error -select_streams a:0 -show_entries stream=codec_name -of default=nw=1:nk=1 -- "$f" 2>/dev/null | head -n1 | tr '[:upper:]' '[:lower:]')

  # No video stream -> skip (not a playable video we can normalize)
  if [ -z "$vcodec" ]; then
    return 2
  fi

  # Compatible enough for phone/TV ExoPlayer: H.264 + AAC (or no audio) in MP4.
  # We still convert non-mp4 containers when codec is odd? For safety, only require codecs.
  # If video is already h264 and audio is aac or missing, it's "playable format" for most devices.
  if [ "$vcodec" = "h264" ]; then
    if [ -z "$acodec" ] || [ "$acodec" = "aac" ] || [ "$acodec" = "mp3" ]; then
      return 1
    fi
  fi
  return 0
}

is_valid_mp4() {
  local f="$1"
  [ -s "$f" ] || return 1
  ffprobe -v error -show_entries format=duration -of default=nw=1:nk=1 -- "$f" >/dev/null 2>&1
}

converted=0
skipped=0
failed=0
would=0

while IFS= read -r -d '' f; do
  base="$(basename "$f")"
  # Skip our own outputs and temp files.
  case "$base" in
    *.compatible.mp4|*.compatible.*.part) skipped=$((skipped+1)); continue ;;
  esac

  dir="$(dirname "$f")"
  stem="${base%.*}"
  out="$dir/$stem.compatible.mp4"
  part="$out.part"

  if [ -f "$out" ] && is_valid_mp4 "$out"; then
    echo "SKIP (already converted): $base"
    skipped=$((skipped+1))
    continue
  fi

  # Keep partials if they exist (may be completable/resumable manually).
  if [ -f "$part" ]; then
    echo "SKIP (partial exists, leaving it): $part"
    skipped=$((skipped+1))
    continue
  fi

  if needs_convert "$f"; then
    :
  else
    rc=$?
    if [ "$rc" -eq 1 ]; then
      echo "SKIP (already compatible): $base"
      skipped=$((skipped+1))
    else
      echo "SKIP (no video stream): $base"
      skipped=$((skipped+1))
    fi
    continue
  fi

  echo "NEEDS CONVERT: $base"
  echo "  -> $out"
  if [ "$DRY_RUN" = "1" ]; then
    would=$((would+1))
    continue
  fi

  rm -f -- "$part"
  # Single ffmpeg, friendly priority. Software decode/encode is CPU heavy on phone.
  # -map 0:v:0 -map 0:a? keeps first video and optional audio (add more audio maps if desired).
  # -movflags +faststart for quick playback start.
  if nice -n 10 ffmpeg -hide_banner -loglevel error -stats -y \
      -i "$f" \
      -map 0:v:0 -map 0:a? \
      -c:v libx264 -preset "$PRESET" -crf "$CRF" -pix_fmt yuv420p \
      -c:a aac -b:a "$AUDIO_BR" -ac 2 \
      -movflags +faststart \
      -f mp4 "$part"; then
    if is_valid_mp4 "$part"; then
      mv -f -- "$part" "$out"
      echo "OK: $out"
      converted=$((converted+1))
    else
      echo "FAIL (invalid output, keeping partial for inspection/resume): $part" >&2
      failed=$((failed+1))
    fi
  else
    echo "FAIL (ffmpeg error, keeping partial for inspection/resume): $part" >&2
    failed=$((failed+1))
  fi

  # Small pause to reduce thermal pressure on phone.
  sleep 1
done < <(find "$MEDIA_DIR" -maxdepth 2 -type f \( \
  -iname '*.mp4' -o -iname '*.mkv' -o -iname '*.avi' -o -iname '*.mov' -o \
  -iname '*.webm' -o -iname '*.m4v' -o -iname '*.ts' -o -iname '*.m2ts' \
\) -print0 | sort -z)

echo "---"
echo "Converted: $converted  Skipped: $skipped  Failed: $failed  Would-convert(DRY_RUN): $would"
echo "Folder: $MEDIA_DIR"
