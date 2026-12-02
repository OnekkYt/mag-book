#!/usr/bin/env python3
"""
Mag Book v2 Cloud Backend Server (zero external Python dependencies; uses ffmpeg for MP4).
- Supports v2 format (incompatible with legacy v1 books)
- Stores & serves:
  1. Image / Manga / PDF pages (/api/v2/books/<id>/meta & /pages/<idx>)
  2. MP4 Media books (/api/v2/books/<id>/media -> ffmpeg transcode to compact MBV2 JPEG frame bundle + WAV audio)
     * Enforces 20 MB limit for normal players and 250 MB limit for VIP players
     * Dynamic VIP whitelist stored in data/vip_users.json with admin API + CLI management
  3. Code Editor books (/api/v2/books/<id>/code — PHP, Java, Python, JS, HTML, CSS, SQL, JSON, C++, Text)
"""

import json
import os
import re
import secrets
import shutil
import struct
import subprocess
import sys
import tempfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HOST = os.environ.get("MANGABOOK_HOST", "127.0.0.1")
PORT = int(os.environ.get("MANGABOOK_PORT", "8787"))
DATA_DIR = Path(os.environ.get("MANGABOOK_DATA_DIR", "/opt/mangabook-backend/data"))
BOOKS_V2_DIR = DATA_DIR / "books_v2"
BOOKS_V1_DIR = DATA_DIR / "books"
VIP_FILE = DATA_DIR / "vip_users.json"
ADMIN_TOKEN_FILE = DATA_DIR / "admin_token.txt"

FORMAT_VERSION = 2
DEFAULT_VIPS = [
    "lubieloki",
    "AdamMickiewicz",
    "Onekk_",
    "Empik",
    "bzimienny",
    "Ertiii21",
]

NORMAL_MP4_LIMIT_MB = 20
VIP_MP4_LIMIT_MB = 250
NORMAL_MP4_LIMIT_BYTES = NORMAL_MP4_LIMIT_MB * 1024 * 1024
VIP_MP4_LIMIT_BYTES = VIP_MP4_LIMIT_MB * 1024 * 1024

MAX_META_BYTES = 32 * 1024
MAX_CODE_BYTES = 512 * 1024
MAX_PAGE_BYTES = 10 * 1024 * 1024
MAX_PAGE_INDEX = 5000
MAX_VIDEO_FRAMES = 3600  # up to 2.5 min at smooth 24fps, 4 min at 15fps, 6 min at 10fps

PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
BOOK_ID_RE = re.compile(r"^[a-z0-9_-]{1,48}$")
USERNAME_RE = re.compile(r"^[A-Za-z0-9_]{1,24}$")


def sanitize_book_id(raw: str) -> str | None:
    if not raw or not BOOK_ID_RE.match(raw):
        return None
    return raw


def resolve_book_file(book_id: str, filename: str) -> Path | None:
    """Checks v2 storage first, then falls back to legacy v1 books/ directory."""
    v2 = BOOKS_V2_DIR / book_id / filename
    if v2.is_file():
        return v2
    v1 = BOOKS_V1_DIR / book_id / filename
    if v1.is_file():
        return v1
    return None


def load_normalized_meta(book_id: str) -> dict | None:
    meta_file = resolve_book_file(book_id, "book.json")
    if meta_file is None:
        return None
    try:
        raw = json.loads(meta_file.read_text("utf-8"))
        if not isinstance(raw, dict):
            return None
        raw.setdefault("formatVersion", FORMAT_VERSION)
        raw["formatVersion"] = FORMAT_VERSION
        raw.setdefault("bookId", book_id)
        raw.setdefault("title", book_id)
        raw.setdefault("author", "Unknown")
        raw.setdefault("pageCount", 1)
        raw.setdefault("rightToLeft", True)
        raw.setdefault("twoPageSpread", True)
        raw.setdefault("contentType", "PAGES")
        raw.setdefault("codeLanguage", "")
        return raw
    except Exception:
        return None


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


def load_vip_list() -> list[str]:
    if not VIP_FILE.is_file():
        save_vip_list(DEFAULT_VIPS)
        return list(DEFAULT_VIPS)
    try:
        raw = json.loads(VIP_FILE.read_text("utf-8"))
        if isinstance(raw, list):
            return [str(x).strip() for x in raw if str(x).strip()]
    except Exception:
        pass
    return list(DEFAULT_VIPS)


def save_vip_list(users: list[str]) -> None:
    seen: dict[str, str] = {}
    for u in users:
        clean = u.strip()
        if clean and USERNAME_RE.match(clean):
            seen[clean.lower()] = clean
    atomic_write(VIP_FILE, json.dumps(list(seen.values()), indent=2).encode("utf-8"))


def is_vip_player(player_name: str | None) -> bool:
    if not player_name:
        return False
    low = player_name.strip().lower()
    return any(u.lower() == low for u in load_vip_list())


def get_or_create_admin_token() -> str:
    if ADMIN_TOKEN_FILE.is_file():
        tok = ADMIN_TOKEN_FILE.read_text("utf-8").strip()
        if tok:
            return tok
    tok = secrets.token_hex(24)
    atomic_write(ADMIN_TOKEN_FILE, (tok + "\n").encode("utf-8"))
    try:
        os.chmod(ADMIN_TOKEN_FILE, 0o600)
    except OSError:
        pass
    return tok


def strip_prefix(path: str) -> str:
    q = path.find("?")
    if q >= 0:
        path = path[:q]
    if path.startswith("/mangabook/"):
        path = path[len("/mangabook"):]
    elif path == "/mangabook":
        path = "/"
    return path


def probe_video_info(mp4_path: Path) -> tuple[float, int, int, bool, float]:
    """Returns (duration_sec, width, height, has_audio, src_fps)."""
    duration = 10.0
    width = 480
    height = 270
    has_audio = False
    src_fps = 24.0
    try:
        cmd = [
            "ffprobe", "-v", "error",
            "-show_entries", "format=duration:stream=codec_type,width,height,avg_frame_rate,r_frame_rate",
            "-of", "json", str(mp4_path),
        ]
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=20, check=True)
        info = json.loads(res.stdout)
        fmt = info.get("format", {})
        if fmt.get("duration"):
            duration = max(0.5, float(fmt["duration"]))
        for st in info.get("streams", []):
            ctype = st.get("codec_type")
            if ctype == "video" and st.get("width") and st.get("height"):
                width = int(st["width"])
                height = int(st["height"])
                rate_str = st.get("avg_frame_rate") or st.get("r_frame_rate") or ""
                if "/" in rate_str:
                    num, den = rate_str.split("/", 1)
                    if float(den) > 0 and float(num) > 0:
                        parsed = float(num) / float(den)
                        if 1.0 <= parsed <= 120.0:
                            src_fps = parsed
            elif ctype == "audio":
                has_audio = True
    except Exception as exc:
        print(f"[MagBookBackend] ffprobe warning: {exc}", flush=True)
    return duration, width, height, has_audio, src_fps


def transcode_mp4_to_bundle(book_dir: Path, mp4_path: Path) -> dict:
    """
    Transcodes an uploaded MP4 into:
      - video.mbv: compact binary bundle of JPEG frames (magic 'MBV2', fps, width, height, count, [len+jpeg]...)
      - audio.wav: 22050Hz mono 16-bit PCM WAV (if audio stream exists)
      - page_0001.png..page_0006.png: keyframe preview PNGs for vanilla Braille fallback
    """
    duration, src_w, src_h, has_audio, src_fps = probe_video_info(mp4_path)

    # Smooth 24 FPS by default (matching source FPS when lower), scaling down only for very long videos
    target_fps = max(8, min(24, int(round(src_fps))))
    if duration * target_fps > MAX_VIDEO_FRAMES:
        target_fps = max(8, min(24, int(MAX_VIDEO_FRAMES / duration)))
    fps = target_fps

    # Scale max width to 480px (or max height 360px), keeping even dimensions
    scale_filter = "scale='min(480,iw)':'min(360,ih)':force_original_aspect_ratio=decrease,scale=trunc(iw/2)*2:trunc(ih/2)*2"

    tmp_dir = Path(tempfile.mkdtemp(prefix="mb_vid_"))
    try:
        frames_pattern = str(tmp_dir / "f_%05d.jpg")
        cmd_frames = [
            "ffmpeg", "-y", "-v", "error", "-threads", "0",
            "-i", str(mp4_path),
            "-vf", f"fps={fps},{scale_filter}",
            "-frames:v", str(MAX_VIDEO_FRAMES),
            "-q:v", "7",
            frames_pattern,
        ]
        subprocess.run(cmd_frames, check=True, timeout=240)

        frame_files = sorted(tmp_dir.glob("f_*.jpg"))
        if not frame_files:
            raise RuntimeError("ffmpeg extracted 0 video frames")

        # Determine exact output dimensions from first frame via ffprobe
        out_w, out_h = 480, 270
        try:
            r = subprocess.run(
                ["ffprobe", "-v", "error", "-select_streams", "v:0",
                 "-show_entries", "stream=width,height", "-of", "csv=p=0:s=x", str(frame_files[0])],
                capture_output=True, text=True, timeout=10, check=True
            )
            parts = r.stdout.strip().split("x")
            if len(parts) == 2:
                out_w, out_h = int(parts[0]), int(parts[1])
        except Exception:
            pass

        # Pack all JPEG frames into single fast binary video.mbv
        # Format: 4B magic "MBV2" | int32 fps | int32 width | int32 height | int32 frameCount | [int32 len + bytes]*
        mbv_path = book_dir / "video.mbv"
        fd, tmp_mbv = tempfile.mkstemp(dir=str(book_dir), prefix=".tmp_mbv_")
        try:
            with os.fdopen(fd, "wb") as out_f:
                out_f.write(b"MBV2")
                out_f.write(struct.pack(">iiii", fps, out_w, out_h, len(frame_files)))
                for ff in frame_files:
                    jb = ff.read_bytes()
                    out_f.write(struct.pack(">i", len(jb)))
                    out_f.write(jb)
            os.replace(tmp_mbv, mbv_path)
        except Exception:
            try:
                os.unlink(tmp_mbv)
            except OSError:
                pass
            raise

        # Extract mono 22050Hz 16-bit WAV audio (fast & natively playable in Java javax.sound.sampled!)
        audio_written = False
        audio_path = book_dir / "audio.wav"
        if has_audio:
            tmp_wav = tmp_dir / "audio.wav"
            max_dur = len(frame_files) / float(fps)
            cmd_audio = [
                "ffmpeg", "-y", "-v", "error",
                "-i", str(mp4_path),
                "-t", f"{max_dur:.2f}",
                "-vn", "-ac", "1", "-ar", "22050", "-acodec", "pcm_s16le",
                str(tmp_wav),
            ]
            res_a = subprocess.run(cmd_audio, timeout=60)
            if res_a.returncode == 0 and tmp_wav.is_file() and tmp_wav.stat().st_size > 64:
                atomic_write(audio_path, tmp_wav.read_bytes())
                audio_written = True

        # Extract up to 6 PNG keyframe previews for vanilla Braille fallback
        preview_count = min(6, len(frame_files))
        for idx in range(preview_count):
            src_idx = int(idx * (len(frame_files) - 1) / max(1, preview_count - 1)) if preview_count > 1 else 0
            out_png = book_dir / f"page_{idx + 1:04d}.png"
            subprocess.run(
                ["ffmpeg", "-y", "-v", "error", "-i", str(frame_files[src_idx]), str(out_png)],
                check=True, timeout=15
            )

        return {
            "fps": fps,
            "frameCount": len(frame_files),
            "videoWidth": out_w,
            "videoHeight": out_h,
            "hasAudio": audio_written,
            "durationSec": round(len(frame_files) / float(fps), 2),
            "previewPages": preview_count,
        }
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)


class MagBookHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt: str, *args) -> None:
        sys.stdout.write("[MagBookBackend] %s - %s\n" % (self.address_string(), fmt % args))
        sys.stdout.flush()

    def send_json(self, status: int, obj: dict) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def send_file(self, status: int, content_type: str, file_path: Path, cache: str = "public, max-age=86400") -> None:
        size = file_path.stat().st_size
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(size))
        self.send_header("Cache-Control", cache)
        self.end_headers()
        with file_path.open("rb") as f:
            while True:
                chunk = f.read(65536)
                if not chunk:
                    break
                self.wfile.write(chunk)

    def read_body(self, max_bytes: int, limit_msg: str | None = None) -> bytes | None:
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
            self.send_json(413, {"error": limit_msg or f"Payload too large (max {max_bytes} bytes)"})
            return None
        data = self.rfile.read(length)
        if len(data) != length:
            self.send_json(400, {"error": "Incomplete body"})
            return None
        return data

    def stream_body_to_file(self, dest: Path, max_bytes: int, limit_msg: str) -> int | None:
        cl_header = self.headers.get("Content-Length")
        if cl_header is None:
            self.send_json(411, {"error": "Missing Content-Length"})
            return None
        try:
            length = int(cl_header)
        except ValueError:
            self.send_json(400, {"error": "Invalid Content-Length"})
            return None
        if length <= 0 or length > max_bytes:
            self.send_json(413, {"error": limit_msg})
            return None

        dest.parent.mkdir(parents=True, exist_ok=True)
        remaining = length
        with dest.open("wb") as f:
            while remaining > 0:
                chunk = self.rfile.read(min(65536, remaining))
                if not chunk:
                    self.send_json(400, {"error": "Incomplete upload"})
                    return None
                f.write(chunk)
                remaining -= len(chunk)
        return length

    def do_GET(self) -> None:
        path = strip_prefix(self.path)

        if path in ("/", "/health"):
            ids = set()
            for root in (BOOKS_V2_DIR, BOOKS_V1_DIR):
                if root.exists():
                    for p in root.iterdir():
                        if p.is_dir():
                            ids.add(p.name)
            self.send_json(200, {
                "ok": True,
                "service": "mag-book-backend",
                "formatVersion": FORMAT_VERSION,
                "legacyV1Supported": True,
                "books": len(ids),
                "normalMp4LimitMb": NORMAL_MP4_LIMIT_MB,
                "vipMp4LimitMb": VIP_MP4_LIMIT_MB,
            })
            return

        if path == "/api/v2/vip":
            self.send_json(200, {
                "vipUsers": load_vip_list(),
                "normalLimitMb": NORMAL_MP4_LIMIT_MB,
                "vipLimitMb": VIP_MP4_LIMIT_MB,
            })
            return

        if path in ("/api/v2/books", "/api/books"):
            by_id: dict[str, dict] = {}
            for root in (BOOKS_V2_DIR, BOOKS_V1_DIR):
                if root.exists():
                    for d in sorted(root.iterdir()):
                        if d.is_dir() and d.name not in by_id:
                            meta = load_normalized_meta(d.name)
                            if meta is not None:
                                by_id[d.name] = meta
            self.send_json(200, {"formatVersion": FORMAT_VERSION, "books": list(by_id.values())})
            return

        # GET /api/v2/books/<bookId>/meta or legacy /api/books/<bookId>/meta
        m = re.match(r"^/api/(?:v2/)?books/([^/]+)/meta$", path)
        if m:
            book_id = sanitize_book_id(m.group(1))
            if not book_id:
                self.send_json(400, {"error": "Invalid bookId"})
                return
            meta = load_normalized_meta(book_id)
            if meta is None:
                self.send_json(404, {"error": "Book not found"})
                return
            self.send_json(200, meta)
            return

        # GET /api/v2/books/<bookId>/pages/<pageIndex> or legacy /api/books/<bookId>/pages/<pageIndex>
        m = re.match(r"^/api/(?:v2/)?books/([^/]+)/pages/([0-9]+)$", path)
        if m:
            book_id = sanitize_book_id(m.group(1))
            page_idx = int(m.group(2))
            if not book_id or page_idx < 0 or page_idx > MAX_PAGE_INDEX:
                self.send_json(400, {"error": "Invalid bookId or pageIndex"})
                return
            page_file = resolve_book_file(book_id, f"page_{page_idx + 1:04d}.png")
            if page_file is None:
                self.send_json(404, {"error": "Page not found"})
                return
            self.send_file(200, "image/png", page_file)
            return

        # GET /api/v2/books/<bookId>/code
        m = re.match(r"^/api/v2/books/([^/]+)/code$", path)
        if m:
            book_id = sanitize_book_id(m.group(1))
            if not book_id:
                self.send_json(400, {"error": "Invalid bookId"})
                return
            code_file = BOOKS_V2_DIR / book_id / "code.json"
            if not code_file.is_file():
                self.send_json(404, {"error": "Code book not found"})
                return
            self.send_file(200, "application/json; charset=utf-8", code_file, "public, max-age=300")
            return

        # GET /api/v2/books/<bookId>/video_bundle
        m = re.match(r"^/api/v2/books/([^/]+)/video_bundle$", path)
        if m:
            book_id = sanitize_book_id(m.group(1))
            if not book_id:
                self.send_json(400, {"error": "Invalid bookId"})
                return
            mbv_file = BOOKS_V2_DIR / book_id / "video.mbv"
            if not mbv_file.is_file():
                self.send_json(404, {"error": "Video bundle not found"})
                return
            self.send_file(200, "application/octet-stream", mbv_file)
            return

        # GET /api/v2/books/<bookId>/audio
        m = re.match(r"^/api/v2/books/([^/]+)/audio$", path)
        if m:
            book_id = sanitize_book_id(m.group(1))
            if not book_id:
                self.send_json(400, {"error": "Invalid bookId"})
                return
            wav_file = BOOKS_V2_DIR / book_id / "audio.wav"
            if not wav_file.is_file():
                self.send_json(404, {"error": "No audio track"})
                return
            self.send_file(200, "audio/wav", wav_file)
            return

        # GET /api/v2/books/<bookId>/media (raw mp4)
        m = re.match(r"^/api/v2/books/([^/]+)/media$", path)
        if m:
            book_id = sanitize_book_id(m.group(1))
            if not book_id:
                self.send_json(400, {"error": "Invalid bookId"})
                return
            mp4_file = BOOKS_V2_DIR / book_id / "video.mp4"
            if not mp4_file.is_file():
                self.send_json(404, {"error": "MP4 not found"})
                return
            self.send_file(200, "video/mp4", mp4_file)
            return

        self.send_json(404, {"error": "Not found (Mag Book v2 API is at /api/v2/...)"})

    def do_POST(self) -> None:
        self._handle_write()

    def do_PUT(self) -> None:
        self._handle_write()

    def _require_admin(self) -> bool:
        expected = get_or_create_admin_token()
        provided = (self.headers.get("X-Admin-Token") or "").strip()
        if not provided or not secrets.compare_digest(provided, expected):
            self.send_json(403, {"error": "Invalid or missing X-Admin-Token"})
            return False
        return True

    def _handle_write(self) -> None:
        path = strip_prefix(self.path)

        # Admin VIP management: POST /api/v2/vip/add or /api/v2/vip/remove
        if path in ("/api/v2/vip/add", "/api/v2/vip/remove"):
            if not self._require_admin():
                return
            body = self.read_body(4096)
            if body is None:
                return
            try:
                obj = json.loads(body.decode("utf-8"))
                username = str(obj.get("username", "")).strip()
                if not USERNAME_RE.match(username):
                    raise ValueError("Invalid Minecraft username")
            except Exception as exc:
                self.send_json(400, {"error": str(exc)})
                return
            users = load_vip_list()
            if path.endswith("/add"):
                if not any(u.lower() == username.lower() for u in users):
                    users.append(username)
            else:
                users = [u for u in users if u.lower() != username.lower()]
            save_vip_list(users)
            self.send_json(200, {"ok": True, "vipUsers": load_vip_list()})
            return

        # POST /api/v2/books/<bookId>/meta
        m = re.match(r"^/api/v2/books/([^/]+)/meta$", path)
        if m:
            book_id = sanitize_book_id(m.group(1))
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
                if int(meta.get("formatVersion", 0)) != FORMAT_VERSION:
                    raise ValueError("Only Mag Book v2 (formatVersion=2) is accepted")
                content_type = str(meta.get("contentType", "PAGES")).upper()
                if content_type not in ("PAGES", "VIDEO", "CODE"):
                    content_type = "PAGES"
                page_count = int(meta.get("pageCount", 1))
                if page_count <= 0 or page_count > MAX_PAGE_INDEX:
                    raise ValueError("Invalid pageCount")
                clean = {
                    "formatVersion": FORMAT_VERSION,
                    "bookId": book_id,
                    "title": str(meta.get("title", book_id))[:120],
                    "author": str(meta.get("author", "Unknown"))[:64],
                    "pageCount": page_count,
                    "rightToLeft": bool(meta.get("rightToLeft", True)),
                    "twoPageSpread": bool(meta.get("twoPageSpread", True)),
                    "contentType": content_type,
                    "codeLanguage": str(meta.get("codeLanguage", ""))[:24],
                }
            except Exception as exc:
                self.send_json(400, {"error": f"Invalid metadata JSON: {exc}"})
                return

            atomic_write(BOOKS_V2_DIR / book_id / "book.json", json.dumps(clean, indent=2, ensure_ascii=False).encode("utf-8"))
            self.send_json(200, {"ok": True, "bookId": book_id})
            return

        # POST /api/v2/books/<bookId>/pages/<pageIndex>
        m = re.match(r"^/api/v2/books/([^/]+)/pages/([0-9]+)$", path)
        if m:
            book_id = sanitize_book_id(m.group(1))
            page_idx = int(m.group(2))
            if not book_id or page_idx < 0 or page_idx > MAX_PAGE_INDEX:
                self.send_json(400, {"error": "Invalid bookId or pageIndex"})
                return
            body = self.read_body(MAX_PAGE_BYTES)
            if body is None:
                return
            if len(body) < 16 or not body.startswith(PNG_MAGIC):
                self.send_json(400, {"error": "Body must be a valid PNG image"})
                return
            atomic_write(BOOKS_V2_DIR / book_id / f"page_{page_idx + 1:04d}.png", body)
            self.send_json(200, {"ok": True, "bookId": book_id, "pageIndex": page_idx, "bytes": len(body)})
            return

        # POST /api/v2/books/<bookId>/code
        m = re.match(r"^/api/v2/books/([^/]+)/code$", path)
        if m:
            book_id = sanitize_book_id(m.group(1))
            if not book_id:
                self.send_json(400, {"error": "Invalid bookId"})
                return
            body = self.read_body(MAX_CODE_BYTES)
            if body is None:
                return
            try:
                obj = json.loads(body.decode("utf-8"))
                language = str(obj.get("language", "php"))[:24].lower()
                code = str(obj.get("code", ""))
                title = str(obj.get("title", book_id))[:120]
                author = str(obj.get("author", "Unknown"))[:64]
                if not code.strip():
                    raise ValueError("Code cannot be empty")
            except Exception as exc:
                self.send_json(400, {"error": f"Invalid code payload: {exc}"})
                return

            book_dir = BOOKS_V2_DIR / book_id
            code_doc = {
                "formatVersion": FORMAT_VERSION,
                "bookId": book_id,
                "title": title,
                "author": author,
                "language": language,
                "code": code,
            }
            meta_doc = {
                "formatVersion": FORMAT_VERSION,
                "bookId": book_id,
                "title": title,
                "author": author,
                "pageCount": 1,
                "rightToLeft": False,
                "twoPageSpread": False,
                "contentType": "CODE",
                "codeLanguage": language,
            }
            atomic_write(book_dir / "code.json", json.dumps(code_doc, indent=2, ensure_ascii=False).encode("utf-8"))
            atomic_write(book_dir / "book.json", json.dumps(meta_doc, indent=2, ensure_ascii=False).encode("utf-8"))
            self.send_json(200, {"ok": True, "bookId": book_id, "language": language, "chars": len(code)})
            return

        # POST /api/v2/books/<bookId>/media (MP4 upload with 20MB normal / 250MB VIP enforcement + ffmpeg transcode!)
        m = re.match(r"^/api/v2/books/([^/]+)/media$", path)
        if m:
            book_id = sanitize_book_id(m.group(1))
            if not book_id:
                self.send_json(400, {"error": "Invalid bookId"})
                return
            player_name = (self.headers.get("X-MC-Player") or "").strip()
            vip = is_vip_player(player_name)
            max_bytes = VIP_MP4_LIMIT_BYTES if vip else NORMAL_MP4_LIMIT_BYTES
            limit_mb = VIP_MP4_LIMIT_MB if vip else NORMAL_MP4_LIMIT_MB
            limit_msg = (
                f"MP4 too large! Normal players are limited to {NORMAL_MP4_LIMIT_MB} MB."
                if not vip else f"MP4 exceeds VIP limit ({VIP_MP4_LIMIT_MB} MB)."
            )

            book_dir = BOOKS_V2_DIR / book_id
            mp4_tmp = book_dir / ".upload_video.mp4"
            written = self.stream_body_to_file(mp4_tmp, max_bytes, limit_msg)
            if written is None:
                try:
                    mp4_tmp.unlink(missing_ok=True)
                except OSError:
                    pass
                return

            # Validate MP4 container signature ('ftyp' within first 64 bytes)
            try:
                with mp4_tmp.open("rb") as f:
                    header = f.read(64)
                if b"ftyp" not in header:
                    mp4_tmp.unlink(missing_ok=True)
                    self.send_json(400, {"error": "File is not a valid MP4 video"})
                    return
            except OSError as exc:
                self.send_json(500, {"error": f"Failed validating MP4: {exc}"})
                return

            mp4_final = book_dir / "video.mp4"
            os.replace(mp4_tmp, mp4_final)

            title = (self.headers.get("X-Book-Title") or book_id)[:120]
            author = (self.headers.get("X-Book-Author") or player_name or "Unknown")[:64]

            try:
                stats = transcode_mp4_to_bundle(book_dir, mp4_final)
            except Exception as exc:
                self.send_json(500, {"error": f"Video transcoding failed: {exc}"})
                return

            meta_doc = {
                "formatVersion": FORMAT_VERSION,
                "bookId": book_id,
                "title": title,
                "author": author,
                "pageCount": max(1, stats["previewPages"]),
                "rightToLeft": False,
                "twoPageSpread": False,
                "contentType": "VIDEO",
                "codeLanguage": "",
                "fps": stats["fps"],
                "frameCount": stats["frameCount"],
                "videoWidth": stats["videoWidth"],
                "videoHeight": stats["videoHeight"],
                "hasAudio": stats["hasAudio"],
                "durationSec": stats["durationSec"],
            }
            atomic_write(book_dir / "book.json", json.dumps(meta_doc, indent=2, ensure_ascii=False).encode("utf-8"))
            self.send_json(200, {
                "ok": True,
                "bookId": book_id,
                "vip": vip,
                "limitMb": limit_mb,
                "uploadedBytes": written,
                "meta": meta_doc,
            })
            return

        self.send_json(404, {"error": "Not found"})


def main() -> None:
    BOOKS_V2_DIR.mkdir(parents=True, exist_ok=True)
    load_vip_list()
    get_or_create_admin_token()
    server = ThreadingHTTPServer((HOST, PORT), MagBookHandler)
    print(f"[MagBookBackend v2] Listening on http://{HOST}:{PORT} (data: {BOOKS_V2_DIR})", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
