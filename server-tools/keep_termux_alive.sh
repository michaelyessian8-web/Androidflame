#!/data/data/com.termux/files/usr/bin/sh
# FlameTV: stop Termux (and the media server + auto-sync running in it)
# from being killed by Android. Run this any time things "keep closing":
#
#     sh ~/server-tools/keep_termux_alive.sh [--open-settings]
#
# What it does automatically:
#   1. Acquires the Termux wake lock (CPU stays up while serving/syncing).
#   2. Best-effort privileged fixes (battery-optimisation whitelist,
#      phantom-process limit, Wi-Fi sleep). These need shell/ADB
#      privileges Android refuses to apps - run from a PC with
#      `adb shell sh /sdcard/.../keep_termux_alive.sh` or just run the
#      printed adb commands there. Failures are reported, not fatal.
#   3. Restarts the FlameTV media server + auto-sync watcher if dead
#      (both start scripts are idempotent) and probes the ports.
#
# What only YOU can do (Android design, 2 minutes, one time):
#   * Settings > Apps > Termux > Battery > "Unrestricted"
#     (Moto/Android 16: also turn OFF "Pause app activity if unused" /
#     "Remove permissions if app unused" on the Termux info page)
#   * In Recents, long-press Termux > lock/"Keep open" so the
#     "Clear all" button skips it. Never swipe Termux away to close it -
#     that force-stops the server until you reopen Termux.
#   * Keep Termux:Boot installed (F-Droid) so servers restart at boot.
#   * Install Termux/Termux:API/Termux:Boot from F-Droid or GitHub,
#     NEVER the Play Store build (ancient, targetSdk 28, gets killed).
#   * Phantom-process killer (Android 12+, the #1 cause of proot/Termux
#     sessions dying mid-work): from a PC with USB debugging on the phone:
#         adb shell settings put global max_phantom_processes 2147483647
#     With Shizuku instead: any Shizuku shell app can run the same line.
#     The limit is then re-checked below on every run of this script.

set -u

echo "== 1. Wake lock =="
if command -v termux-wake-lock >/dev/null 2>&1; then
    termux-wake-lock >/dev/null 2>&1 && echo "  termux-wake-lock requested (needs Termux:API app installed)" \
        || echo "  termux-wake-lock FAILED - install Termux:API from F-Droid"
else
    echo "  termux-wake-lock not found - Termux install looks incomplete"
fi

echo "== 2. Privileged fixes (work from adb shell; expected to be denied in-app) =="
try_fix() {
    desc="$1"; shift
    if out=$("$@" 2>&1 >/dev/null); then
        echo "  OK: $desc"
    else
        echo "  denied (normal in-app): $desc"
        echo "      run via PC:  adb shell $*"
    fi
}
try_fix "battery-optimisation whitelist" dumpsys deviceidle whitelist +com.termux
try_fix "disable phantom-process killer" settings put global max_phantom_processes 2147483647
try_fix "keep Wi-Fi awake" settings put global wifi_sleep_policy 2
echo "  phantom limit now: $(settings get global max_phantom_processes 2>/dev/null || echo unknown)"

echo "== 3. FlameTV services =="
HERE=$(CDPATH= cd -- "$(dirname -- "$0")" 2>/dev/null && pwd)
[ -n "$HERE" ] && [ -f "$HERE/start_auto_sync.sh" ] && sh "$HERE/start_auto_sync.sh" || \
    sh "$HOME/start_auto_sync.sh" 2>/dev/null || echo "  auto-sync starter not found"
[ -n "$HERE" ] && [ -f "$HERE/start_media_server.sh" ] && sh "$HERE/start_media_server.sh" || \
    sh "$HOME/start_media_server.sh" 2>/dev/null || echo "  media server starter not found"
[ -n "$HERE" ] && [ -f "$HERE/start_download_requests.sh" ] && sh "$HERE/start_download_requests.sh" || \
    sh "$HOME/start_download_requests.sh" 2>/dev/null || echo "  download-request starter not found"
python3 - <<'EOF' 2>/dev/null || echo "  (port probe unavailable)"
import socket
# Servers bind the LAN IP (not 0.0.0.0/loopback), so probe every local
# address this device has, loopback included.
hosts = ["127.0.0.1"]
try:
    hosts += socket.gethostbyname_ex(socket.gethostname())[2]
except Exception:
    pass
try:
    import subprocess
    hosts += subprocess.run(["hostname", "-I"], capture_output=True, text=True, timeout=5).stdout.split()
except Exception:
    pass
hosts = list(dict.fromkeys(hosts))
for name, port in (("media server (Termux fallback)", 8000), ("built-in app server", 8100)):
    ok = False
    for h in hosts:
        s = socket.socket(); s.settimeout(1)
        if s.connect_ex((h, port)) == 0:
            ok = True
        s.close()
        if ok:
            break
    print(f"  {name} port {port}: {'LISTENING' if ok else 'not listening (starts when Termux/FlameTV app runs)'}")
EOF

echo "== Manual steps that need your finger (see header of this script) =="
echo "  Settings > Apps > Termux > Battery > Unrestricted, lock Termux in"
echo "  Recents, and run the phantom-process adb command from a PC once."

if [ "${1:-}" = "--open-settings" ]; then
    am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:com.termux >/dev/null 2>&1 \
        && echo "Opened Termux app settings - tap Battery > Unrestricted." \
        || echo "Could not open Settings automatically - open it manually."
fi
echo "Done."
