#!/usr/bin/env python3
"""FlameTV "Play now" streaming sessions (phone/Termux host side).

Goal: tap a TMDB title on the phone *or the TV* and start watching without a
permanent download and without waiting for the whole file. The host does all
the work; the TV only receives an HTTP stream, so it stores nothing.

How it works
------------
1. ``start(request)`` resolves a magnet exactly like the download-request
   worker does (user-pasted magnet / configured API source / RSS feed), adds
   it to Transmission *inside its own temporary folder* with sequential
   download enabled, and keeps only the largest video file wanted.
2. ``status(id)`` reports progress. A stream becomes playable when the
   contiguous downloaded prefix is either the whole file (fast swarm: waits
   so seeking is perfect) or at least a healthy buffer (slow swarm: start
   watching while it keeps downloading).
3. ``available(id)`` / ``file_for(id)`` let ``serve_library.py`` stream the
   growing file with Range support, pausing at the downloaded frontier.
4. ``stop(id)`` removes the torrent *and deletes its temporary data*.
   ``gc()`` does the same for abandoned sessions (no reads for 30 minutes,
   or older than 6 hours), so storage never slowly fills up.

Only loopback Transmission RPC is used; this module opens no ports itself.
It is imported by ``serve_library.py`` (no extra daemon needed).
"""
import base64
import json
import os
import shutil
import threading
import time
import urllib.parse

import download_requests as dr

HOME = os.environ.get("FLAMETV_HOME") or "/data/data/com.termux/files/home"
if not os.path.isdir(HOME):
    HOME = os.path.expanduser("~")

ROOT = os.environ.get("FLAMETV_STREAM_DIR") or os.path.join(HOME, "flametv-streams")

IDLE_SECONDS = 30 * 60          # no byte served -> delete the temporary copy
MAX_LIFETIME = 6 * 60 * 60      # hard cap even if something keeps polling
# Start watching after this much contiguous data at most...
BUFFER_BYTES = 96 * 1024 * 1024
# Playback may start much earlier than the comfy buffer: the HTTP layer
# holds the response open at the download frontier and resumes as pieces
# land, so a magnet stream starts after this much contiguous data.
MIN_READY_BYTES = 32 * 1024 * 1024
# ...but if the whole file is this close, finish it first (perfect seeking).
FAST_FINISH_SECONDS = 180

VIDEO_EXT = (
    ".mkv", ".mp4", ".m4v", ".avi", ".mov", ".webm", ".ts", ".m2ts",
    ".mts", ".mpg", ".mpeg", ".wmv", ".flv", ".ogv", ".divx", ".rmvb",
)

_lock = threading.RLock()
_feed_cache = {}


# --------------------------------------------------------------------------
# State helpers
# --------------------------------------------------------------------------

def _state_path(sid):
    return os.path.join(ROOT, sid + ".json")


def _load(sid):
    if not sid or "/" in sid or "\\" in sid or sid.startswith("."):
        return None
    try:
        with open(_state_path(sid), encoding="utf-8") as fh:
            value = json.load(fh)
        return value if isinstance(value, dict) else None
    except (OSError, ValueError):
        return None


def _save(state):
    os.makedirs(ROOT, exist_ok=True)
    path = _state_path(state["id"])
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as fh:
        json.dump(state, fh, ensure_ascii=False, indent=2)
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp, path)


def _all_states():
    try:
        names = os.listdir(ROOT)
    except OSError:
        return []
    states = []
    for name in names:
        if not name.endswith(".json"):
            continue
        state = _load(name[:-5])
        if state:
            states.append(state)
    return states


def _cfg():
    cfg, _path = dr.load_config()
    return cfg


def _transmission(cfg=None):
    cfg = cfg or _cfg()
    return dr.Transmission(
        cfg["transmission_url"],
        cfg.get("transmission_user", ""),
        cfg.get("transmission_pass", ""),
    )


def _sid():
    return base64.urlsafe_b64encode(os.urandom(9)).decode("ascii").rstrip("=")


def _fmt(size):
    """Human bytes with sensible units (0.5 MiB, not 0.00 GiB)."""
    try:
        value = float(int(size))
    except (TypeError, ValueError):
        return "unknown size"
    for unit in ("B", "KiB", "MiB", "GiB"):
        if value < 1024:
            return ("%d %s" % (value, unit)) if unit == "B" else (
                "%.1f %s" % (value, unit)
            )
        value /= 1024
    return "%.1f TiB" % value


# --------------------------------------------------------------------------
# Storage budget: a temporary stream may never fill the phone's storage.
# Each new magnet stream is given at most:
#   free space - safety reserve - sizes promised to other live streams
# The reserve (5% of the disk, clamped to 2-10 GiB) keeps room for the OS,
# permanent downloads and other apps. Library (external) streams are
# exempt: their files already occupy space that "free" no longer counts.
# --------------------------------------------------------------------------

def _disk_space(path=None):
    """(free, total) bytes on the filesystem holding the stream folder."""
    target = path or ROOT
    while target and not os.path.exists(target):
        target = os.path.dirname(target)
    try:
        st = os.statvfs(target or "/")
    except OSError:
        return 0, 0
    return int(st.f_bavail * st.f_frsize), int(st.f_blocks * st.f_frsize)


def _reserve_bytes(total):
    if not total:
        return 2 * 1024 * 1024 * 1024
    return max(
        2 * 1024 * 1024 * 1024,
        min(10 * 1024 * 1024 * 1024, total // 20),
    )


def _other_stream_bytes(exclude_id=None):
    total = 0
    for state in _all_states():
        if state.get("id") == exclude_id or state.get("external"):
            continue
        if state.get("state") in ("stopped", "error"):
            continue
        total += int(state.get("size") or 0)
    return total


def _stream_budget(exclude_id=None):
    """(budget, free, reserve): max size for a new temporary stream."""
    free, total = _disk_space()
    reserve = _reserve_bytes(total)
    budget = free - reserve - _other_stream_bytes(exclude_id)
    return max(0, budget), free, reserve


def _space_detail(size, exclude_id=None):
    """Explanation when size exceeds the current stream budget, else ""."""
    budget, free, reserve = _stream_budget(exclude_id)
    if not size or size <= budget:
        return ""
    return (
        "Not enough free space on the phone for this stream: it needs %s, "
        "but only %s is available for streams (%s free, %s kept in "
        "reserve). Free up space, stop another stream, or choose a "
        "smaller source."
        % (_fmt(size), _fmt(budget), _fmt(free), _fmt(reserve))
    )


# --------------------------------------------------------------------------
# Source resolution (same matching rules as the download-request worker)
# --------------------------------------------------------------------------

def _find_link(request, cfg):
    """Reuse download_requests' scoring/matching. Returns (link, detail, state)."""
    wanted_norm = dr.normalize(request.get("title", ""))
    for excluded in cfg.get("excluded_titles") or []:
        ex_norm = dr.normalize(excluded)
        if ex_norm and (ex_norm in wanted_norm or wanted_norm in ex_norm):
            return "", f"excluded by user configuration ({excluded})", False
    # Supplied magnets/.torrent URLs have no known size up front, so they
    # skip the picker cap; start()/status()/gc() enforce the same budget
    # as soon as the file size is known (see _space_detail).
    if request.get("magnet"):
        return request["magnet"].strip(), "magnet supplied with the request", "found"
    if request.get("torrentUrl"):
        return request["torrentUrl"].strip(), "torrent URL supplied with the request", "found"

    # Streaming copies are temporary and deleted after playback, so do not
    # inherit the permanent auto-download size cap. Instead the ceiling is
    # dynamic: whatever the phone can spare right now (free space minus a
    # safety reserve minus other live streams). An explicit
    # "max_stream_bytes" config may still lower it further.
    budget, free, reserve = _stream_budget()
    if budget <= 0:
        return "", (
            "Not enough free space on the phone to start a stream: %s "
            "free, %s kept in reserve. Free up space or stop another "
            "stream first." % (_fmt(free), _fmt(reserve))
        ), False
    cap = budget
    cfg_cap = cfg.get("max_stream_bytes")
    if cfg_cap:
        cap = min(cap, int(cfg_cap))
    best = None
    best_label = ""
    oversized = None
    for source in cfg.get("json_api_sources") or []:
        cache_key = ("api", source, dr.api_query_for(request).lower())
        if cache_key not in _feed_cache:
            try:
                _feed_cache[cache_key] = dr.fetch_api_entries(source, request)
            except Exception:  # noqa: BLE001 - one bad source must not stop the rest
                _feed_cache[cache_key] = []
        cand, over = dr.pick_link(
            _feed_cache[cache_key], request, cfg.get("min_score", 60), cap
        )
        if cand and (best is None or cand[0] > best[0]):
            best, best_label = cand, "API"
        if over and (oversized is None or over[0] > oversized[0]):
            oversized = over
    feeds = cfg.get("rss_feeds") or []
    if best is None and feeds:
        entries = []
        for feed in feeds:
            if feed not in _feed_cache:
                try:
                    _feed_cache[feed] = dr.parse_feed(dr.fetch_bytes(feed))
                except Exception:  # noqa: BLE001
                    _feed_cache[feed] = []
            entries.extend(_feed_cache[feed])
        if entries:
            cand, over = dr.pick_link(
                entries, request, cfg.get("min_score", 60), cap
            )
            if cand:
                best, best_label = cand, "RSS"
            if over and (oversized is None or over[0] > oversized[0]):
                oversized = over
    if best:
        _score, _magnet, title, link, size = best
        detail = f"{best_label} match"
        if size:
            detail += f" ({_fmt(size)})"
        detail += f": {title}"
        return link, detail, "found"
    if oversized:
        _score, _magnet, title, _link, size = oversized
        return "", (
            f"best source is {_fmt(size)}, above the {_fmt(cap)} currently "
            f"available for a stream (phone free space minus reserve) - "
            f"waiting for a smaller source fits better"
        ), False
    if not (cfg.get("json_api_sources") or feeds):
        return "", (
            "no torrent source configured; add rss_feeds or json_api_sources "
            "in ~/flametv-automation.json, or paste a magnet"
        ), False
    return "", (
        "no non-CAM English source matched this title closely enough (yet) "
        "- waiting for a proper release"
    ), False


# --------------------------------------------------------------------------
# Torrent + file helpers
# --------------------------------------------------------------------------

_FIELDS = [
    "id", "hashString", "name", "status", "error", "errorString",
    "percentDone", "metadataPercentComplete", "rateDownload", "eta",
    "totalSize", "sizeWhenDone", "leftUntilDone", "downloadDir",
    "pieces", "pieceSize", "pieceCount", "files", "fileStats",
    "sequentialDownload", "sequential_download", "isFinished",
]


def _torrent(trans, torrent_hash):
    response = trans._post(
        {"method": "torrent-get", "arguments": {"fields": _FIELDS, "ids": [torrent_hash]}}
    )
    torrents = (response.get("arguments") or {}).get("torrents") or []
    return torrents[0] if torrents else None


_ENGLISH_TOKENS = {"eng", "english"}
_NON_ENGLISH_TOKENS = {
    "ita", "italian", "fre", "french", "ger", "german", "rus", "russian",
    "spa", "spanish", "kor", "korean", "hin", "hindi", "jpn", "japanese",
}


def _pick_file(torrent):
    """Best video file: English-tagged first, then untagged, then largest.

    Returns (index, relname, size). Sample clips and non-English-only
    files are demoted so a pack streams the right episode/file.
    """
    files = torrent.get("files") or []
    best = (-1, None, 0)
    best_rank = None
    for index, entry in enumerate(files):
        name = entry.get("name") or ""
        length = int(entry.get("length") or 0)
        if length <= 0:
            continue
        tokens = set(dr.normalize(name).split())
        if "sample" in tokens:
            continue
        is_video = name.lower().endswith(VIDEO_EXT)
        if tokens & _ENGLISH_TOKENS:
            lang_rank = 2
        elif tokens & _NON_ENGLISH_TOKENS:
            lang_rank = 0
        else:
            lang_rank = 1
        # Prefer video; among videos prefer ENG-tagged, then untagged,
        # then non-English-only; size breaks ties.
        rank = (1 if is_video else 0, lang_rank if is_video else 0, length)
        if best_rank is None or rank > best_rank:
            best = (index, name, length)
            best_rank = rank
    if best[0] < 0:
        return -1, "", 0
    return best[0], best[1], best[2]


def _session_dirs(trans):
    """Transmission's incomplete-dir setup (partial files live there)."""
    try:
        args = trans.session_get().get("arguments") or {}
    except Exception:  # noqa: BLE001
        return {"incompleteDir": "", "renamePartial": True}
    return {
        "incompleteDir": str(args.get("incomplete-dir") or "")
        if args.get("incomplete-dir-enabled")
        else "",
        "renamePartial": bool(args.get("rename-partial-files", True)),
    }


def _resolve_path(state):
    """Where the chosen file actually is right now.

    While a download is in flight Transmission keeps it in the session
    incomplete directory (``<incomplete-dir>/<file>.part``, or
    ``<download-dir>/<file>.part`` when that feature is off) and renames /
    moves it only when complete, so the path changes mid-stream.
    """
    rel = state.get("rel") or ""
    if not rel:
        return state.get("file") or ""
    roots = [state.get("fileRoot") or state.get("dir") or ""]
    if state.get("incompleteDir"):
        roots.append(state["incompleteDir"])
    suffix = ".part" if state.get("renamePartial", True) else ""
    candidates = []
    for root in roots:
        if not root:
            continue
        candidates.append(os.path.join(root, rel))
        if suffix:
            candidates.append(os.path.join(root, rel) + suffix)
    for candidate in candidates:
        try:
            if os.path.isfile(candidate):
                return candidate
        except OSError:
            continue
    return candidates[0] if candidates else ""


def _available_bytes(torrent, file_index, file_size):
    """Contiguous downloaded prefix of the chosen file, from the bitfield.

    Sequential download fills from the start, so this is the amount the
    player can safely read. Falls back to per-file bytesCompleted when the
    bitfield is unavailable.
    """
    files = torrent.get("files") or []
    stats = torrent.get("fileStats") or []
    if file_index < 0 or file_index >= len(files):
        return 0
    offset = sum(int(f.get("length") or 0) for f in files[:file_index])
    piece_size = int(torrent.get("pieceSize") or 0)
    raw = torrent.get("pieces") or ""
    if not piece_size or not raw:
        done = int((stats[file_index] or {}).get("bytesCompleted") or 0) \
            if file_index < len(stats) else 0
        return max(0, min(file_size, done))
    try:
        bits = base64.b64decode(raw)
    except Exception:  # noqa: BLE001
        return 0
    total_pieces = int(torrent.get("pieceCount") or len(bits) * 8)
    first = offset // piece_size
    last = (offset + max(1, file_size) - 1) // piece_size
    complete = 0
    for piece in range(first, min(last, total_pieces - 1) + 1):
        byte = piece // 8
        if byte >= len(bits):
            break
        if (bits[byte] >> (7 - (piece % 8))) & 1:
            complete += 1
        else:
            break
    end = first * piece_size + complete * piece_size - offset
    return max(0, min(file_size, end))


def _describe(state, torrent=None, error=""):
    """Public status payload shared by /stream/start and /stream/status."""
    # Two clearly-labelled stream types:
    #  - "magnet": temporary torrent stream. Pieces download into a temp
    #    folder on the host and everything is deleted when playback stops;
    #    nothing is saved to the library or storage.
    #  - "library": streams an already-downloaded/saved library file (or
    #    attaches to its in-progress download) in place; never deleted.
    external = bool(state.get("external"))
    kind = "library" if external else "magnet"
    label = (
        "Library file \u00b7 saved on phone"
        if external
        else "Magnet stream \u00b7 temporary (auto-deletes, nothing saved)"
    )
    budget, free, reserve = _stream_budget(exclude_id=state.get("id"))
    payload = {
        "ok": True,
        "id": state.get("id", ""),
        "title": state.get("title", ""),
        "state": state.get("state", "downloading"),
        "detail": state.get("detail", ""),
        "path": "",
        "size": int(state.get("size") or 0),
        "downloaded": 0,
        "progress": 0.0,
        "percent": 0.0,
        "rate": 0,
        "eta": -1,
        "ready": False,
        "speed": "",
        "kind": kind,
        "label": label,
        "freeBytes": free,
        "budgetBytes": budget,
        "reserveBytes": reserve,
    }
    if error:
        payload["state"] = "error"
        payload["detail"] = error
        return payload
    if torrent is None:
        payload["state"] = state.get("state", "downloading")
        if payload["state"] not in ("stopped", "error"):
            payload["state"] = "error"
            payload["detail"] = "torrent is no longer in Transmission"
        return payload
    if (torrent.get("error") or 0) not in (0, None):
        payload["state"] = "error"
        payload["detail"] = torrent.get("errorString") or "Transmission error"
        return payload
    if float(torrent.get("metadataPercentComplete") or 0) < 1.0:
        payload["state"] = "metadata"
        payload["detail"] = "Finding torrent metadata…"
        return payload
    file_index = int(state.get("fileIndex", -1))
    if file_index < 0:
        payload["state"] = "downloading"
        payload["detail"] = "Choosing the video file…"
        return payload
    size = int(state.get("size") or 0)
    done = _available_bytes(torrent, file_index, size)
    rate = int(torrent.get("rateDownload") or 0)
    remain = max(0, size - done)
    eta = int(remain / rate) if rate > 0 else -1
    progress = (done / size) if size > 0 else 0.0
    # Playable when the file is essentially whole, OR as soon as a usable
    # contiguous prefix exists: sequential download fills in order and the
    # HTTP layer holds the connection open at the frontier, resuming as
    # pieces arrive - so watching starts now instead of waiting for a
    # large buffer (previously 96 MiB, which could stall forever when one
    # early piece was missing from the swarm).
    complete = size > 0 and done >= size - (4 * 1024 * 1024)
    startable = size > 0 and done >= min(size, MIN_READY_BYTES)
    ready = complete or startable
    if ready:
        payload["state"] = "ready"
        payload["detail"] = "Ready to stream" + (
            "" if complete else " (downloads ahead as you watch)"
        )
        payload["path"] = "/stream/%s/%s" % (
            state["id"],
            urllib.parse.quote(
                os.path.basename(state.get("rel") or state.get("file") or "video")
            ),
        )
    else:
        payload["state"] = "buffering"
        if rate > 0:
            payload["detail"] = (
                "Buffering %d%% · %s/s · %s left"
                % (
                    int(progress * 100),
                    _fmt(rate),
                    ("%dm %02ds" % (eta // 60, eta % 60)) if eta >= 0 else "—",
                )
            )
        else:
            payload["detail"] = "Waiting for peers… (%d%% downloaded)" % int(progress * 100)
    payload["downloaded"] = done
    payload["percent"] = round(float(torrent.get("percentDone") or 0), 4)
    payload["progress"] = round(progress, 4)
    payload["rate"] = rate
    payload["eta"] = eta
    payload["ready"] = ready
    payload["speed"] = _fmt(rate) + "/s" if rate > 0 else ""
    return payload


def _refresh_file_choice(state, torrent, trans):
    """Lock in the video file and stop downloading the other files."""
    file_index, rel, file_size = _pick_file(torrent)
    if file_index < 0:
        return state
    dirs = _session_dirs(trans)
    state["fileIndex"] = file_index
    state["rel"] = rel
    state["incompleteDir"] = dirs["incompleteDir"]
    state["renamePartial"] = dirs["renamePartial"]
    state["size"] = file_size
    state["file"] = _resolve_path(state)
    if state.get("external"):
        # An already-existing (library) torrent: never change its file
        # selection and never delete it later.
        _save(state)
        return state
    others = [
        i for i in range(len(torrent.get("files") or [])) if i != file_index
    ]
    try:
        if others:
            trans._post({
                "method": "torrent-set",
                "arguments": {"ids": [state["hash"]], "files-unwanted": others},
            })
    except Exception:  # noqa: BLE001 - optional storage optimisation
        pass
    _save(state)
    return state


# --------------------------------------------------------------------------
# Public API
# --------------------------------------------------------------------------

def _add_arguments(link, download_dir):
    """torrent-add arguments; fetch .torrent URLs here, not in Transmission.

    Transmission's own URL fetcher fails on some HTTPS hosts ("No Response")
    and would also bypass the VPN bind in odd ways; Python's stack works and
    hands over the metainfo directly instead.
    """
    arguments = {"download-dir": download_dir, "paused": False}
    clean = link.lower().split("?", 1)[0]
    if link.startswith(("http://", "https://")) and (
        clean.endswith(".torrent") or "torrent" in clean
    ):
        try:
            payload = dr.fetch_bytes(link)
            if payload[:1] == b"d":  # bencoded metainfo
                arguments["metainfo"] = base64.b64encode(payload).decode("ascii")
                return arguments
        except Exception:  # noqa: BLE001 - let Transmission try the URL
            pass
    arguments["filename"] = dr.with_default_trackers(link)
    return arguments


def _start_existing(request, cfg, trans, existing):
    """Stream a torrent already in Transmission (a library title).

    Used for incomplete library downloads: attaches to the existing
    download in place (external - never removed/deleted on stop).
    """
    torrent_hash = existing.get("hashString") or str(request.get("hash") or "")
    title = str(request.get("title") or existing.get("name") or "Untitled").strip()
    try:
        trans._post({
            "method": "torrent-set",
            "arguments": {
                "ids": [torrent_hash],
                "sequential_download": True,
                "sequentialDownload": True,
            },
        })
    except Exception:  # noqa: BLE001 - sequential is a nicety, not required
        pass
    dirs = _session_dirs(trans)
    download_dir = existing.get("downloadDir") or ""
    state = {
        "id": _sid(),
        "hash": torrent_hash,
        "title": title,
        "tmdbId": request.get("tmdbId"),
        "mediaType": str(request.get("mediaType") or "movie"),
        "year": request.get("year"),
        "season": request.get("season"),
        "episode": request.get("episode"),
        "dir": download_dir,
        "fileRoot": download_dir,
        "external": True,
        "incompleteDir": dirs["incompleteDir"],
        "renamePartial": dirs["renamePartial"],
        "file": "",
        "rel": "",
        "fileIndex": -1,
        "size": 0,
        "created": time.time(),
        "lastAccess": time.time(),
        "state": "downloading",
        "detail": "streaming existing library download",
    }
    _save(state)
    torrent = _torrent(trans, torrent_hash) or existing
    if torrent:
        state = _refresh_file_choice(state, torrent, trans)
    return _describe(state, _safe_torrent(cfg, state))


def library_torrents():
    """Every Transmission torrent for the app library (complete + partial).

    Complete titles also arrive via the folder crawl; in-progress entries
    carry their hash so the app can show them as selectable streamable
    titles and attach playback to the existing download.
    """
    with _lock:
        cfg = _cfg()
        trans = _transmission(cfg)
        try:
            response = trans._post({
                "method": "torrent-get",
                "arguments": {"fields": list(_FIELDS)},
            })
        except Exception as error:  # noqa: BLE001
            return {"ok": False, "torrents": [], "detail": str(error)}
        out = []
        for tr in (response.get("arguments") or {}).get("torrents") or []:
            index, rel, size = _pick_file(tr)
            if index < 0:
                continue
            tokens = set(dr.normalize(rel or tr.get("name") or "").split())
            if tokens & {"camrip", "hdcam", "hdts", "telesync", "telecine"}:
                continue
            pct = float(tr.get("percentDone") or 0)
            out.append({
                "id": tr.get("id"),
                "hash": tr.get("hashString") or "",
                "name": tr.get("name") or "",
                "file": rel,
                "size": int(size or tr.get("totalSize") or 0),
                "percent": round(pct, 4),
                "complete": pct >= 1.0,
                "status": int(tr.get("status") or 0),
            })
        return {"ok": True, "torrents": out}


def start(request):
    """Resolve + add a streaming torrent. Returns a status payload."""
    with _lock:
        cfg = _cfg()
        _budget, _free, _reserve = _stream_budget()
        title = str(request.get("title") or "Untitled").strip()
        media_type = str(request.get("mediaType") or "movie")
        # Library title already downloading/present on the host: attach to
        # that exact torrent instead of resolving a new source.
        wanted_hash = str(request.get("hash") or "").strip()
        if wanted_hash:
            trans = _transmission(cfg)
            try:
                existing = _torrent(trans, wanted_hash)
            except Exception:  # noqa: BLE001
                existing = None
            if existing:
                return _start_existing(request, cfg, trans, existing)
        # Reuse an in-flight stream of the same title instead of duplicating.
        for state in _all_states():
            if (
                state.get("title") == title
                and state.get("tmdbId") == request.get("tmdbId")
                and state.get("state") not in ("stopped", "error")
            ):
                torrent = _safe_torrent(cfg, state)
                if (
                    torrent
                    and int(state.get("fileIndex", -1)) < 0
                    and float(torrent.get("metadataPercentComplete") or 0) >= 1.0
                ):
                    trans = _transmission(cfg)
                    state = _refresh_file_choice(state, torrent, trans)
                return _describe(state, torrent)
        link, detail, found = _find_link(request, cfg)
        if not found or not link:
            return {
                "ok": True, "id": "", "title": title, "state": "no-source",
                "detail": detail, "path": "", "size": 0, "downloaded": 0,
                "progress": 0.0, "rate": 0, "eta": -1, "ready": False,
                "speed": "", "kind": "magnet", "freeBytes": _free,
                "budgetBytes": _budget,
            }
        sid = _sid()
        download_dir = os.path.join(ROOT, sid)
        os.makedirs(download_dir, exist_ok=True)
        trans = _transmission(cfg)
        try:
            response = trans._post({
                "method": "torrent-add",
                "arguments": _add_arguments(link, download_dir),
            })
        except Exception as error:  # noqa: BLE001 - report to the app
            shutil.rmtree(download_dir, ignore_errors=True)
            return {
                "ok": True, "id": "", "title": title, "state": "error",
                "detail": "could not start torrent: %s" % error,
                "path": "", "size": 0, "downloaded": 0, "progress": 0.0,
                "rate": 0, "eta": -1, "ready": False, "speed": "",
                "kind": "magnet", "freeBytes": _free, "budgetBytes": _budget,
            }
        arguments = response.get("arguments") or {}
        info = arguments.get("torrent-added") or arguments.get("torrent-duplicate") or {}
        torrent_hash = info.get("hashString")
        if not torrent_hash:
            shutil.rmtree(download_dir, ignore_errors=True)
            return {
                "ok": True, "id": "", "title": title, "state": "error",
                "detail": "Transmission did not return a torrent hash",
                "path": "", "size": 0, "downloaded": 0, "progress": 0.0,
                "rate": 0, "eta": -1, "ready": False, "speed": "",
                "kind": "magnet", "freeBytes": _free, "budgetBytes": _budget,
            }
        external = "torrent-duplicate" in arguments
        file_root = download_dir
        if external:
            # Already present in Transmission (probably the permanent
            # library copy). Stream it in place and NEVER remove/delete it.
            existing = _torrent(trans, torrent_hash) or {}
            file_root = existing.get("downloadDir") or download_dir
            shutil.rmtree(download_dir, ignore_errors=True)
        else:
            try:
                trans._post({
                    "method": "torrent-set",
                    "arguments": {
                        "ids": [torrent_hash],
                        # Transmission 4 names this snake_case; older
                        # builds used camelCase. Send both, harmless
                        # when one is unknown.
                        "sequential_download": True,
                        "sequentialDownload": True,
                        "downloadLimit": 0,
                        "downloadLimited": False,
                    },
                })
            except Exception:  # noqa: BLE001 - sequential is a nicety, not required
                pass
        dirs = _session_dirs(trans)
        state = {
            "id": sid,
            "hash": torrent_hash,
            "title": title,
            "tmdbId": request.get("tmdbId"),
            "mediaType": media_type,
            "year": request.get("year"),
            "season": request.get("season"),
            "episode": request.get("episode"),
            "dir": download_dir,
            "fileRoot": file_root,
            "external": external,
            "incompleteDir": dirs["incompleteDir"],
            "renamePartial": dirs["renamePartial"],
            "file": "",
            "rel": "",
            "fileIndex": -1,
            "size": 0,
            "created": time.time(),
            "lastAccess": time.time(),
            "state": "downloading",
            "detail": detail,
        }
        _save(state)
        torrent = _torrent(trans, torrent_hash)
        if torrent:
            state = _refresh_file_choice(state, torrent, trans)
        if not external:
            over_detail = _space_detail(
                int(state.get("size") or 0), exclude_id=sid
            )
            if over_detail:
                stop(sid)
                return {
                    "ok": True, "id": "", "title": title, "state": "error",
                    "detail": over_detail, "path": "",
                    "size": int(state.get("size") or 0), "downloaded": 0,
                    "progress": 0.0, "rate": 0, "eta": -1, "ready": False,
                    "speed": "", "kind": "magnet",
                    "label": "Magnet stream \u00b7 temporary (auto-deletes, nothing saved)",
                    "freeBytes": _free, "budgetBytes": _budget,
                }
        return _describe(state, _safe_torrent(cfg, state))


def _safe_torrent(cfg, state):
    try:
        return _torrent(_transmission(cfg), state.get("hash") or "")
    except Exception:  # noqa: BLE001
        return None


def status(sid, touch=False):
    """Current status for one stream. Also finalises the file choice."""
    with _lock:
        state = _load(sid)
        if not state:
            return {
                "ok": False, "id": sid, "state": "stopped",
                "detail": "unknown or expired stream", "path": "",
                "size": 0, "downloaded": 0, "progress": 0.0, "rate": 0,
                "eta": -1, "ready": False, "speed": "",
            }
        if touch:
            state["lastAccess"] = time.time()
            _save(state)
        cfg = _cfg()
        trans = _transmission(cfg)
        try:
            torrent = _torrent(trans, state.get("hash") or "")
        except Exception as error:  # noqa: BLE001
            return _describe(state, None, "Transmission RPC failed: %s" % error)
        if not torrent:
            payload = _describe(state, None)
            payload["state"] = "stopped"
            payload["detail"] = "stream ended"
            return payload
        if int(state.get("fileIndex", -1)) < 0 and float(
            torrent.get("metadataPercentComplete") or 0
        ) >= 1.0:
            state = _refresh_file_choice(state, torrent, trans)
        if not state.get("external"):
            size = int(state.get("size") or 0)
            free, total = _disk_space()
            if size and free < _reserve_bytes(total):
                detail = _space_detail(size, exclude_id=sid)
                if detail:
                    detail = "Stopped to protect phone storage: " + detail
                    stop(sid)
                    return _describe(state, None, detail)
        return _describe(state, torrent)


def file_info(sid, touch=False):
    """(path, logical_size, available, filename) for the HTTP handler."""
    with _lock:
        state = _load(sid)
        if not state or state.get("fileIndex", -1) < 0:
            return None
        if touch:
            state["lastAccess"] = time.time()
            _save(state)
        try:
            torrent = _torrent(_transmission(), state.get("hash") or "")
        except Exception:  # noqa: BLE001
            torrent = None
        available = int(state.get("size") or 0)
        if torrent:
            available = _available_bytes(
                torrent, int(state["fileIndex"]), int(state.get("size") or 0)
            )
        elif state.get("state") == "stopped":
            return None
        path = _resolve_path(state)
        return (
            path,
            int(state.get("size") or 0),
            int(available),
            state.get("rel") or os.path.basename(path),
        )


def is_allowed_path(path):
    """True when a stream file lives under a torrent/serving directory."""
    roots = [os.path.realpath(ROOT)]
    try:
        media = _cfg().get("media_dir")
        if media:
            roots.append(os.path.realpath(media))
    except Exception:  # noqa: BLE001
        pass
    try:
        settings_path = os.path.join(
            HOME, ".config", "transmission-daemon", "settings.json"
        )
        with open(settings_path, encoding="utf-8") as fh:
            settings = json.load(fh)
        incomplete = settings.get("incomplete-dir")
        if incomplete:
            roots.append(os.path.realpath(incomplete))
    except (OSError, ValueError):
        pass
    real = os.path.realpath(path or "")
    return any(real == root or real.startswith(root + os.sep) for root in roots)


def stop(sid):
    """Remove the torrent and delete its temporary files immediately."""
    with _lock:
        state = _load(sid)
        if not state:
            return {"ok": True, "removed": False, "detail": "already gone"}
        if not state.get("external"):
            try:
                _transmission()._post({
                    "method": "torrent-remove",
                    "arguments": {
                        "ids": [state.get("hash") or ""],
                        "delete-local-data": True,
                    },
                })
            except Exception:  # noqa: BLE001 - still clean the folder below
                pass
            shutil.rmtree(state.get("dir") or "", ignore_errors=True)
        try:
            os.remove(_state_path(sid))
        except OSError:
            pass
        return {"ok": True, "removed": True, "detail": "stream stopped"}


def gc():
    """Evict abandoned streams so temporary storage never accumulates."""
    now = time.time()
    removed = []
    for state in _all_states():
        last = float(state.get("lastAccess") or state.get("created") or 0)
        created = float(state.get("created") or 0)
        if now - last > IDLE_SECONDS or (created and now - created > MAX_LIFETIME):
            try:
                stop(state["id"])
                removed.append(state["id"])
            except Exception:  # noqa: BLE001
                pass
    # Storage backstop: if free space has fallen into the safety reserve
    # (e.g. a stream pre-allocated a huge file), evict the largest
    # temporary streams first until the reserve is restored. Library
    # files are never touched.
    try:
        free, total = _disk_space()
        reserve = _reserve_bytes(total)
        if free < reserve:
            candidates = [
                s for s in _all_states()
                if not s.get("external")
                and s.get("state") not in ("stopped", "error")
            ]
            candidates.sort(
                key=lambda s: int(s.get("size") or 0), reverse=True
            )
            for state in candidates:
                if free >= reserve:
                    break
                try:
                    stop(state["id"])
                    removed.append(state["id"])
                except Exception:  # noqa: BLE001
                    pass
                free, _total = _disk_space()
    except Exception:  # noqa: BLE001 - gc must never raise
        pass
    return removed
