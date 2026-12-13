# FlameTV virtual drive: serves the library folder over HTTP with
# single-Range support (streaming/seeking in FlameTV needs it).
# python3 -m http.server provides both: HTML index listings and
# Range-request file serving, which VirtualFolderCrawler + Media3 use.
FROM python:3.12-alpine

WORKDIR /library
EXPOSE 8000

HEALTHCHECK --interval=30s --timeout=5s --retries=3 \
  CMD wget -q -O /dev/null http://127.0.0.1:8000/ || exit 1

CMD ["python3", "-m", "http.server", "8000", "--bind", "0.0.0.0", "--directory", "/library"]
