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

## 2. Build the APK (GitHub Actions only)

Builds never run locally. Every push to `main` triggers
`.github/workflows/build-apk.yml` on a GitHub `ubuntu-latest` runner
(JDK 17, Android SDK platform 35, Gradle 8.9). It runs
`./gradlew assembleDebug` and uploads **`FlameTV.apk`** as the
`FlameTV-apk` workflow artifact (repo → Actions tab → latest run →
Artifacts).

Pushing a version tag (e.g. `v1.0.0`) additionally attaches `FlameTV.apk`
to a GitHub Release:

```bash
git tag v1.0.0 && git push origin v1.0.0
```

Download the APK from the Release (or artifact), then sideload it below.

## 3. Sideload onto the Onn 4K / 4K Pro via ADB

On the Onn box: **Settings → Device Preferences → About →/internal storage** —
enable **Developer options → Network debugging** (shows its IP, port 5555).

```bash
pkg install -y android-tools   # adb, if not already present
adb connect <ONN_IP>:5555      # e.g. adb connect 192.168.1.50:5555
adb install -r /storage/emulated/0/Download/FlameTV.apk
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
