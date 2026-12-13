# FlameTV virtual drive (Docker)

A containerized drive that hosts the FlameTV library over your LAN.

## Run it

```bash
cd docker
mkdir -p library
# Put/link your videos here, e.g.:
#   cp /path/to/movie.mkv library/
#   ln -s /mnt/media library/media
docker compose up -d --build
docker compose logs -f   # urls + requests
```

The drive serves `library/` read-only on `http://<docker-host-lan-ip>:8000`.
FlameTV → Server Setup → **Advanced**, set that URL once (or on the same
device use `http://127.0.0.1:8000`). Directory listings and Range streaming
work out of the box with `VirtualFolderCrawler` + Media3.

Point the drive at an existing folder anywhere on the host:

```bash
LIBRARY_DIR=/storage/emulated/0/FlameTV docker compose up -d
```

## Stop / start

```bash
docker compose down        # stop (library files untouched - read-only mount)
docker compose up -d       # start again
docker compose restart     # restart
```

`restart: unless-stopped` brings it back after host reboots.

## On this Android/Termux device

Docker needs a Linux daemon and cannot run directly on Android. The
identical setup is already running natively here: the same library folder
(`/storage/emulated/0/FlameTV`) served by the hardened `serve_library.py`
(real HTTP Range for streaming/seeking) via `~/start_media_server.sh`
(stop everything with `~/stop_auto_sync.sh`). The Docker files above are
for any Linux box, NAS, mini-PC or cloud VM — and also work
inside a GitHub Codespace (Docker is available there), where the forwarded
port 8000 becomes a public `https://…-8000.app.github.dev` URL.
