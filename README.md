# FlameTV — Netflix-style Android TV player for Walmart Onn 4K / 4K Pro

Native **Kotlin + Jetpack Compose for TV** app. It streams video over your
home Wi-Fi from a **100% free virtual folder hosted on Termux/Linux**
(`python3 -m http.server`, `miniserve`, or `rclone serve webdav/http`).
**No video bytes are ever downloaded to the Onn box** — ExoPlayer (Media3)
streams via HTTP Range requests, and Coil's poster cache is hard-capped at
**30 MB disk**. Room stores only URLs, parsed titles, TMDB text/art URLs,
and watch progress.

- D-pad first UI: navigation rail (Search, Home, Movies, TV Shows, Server Setup),
  featured hero, horizontal `TvLazyRow` carousels (Continue Watching with progress
  bars, Recently Added, Movies, TV Shows), detail screens with season selector +
  episode list, full-screen player.
- Torrent filename parser: `Severance.S02E01.1080p.WEB-DL.x265.mkv` →
  Title *Severance*, S2 E1; scene tags stripped; movies vs. episodes classified.
- TMDB: free API key (stored in DataStore) fetches posters, backdrops, synopses,
  ratings, and per-episode titles/stills via `/tv/{id}/season/{season}`.
- Player: `.mkv/.mp4/.avi/.mov/.webm`, HEVC H.265, AC3/EAC3, external `.srt/.vtt/.ass`.
  D-pad **Left/Right** seek ±10s, **Up** cycles audio tracks, **Down** cycles
  subtitles/off, progress auto-saves every 10s, **Next Episode** prompt at the end.

## 1. Start the free virtual media server (Termux / Linux)

```bash
pkg update -y && pkg install -y python   # one-time (already needed for Termux)
mkdir -p ~/torrents
# drop your downloaded .mkv/.mp4/.srt files into ~/torrents, e.g.
#   ~/torrents/Severance.S02E01.1080p.WEB-DL.x265.mkv
#   ~/torrents/Severance.S02E01.srt          <- optional sidecar subtitle
cd ~/torrents
python3 -m http.server 8000                # Range-capable, zero cost
```

Alternatives (same folder): `rclone serve webdav ~/torrents --addr :8080`
or `miniserve -p 8080 ~/torrents`.

Find this machine's Wi-Fi IP with `ifconfig` / `ip addr` (e.g. `192.168.1.20`),
then in FlameTV open **Server Setup**, enter `http://192.168.1.20:8000`
(optional username/password), paste a free TMDB API key from
<https://www.themoviedb.org/settings/api>, and press **Sync Virtual Folder**.

## 2. Build the APK on ARM64 Termux

Prerequisites (ARM64-native, no x86 tools):

```bash
pkg install -y openjdk-17 git aapt2   # aapt2 = system ARM64 resource compiler
# Android SDK command-line tools for Termux (one-time):
mkdir -p ~/android-sdk/cmdline-tools
# download https://dl.google.com/android/repository/commandlinetools-linux-...-linux.zip
# unzip into ~/android-sdk/cmdline-tools/latest, then:
export ANDROID_HOME=~/android-sdk
yes | $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager "platforms;android-34" "build-tools;34.0.0" \
  || sdk install platforms
echo "sdk.dir=$ANDROID_HOME" > local.properties
```

Generate the wrapper once if `gradle/wrapper/gradle-wrapper.jar` is absent
(`gradle wrapper --gradle-version 8.2`), then build. The Maven-published
`aapt2` is an x86_64 binary that cannot run on Termux, so point AGP at the
system ARM64 `aapt2`:

```bash
cd ~/flametv
./gradlew assembleDebug -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2
# -> app/build/outputs/apk/debug/app-debug.apk
```

> The same override can be persisted by uncommenting
> `android.aapt2FromMavenOverride=...` in `gradle.properties`.

## 3. Sideload onto the Onn 4K / 4K Pro via ADB

On the Onn box: **Settings → Device Preferences → About →/internal storage** —
enable **Developer options → Network debugging** (shows its IP, port 5555).

```bash
pkg install -y android-tools   # adb, if not already present
adb connect <ONN_IP>:5555      # e.g. adb connect 192.168.1.50:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Launch **FlameTV** from the TV home screen (it registers `LEANBACK_LAUNCHER`),
open **Server Setup**, sync, and play.

## Project layout

```
app/src/main/java/com/flametv/
├── MainActivity.kt                  # Compose TV nav graph + navigation rail
├── FlameTVApplication.kt            # Coil ImageLoader, strict 30 MB disk cache
├── data/
│   ├── database/                    # Room: MediaItemEntity, DAO, FlameDatabase
│   ├── network/                     # TMDB Retrofit API + HTTP/WebDAV crawler (Jsoup)
│   ├── parser/TorrentFilenameParser # SxxExx / year / scene-tag cleanup
│   └── repository/                  # MediaRepository (sync+TMDB), Preferences (DataStore)
├── player/                          # (Media3 player lives in ui/screen/PlayerScreen.kt)
└── ui/
    ├── theme/Theme.kt               # dark Netflix-style Material3/TV theme
    ├── component/Components.kt      # focus-scaling cards, posters, progress bars
    └── screen/                      # Home, Details, Library/Search, ServerSetup, Player
```

Manifest declares `LEANBACK_LAUNCHER` and `android:usesCleartextTraffic="true"`
(required for plain `http://` LAN streaming).
