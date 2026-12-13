#!/usr/bin/env python3
"""Automatic FlameTV torrent sync watcher.

Polls ~/torrents (the virtual folder served to FlameTV) and
/storage/emulated/0/Download every 30 seconds, forever:

  - When a torrent finishes downloading into Download/, its keeper (highest
    resolution, then largest) is MOVED into ~/torrents as a real file
    (no symlinks) and the Download copy is removed - storage is reclaimed
    and there is exactly one copy of every episode/movie.
  - Moves on the same filesystem are plain atomic renames: a finished
    torrent is never copied a second time, so peak storage stays flat.
    Across volumes (SD card / network mount) a verified staged copy is
    used instead.
  - A file is only moved once it is provably finished: size AND mtime must
    be unchanged across polls, and every duplicate copy must be >=99.5% of
    the keeper size. Still-growing downloads are logged and left alone.
  - Duplicate ripped copies in Download are deleted once finished.
  - Matching subtitle sidecars (.srt/.vtt/.ass/.ssa) are moved into
    ~/torrents alongside their video.
  - Personal videos (DCIM/Pictures/Camera/WhatsApp, IMG_/VID_/SCREEN_...
    names) and non-scene files are never touched. FlameTV.apk etc. in
    Download are ignored.

The destination is the "virtual storage" FlameTV streams from. Override it
without editing this file with FLAMETV_MEDIA_DIR (and FLAMETV_DOWNLOAD_DIR
for the downloader's own folder) - e.g. an SD card or rclone mount, which
keeps the phone's internal storage free.

Usage:
  python3 auto_sync_torrents.py            # watch forever (default)
  python3 auto_sync_torrents.py --watch    # same
  python3 auto_sync_torrents.py --once     # one stability-checked pass

Single instance enforced via ~/auto_sync_torrents.pid.
Start it detached with ~/start_auto_sync.sh (also hooked into Termux:Boot).
"""
import os
import re
import shutil
import signal
import sys
import time
from datetime import datetime

HOME = "/data/data/com.termux/files/home"
# Canonical library home: shared storage, so the FlameTV APK's built-in
# server can serve it directly (~/torrents is a symlink to this folder).
# Both paths can be redirected (e.g. to an SD card or an rclone/network mount)
# without editing this file:
#   FLAMETV_MEDIA_DIR=/storage/XXXX-XXXX/FlameTV
#   FLAMETV_DOWNLOAD_DIR=/storage/XXXX-XXXX/Download
DEST = os.environ.get("FLAMETV_MEDIA_DIR", "/storage/emulated/0/FlameTV")
DOWNLOAD = os.environ.get("FLAMETV_DOWNLOAD_DIR", "/storage/emulated/0/Download")
PIDFILE = os.path.join(HOME, "auto_sync_torrents.pid")
POLL_SECONDS = 30

VIDEO_EXTS = {
    ".mkv", ".mp4", ".m4v", ".mov", ".webm", ".avi", ".divx",
    ".ts", ".mts", ".m2ts", ".mpg", ".mpeg", ".m2v", ".vob",
    ".wmv", ".asf", ".flv", ".f4v", ".3gp", ".3g2", ".ogv", ".rmvb",
}
SIDECAR_EXTS = {".srt", ".vtt", ".ass", ".ssa", ".sub"}
PERSONAL_SEGMENTS = {"dcim", "pictures", "camera", "whatsapp"}
PERSONAL_NAME = re.compile(r"^(img|vid|mvimg|mov|screen|vido|pxl|dsc)[_\-\d]", re.I)
SCENE_MARKERS = re.compile(
    r"(s\d{1,2}e\d{1,3}|\b(2160p|1080p|720p|480p|4k)\b|web[-_. ]?dl|bluray|blu[-_. ]?ray|"
    r"hevc|x26[45]|h\.?26[45]|eztv|yts|amzn|webrip|hdrip|\bweb\b|ddp5|aac5)",
    re.I,
)

_stop = False


def _handle(signum, _frame):
    global _stop
    _stop = True


def log(msg):
    print(f"[{datetime.now().strftime('%Y-%m-%d %H:%M:%S')}] {msg}", flush=True)


def is_personal(path):
    if {p.lower() for p in path.split(os.sep)} & PERSONAL_SEGMENTS:
        return True
    return bool(PERSONAL_NAME.match(os.path.basename(path)))


def clean_title(text):
    text = re.sub(r"[^a-z0-9 ]", " ", text.lower())
    return " ".join(t for t in text.split() if t not in {"www", "uindex", "org", "com"})


def group_key(name):
    low = name.lower()
    ep = re.search(r"s(\d{1,2})e(\d{1,3})", low)
    if ep:
        return ("tv", clean_title(low[: ep.start()]), int(ep.group(1)), int(ep.group(2)))
    year = re.search(r"(?<![0-9])(19[0-9]{2}|20[0-2][0-9])(?![0-9])", low)
    if year:
        return ("movie", clean_title(low[: year.start()]), int(year.group(1)))
    return ("other", clean_title(os.path.splitext(low)[0]))


def resolution_score(name):
    low = name.lower()
    for token, score in (("2160p", 4), ("4k", 4), ("1080p", 3), ("720p", 2), ("480p", 1)):
        if token in low:
            return score
    return 0


def in_dest(path):
    return os.path.abspath(path).startswith(os.path.abspath(DEST) + os.sep)


def label(key):
    if key[0] == "tv":
        return f"{key[1]} S{key[2]:02d}E{key[3]:02d}"
    return " ".join(str(x) for x in key)


def collect():
    """group_key -> list of (realpath, size, mtime_ns). Symlinks resolved,
    partial-download temp files (.part/.!qB/...) ignored by extension."""
    groups = {}
    seen = set()
    for root in (DEST, DOWNLOAD):
        if not os.path.isdir(root):
            continue
        for dirpath, _dirs, files in os.walk(root):
            for fn in files:
                if os.path.splitext(fn)[1].lower() not in VIDEO_EXTS:
                    continue
                if ".part" in fn.lower() or fn.endswith(".!qB"):
                    continue
                path = os.path.join(dirpath, fn)
                if is_personal(path) or not SCENE_MARKERS.search(fn):
                    continue
                rp = os.path.realpath(path)
                if rp in seen or not os.path.isfile(rp):
                    continue
                seen.add(rp)
                st = os.stat(rp)
                if st.st_size == 0:
                    continue
                groups.setdefault(group_key(os.path.basename(rp)), []).append(
                    (rp, st.st_size, st.st_mtime_ns)
                )
    return groups


def pick_keeper(cands):
    return max(cands, key=lambda c: (resolution_score(c[0]), c[1], 1 if in_dest(c[0]) else 0))


def prune_empty_parents(dirpath):
    dl = os.path.abspath(DOWNLOAD)
    parent = os.path.abspath(dirpath)
    while parent.startswith(dl) and parent != dl:
        try:
            os.rmdir(parent)
        except OSError:
            break
        parent = os.path.dirname(parent)


def move_file(src, dst):
    """Move src to dst (real file in DEST) with a same-volume atomic rename,
    so the virtual folder never needs a second full copy of the video (that
    is what kept device storage free). Across volumes (SD card / network
    mount) fall back to a staged copy verified by size, then swap in."""
    src_abs = os.path.abspath(src)
    dst_abs = os.path.abspath(dst)
    if src_abs == dst_abs:
        return
    os.makedirs(os.path.dirname(dst_abs), exist_ok=True)
    try:
        same_volume = os.stat(src_abs).st_dev == os.stat(os.path.dirname(dst_abs)).st_dev
    except OSError:
        same_volume = False
    if same_volume:
        os.replace(src_abs, dst_abs)
        prune_empty_parents(os.path.dirname(src_abs))
        return
    size = os.path.getsize(src_abs)
    stage = os.path.join(
        os.path.dirname(dst_abs), ".autosync-" + os.path.basename(dst_abs) + ".part"
    )
    if not (os.path.isfile(stage) and os.path.getsize(stage) == size):
        if os.path.exists(stage):
            os.remove(stage)
        shutil.copyfile(src_abs, stage)
    if os.path.getsize(stage) != size:
        raise IOError(f"copy size mismatch for {src_abs}")
    os.replace(stage, dst_abs)
    os.remove(src_abs)
    prune_empty_parents(os.path.dirname(src_abs))


def delete_copy(path):
    size = os.path.getsize(path) if os.path.exists(path) else 0
    os.remove(path)
    prune_empty_parents(os.path.dirname(path))
    return size


def move_sidecars_for(keeper_path):
    """Move .srt/.vtt/.ass sidecars sitting next to a keeper (same folder, and
    a Subs/ subfolder if present) into DEST under their own names."""
    src_dir = os.path.dirname(keeper_path)
    moved = 0
    candidates = []
    if os.path.isdir(src_dir):
        candidates += [os.path.join(src_dir, f) for f in os.listdir(src_dir)]
        subs = os.path.join(src_dir, "Subs")
        if os.path.isdir(subs):
            candidates += [os.path.join(subs, f) for f in os.listdir(subs)]
    for cand in candidates:
        if not os.path.isfile(cand):
            continue
        if os.path.splitext(cand)[1].lower() not in SIDECAR_EXTS:
            continue
        dst = os.path.join(DEST, os.path.basename(cand))
        if os.path.exists(dst):
            continue
        try:
            move_file(cand, dst)
            moved += 1
            log(f"SIDECAR moved {os.path.basename(cand)} -> virtual folder")
        except OSError as e:
            log(f"SIDECAR failed {cand}: {e}")
    return moved


def move_orphan_sidecars():
    """Sidecars left in Download (e.g. subs of an already-moved video) whose
    stem matches a DEST video, or whose folder matches a DEST title, are
    moved into the virtual folder. Unmatched sidecars are left alone."""
    dest_stems = set()
    dest_firstwords = set()
    if os.path.isdir(DEST):
        for fn in os.listdir(DEST):
            if os.path.splitext(fn)[1].lower() in VIDEO_EXTS:
                dest_stems.add(os.path.splitext(fn)[0].lower())
                key = group_key(fn)
                if key[1]:
                    dest_firstwords.add(key[1].split()[0])
    if not dest_stems or not os.path.isdir(DOWNLOAD):
        return
    for dirpath, _dirs, files in os.walk(DOWNLOAD):
        for fn in files:
            if os.path.splitext(fn)[1].lower() not in SIDECAR_EXTS:
                continue
            path = os.path.join(dirpath, fn)
            if is_personal(path):
                continue
            stem_match = os.path.splitext(fn)[0].lower() in dest_stems
            folder_match = False
            if not stem_match:
                for parent in (dirpath, os.path.dirname(dirpath)):
                    words = clean_title(os.path.basename(parent)).split()
                    if words and words[0] in dest_firstwords:
                        folder_match = True
                        break
            if not (stem_match or folder_match):
                continue
            dst = os.path.join(DEST, fn)
            if os.path.exists(dst):
                continue
            try:
                move_file(path, dst)
                log(f"SIDECAR moved {fn} -> virtual folder")
            except OSError as e:
                log(f"SIDECAR failed {path}: {e}")


def finalize_group(key, cands, keeper):
    """Move keeper into DEST (as a real file) if needed, delete all other
    copies, move its sidecars. Returns bytes freed."""
    keeper_path = keeper[0]
    final_path = os.path.join(DEST, os.path.basename(keeper_path))
    freed = 0
    if not in_dest(keeper_path):
        move_file(keeper_path, final_path)
        move_sidecars_for(keeper_path)
    for path, size, _mt in cands:
        if os.path.abspath(path) == os.path.abspath(keeper_path):
            continue
        if os.path.abspath(path) == os.path.abspath(final_path):
            continue  # overwritten in place by the keeper move
        if os.path.exists(path):
            try:
                freed += delete_copy(path)
                log(f"  deleted duplicate {os.path.basename(path)} ({size/1e9:.2f} GB)")
            except OSError as e:
                log(f"  delete failed {path}: {e}")
    return freed


def run_pass(prev_sigs):
    """One sync pass. prev_sigs: path -> (size, mtime_ns) from previous poll
    (None on the first poll). Returns current signatures."""
    groups = collect()
    total_freed = 0
    for key in sorted(groups, key=str):
        cands = groups[key]
        keeper = pick_keeper(cands)
        keeper_path, keeper_size, _kmt = keeper
        if in_dest(keeper_path):
            unfinished = [c for c in cands if c[0] != keeper_path and c[1] < keeper_size * 0.995]
            if unfinished:
                pct = 100.0 * min(c[1] for c in unfinished) / keeper_size if keeper_size else 0.0
                log(f"DOWNLOADING {label(key)}  (duplicate rip at {pct:.1f}% still fetching - untouched)")
            else:
                freed = finalize_group(key, cands, keeper)
                total_freed += freed
                log(f"COMPLETE   {label(key)}  [real file in virtual folder]  freed {freed/1e9:.2f} GB")
        else:
            stable = prev_sigs is not None and all(
                prev_sigs.get(p) == (s, m) for p, s, m in cands
            )
            dups_done = all(s >= keeper_size * 0.995 for _p, s, _m in cands)
            if stable and dups_done:
                freed = finalize_group(key, cands, keeper)
                total_freed += freed
                log(f"MOVED      {label(key)}  [Download -> virtual folder]  freed {freed/1e9:.2f} GB")
            elif not dups_done:
                smallest = min(s for _p, s, _m in cands)
                pct = 100.0 * smallest / keeper_size if keeper_size else 0.0
                log(f"DOWNLOADING {label(key)}  ({pct:.1f}% - a copy is still being fetched, untouched)")
            else:
                log(f"WAITING    {label(key)}  (download looks finished, confirming stability before moving)")
    move_orphan_sidecars()
    sigs = {p: (s, m) for cands in groups.values() for p, s, m in cands}
    if total_freed:
        log(f"Reclaimed this pass: {total_freed/1e9:.2f} GB")
    return sigs


def acquire_pidfile():
    if os.path.exists(PIDFILE):
        try:
            with open(PIDFILE) as f:
                old = int(f.read().strip())
            os.kill(old, 0)
            log(f"Already running (pid {old}). Exiting.")
            return False
        except (OSError, ValueError):
            pass  # stale pidfile
    with open(PIDFILE, "w") as f:
        f.write(str(os.getpid()))
    return True


def release_pidfile():
    try:
        with open(PIDFILE) as f:
            if int(f.read().strip()) == os.getpid():
                os.remove(PIDFILE)
    except (OSError, ValueError):
        pass


def main():
    os.makedirs(DEST, exist_ok=True)
    signal.signal(signal.SIGTERM, _handle)
    signal.signal(signal.SIGINT, _handle)

    if "--once" in sys.argv:
        log("One-shot pass: sampling sizes, then confirming after one interval...")
        prev = {p: (s, m) for cands in collect().values() for p, s, m in cands}
        time.sleep(POLL_SECONDS)
        run_pass(prev)
        log("One-shot pass done.")
        return 0

    if not acquire_pidfile():
        return 1
    log(f"Auto-sync watcher started (pid {os.getpid()}), polling every {POLL_SECONDS}s.")
    prev = None
    try:
        while not _stop:
            prev = run_pass(prev)
            for _ in range(POLL_SECONDS):
                if _stop:
                    break
                time.sleep(1)
    finally:
        release_pidfile()
    log("Auto-sync watcher stopped.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
