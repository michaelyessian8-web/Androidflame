#!/data/data/com.termux/files/usr/bin/python3
"""FlameTV self-healing maintenance bot (runit service flametv-maintenance).

Android periodically kills Termux under load; the supervision chain
(runsvdir -> runsv -> services) mostly self-heals, but leftovers hurt:
orphaned server/proxy/watcher processes (PPID 1) keep holding :8000 /
:1080 binds so their supervised replacements die with 'Address already
in use', transmission's queue-size resets to 5 on daemon restart, and
the throttled Wildwood re-encode dies mid-run. This bot runs every 60s
and fixes all of that unattended:

- reaps PPID-1 orphans of the managed scripts (supervised processes
  have live parents and are never touched; runsvdir itself is
  legitimately PPID 1 and excluded). A sole orphan watcher (no
  supervised watcher anywhere) is left alone - the runsvdir relaunch
  below is what replaces it.
- relaunches runsvdir if it died (its services then re-supervise,
  and the watcher's startup reap clears the orphan it replaces).
- reapplies transmission download-queue-size=12 after daemon restarts.
- relaunches the Wildwood re-encode if it died before DONE (the
  script resumes from cached parts).
- trims oversized logs (direct_proxy.log / media_server.log) keeping
  a tail, so the TV's Internet page stays readable.

Every action is logged to ~/flametv-maintenance.log and mirrored into
direct_proxy.log ([maintenance] prefix) so the TV's Internet page
shows the self-healing happening. The loop never dies: per-check
errors are swallowed and retried next cycle.
"""
import fcntl
import http.client
import json
import os
import signal
import subprocess
import time

HOME = "/data/data/com.termux/files/home"
SH = "/data/data/com.termux/files/usr/bin/sh"
RUNSVDIR = "/data/data/com.termux/files/usr/bin/runsvdir"
RUNSV = "/data/data/com.termux/files/usr/bin/runsv"
SVC_DIR = "/data/data/com.termux/files/usr/var/service"
MAINT_LOG = os.path.join(HOME, "flametv-maintenance.log")
PROXY_LOG = os.path.join(HOME, "direct_proxy.log")
MEDIA_LOG = os.path.join(HOME, "media_server.log")
STATUS = os.path.join(HOME, "wildwood-reencode.status")
ENCODE_SCRIPT = os.path.join(HOME, "reencode_wildwood.sh")
MANAGED = ("serve_library.py", "media_binds_watcher.py", "direct_proxy.py")
EXPECTED_RUNSV = ("flametv-media", "flametv-media-loopback", "flametv-media-p2p",
                  "flametv-maintenance", "transmission",
                  "flametv-download-requests", "flametv-auto-sync",
                  "flametv-privacy")
CYCLE = 60


def log(msg):
    line = f"[maintenance] {time.strftime('%H:%M:%S')} {msg}"
    for path in (MAINT_LOG, PROXY_LOG):
        try:
            with open(path, "a") as f:
                f.write(line + "\n")
        except OSError:
            pass


def proc_table():
    """[(pid, ppid, cmdline, comm, state)] for every readable process.
    Zombies are included (callers skip state 'Z'); comm is the fallback
    identity when cmdline is unreadable (different-uid processes)."""
    out = []
    try:
        names = os.listdir("/proc")
    except OSError:
        return out
    for name in names:
        if not name.isdigit():
            continue
        pid = int(name)
        try:
            with open(f"/proc/{pid}/cmdline", "rb") as f:
                cmd = f.read().replace(b"\x00", b" ").decode("utf-8", "replace")
        except OSError:
            cmd = ""
        try:
            with open(f"/proc/{pid}/comm") as f:
                comm = f.read().strip()
        except OSError:
            comm = ""
        try:
            with open(f"/proc/{pid}/stat") as f:
                after = f.read().rsplit(")", 1)[1].split()
            state, ppid = after[0], int(after[1])
        except (OSError, ValueError, IndexError):
            continue
        out.append((pid, ppid, cmd, comm, state))
    return out


def sweep_zombies():
    """Reap our own dead children (relaunched runsvdir/encode shells)
    so they don't linger as defunct entries in the process table."""
    while True:
        try:
            pid, _ = os.waitpid(-1, os.WNOHANG)
        except (ChildProcessError, OSError):
            return
        if pid <= 0:
            return


def ensure_supervision(procs):
    """Relaunch runsvdir only when a service actually lost its runsv.

    runsv processes survive runsvdir's death (reparented to init) and
    keep supervising their services indefinitely - runsvdir is only
    the janitor that respawns dead runsvs. Relaunching it while the
    old runsvs live makes every new runsv lock-fail against
    supervise/lock forever, so: if runsvdir is alive, or every
    expected service still has its runsv, do nothing."""
    live = [(c, comm) for _, _, c, comm, st in procs if st != "Z"]
    if any("runsvdir" in c or comm == "runsvdir" for c, comm in live):
        return
    supervised = set()
    for cmd, comm in live:
        toks = cmd.split()
        for i, tok in enumerate(toks[:-1]):
            if tok == "runsv" or tok.endswith("/runsv"):
                supervised.add(os.path.basename(toks[i + 1]))
    missing = [s for s in EXPECTED_RUNSV if s not in supervised]
    if not missing:
        return  # all runsvs alive; janitor absence is harmless
    if any(cm == "runsv" for _, cm in live):
        # Survivors exist: a fresh runsvdir would spawn lock-failed
        # duplicate runsvs for every supervised service (duplicate
        # supervisor trees blew Android's phantom-process limit and
        # kept killing Termux). Spawn only the missing supervisors.
        for s in missing:
            try:
                fresh = [(c, cm) for _, _, c, cm, st in proc_table()
                         if st != "Z"]
                if any("runsvdir" in c or cm == "runsvdir" for c, cm in fresh):
                    return  # janitor appeared meanwhile; it respawns all
                if any(cm == "runsv" and s in c.split() for c, cm in fresh):
                    continue  # supervisor appeared meanwhile
                subprocess.Popen(
                    [RUNSV, os.path.join(SVC_DIR, s)],
                    stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL, start_new_session=True)
                log(f"missing runsv {s} - spawned individual runsv "
                    "(runsvdir NOT relaunched)")
            except OSError as e:
                log(f"individual runsv {s} spawn FAILED: {e}")
        return
    # No runsv alive at all: relaunch the janitor exactly once, after a
    # fresh re-check so a concurrently started runsvdir (e.g. session
    # startup) is never duplicated.
    fresh = [(c, cm) for _, _, c, cm, st in proc_table() if st != "Z"]
    if any("runsvdir" in c or cm == "runsvdir" for c, cm in fresh):
        return
    try:
        subprocess.Popen(
            [RUNSVDIR, "-P", SVC_DIR],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL, start_new_session=True)
        log("no runsvs alive - relaunched runsvdir once")
    except OSError as e:
        log(f"runsvdir relaunch FAILED: {e}")


def reap_orphans(procs):
    me = os.getpid()
    watchers = [(p, pp) for p, pp, c, _, st in procs
                if "media_binds_watcher.py" in c and st != "Z"]
    supervised_watcher = any(pp != 1 for _, pp in watchers)
    for pid, ppid, cmd, _, st in procs:
        if st == "Z":
            continue
        if ppid != 1 or pid == me:
            continue
        if "runsvdir" in cmd:
            continue  # legitimately parented to init via setsid
        script = next((m for m in MANAGED if m in cmd), None)
        if not script:
            continue
        if script == "media_binds_watcher.py" and not supervised_watcher:
            # The only watcher left (runsv chain broken): killing it
            # would take the binds down with nobody to respawn them.
            # ensure_runsvdir (same cycle) restores supervision; the
            # new watcher's startup reap clears this orphan next cycle.
            continue
        try:
            os.kill(pid, signal.SIGTERM)
            log(f"killed PPID-1 orphan pid={pid} ({script}) - supervised replacement takes over")
        except OSError:
            pass


def ensure_queue():
    def rpc(payload, sid=None):
        conn = http.client.HTTPConnection("127.0.0.1", 9091, timeout=5)
        headers = {"Content-Type": "application/json"}
        if sid:
            headers["X-Transmission-Session-Id"] = sid
        conn.request("POST", "/transmission/rpc", json.dumps(payload), headers)
        resp = conn.getresponse()
        body = resp.read().decode("utf-8", "replace")
        out_sid = resp.getheader("X-Transmission-Session-Id")
        conn.close()
        return out_sid, body

    try:
        sid, _ = rpc({"method": "session-get"})
        if not sid:
            return
        _, body = rpc({"method": "session-get"}, sid)
        queue = json.loads(body)["arguments"].get("download-queue-size")
        if queue != 12:
            rpc({"method": "session-set",
                 "arguments": {"download-queue-size": 12}}, sid)
            log(f"transmission download-queue-size was {queue} (daemon restart?) - reset to 12")
        ensure_omega_priority(rpc, sid)
    except Exception:
        pass  # daemon down/restarting: next cycle


# The Omega download (user-designated priority torrent) always wins
# bandwidth: high priority, top of the queue, running. Every other
# incomplete torrent sits at low bandwidth priority so it can never
# shoulder Omega aside, but is never stopped for this. bandwidthPriority
# RPC enum: -1 low, 0 normal, 1 high. Only repairs drift (logs once per
# fix), so a healthy cycle is silent.
OMEGA_HASH = "048b68247000df4af0ae37fb6e4af46d1157db37"


def ensure_omega_priority(rpc, sid):
    _, body = rpc({"method": "torrent-get",
                   "arguments": {"fields": ["id", "name", "hashString",
                                            "percentDone", "status",
                                            "bandwidthPriority",
                                            "queuePosition"]}}, sid)
    torrents = json.loads(body)["arguments"].get("torrents", [])
    omega = next((t for t in torrents
                  if t.get("name", "").lower() == "omega"
                  or t.get("hashString", "").lower() == OMEGA_HASH), None)
    if omega is None or omega.get("percentDone", 0) >= 1:
        return
    oid = omega["id"]
    if omega.get("bandwidthPriority") != 1 or omega.get("queuePosition") != 0:
        rpc({"method": "torrent-set",
             "arguments": {"ids": [oid], "bandwidthPriority": 1,
                           "queuePosition": 0}}, sid)
        log("Omega priority restored (bandwidth=high, queue top)")
    if omega.get("status") == 0:  # stopped
        rpc({"method": "torrent-start", "arguments": {"ids": [oid]}}, sid)
        log("Omega was stopped - restarted (priority download)")
    demote = [t["id"] for t in torrents
              if t["id"] != oid and t.get("percentDone", 0) < 1
              and t.get("bandwidthPriority") != -1]
    if demote:
        rpc({"method": "torrent-set",
             "arguments": {"ids": demote, "bandwidthPriority": -1}}, sid)
        log(f"demoted {len(demote)} other incomplete torrent(s) to low "
            "bandwidth priority (Omega first)")


def ensure_encode(procs):
    # Wildwood re-encode cancelled: the 60s relaunch loop kept respawning
    # ffmpeg at ~400% CPU and getting Termux killed, never progressing
    # past part 3. Player 1.4.29 plays the original via on-demand
    # transcode (audio probe + compatible stream), so no permanent
    # re-encode is needed.
    return
    try:
        with open(STATUS) as f:
            if f.read().startswith("DONE"):
                return
    except OSError:
        return  # never started or already swapped: nothing to heal
    if any(("reencode_wildwood" in c or ("ffmpeg" in c and "Wildwood" in c))
           and st != "Z" for _, _, c, _, st in procs):
        return
    if not os.path.exists(ENCODE_SCRIPT):
        return
    try:
        subprocess.Popen(
            ["setsid", "nohup", "nice", "-n", "15", SH, ENCODE_SCRIPT],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL, start_new_session=True, cwd=HOME)
        log("Wildwood re-encode was dead (Termux kill?) - relaunched (resumes from cached parts)")
    except OSError as e:
        log(f"encode relaunch FAILED: {e}")


def trim_log(path, max_bytes, keep_bytes):
    try:
        size = os.path.getsize(path)
        if size <= max_bytes:
            return
        with open(path, "rb") as f:
            f.seek(size - keep_bytes)
            data = f.read()
        with open(path, "wb") as f:
            f.write(data)
        log(f"trimmed {os.path.basename(path)} ({size} -> {keep_bytes} bytes)")
    except OSError:
        pass


def main():
    # Single instance: if a supervised twin starts while an orphaned
    # bot (runsv dead) still runs, the twin must exit, not race the
    # orphan (e.g. double-launching the encode). runsv retries us;
    # when the orphan eventually dies we take the lock for good.
    lockf = open(os.path.join(HOME, ".flametv-maintenance.lock"), "w")
    while True:
        try:
            fcntl.flock(lockf, fcntl.LOCK_EX | fcntl.LOCK_NB)
            break
        except OSError:
            # An orphaned twin (its runsv died) holds the lock and is
            # doing the work: wait quietly instead of flap-exiting
            # under runsv every second. When it dies, take over.
            time.sleep(10)
    log("maintenance bot started (60s self-heal loop)")
    while True:
        try:
            sweep_zombies()
            procs = proc_table()
            ensure_supervision(procs)
            reap_orphans(procs)
            ensure_queue()
            ensure_encode(procs)
            trim_log(PROXY_LOG, 4 * 1024 * 1024, 256 * 1024)
            trim_log(MEDIA_LOG, 16 * 1024 * 1024, 1024 * 1024)
        except Exception as e:  # noqa: BLE001 - the loop must never die
            log(f"cycle error (continuing): {e!r}")
        time.sleep(CYCLE)


if __name__ == "__main__":
    main()
