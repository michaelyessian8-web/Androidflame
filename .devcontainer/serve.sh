#!/usr/bin/env bash
# Serve videos/ over HTTP on port 8000 (Codespaces port-forwarding makes it
# reachable as https://<codespace>-8000.app.github.dev - set the port
# visibility to Public in the Ports tab to watch from a TV/phone).
# NOTE: Codespaces are ephemeral dev environments (auto-stop when idle,
# storage wiped when the codespace is deleted) - this is for cloud
# development/testing, NOT permanent hosting of the library. The permanent
# free setup is the phone-hosted built-in server (see README).
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p videos
echo "Serving $(pwd)/videos on http://0.0.0.0:8000"
exec python3 -m http.server 8000 --bind 0.0.0.0 --directory videos
