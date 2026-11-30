#!/usr/bin/env python3
"""
MangaBook Cloud Backend Server (zero external dependencies, Python 3.10+).
Stores & serves HD manga book metadata and PNG pages so Fabric clients can share
full-resolution manga books on ANY Minecraft server without needing a server plugin.
"""

import json
import os
import re
import sys
import tempfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HOST = os.environ.get("MANGABOOK_HOST", "127.0.0.1")
PORT = int(os.environ.get("MANGABOOK_PORT", "8787"))
DATA_DIR = Path(os.environ.get("MANGABOOK_DATA_DIR", "/opt/mangabook-backend/data"))
BOOKS_DIR = DATA_DIR / "books"

MAX_META_BYTES = 16 * 1024
MAX_PAGE_BYTES = 6 * 1024 * 1024
MAX_PAGE_INDEX = 5000
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
BOOK_ID_RE = re.compile(r"^[a-z0-9_-]{1,48}$")


def sanitize_book_id(raw: str) -> str | None:
    if not raw or not BOOK_ID_RE.match(raw):
        return None
    return raw


def atomic_write(target: Path, data: bytes) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(dir=str(target.parent), prefix=".tmp_")
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
        os.replace(tmp_name, target)
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def strip_prefix(path: str) -> str:
    # Support both direct /api/... and proxied /mangabook/api/...
    q = path.find("?")
    if q >= 0:
        path = path[:q]
    if path.startswith("/mangabook/"):
        path = path[len("/mangabook"):]
    elif path == "/mangabook":
        path = "/"
    return path


class MangaBookHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt: str, *args) -> None:
        sys.stdout.write("[MangaBookBackend] %s - %s\n" % (self.address_string(), fmt % args))
        sys.stdout.flush()

    def send_json(self, status: int, obj: dict) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def send_bytes(self, status: int, content_type: str, body: bytes, cache: str = "no-store") -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", cache)
        self.end_headers()
        self.wfile.write(body)

    def read_body(self, max_bytes: int) -> bytes | None:
        cl_header = self.headers.get("Content-Length")
        if cl_header is None:
            self.send_json(411, {"error": "Missing Content-Length"})
            return None
        try:
            length = int(cl_header)
        except ValueError:
            self.send_json(400, {"error": "Invalid Content-Length"})
            return None
        if length < 0 or length > max_bytes:
            self.send_json(413, {"error": f"Payload too large (max {max_bytes} bytes)"})
            return None
        data = self.rfile.read(length)
        if len(data) != length:
            self.send_json(400, {"error": "Incomplete body"})
            return None
        return data

    def do_GET(self) -> None:
        path = strip_prefix(self.path)

        if path in ("/", "/health"):
            count = sum(1 for p in BOOKS_DIR.iterdir() if p.is_dir()) if BOOKS_DIR.exists() else 0
            self.send_json(200, {"ok": True, "service": "mangabook-backend", "books": count})
            return

        if path == "/api/books":
            books = []
            if BOOKS_DIR.exists():
                for d in sorted(BOOKS_DIR.iterdir()):
                    meta_file = d / "book.json"
                    if meta_file.is_file():
                        try:
                            books.append(json.loads(meta_file.read_text("utf-8")))
                        except Exception:
                            pass
            self.send_json(200, {"books": books})
            return

        # GET /api/books/<bookId>/meta
        m_meta = re.match(r"^/api/books/([^/]+)/meta$", path)
        if m_meta:
            book_id = sanitize_book_id(m_meta.group(1))
            if not book_id:
                self.send_json(400, {"error": "Invalid bookId"})
                return
            meta_file = BOOKS_DIR / book_id / "book.json"
            if not meta_file.is_file():
                self.send_json(404, {"error": "Book not found"})
                return
            self.send_bytes(200, "application/json; charset=utf-8", meta_file.read_bytes(), "public, max-age=60")
            return

        # GET /api/books/<bookId>/pages/<pageIndex>
        m_page = re.match(r"^/api/books/([^/]+)/pages/([0-9]+)$", path)
        if m_page:
            book_id = sanitize_book_id(m_page.group(1))
            page_idx = int(m_page.group(2))
            if not book_id or page_idx < 0 or page_idx > MAX_PAGE_INDEX:
                self.send_json(400, {"error": "Invalid bookId or pageIndex"})
                return
            page_file = BOOKS_DIR / book_id / f"page_{page_idx + 1:04d}.png"
            if not page_file.is_file():
                self.send_json(404, {"error": "Page not found"})
                return
            self.send_bytes(200, "image/png", page_file.read_bytes(), "public, max-age=86400")
            return

        self.send_json(404, {"error": "Not found"})

    def do_POST(self) -> None:
        self._handle_write()

    def do_PUT(self) -> None:
        self._handle_write()

    def _handle_write(self) -> None:
        path = strip_prefix(self.path)

        # POST /api/books/<bookId>/meta
        m_meta = re.match(r"^/api/books/([^/]+)/meta$", path)
        if m_meta:
            book_id = sanitize_book_id(m_meta.group(1))
            if not book_id:
                self.send_json(400, {"error": "Invalid bookId"})
                return
            body = self.read_body(MAX_META_BYTES)
            if body is None:
                return
            try:
                meta = json.loads(body.decode("utf-8"))
                if not isinstance(meta, dict):
                    raise ValueError("Expected JSON object")
                page_count = int(meta.get("pageCount", 0))
                if page_count <= 0 or page_count > MAX_PAGE_INDEX:
                    raise ValueError("Invalid pageCount")
                clean = {
                    "bookId": book_id,
                    "title": str(meta.get("title", book_id))[:120],
                    "author": str(meta.get("author", "Unknown"))[:64],
                    "pageCount": page_count,
                    "rightToLeft": bool(meta.get("rightToLeft", True)),
                    "twoPageSpread": bool(meta.get("twoPageSpread", True)),
                }
            except Exception as exc:
                self.send_json(400, {"error": f"Invalid metadata JSON: {exc}"})
                return

            meta_file = BOOKS_DIR / book_id / "book.json"
            atomic_write(meta_file, json.dumps(clean, indent=2, ensure_ascii=False).encode("utf-8"))
            self.send_json(200, {"ok": True, "bookId": book_id})
            return

        # POST /api/books/<bookId>/pages/<pageIndex>
        m_page = re.match(r"^/api/books/([^/]+)/pages/([0-9]+)$", path)
        if m_page:
            book_id = sanitize_book_id(m_page.group(1))
            page_idx = int(m_page.group(2))
            if not book_id or page_idx < 0 or page_idx > MAX_PAGE_INDEX:
                self.send_json(400, {"error": "Invalid bookId or pageIndex"})
                return
            body = self.read_body(MAX_PAGE_BYTES)
            if body is None:
                return
            if len(body) < 16 or not body.startswith(PNG_MAGIC):
                self.send_json(400, {"error": "Body must be a valid PNG image"})
                return

            page_file = BOOKS_DIR / book_id / f"page_{page_idx + 1:04d}.png"
            atomic_write(page_file, body)
            self.send_json(200, {"ok": True, "bookId": book_id, "pageIndex": page_idx, "bytes": len(body)})
            return

        self.send_json(404, {"error": "Not found"})


def main() -> None:
    BOOKS_DIR.mkdir(parents=True, exist_ok=True)
    server = ThreadingHTTPServer((HOST, PORT), MangaBookHandler)
    print(f"[MangaBookBackend] Listening on http://{HOST}:{PORT} (data: {BOOKS_DIR})", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
