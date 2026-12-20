#!/usr/bin/env python3
"""imgsyncd - minimal media relay for the ImgSync Android app.

The Android app in the googleless user uploads photos/videos here; the app in
the Google user downloads them again so Google Photos can back them up.

Standard library only. See README.md for the API and deployment notes.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import sqlite3
import time
import uuid
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import cast
from urllib.parse import parse_qs, unquote, urlsplit

DEFAULT_MAX_UPLOAD_BYTES = 20 * 1024 * 1024 * 1024  # 20 GiB
CHUNK = 1024 * 1024
MAX_LIST_LIMIT = 5000
DEFAULT_LIST_LIMIT = 500
MAX_FILENAME_BYTES = 200

# Cloudflare Access adds this header to every request it forwards to the
# origin, whatever the client authenticated with (service token, SSO, cookie).
CLOUDFLARE_JWT_HEADER = "Cf-Access-Jwt-Assertion"

SCHEMA = """
CREATE TABLE IF NOT EXISTS files (
    id            TEXT PRIMARY KEY,
    filename      TEXT NOT NULL,
    mime_type     TEXT NOT NULL,
    size          INTEGER NOT NULL,
    sha256        TEXT NOT NULL,
    mtime_sec     INTEGER NOT NULL,
    date_taken_ms INTEGER,
    device        TEXT NOT NULL,
    state         TEXT NOT NULL DEFAULT 'pending',
    created_at    INTEGER NOT NULL,
    delivered_at  INTEGER
);
CREATE INDEX IF NOT EXISTS idx_files_state ON files(state, created_at);
CREATE INDEX IF NOT EXISTS idx_files_sha ON files(sha256, state);
"""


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


class _Server(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, handler, *, data_dir, token, require_cloudflare,
                 delete_on_ack, max_upload_bytes, verbose):
        super().__init__(addr, handler)
        self.data_dir = data_dir
        self.token = token
        self.require_cloudflare = require_cloudflare
        self.delete_on_ack = delete_on_ack
        self.max_upload_bytes = max_upload_bytes
        self.verbose = verbose
        self.blob_dir = os.path.join(data_dir, "blobs")
        self.tmp_dir = os.path.join(data_dir, "tmp")
        self.db_path = os.path.join(data_dir, "index.db")
        os.makedirs(self.blob_dir, exist_ok=True)
        os.makedirs(self.tmp_dir, exist_ok=True)
        with self.db() as db:
            db.executescript(SCHEMA)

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
    server_version = "imgsyncd/1.0"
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
        if path.startswith("/api/files/") and path.endswith("/content"):
            self._download(path[len("/api/files/"):-len("/content")])
            return
        self._send_error(404, "not found")

    def do_POST(self) -> None:  # noqa: N802 - stdlib signature
        if not self._authorized():
            self._unauthorized()
            return
        path = self._path()
        if path == "/api/files":
            self._upload()
            return
        if path.startswith("/api/files/") and path.endswith("/ack"):
            self._ack(path[len("/api/files/"):-len("/ack")])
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
                row = db.execute(
                    "SELECT id FROM files WHERE sha256 = ? AND state = 'pending'",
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
                     device, int(time.time() * 1000)),
                )
            self._send_json(201, {"id": file_id, "duplicate": False}, body_consumed=True)
        except (BrokenPipeError, ConnectionResetError):
            if os.path.exists(tmp_path):
                os.unlink(tmp_path)
            raise

    def _list_files(self) -> None:
        state = (self._query.get("state", ["pending"])[0] or "pending").lower()
        if state not in ("pending", "delivered", "all"):
            self._send_error(400, "state must be pending, delivered or all")
            return
        try:
            limit = int(self._query.get("limit", [DEFAULT_LIST_LIMIT])[0])
        except ValueError:
            self._send_error(400, "limit must be an integer")
            return
        limit = max(1, min(limit, MAX_LIST_LIMIT))
        sql = (
            "SELECT id, filename, mime_type, size, sha256, mtime_sec, date_taken_ms,"
            " device, state, created_at FROM files"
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
                " SUM(CASE WHEN state = 'delivered' THEN 1 ELSE 0 END) AS delivered"
                " FROM files"
            ).fetchone()
        self._send_json(
            200,
            {
                "pending": row["pending"] or 0,
                "pending_bytes": row["pending_bytes"] or 0,
                "delivered": row["delivered"] or 0,
            },
        )

    def _ack(self, file_id: str) -> None:
        if not file_id or "/" in file_id:
            self._send_error(404, "not found")
            return
        delete = self.srv.delete_on_ack
        length = self._header_int("Content-Length", 0) or 0
        if length > 0:
            if length > 4096:
                self._send_error(413, "ack body is too large")
                return
            raw = self.rfile.read(length)
            try:
                payload = json.loads(raw)
            except ValueError:
                self._send_error(400, "ack body must be JSON", body_consumed=True)
                return
            if not isinstance(payload, dict):
                self._send_error(400, "ack body must be a JSON object", body_consumed=True)
                return
            if "delete" in payload:
                if not isinstance(payload["delete"], bool):
                    self._send_error(400, "delete must be a boolean", body_consumed=True)
                    return
                delete = payload["delete"]

        with self.srv.db() as db:
            row = db.execute("SELECT state FROM files WHERE id = ?", (file_id,)).fetchone()
            if row is None:
                self._send_error(404, "not found", body_consumed=True)
                return
            if row["state"] != "delivered":
                db.execute(
                    "UPDATE files SET state = 'delivered', delivered_at = ? WHERE id = ?",
                    (int(time.time() * 1000), file_id),
                )
        deleted = False
        blob = os.path.join(self.srv.blob_dir, file_id)
        if delete and os.path.exists(blob):
            os.unlink(blob)
            deleted = True
        self._send_json(
            200,
            {"id": file_id, "state": "delivered", "deleted": deleted},
            body_consumed=True,
        )

    def _download(self, file_id: str) -> None:
        if not file_id or "/" in file_id:
            self._send_error(404, "not found")
            return
        with self.srv.db() as db:
            row = db.execute(
                "SELECT filename, mime_type, size, sha256 FROM files WHERE id = ?",
                (file_id,),
            ).fetchone()
        if row is None:
            self._send_error(404, "not found")
            return
        blob = os.path.join(self.srv.blob_dir, file_id)
        if not os.path.exists(blob):
            self._send_error(410, "file content is no longer stored on the server")
            return
        size = os.path.getsize(blob)
        self.send_response(200)
        self.send_header("Content-Type", row["mime_type"])
        self.send_header("Content-Length", str(size))
        self.send_header("X-Sha256", row["sha256"])
        self.send_header("Content-Disposition", f'attachment; filename="{row["filename"]}"')
        self.end_headers()
        with open(blob, "rb") as src:
            while True:
                chunk = src.read(CHUNK)
                if not chunk:
                    break
                self.wfile.write(chunk)


def create_server(
    host: str,
    port: int,
    *,
    data_dir: str,
    token: str = "",
    require_cloudflare: bool = False,
    delete_on_ack: bool = True,
    max_upload_bytes: int = DEFAULT_MAX_UPLOAD_BYTES,
    verbose: bool = False,
) -> ThreadingHTTPServer:
    """Builds (but does not start) a relay server bound to host:port.

    With an empty token the relay checks nobody itself and serves whatever
    reaches it, which is the setup behind Cloudflare Access: the app sends a
    service token, Access validates it at the edge, and only authenticated
    requests are forwarded here. require_cloudflare additionally rejects
    requests without the header Access adds to everything it forwards; it
    catches traffic that bypassed Access, so keep the origin unreachable
    from the internet as well.
    """
    os.makedirs(data_dir, exist_ok=True)
    return _Server(
        (host, port),
        _Handler,
        data_dir=data_dir,
        token=token,
        require_cloudflare=require_cloudflare,
        delete_on_ack=delete_on_ack,
        max_upload_bytes=max_upload_bytes,
        verbose=verbose,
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
    parser.add_argument("--keep-on-ack", action="store_true",
                        help="keep blobs on the server after a client acks delivery")
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args(argv)
    if not args.token and not args.require_cloudflare:
        print("warning: no token set and Cloudflare not required: every request "
              "that reaches this port is served. Put Cloudflare Access in front "
              "and keep the origin unreachable from the internet.", flush=True)
    server = create_server(
        args.host,
        args.port,
        data_dir=args.data_dir,
        token=args.token,
        require_cloudflare=args.require_cloudflare,
        delete_on_ack=not args.keep_on_ack,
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
