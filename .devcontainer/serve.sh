#!/usr/bin/env bash
# Serve videos/ over HTTP on port 8000 via Codespaces port forwarding
# (reachable from your own devices at https://<codespace>-8000.app.github.dev
# while signed in to GitHub).
#
# SECURITY: binds 127.0.0.1 inside the codespace (the forward connects to
# localhost). NEVER set this port's visibility to Public - anyone on the
# internet could then browse/download the whole folder. If you ever do
# need a public URL, set FLAMETV_PASSWORD first (Basic auth, user
# "flametv") and enter it in FlameTV Server Setup > Advanced.
#
# NOTE: Codespaces are ephemeral dev environments (auto-stop when idle,
# storage wiped when the codespace is deleted) - this is for cloud
# development/testing, NOT permanent hosting of the library. The permanent
# free setup is the phone-hosted built-in server (see README).
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p videos
echo "Serving $(pwd)/videos on http://127.0.0.1:8000 (Codespaces forward, keep visibility Private)"
exec python3 server-tools/serve_library.py --port 8000 --bind 127.0.0.1 --directory videos
