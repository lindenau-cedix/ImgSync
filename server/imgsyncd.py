#!/usr/bin/env python3
"""imgsyncd - media relay that uploads to Google Photos.

The Android app in the googleless user uploads photos/videos here; imgsyncd
pushes them into Google Photos through the Library API and drops its own copy
once Google has confirmed the media item.

Standard library only. See README.md for the API and deployment notes.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import sqlite3
import threading
import time
import uuid
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Callable, cast
from urllib.parse import parse_qs, unquote, urlsplit

import gphotos

DEFAULT_MAX_UPLOAD_BYTES = 20 * 1024 * 1024 * 1024  # 20 GiB
CHUNK = 1024 * 1024
MAX_LIST_LIMIT = 5000
DEFAULT_LIST_LIMIT = 500
MAX_FILENAME_BYTES = 200

# POST /api/confirmed: how many relay ids one request may ask about, and how
# many of them go into a single SQL IN (...) — older SQLite builds cap the
# number of bound parameters at 999.
MAX_CONFIRM_IDS = 1000
MAX_CONFIRM_BODY_BYTES = 256 * 1024
_SQL_IN_CHUNK = 500

# How often the worker looks for files whose backoff has elapsed, and how it
# spaces retries. Google asks for at least 30 s before retrying a 429.
DEFAULT_POLL_INTERVAL_SEC = 5.0
DEFAULT_RETRY_BASE_SEC = 30.0
MAX_RETRY_DELAY_SEC = 3600.0
DEFAULT_MAX_ATTEMPTS = 8
# A refused refresh token needs a human; do not hammer Google meanwhile.
AUTH_RETRY_SEC = 900.0

STATES = ("pending", "uploaded", "failed")

# Cloudflare Access adds this header to every request it forwards to the
# origin, whatever the client authenticated with (service token, SSO, cookie).
CLOUDFLARE_JWT_HEADER = "Cf-Access-Jwt-Assertion"

SCHEMA = """
CREATE TABLE IF NOT EXISTS files (
    id              TEXT PRIMARY KEY,
    filename        TEXT NOT NULL,
    mime_type       TEXT NOT NULL,
    size            INTEGER NOT NULL,
    sha256          TEXT NOT NULL,
    mtime_sec       INTEGER NOT NULL,
    date_taken_ms   INTEGER,
    device          TEXT NOT NULL,
    state           TEXT NOT NULL DEFAULT 'pending',
    created_at      INTEGER NOT NULL,
    uploaded_at     INTEGER,
    attempts        INTEGER NOT NULL DEFAULT 0,
    next_attempt_at INTEGER NOT NULL DEFAULT 0,
    error           TEXT,
    google_media_id TEXT
);
CREATE INDEX IF NOT EXISTS idx_files_state ON files(state, created_at);
CREATE INDEX IF NOT EXISTS idx_files_sha ON files(sha256, state);
"""

# Columns added after the first release, for indexes that already exist.
_ADDED_COLUMNS = (
    ("uploaded_at", "INTEGER"),
    ("attempts", "INTEGER NOT NULL DEFAULT 0"),
    ("next_attempt_at", "INTEGER NOT NULL DEFAULT 0"),
    ("error", "TEXT"),
    ("google_media_id", "TEXT"),
)


def _now_ms() -> int:
    return int(time.time() * 1000)


def _migrate(db: sqlite3.Connection) -> None:
    """Brings an index written by an older relay up to the current schema."""
    columns = {row["name"] for row in db.execute("PRAGMA table_info(files)")}
    for name, definition in _ADDED_COLUMNS:
        if name not in columns:
            db.execute(f"ALTER TABLE files ADD COLUMN {name} {definition}")
    if "delivered_at" in columns:
        # The download-era relay called a finished file "delivered".
        db.execute(
            "UPDATE files SET uploaded_at = delivered_at"
            " WHERE uploaded_at IS NULL AND delivered_at IS NOT NULL"
        )
        db.execute("UPDATE files SET state = 'uploaded' WHERE state = 'delivered'")


def sanitize_filename(raw: str) -> str:
    """Reduces a client-supplied name to a safe leaf name."""
    name = raw.replace("\\", "/").split("/")[-1]
    name = "".join(ch for ch in name if ch.isprintable() and ch not in '<>:"|?*')
    name = name.strip().strip(".")
    if not name:
        return "file"
    if len(name.encode()) > MAX_FILENAME_BYTES:
        stem, dot, ext = name.rpartition(".")
        ext = (dot + ext) if dot else ""
        keep = MAX_FILENAME_BYTES - len(ext.encode())
        name = stem.encode()[: max(keep, 1)].decode(errors="ignore") + ext
    return name or "file"


class GooglePhotosWorker:
    """Pushes queued files to Google Photos, one at a time.

    The API allows one mediaItems:batchCreate call at a time per user, so a
    single worker is the whole concurrency. Its loop and the row updates are
    plain methods: `run_once` handles one due file and says whether it did.
    """

    def __init__(
        self,
        server: "_Server",
        client: gphotos.GooglePhotosClient,
        *,
        poll_interval: float = DEFAULT_POLL_INTERVAL_SEC,
        retry_base_sec: float = DEFAULT_RETRY_BASE_SEC,
        max_attempts: int = DEFAULT_MAX_ATTEMPTS,
        auth_retry_sec: float = AUTH_RETRY_SEC,
        clock: Callable[[], float] = time.time,
    ) -> None:
        self.server = server
        self.client = client
        self.poll_interval = poll_interval
        self.retry_base_sec = retry_base_sec
        self.max_attempts = max_attempts
        self.auth_retry_sec = auth_retry_sec
        self.clock = clock
        self.auth_failed = False
        self._blocked_until = 0.0
        self._stop = threading.Event()
        self._wake = threading.Event()
        self._thread: threading.Thread | None = None

    # -- lifecycle -------------------------------------------------------
    def start(self) -> None:
        self._thread = threading.Thread(target=self.run, name="imgsync-google", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        self._wake.set()
        if self._thread is not None:
            self._thread.join(timeout=30)
            self._thread = None

    def wake(self) -> None:
        self._wake.set()

    def run(self) -> None:
        while not self._stop.is_set():
            try:
                busy = self.run_once()
            except Exception as error:  # the queue must survive anything
                print(f"imgsyncd: Google Photos worker error: {error!r}", flush=True)
                busy = False
            if busy:
                continue
            self._wake.wait(self.poll_interval)
            self._wake.clear()

    # -- work ------------------------------------------------------------
    def run_once(self) -> bool:
        """Pushes the oldest due file to Google Photos. False if none was due."""
        if self.clock() < self._blocked_until:
            return False
        with self.server.db() as db:
            row = db.execute(
                "SELECT id, filename, mime_type, attempts FROM files"
                " WHERE state = 'pending' AND next_attempt_at <= ?"
                " ORDER BY created_at ASC, rowid ASC LIMIT 1",
                (_now_ms(),),
            ).fetchone()
        if row is None:
            return False

        file_id = row["id"]
        blob = os.path.join(self.server.blob_dir, file_id)
        if not os.path.exists(blob):
            self._update(
                file_id,
                state="failed",
                attempts=row["attempts"] + 1,
                error="the uploaded file is no longer on the server",
            )
            return True

        try:
            upload_token = self.client.upload_bytes(blob, row["mime_type"])
            media_id = self.client.create_media_item(upload_token, row["filename"])
        except gphotos.CredentialsError as error:
            self.auth_failed = True
            # One refused token says nothing about the next file: hold the
            # whole queue, so a dead token costs one request per wait.
            self._blocked_until = self.clock() + self.auth_retry_sec
            self._update(
                file_id,
                next_attempt_at=_now_ms() + int(self.auth_retry_sec * 1000),
                error=str(error),
            )
            print(f"imgsyncd: Google Photos refused the credentials: {error}", flush=True)
        except gphotos.GooglePhotosError as error:
            self._retry_or_fail(file_id, row["attempts"], error)
        except Exception as error:  # anything else: treat it as worth retrying
            self._retry_or_fail(
                file_id,
                row["attempts"],
                gphotos.GooglePhotosError(f"unexpected error: {error!r}", retryable=True),
            )
        else:
            self.auth_failed = False
            self._uploaded(file_id, media_id)
            print(
                f"imgsyncd: {row['filename']} is in Google Photos ({media_id})",
                flush=True,
            )
        return True

    def _uploaded(self, file_id: str, media_id: str) -> None:
        self._update(
            file_id,
            state="uploaded",
            uploaded_at=_now_ms(),
            google_media_id=media_id,
            error=None,
        )
        if not self.server.keep_after_upload:
            self._drop_blob(file_id)

    def _retry_or_fail(
        self, file_id: str, attempts: int, error: gphotos.GooglePhotosError
    ) -> None:
        attempts += 1
        if error.retryable and attempts < self.max_attempts:
            delay = min(self.retry_base_sec * (2 ** (attempts - 1)), MAX_RETRY_DELAY_SEC)
            self._update(
                file_id,
                attempts=attempts,
                next_attempt_at=_now_ms() + int(delay * 1000),
                error=str(error),
            )
            print(f"imgsyncd: Google Photos upload failed, will retry: {error}", flush=True)
        else:
            # The blob stays: a failed file is the operator's to look at.
            self._update(file_id, state="failed", attempts=attempts, error=str(error))
            print(f"imgsyncd: Google Photos upload failed for good: {error}", flush=True)

    def _update(self, file_id: str, **fields) -> None:
        assignments = ", ".join(f"{column} = ?" for column in fields)
        with self.server.db() as db:
            db.execute(
                f"UPDATE files SET {assignments} WHERE id = ?",
                (*fields.values(), file_id),
            )

    def _drop_blob(self, file_id: str) -> None:
        blob = os.path.join(self.server.blob_dir, file_id)
        try:
            os.unlink(blob)
        except FileNotFoundError:
            pass


class _Server(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, handler, *, data_dir, token, require_cloudflare,
                 max_upload_bytes, verbose, google_client, keep_after_upload,
                 start_worker, poll_interval, retry_base_sec, max_attempts):
        super().__init__(addr, handler)
        self.data_dir = data_dir
        self.token = token
        self.require_cloudflare = require_cloudflare
        self.max_upload_bytes = max_upload_bytes
        self.verbose = verbose
        self.keep_after_upload = keep_after_upload
        self.blob_dir = os.path.join(data_dir, "blobs")
        self.tmp_dir = os.path.join(data_dir, "tmp")
        self.db_path = os.path.join(data_dir, "index.db")
        os.makedirs(self.blob_dir, exist_ok=True)
        os.makedirs(self.tmp_dir, exist_ok=True)
        with self.db() as db:
            db.executescript(SCHEMA)
            _migrate(db)
        self.google_worker: GooglePhotosWorker | None = None
        if google_client is not None:
            self.google_worker = GooglePhotosWorker(
                self,
                google_client,
                poll_interval=poll_interval,
                retry_base_sec=retry_base_sec,
                max_attempts=max_attempts,
            )
            if start_worker:
                self.google_worker.start()

    def wake_worker(self) -> None:
        if self.google_worker is not None:
            self.google_worker.wake()

    def server_close(self) -> None:
        # A failed bind closes the half-built server before google_worker exists.
        worker = getattr(self, "google_worker", None)
        if worker is not None:
            worker.stop()
        super().server_close()

    @contextmanager
    def db(self):
        """Yields a connection inside a transaction and always closes it."""
        conn = sqlite3.connect(self.db_path, timeout=30)
        conn.row_factory = sqlite3.Row
        try:
            with conn:
                yield conn
        finally:
            conn.close()


class _Handler(BaseHTTPRequestHandler):
    server_version = "imgsyncd/2.0"
    protocol_version = "HTTP/1.1"

    @property
    def srv(self) -> "_Server":
        return cast("_Server", self.server)

    def handle_one_request(self) -> None:
        try:
            super().handle_one_request()
        except (BrokenPipeError, ConnectionResetError):
            # The client went away mid-response (common for aborted uploads).
            self.close_connection = True

    def log_message(self, format, *args):  # noqa: A002 - stdlib signature
        if self.srv.verbose:
            super().log_message(format, *args)

    # -- plumbing --------------------------------------------------------
    @property
    def _query(self) -> dict:
        if not hasattr(self, "_query_cache"):
            self._query_cache = parse_qs(urlsplit(self.path).query)
        return self._query_cache

    def _path(self) -> str:
        return urlsplit(self.path).path.rstrip("/") or "/"

    def _authorized(self) -> bool:
        srv = self.srv
        if srv.token:
            supplied = self.headers.get("Authorization", "").encode()
            expected = f"Bearer {srv.token}".encode()
            if not hmac.compare_digest(supplied, expected):
                return False
        if srv.require_cloudflare and not self.headers.get(CLOUDFLARE_JWT_HEADER):
            return False
        return True

    def _send_bytes(self, status: int, body: bytes, content_type: str,
                    extra_headers: dict | None = None) -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        for key, value in (extra_headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        self.wfile.write(body)

    def _send_json(self, status: int, payload, body_consumed: bool = False) -> None:
        if not body_consumed:
            self.close_connection = True
        self._send_bytes(status, json.dumps(payload).encode(), "application/json")

    def _send_error(self, status: int, message: str, body_consumed: bool = False) -> None:
        self._send_json(status, {"error": message}, body_consumed=body_consumed)

    def _unauthorized(self) -> None:
        self._send_error(401, "unauthorized")

    def _header_int(self, name: str, default: int | None = None) -> int | None:
        raw = self.headers.get(name)
        if raw is None or raw == "":
            return default
        try:
            return int(raw)
        except ValueError:
            return None

    # -- routes ----------------------------------------------------------
    def do_GET(self) -> None:  # noqa: N802 - stdlib signature
        if not self._authorized():
            self._unauthorized()
            return
        path = self._path()
        if path == "/api/health":
            self._send_json(200, {"ok": True})
            return
        if path == "/api/stats":
            self._stats()
            return
        if path == "/api/files":
            self._list_files()
            return
        self._send_error(404, "not found")

    def do_POST(self) -> None:  # noqa: N802 - stdlib signature
        if not self._authorized():
            self._unauthorized()
            return
        if self._path() == "/api/files":
            self._upload()
            return
        if self._path() == "/api/confirmed":
            self._confirmed()
            return
        self._send_error(404, "not found")

    # -- handlers --------------------------------------------------------
    def _upload(self) -> None:
        srv = self.srv
        filename_raw = self.headers.get("X-Filename", "")
        if not filename_raw.strip():
            self._send_error(400, "X-Filename header is required")
            return
        length = self._header_int("Content-Length")
        if length is None or length < 0:
            self._send_error(411, "Content-Length header is required")
            return
        if length > srv.max_upload_bytes:
            self._send_error(413, "file exceeds the configured size limit")
            return
        mtime = self._header_int("X-Mtime-Sec", int(time.time()))
        if mtime is None:
            self._send_error(400, "X-Mtime-Sec must be an integer")
            return
        date_taken = self._header_int("X-Date-Taken-Ms", None)
        if date_taken is None and self.headers.get("X-Date-Taken-Ms"):
            self._send_error(400, "X-Date-Taken-Ms must be an integer")
            return
        filename = sanitize_filename(unquote(filename_raw))
        mime = (self.headers.get("X-Mime-Type") or "application/octet-stream").strip()
        device = (self.headers.get("X-Device") or "unknown").strip() or "unknown"

        file_id = uuid.uuid4().hex
        tmp_path = os.path.join(srv.tmp_dir, f"{file_id}.part")
        digest = hashlib.sha256()
        written = 0
        try:
            with open(tmp_path, "wb") as out:
                while written < length:
                    chunk = self.rfile.read(min(CHUNK, length - written))
                    if not chunk:
                        break
                    out.write(chunk)
                    digest.update(chunk)
                    written += len(chunk)
            if written != length:
                os.unlink(tmp_path)
                self._send_error(400, "request body shorter than Content-Length")
                return

            sha = digest.hexdigest()
            with srv.db() as db:
                # Pending or already in Google Photos: the bytes are there.
                row = db.execute(
                    "SELECT id FROM files WHERE sha256 = ?"
                    " AND state IN ('pending', 'uploaded')",
                    (sha,),
                ).fetchone()
                if row is not None:
                    os.unlink(tmp_path)
                    self._send_json(
                        200, {"id": row["id"], "duplicate": True}, body_consumed=True
                    )
                    return
                os.replace(tmp_path, os.path.join(srv.blob_dir, file_id))
                db.execute(
                    "INSERT INTO files (id, filename, mime_type, size, sha256, mtime_sec,"
                    " date_taken_ms, device, state, created_at)"
                    " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?)",
                    (file_id, filename, mime, written, sha, mtime, date_taken,
                     device, _now_ms()),
                )
            srv.wake_worker()
            self._send_json(201, {"id": file_id, "duplicate": False}, body_consumed=True)
        except (BrokenPipeError, ConnectionResetError):
            if os.path.exists(tmp_path):
                os.unlink(tmp_path)
            raise

    def _confirmed(self) -> None:
        """Answers which of the given file ids Google Photos has confirmed.

        A file counts as confirmed only when the worker created a media item for
        it: pending, failed and unknown ids are left out. The app deletes
        nothing from the phone that is not in this list, so the filter is
        deliberately strict — a row without a Google media id (an index migrated
        from the download-era relay, for instance) is never confirmed.
        """
        length = self._header_int("Content-Length", 0)
        if length is None or length < 0:
            self._send_error(400, "Content-Length must be an integer")
            return
        if length > MAX_CONFIRM_BODY_BYTES:
            self._send_error(413, f"at most {MAX_CONFIRM_IDS} ids per request")
            return
        raw = self.rfile.read(length) if length else b""
        try:
            payload = json.loads(raw or b"{}")
        except ValueError:
            self._send_error(400, "body must be JSON", body_consumed=True)
            return
        ids = payload.get("ids") if isinstance(payload, dict) else None
        if not isinstance(ids, list) or not all(isinstance(i, str) for i in ids):
            self._send_error(400, "ids must be a list of strings", body_consumed=True)
            return
        if len(ids) > MAX_CONFIRM_IDS:
            self._send_error(400, f"at most {MAX_CONFIRM_IDS} ids per request", body_consumed=True)
            return
        unique = list(dict.fromkeys(ids))
        confirmed: list[str] = []
        with self.srv.db() as db:
            for start in range(0, len(unique), _SQL_IN_CHUNK):
                chunk = unique[start:start + _SQL_IN_CHUNK]
                marks = ", ".join("?" * len(chunk))
                confirmed += [
                    row["id"]
                    for row in db.execute(
                        "SELECT id FROM files WHERE state = 'uploaded'"
                        " AND google_media_id IS NOT NULL"
                        f" AND id IN ({marks})",
                        chunk,
                    )
                ]
        self._send_json(
            200, {"confirmed": confirmed, "count": len(confirmed)}, body_consumed=True
        )

    def _list_files(self) -> None:
        state = (self._query.get("state", ["pending"])[0] or "pending").lower()
        if state not in STATES and state != "all":
            self._send_error(400, "state must be pending, uploaded, failed or all")
            return
        try:
            limit = int(self._query.get("limit", [DEFAULT_LIST_LIMIT])[0])
        except ValueError:
            self._send_error(400, "limit must be an integer")
            return
        limit = max(1, min(limit, MAX_LIST_LIMIT))
        sql = (
            "SELECT id, filename, mime_type, size, sha256, mtime_sec, date_taken_ms,"
            " device, state, created_at, uploaded_at, attempts, error, google_media_id"
            " FROM files"
        )
        params: tuple = ()
        if state != "all":
            sql += " WHERE state = ?"
            params = (state,)
        sql += " ORDER BY created_at ASC, rowid ASC LIMIT ?"
        params += (limit,)
        with self.srv.db() as db:
            rows = db.execute(sql, params).fetchall()
        files = [
            {
                "id": r["id"],
                "filename": r["filename"],
                "mime_type": r["mime_type"],
                "size": r["size"],
                "sha256": r["sha256"],
                "mtime_sec": r["mtime_sec"],
                "date_taken_ms": r["date_taken_ms"],
                "device": r["device"],
                "state": r["state"],
                "created_at": r["created_at"],
                "uploaded_at": r["uploaded_at"],
                "attempts": r["attempts"],
                "error": r["error"],
                "google_media_id": r["google_media_id"],
            }
            for r in rows
        ]
        self._send_json(200, {"files": files, "count": len(files)})

    def _stats(self) -> None:
        with self.srv.db() as db:
            row = db.execute(
                "SELECT"
                " SUM(CASE WHEN state = 'pending' THEN 1 ELSE 0 END) AS pending,"
                " SUM(CASE WHEN state = 'pending' THEN size ELSE 0 END) AS pending_bytes,"
                " SUM(CASE WHEN state = 'uploaded' THEN 1 ELSE 0 END) AS uploaded,"
                " SUM(CASE WHEN state = 'failed' THEN 1 ELSE 0 END) AS failed"
                " FROM files"
            ).fetchone()
        worker = self.srv.google_worker
        if worker is None:
            google_photos = "missing"
        elif worker.auth_failed:
            google_photos = "auth_failed"
        else:
            google_photos = "configured"
        self._send_json(
            200,
            {
                "pending": row["pending"] or 0,
                "pending_bytes": row["pending_bytes"] or 0,
                "uploaded": row["uploaded"] or 0,
                "failed": row["failed"] or 0,
                "google_photos": google_photos,
            },
        )


def create_server(
    host: str,
    port: int,
    *,
    data_dir: str,
    token: str = "",
    require_cloudflare: bool = False,
    max_upload_bytes: int = DEFAULT_MAX_UPLOAD_BYTES,
    verbose: bool = False,
    google_client: gphotos.GooglePhotosClient | None = None,
    keep_after_upload: bool = False,
    start_worker: bool = True,
    poll_interval: float = DEFAULT_POLL_INTERVAL_SEC,
    retry_base_sec: float = DEFAULT_RETRY_BASE_SEC,
    max_attempts: int = DEFAULT_MAX_ATTEMPTS,
) -> ThreadingHTTPServer:
    """Builds (but does not start) a relay server bound to host:port.

    With an empty token the relay checks nobody itself and serves whatever
    reaches it, which is the setup behind Cloudflare Access: the app sends a
    service token, Access validates it at the edge, and only authenticated
    requests are forwarded here. require_cloudflare additionally rejects
    requests without the header Access adds to everything it forwards; it
    catches traffic that bypassed Access, so keep the origin unreachable
    from the internet as well.

    Without a google_client nothing is sent to Google Photos; uploads are
    stored and stay pending.
    """
    os.makedirs(data_dir, exist_ok=True)
    return _Server(
        (host, port),
        _Handler,
        data_dir=data_dir,
        token=token,
        require_cloudflare=require_cloudflare,
        max_upload_bytes=max_upload_bytes,
        verbose=verbose,
        google_client=google_client,
        keep_after_upload=keep_after_upload,
        start_worker=start_worker,
        poll_interval=poll_interval,
        retry_base_sec=retry_base_sec,
        max_attempts=max_attempts,
    )


def _env_flag(name: str) -> bool:
    return os.environ.get(name, "").strip().lower() in ("1", "true", "yes", "on")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="ImgSync relay server")
    parser.add_argument("--host", default=os.environ.get("IMGSYNC_HOST", "127.0.0.1"))
    parser.add_argument("--port", type=int, default=int(os.environ.get("IMGSYNC_PORT", "8730")))
    parser.add_argument("--data-dir", default=os.environ.get("IMGSYNC_DATA", "./imgsync-data"))
    parser.add_argument("--token", default=os.environ.get("IMGSYNC_TOKEN", ""),
                        help="bearer token clients must send; leave empty when "
                             "Cloudflare Access is the gate")
    parser.add_argument("--require-cloudflare", action="store_true",
                        default=_env_flag("IMGSYNC_REQUIRE_CLOUDFLARE"),
                        help=f"reject requests without the {CLOUDFLARE_JWT_HEADER} "
                             "header that Cloudflare Access adds")
    parser.add_argument("--google-client-id",
                        default=os.environ.get("IMGSYNC_GOOGLE_CLIENT_ID", ""))
    parser.add_argument("--google-client-secret",
                        default=os.environ.get("IMGSYNC_GOOGLE_CLIENT_SECRET", ""))
    parser.add_argument("--google-refresh-token",
                        default=os.environ.get("IMGSYNC_GOOGLE_REFRESH_TOKEN", ""))
    parser.add_argument("--google-album-id",
                        default=os.environ.get("IMGSYNC_GOOGLE_ALBUM_ID", ""),
                        help="album every upload is added to; it must be an album "
                             "this OAuth client created")
    parser.add_argument("--keep-after-upload", action="store_true",
                        help="keep blobs on the server after Google Photos has them")
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args(argv)
    if not args.token and not args.require_cloudflare:
        print("warning: no token set and Cloudflare not required: every request "
              "that reaches this port is served. Put Cloudflare Access in front "
              "and keep the origin unreachable from the internet.", flush=True)

    google_client = None
    if args.google_client_id and args.google_client_secret and args.google_refresh_token:
        google_client = gphotos.GooglePhotosClient(
            args.google_client_id,
            args.google_client_secret,
            args.google_refresh_token,
            album_id=args.google_album_id,
        )
    else:
        print("warning: Google Photos credentials are incomplete "
              "(IMGSYNC_GOOGLE_CLIENT_ID, IMGSYNC_GOOGLE_CLIENT_SECRET and "
              "IMGSYNC_GOOGLE_REFRESH_TOKEN are all needed): uploads are stored "
              "but nothing is sent to Google Photos.", flush=True)

    server = create_server(
        args.host,
        args.port,
        data_dir=args.data_dir,
        token=args.token,
        require_cloudflare=args.require_cloudflare,
        keep_after_upload=args.keep_after_upload,
        google_client=google_client,
        verbose=args.verbose,
    )
    print(f"imgsyncd listening on {args.host}:{args.port} data={args.data_dir}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
