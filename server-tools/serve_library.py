#!/usr/bin/env python3
"""Hardened FlameTV library server (Termux fallback + Docker virtual drive).

Drop-in replacement for ``python3 -m http.server`` with the pieces a media
library actually needs:

  * HTTP Range requests (206/416) so ExoPlayer can stream and seek - the
    stdlib server IGNORES Range and sends the whole file every time.
  * Optional HTTP Basic auth (constant-time compare). Set via
    ``--password-file`` (Termux: ``~/.flametv_server_password``), the
    ``FLAMETV_PASSWORD`` environment variable, or ``--password``.
    Username defaults to ``flametv`` (``FLAMETV_USER`` / ``--user``).
    With no password configured the server is open - only ever run it
    bound to a home-LAN address (the start scripts do this for you).
  * Directory listings in the same relative-href format
    VirtualFolderCrawler understands. Path traversal is rejected by
    SimpleHTTPRequestHandler.translate_path (canonicalised under the
    served directory).
  * No Python/version banner leakage (``Server`` header is generic).

Usage:
  python3 serve_library.py [--port 8000] [--bind 192.168.1.20]
      [--directory /storage/emulated/0/FlameTV]
      [--password-file ~/.flametv_server_password] [--user flametv]
"""
import argparse
import base64
import hmac
import html
import os
import shutil
import subprocess
import sys
import urllib.parse
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote


class RangeRequestHandler(SimpleHTTPRequestHandler):
    server_version = "FlameTV/1.0"
    sys_version = ""

    # Correct MIME types for every container FlameTV plays, so Media3/ExoPlayer
    # (and browsers) receive the right type even for extensions Python's
    # mimetypes database does not know (mkv/divx/rmvb/...).
    extensions_map = {
        **SimpleHTTPRequestHandler.extensions_map,
        ".mkv": "video/x-matroska",
        ".m4v": "video/mp4",
        ".avi": "video/x-msvideo",
        ".divx": "video/x-msvideo",
        ".mov": "video/quicktime",
        ".webm": "video/webm",
        ".ts": "video/mp2t",
        ".mts": "video/mp2t",
        ".m2ts": "video/mp2t",
        ".vob": "video/mp2t",
        ".mpg": "video/mpeg",
        ".mpeg": "video/mpeg",
        ".m2v": "video/mpeg",
        ".wmv": "video/x-ms-wmv",
        ".asf": "video/x-ms-asf",
        ".flv": "video/x-flv",
        ".f4v": "video/x-flv",
        ".3gp": "video/3gpp",
        ".3g2": "video/3gpp2",
        ".ogv": "video/ogg",
        ".rmvb": "application/vnd.rn-realmedia-vbr",
        ".srt": "text/plain; charset=utf-8",
        ".vtt": "text/vtt",
        ".ass": "text/plain; charset=utf-8",
        ".ssa": "text/plain; charset=utf-8",
        ".sub": "text/plain; charset=utf-8",
    }

    # Set from env/file in main(); (user, password) or None = open server.
    credentials = None

    # -- auth -------------------------------------------------------------
    def _authorized(self):
        if self.credentials is None:
            return True
        header = self.headers.get("Authorization", "")
        if not header.startswith("Basic "):
            return False
        try:
            decoded = base64.b64decode(header[6:].strip()).decode("utf-8", "replace")
        except Exception:
            return False
        expected = f"{self.credentials[0]}:{self.credentials[1]}"
        return hmac.compare_digest(decoded, expected)

    def _is_apk_path(self):
        # The FlameTV installer is a public file (also on GitHub Releases):
        # TVs can download it without a password prompt. Videos stay gated.
        p = self.path.split("?", 1)[0].rstrip("/")
        return p.rsplit("/", 1)[-1].lower() == "flametv.apk"

    def _is_hidden_path(self):
        # The download queue lives in a dot-folder (.requests) and can contain
        # magnet links. Never serve it, even when the server is unauthenticated.
        path = unquote(self.path.split("?", 1)[0])
        return any(part.startswith(".") for part in path.split("/") if part)

    def _require_auth(self):
        if self._is_apk_path():
            return True
        if self._authorized():
            return True
        self.send_response(401)
        self.send_header("WWW-Authenticate", 'Basic realm="FlameTV library"')
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", "12")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(b"Unauthorized")
        return False

    # -- Range support --------------------------------------------------------
    def send_head(self):
        """Like SimpleHTTPRequestHandler.send_head, plus single-Range."""
        self._range_remaining = None
        path = self.translate_path(self.path.split("?", 1)[0])
        if os.path.isdir(path):
            return super().send_head()
        if not os.path.isfile(path):
            return super().send_head()

        range_header = self.headers.get("Range", "")
        f = open(path, "rb")
        size = os.fstat(f.fileno()).st_size
        start, end, partial = 0, size - 1, False
        if range_header.startswith("bytes="):
            spec = range_header[len("bytes="):].split(",", 1)[0].strip()
            a, _, b = spec.partition("-")
            try:
                if a == "":
                    n = int(b)
                    if 1 <= n <= size:
                        start, partial = size - n, True
                else:
                    start = int(a)
                    if b:
                        end = int(b)
                    partial = True
            except ValueError:
                partial = False
        if partial and (start < 0 or start >= size or end < start):
            f.close()
            self.send_response(416)
            self.send_header("Content-Range", f"bytes */{size}")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return None
        if partial:
            end = min(end, size - 1)
            self._range_remaining = end - start + 1
            f.seek(start)
        self.send_response(206 if partial else 200)
        self.send_header("Content-Type", self.guess_type(path))
        self.send_header("Accept-Ranges", "bytes")
        if partial:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.send_header("Content-Length", str(end - start + 1))
        self.send_header("Last-Modified", self.date_time_string(os.path.getmtime(path)))
        self.end_headers()
        if self.command == "HEAD":
            f.close()
            return None
        return f

    def copyfile(self, source, outputfile, length=None):
        # Self-contained copy (stdlib copyfile signature differs between
        # Python versions). Limits output to the negotiated Range when
        # one is active; otherwise copies the whole source.
        remaining = getattr(self, "_range_remaining", None)
        if remaining is None:
            remaining = length
        while remaining is None or remaining > 0:
            to_read = 64 * 1024 if remaining is None else min(64 * 1024, remaining)
            chunk = source.read(to_read)
            if not chunk:
                break
            try:
                outputfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError):
                break
            if remaining is not None:
                remaining -= len(chunk)
        if getattr(self, "_range_remaining", None) is not None:
            self._range_remaining = remaining or 0

    # -- verbs: GET/HEAD only ---------------------------------------------------
    def _download_page(self, with_body=True):
        html = (
            "<!DOCTYPE html><html><head><title>FlameTV for your TV</title>"
            '<meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">'
            "<style>body{background:#111;color:#fff;font-family:sans-serif;text-align:center;padding:32px 16px}"
            "h1{font-size:28px}a.btn{display:inline-block;background:#E50914;color:#fff;font-size:22px;"
            "padding:16px 28px;border-radius:10px;text-decoration:none;margin:18px 0}"
            "p{font-size:17px;line-height:1.5;color:#ccc}</style></head><body>"
            "<h1>FlameTV</h1><p>Install the FlameTV app on this TV:</p>"
            '<p><a class="btn" href="/FlameTV.apk">Download FlameTV.apk</a></p>'
            "<p>1. Tap Download above and wait for the file.<br>"
            "2. Open the downloaded file (Downloads folder) and tap <b>Install</b>.<br>"
            "3. If asked, allow installs from this browser in Settings.<br>"
            "4. Open FlameTV - it finds this library automatically. No setup, no typing.</p>"
            "<p>After this one install, future versions download automatically "
            "from GitHub Releases inside the app.</p></body></html>"
        ).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(html)))
        self.end_headers()
        if with_body:
            self.wfile.write(html)

    # -- Compatible-stream transcoding (phone decoder fallback) -------------
    def _query_params(self):
        return urllib.parse.parse_qs(
            urllib.parse.urlparse(self.path).query
        )

    def _serve_transcode(self):
        """Stream an H.264/AAC re-encode for devices whose MediaCodec
        cannot decode the source (e.g. HEVC 10-bit on some phones).
        Requested with ?tr=1[&start=<ms>]; live stream, no Range/seek
        (start offset is baked into ffmpeg). Direct file serving above
        stays the default and is unaffected."""
        raw_path = self.path.split("?", 1)[0]
        path = self.translate_path(raw_path)
        if not os.path.isfile(path):
            self.send_error(404)
            return
        ffmpeg = shutil.which("ffmpeg")
        if not ffmpeg:
            for cand in (
                "/data/data/com.termux/files/usr/bin/ffmpeg",
                "/usr/bin/ffmpeg",
            ):
                if os.path.isfile(cand) and os.access(cand, os.X_OK):
                    ffmpeg = cand
                    break
        if not ffmpeg:
            body = (
                b"Transcoding unavailable: install ffmpeg on the phone "
                b"(pkg install ffmpeg), then restart the server."
            )
            self.send_response(503)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)
            return
        start_ms = 0
        raw_start = (self._query_params().get("start") or ["0"])[0]
        if str(raw_start).isdigit():
            start_ms = min(int(raw_start), 24 * 3600 * 1000)
        cmd = [ffmpeg, "-hide_banner", "-loglevel", "error"]
        if start_ms > 0:
            cmd += ["-ss", f"{start_ms / 1000:.3f}"]
        cmd += [
            "-i", path,
            "-map", "0:v:0",
            "-map", "0:a:0?",
            "-vf", "scale='min(1280,iw)':-2",
            "-c:v", "libx264", "-preset", "veryfast", "-crf", "23",
            "-pix_fmt", "yuv420p",
            "-c:a", "aac", "-b:a", "160k",
            "-f", "matroska", "pipe:1",
        ]
        try:
            # ffmpeg's stderr (loglevel=error only) goes to the server log
            # so transcode failures are diagnosable instead of silent.
            proc = subprocess.Popen(
                cmd, stdout=subprocess.PIPE
            )
        except OSError:
            self.send_error(503)
            return
        try:
            self.send_response(200)
            self.send_header("Content-Type", "video/x-matroska")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            if self.command != "HEAD":
                self.copyfile(proc.stdout, self.wfile)
        finally:
            try:
                proc.stdout.close()
            except Exception:
                pass
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except Exception:
                proc.kill()

    def do_GET(self):
        if self.path.split("?", 1)[0].rstrip("/") == "/download":
            self._download_page(True)
            return
        if self._is_hidden_path():
            self.send_error(404)
            return
        if self._require_auth():
            if (self._query_params().get("tr") or [""])[0] == "1":
                self._serve_transcode()
            else:
                super().do_GET()

    def do_HEAD(self):
        if self.path.split("?", 1)[0].rstrip("/") == "/download":
            self._download_page(False)
            return
        if self._is_hidden_path():
            self.send_error(404)
            return
        if self._require_auth():
            super().do_HEAD()

    def list_directory(self, path):
        # Same relative-href listing as stdlib, but dot entries (the private
        # .requests queue) are never shown. Files are still denied by
        # _is_hidden_path even if a client guesses the name.
        try:
            names = sorted(
                (n for n in os.listdir(path) if not n.startswith(".")),
                key=str.lower,
            )
        except OSError:
            self.send_error(404, "No permission to list directory")
            return None
        display = html.escape(unquote(self.path.split("?", 1)[0]))
        rows = [
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\">",
            f"<title>Directory listing for {display}</title>",
            "<style>body{background:#111;color:#eee;font-family:sans-serif}"
            "a{color:#8ab4f8}</style></head><body>",
            f"<h2>Directory listing for {display}</h2><hr><ul>",
        ]
        for name in names:
            is_dir = os.path.isdir(os.path.join(path, name))
            href = urllib.parse.quote(name) + ("/" if is_dir else "")
            label = html.escape(name) + ("/" if is_dir else "")
            rows.append(f'<li><a href="{href}">{label}</a></li>')
        rows.append("</ul><hr></body></html>")
        body = "\n".join(rows).encode("utf-8", "surrogateescape")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)
        return None


def load_password(args):
    if args.password_file and os.path.isfile(args.password_file):
        with open(args.password_file, encoding="utf-8") as fh:
            pw = fh.read().strip()
        if pw:
            return pw
    if args.password:
        return args.password
    return os.environ.get("FLAMETV_PASSWORD") or None


def main():
    ap = argparse.ArgumentParser(description="FlameTV library server")
    ap.add_argument("--port", type=int, default=8000)
    ap.add_argument("--bind", default="127.0.0.1",
                    help="interface to bind (default loopback; start scripts pass the LAN IP)")
    ap.add_argument("--directory", default=".")
    ap.add_argument("--user", default=os.environ.get("FLAMETV_USER", "flametv"))
    ap.add_argument("--password", default=None)
    ap.add_argument("--password-file", default=None)
    args = ap.parse_args()

    password = load_password(args)
    if password:
        RangeRequestHandler.credentials = (args.user, password)

    handler = partial(RangeRequestHandler, directory=args.directory)
    httpd = ThreadingHTTPServer((args.bind, args.port), handler)
    httpd.daemon_threads = True
    auth = "Basic auth ON" if password else "NO AUTH (trusted-LAN only!)"
    print(f"FlameTV library server on http://{args.bind}:{args.port} "
          f"serving {os.path.abspath(args.directory)} - {auth}", flush=True)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
