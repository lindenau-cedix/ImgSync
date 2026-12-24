"""Tests for the imgsyncd relay server.

Run from the repo root:
    python3 -m unittest discover -s server/tests -t server -v
"""

import hashlib
import http.client
import json
import errno
import os
import socket
import sqlite3
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import gphotos  # noqa: E402
import imgsyncd  # noqa: E402
from tests.fake_google import (  # noqa: E402
    BATCH_CREATE_PATH,
    TOKEN_PATH,
    UPLOAD_PATH,
    FakeGoogle,
)

TOKEN = "s3cr3t-token"
_UNSET = object()


class ServerTestCase(unittest.TestCase):
    """Starts a real imgsyncd on an ephemeral port against a temp data dir.

    Google Photos is the fake endpoint, reached through the real client. The
    worker thread is not started: tests call ``worker.run_once()`` so that
    every step is deterministic.
    """

    token = TOKEN
    require_cloudflare = False
    max_upload_bytes = imgsyncd.DEFAULT_MAX_UPLOAD_BYTES
    keep_after_upload = False
    max_attempts = imgsyncd.DEFAULT_MAX_ATTEMPTS
    with_google = True

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.data_dir = self._tmp.name
        self.google = FakeGoogle()
        self._start_server()

    def _start_server(self, **overrides):
        options = dict(
            data_dir=self.data_dir,
            token=self.token,
            require_cloudflare=self.require_cloudflare,
            max_upload_bytes=self.max_upload_bytes,
            keep_after_upload=self.keep_after_upload,
            max_attempts=self.max_attempts,
            start_worker=False,
            google_client=self._google_client() if self.with_google else None,
        )
        options.update(overrides)
        self.server = imgsyncd.create_server("127.0.0.1", 0, **options)
        self.port = self.server.server_address[1]
        self.base = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(
            target=self.server.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True
        )
        self.thread.start()

    def _google_client(self):
        return gphotos.GooglePhotosClient(
            "client-id",
            "client-secret",
            "refresh-token",
            upload_url=self.google.upload_url,
            batch_create_url=self.google.batch_create_url,
            token_url=self.google.token_url,
        )

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=5)
        self.google.stop()
        self._tmp.cleanup()

    # -- helpers ---------------------------------------------------------
    @property
    def worker(self):
        return self.server.google_worker

    def request(self, method, path, body=None, headers=None, token=_UNSET):
        """Returns (status, headers, body_bytes). Never raises on HTTP errors."""
        url = self.base + path
        req = urllib.request.Request(url, data=body, method=method)
        if token is _UNSET:
            token = self.token
        if token:
            req.add_header("Authorization", f"Bearer {token}")
        for k, v in (headers or {}).items():
            req.add_header(k, v)
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                return resp.status, dict(resp.headers), resp.read()
        except urllib.error.HTTPError as e:
            try:
                return e.code, dict(e.headers), e.read()
            finally:
                e.close()

    def json_request(self, method, path, body=None, headers=None, token=_UNSET):
        status, hdrs, raw = self.request(method, path, body=body, headers=headers, token=token)
        return status, (json.loads(raw) if raw else None)

    def upload(self, filename, content, mime="image/jpeg", mtime=1700000000,
               date_taken=None, device="phone-nosync"):
        headers = {
            "Content-Type": "application/octet-stream",
            "X-Filename": filename,
            "X-Mime-Type": mime,
            "X-Mtime-Sec": str(mtime),
            "X-Device": device,
        }
        if date_taken is not None:
            headers["X-Date-Taken-Ms"] = str(date_taken)
        return self.json_request("POST", "/api/files", body=content, headers=headers)

    def blob_path(self, file_id):
        return os.path.join(self.data_dir, "blobs", file_id)

    def row(self, file_id):
        with self.server.db() as db:
            return db.execute("SELECT * FROM files WHERE id = ?", (file_id,)).fetchone()

    def make_due(self):
        """Lets a file whose backoff has not elapsed be picked up again."""
        with self.server.db() as db:
            db.execute("UPDATE files SET next_attempt_at = 0")

    def ids_oldest_first(self):
        with self.server.db() as db:
            return [r["id"] for r in db.execute(
                "SELECT id FROM files ORDER BY created_at ASC, rowid ASC"
            )]


class TestAuthAndHealth(ServerTestCase):
    def test_health_requires_a_token(self):
        status, _ = self.json_request("GET", "/api/health", token=None)
        self.assertEqual(status, 401)

    def test_wrong_token_is_rejected(self):
        status, _ = self.json_request("GET", "/api/health", token="nope")
        self.assertEqual(status, 401)

    def test_health_with_valid_token_reports_ok(self):
        status, payload = self.json_request("GET", "/api/health")
        self.assertEqual(status, 200)
        self.assertEqual(payload, {"ok": True})


class TestBehindCloudflareAccess(ServerTestCase):
    """The relay as it runs behind Cloudflare Access: no token of its own."""

    token = ""

    def test_requests_without_a_token_are_served(self):
        status, payload = self.json_request("GET", "/api/health")
        self.assertEqual(status, 200)
        self.assertEqual(payload, {"ok": True})

    def test_service_token_headers_do_not_get_in_the_way(self):
        status, payload = self.json_request(
            "GET", "/api/stats",
            headers={"CF-Access-Client-Id": "abc123.access",
                     "CF-Access-Client-Secret": "shh"},
        )
        self.assertEqual(status, 200)
        self.assertEqual(payload["pending"], 0)

    def test_media_is_accepted_without_a_token(self):
        status, up = self.upload("p.jpg", b"photo-bytes")
        self.assertEqual(status, 201)
        self.assertTrue(os.path.exists(self.blob_path(up["id"])))


class TestRequireCloudflare(ServerTestCase):
    """--require-cloudflare: only requests Access forwarded are served."""

    token = ""
    require_cloudflare = True

    def test_request_without_the_access_header_is_rejected(self):
        status, _ = self.json_request("GET", "/api/health")
        self.assertEqual(status, 401)

    def test_request_with_the_access_header_is_served(self):
        status, payload = self.json_request(
            "GET", "/api/health",
            headers={imgsyncd.CLOUDFLARE_JWT_HEADER: "header.payload.signature"},
        )
        self.assertEqual(status, 200)
        self.assertEqual(payload, {"ok": True})


class TestTokenAndCloudflare(ServerTestCase):
    """Both checks apply when a token and --require-cloudflare are combined."""

    require_cloudflare = True

    def test_token_alone_is_not_enough(self):
        status, _ = self.json_request("GET", "/api/health")
        self.assertEqual(status, 401)

    def test_header_alone_is_not_enough(self):
        status, _ = self.json_request("GET", "/api/health", token=None,
                                      headers={imgsyncd.CLOUDFLARE_JWT_HEADER: "x"})
        self.assertEqual(status, 401)

    def test_token_and_header_are_served(self):
        status, payload = self.json_request(
            "GET", "/api/health",
            headers={imgsyncd.CLOUDFLARE_JWT_HEADER: "header.payload.signature"},
        )
        self.assertEqual(status, 200)
        self.assertEqual(payload, {"ok": True})


class TestUpload(ServerTestCase):
    def test_uploaded_file_waits_in_the_pending_list_with_metadata(self):
        content = b"\xff\xd8\xff\xe0 fake jpeg" * 10
        status, payload = self.upload(
            "IMG_0001.jpg",
            content,
            mime="image/jpeg",
            mtime=1700000123,
            date_taken=1699999999000,
            device="nosync-user",
        )
        self.assertEqual(status, 201)
        file_id = payload["id"]
        self.assertTrue(file_id)
        self.assertFalse(payload["duplicate"])

        status, listing = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual(status, 200)
        self.assertEqual(listing["count"], 1)
        entry = listing["files"][0]
        self.assertEqual(entry["id"], file_id)
        self.assertEqual(entry["filename"], "IMG_0001.jpg")
        self.assertEqual(entry["mime_type"], "image/jpeg")
        self.assertEqual(entry["size"], len(content))
        self.assertEqual(entry["sha256"], hashlib.sha256(content).hexdigest())
        self.assertEqual(entry["mtime_sec"], 1700000123)
        self.assertEqual(entry["date_taken_ms"], 1699999999000)
        self.assertEqual(entry["device"], "nosync-user")
        self.assertEqual(entry["state"], "pending")
        self.assertEqual(entry["attempts"], 0)
        self.assertIsNone(entry["error"])
        self.assertIsNone(entry["google_media_id"])

    def test_pending_list_is_oldest_first(self):
        _, first = self.upload("a.jpg", b"aaaa")
        _, second = self.upload("b.jpg", b"bbbb")
        _, listing = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual([f["id"] for f in listing["files"]], [first["id"], second["id"]])

    def test_duplicate_upload_reuses_the_pending_file(self):
        content = b"same-bytes"
        _, first = self.upload("one.jpg", content)
        status, second = self.upload("two.jpg", content)
        self.assertEqual(status, 200)
        self.assertTrue(second["duplicate"])
        self.assertEqual(second["id"], first["id"])
        _, listing = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual(listing["count"], 1)

    def test_bytes_already_in_google_photos_are_reported_as_a_duplicate(self):
        content = b"round-trip"
        _, first = self.upload("one.jpg", content)
        self.assertTrue(self.worker.run_once())

        status, second = self.upload("one.jpg", content)

        self.assertEqual(status, 200)
        self.assertTrue(second["duplicate"])
        self.assertEqual(second["id"], first["id"])
        self.assertEqual(1, len(self.google.upload_requests))

    def test_a_file_google_rejected_can_be_uploaded_again(self):
        content = b"retry-me"
        self.google.queue_error(UPLOAD_PATH, 400, "Failed to upload: unsupported file type")
        _, first = self.upload("one.jpg", content)
        self.assertTrue(self.worker.run_once())
        self.assertEqual("failed", self.row(first["id"])["state"])

        status, second = self.upload("one.jpg", content)

        self.assertEqual(status, 201)
        self.assertFalse(second["duplicate"])
        self.assertNotEqual(second["id"], first["id"])


class TestGooglePhotosUpload(ServerTestCase):
    def test_a_pending_file_reaches_google_photos_and_its_blob_is_dropped(self):
        content = bytes(range(256)) * 64
        _, up = self.upload("IMG_0001.jpg", content, mime="image/jpeg")
        file_id = up["id"]
        self.assertTrue(os.path.exists(self.blob_path(file_id)))

        self.assertTrue(self.worker.run_once())

        # The bytes Google received are the uploaded ones.
        self.assertEqual(1, len(self.google.upload_requests))
        sent = self.google.upload_requests[0]
        self.assertEqual(content, sent["body"])
        self.assertEqual("image/jpeg", sent["headers"]["x-goog-upload-content-type"])
        created = self.google.create_requests[0]["json"]
        self.assertEqual(
            "IMG_0001.jpg",
            created["newMediaItems"][0]["simpleMediaItem"]["fileName"],
        )

        row = self.row(file_id)
        self.assertEqual("uploaded", row["state"])
        self.assertEqual("media-1", row["google_media_id"])
        self.assertIsNone(row["error"])
        self.assertIsNotNone(row["uploaded_at"])
        self.assertFalse(os.path.exists(self.blob_path(file_id)))

        _, stats = self.json_request("GET", "/api/stats")
        self.assertEqual(0, stats["pending"])
        self.assertEqual(0, stats["pending_bytes"])
        self.assertEqual(1, stats["uploaded"])
        self.assertEqual(0, stats["failed"])

    def test_files_are_pushed_oldest_first(self):
        _, first = self.upload("a.jpg", b"aaaa")
        _, second = self.upload("b.jpg", b"bbbb")

        self.assertTrue(self.worker.run_once())
        self.assertTrue(self.worker.run_once())

        self.assertEqual(b"aaaa", self.google.upload_requests[0]["body"])
        self.assertEqual(b"bbbb", self.google.upload_requests[1]["body"])
        self.assertEqual("uploaded", self.row(first["id"])["state"])
        self.assertEqual("uploaded", self.row(second["id"])["state"])

    def test_nothing_is_pushed_when_no_file_is_due(self):
        self.assertFalse(self.worker.run_once())
        self.assertEqual(0, len(self.google.upload_requests))

    def test_a_quota_error_keeps_the_file_pending_with_a_backoff(self):
        _, up = self.upload("p.jpg", b"photo-bytes")
        self.google.queue_error(UPLOAD_PATH, 429, "Quota exceeded")

        self.assertTrue(self.worker.run_once())

        row = self.row(up["id"])
        self.assertEqual("pending", row["state"])
        self.assertEqual(1, row["attempts"])
        self.assertIn("Quota exceeded", row["error"])
        self.assertGreater(row["next_attempt_at"], int(time.time() * 1000))
        self.assertTrue(os.path.exists(self.blob_path(up["id"])))

        # The backoff is respected: the file is not sent again yet.
        self.assertFalse(self.worker.run_once())
        self.assertEqual(1, len(self.google.upload_requests))

        # Once the backoff has elapsed the same file goes through.
        self.make_due()
        self.assertTrue(self.worker.run_once())
        self.assertEqual("uploaded", self.row(up["id"])["state"])

    def test_an_item_google_rejects_is_marked_failed(self):
        self.google.queue(BATCH_CREATE_PATH, 200, {
            "newMediaItemResults": [
                {"uploadToken": "t", "status": {"code": 3, "message": "Invalid media item"}}
            ]
        })
        _, up = self.upload("p.jpg", b"photo-bytes")

        self.assertTrue(self.worker.run_once())

        row = self.row(up["id"])
        self.assertEqual("failed", row["state"])
        self.assertIn("Invalid media item", row["error"])
        self.assertEqual(1, row["attempts"])
        # Nothing more is sent for a failed file.
        self.assertFalse(self.worker.run_once())

    def test_a_revoked_refresh_token_leaves_files_pending(self):
        _, up = self.upload("p.jpg", b"photo-bytes")
        self.google.queue(TOKEN_PATH, 400, {"error": "invalid_grant",
                                            "error_description": "Token has been expired or revoked."})
        now = time.time()
        self.worker.clock = lambda: now

        self.assertTrue(self.worker.run_once())

        row = self.row(up["id"])
        self.assertEqual("pending", row["state"])
        self.assertEqual(0, row["attempts"])
        self.assertIn("Token has been expired or revoked", row["error"])
        self.assertTrue(self.worker.auth_failed)
        self.assertEqual("auth_failed", self.json_request("GET", "/api/stats")[1]["google_photos"])

        # A new refresh token on the same client is picked up without a restart.
        now += self.worker.auth_retry_sec
        self.make_due()
        self.assertTrue(self.worker.run_once())
        self.assertEqual("uploaded", self.row(up["id"])["state"])
        self.assertFalse(self.worker.auth_failed)
        self.assertEqual("configured", self.json_request("GET", "/api/stats")[1]["google_photos"])

    def test_a_revoked_refresh_token_stops_the_worker_from_trying_more_files(self):
        self.upload("a.jpg", b"aaaa")
        self.upload("b.jpg", b"bbbb")
        self.google.queue(TOKEN_PATH, 400, {"error": "invalid_grant"})
        now = time.time()
        self.worker.clock = lambda: now

        self.assertTrue(self.worker.run_once())

        # The second file is not even looked at until the wait has passed, so a
        # dead token costs one request per wait, not one per queued file.
        self.assertFalse(self.worker.run_once())
        self.assertEqual(1, len(self.google.token_requests))
        self.assertEqual("pending", self.row(self.ids_oldest_first()[0])["state"])

        # After the wait the queue is tried again, starting with the oldest file.
        now += self.worker.auth_retry_sec
        self.make_due()
        self.assertTrue(self.worker.run_once())
        self.assertEqual("uploaded", self.row(self.ids_oldest_first()[0])["state"])

    def test_a_missing_blob_is_failed_without_calling_google(self):
        _, up = self.upload("p.jpg", b"photo-bytes")
        os.unlink(self.blob_path(up["id"]))

        self.assertTrue(self.worker.run_once())

        row = self.row(up["id"])
        self.assertEqual("failed", row["state"])
        self.assertIn("no longer on the server", row["error"])
        self.assertEqual(0, len(self.google.upload_requests))

    def test_the_worker_thread_pushes_uploads_in_the_background(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=5)
        self._start_server(start_worker=True, poll_interval=0.05)
        _, up = self.upload("p.jpg", b"photo-bytes")

        deadline = time.time() + 10
        while time.time() < deadline:
            if self.row(up["id"])["state"] == "uploaded":
                break
            time.sleep(0.05)

        self.assertEqual("uploaded", self.row(up["id"])["state"])
        self.assertEqual(b"photo-bytes", self.google.upload_requests[0]["body"])


class TestAttemptLimit(ServerTestCase):
    max_attempts = 3

    def test_a_file_is_failed_after_the_attempt_limit(self):
        _, up = self.upload("p.jpg", b"photo-bytes")
        for _ in range(4):
            self.google.queue_error(UPLOAD_PATH, 503, "Backend Error")

        for _ in range(3):
            self.assertTrue(self.worker.run_once())
            self.make_due()

        row = self.row(up["id"])
        self.assertEqual("failed", row["state"])
        self.assertEqual(3, row["attempts"])
        self.assertIn("Backend Error", row["error"])
        self.assertEqual(3, len(self.google.upload_requests))
        # A failed file is not tried again, however often the worker runs.
        self.assertFalse(self.worker.run_once())


class TestKeepAfterUpload(ServerTestCase):
    keep_after_upload = True

    def test_the_blob_stays_on_the_server(self):
        _, up = self.upload("p.jpg", b"stay")

        self.assertTrue(self.worker.run_once())

        self.assertEqual("uploaded", self.row(up["id"])["state"])
        self.assertTrue(os.path.exists(self.blob_path(up["id"])))


class TestWithoutGoogleCredentials(ServerTestCase):
    with_google = False

    def test_files_are_stored_and_stay_pending(self):
        status, up = self.upload("p.jpg", b"photo-bytes")
        self.assertEqual(status, 201)

        _, stats = self.json_request("GET", "/api/stats")

        self.assertEqual(1, stats["pending"])
        self.assertEqual("missing", stats["google_photos"])
        self.assertIsNone(self.server.google_worker)
        self.assertTrue(os.path.exists(self.blob_path(up["id"])))


class TestApi(ServerTestCase):
    def test_listing_filters_by_state(self):
        _, first = self.upload("first.jpg", b"first")
        _, second = self.upload("second.jpg", b"second")
        _, third = self.upload("third.jpg", b"third")
        self.assertTrue(self.worker.run_once())  # first.jpg
        self.assertTrue(self.worker.run_once())  # second.jpg
        self.google.queue_error(UPLOAD_PATH, 400, "Failed to upload: unsupported file type")
        self.assertTrue(self.worker.run_once())  # third.jpg

        def ids(state):
            _, listing = self.json_request("GET", f"/api/files?state={state}")
            return {f["id"] for f in listing["files"]}

        self.assertEqual(set(), ids("pending"))
        self.assertEqual({first["id"], second["id"]}, ids("uploaded"))
        self.assertEqual({third["id"]}, ids("failed"))
        self.assertEqual({first["id"], second["id"], third["id"]}, ids("all"))

    def test_invalid_state_filter_is_400(self):
        status, _ = self.json_request("GET", "/api/files?state=banana")
        self.assertEqual(status, 400)

    def test_limit_caps_the_listing(self):
        self.upload("a.jpg", b"a")
        self.upload("b.jpg", b"b")
        self.upload("c.jpg", b"c")
        _, listing = self.json_request("GET", "/api/files?state=pending&limit=2")
        self.assertEqual(listing["count"], 2)
        self.assertEqual(len(listing["files"]), 2)

    def test_download_and_ack_routes_are_gone(self):
        _, up = self.upload("p.jpg", b"photo-bytes")
        status, _, _ = self.request("GET", f"/api/files/{up['id']}/content")
        self.assertEqual(status, 404)
        status, _ = self.json_request("POST", f"/api/files/{up['id']}/ack", body=b"")
        self.assertEqual(status, 404)

    def test_unknown_route_is_404(self):
        status, _ = self.json_request("GET", "/api/nope")
        self.assertEqual(status, 404)


class TestConfirmed(ServerTestCase):
    """POST /api/confirmed: which relay ids Google Photos has confirmed.

    The app asks before it deletes anything from the phone, so the answer has to
    be exactly the files with a media item in Google Photos: nothing pending,
    nothing failed, nothing the relay never saw.
    """

    def confirm(self, ids, token=_UNSET):
        return self.json_request(
            "POST", "/api/confirmed", body=json.dumps({"ids": ids}).encode(), token=token
        )

    def test_only_files_google_photos_confirmed_are_reported(self):
        _, done = self.upload("done.jpg", b"done")
        _, rejected = self.upload("rejected.jpg", b"rejected")
        _, waiting = self.upload("waiting.jpg", b"waiting")
        self.assertTrue(self.worker.run_once())  # done.jpg
        self.google.queue_error(UPLOAD_PATH, 400, "Failed to upload: unsupported file type")
        self.assertTrue(self.worker.run_once())  # rejected.jpg

        status, payload = self.confirm([done["id"], rejected["id"], waiting["id"], "unknown-id"])

        self.assertEqual(status, 200)
        self.assertEqual(payload["confirmed"], [done["id"]])
        self.assertEqual(payload["count"], 1)

    def test_a_file_is_confirmed_only_once_google_has_it(self):
        _, up = self.upload("p.jpg", b"photo-bytes")

        _, before = self.confirm([up["id"]])
        self.assertEqual(before["confirmed"], [])

        self.assertTrue(self.worker.run_once())

        _, after = self.confirm([up["id"]])
        self.assertEqual(after["confirmed"], [up["id"]])

    def test_duplicate_ids_are_answered_once(self):
        _, up = self.upload("a.jpg", b"a")
        self.assertTrue(self.worker.run_once())

        _, payload = self.confirm([up["id"], up["id"]])

        self.assertEqual(payload["confirmed"], [up["id"]])

    def test_an_empty_list_is_answered(self):
        status, payload = self.confirm([])
        self.assertEqual(status, 200)
        self.assertEqual(payload, {"confirmed": [], "count": 0})

    def test_unknown_ids_are_not_confirmed(self):
        status, payload = self.confirm(["nope", "still-nope"])
        self.assertEqual(status, 200)
        self.assertEqual(payload["confirmed"], [])

    def test_a_token_is_required(self):
        status, _ = self.confirm([], token=None)
        self.assertEqual(status, 401)

    def test_a_body_that_is_not_a_list_of_ids_is_rejected(self):
        for body in (b"not json", b"[]", b'{"ids": "abc"}', b'{"ids": [1, 2]}', b'{"ids": null}'):
            with self.subTest(body=body):
                status, _ = self.json_request("POST", "/api/confirmed", body=body)
                self.assertEqual(status, 400)

    def test_too_many_ids_are_rejected(self):
        ids = [f"id-{n}" for n in range(imgsyncd.MAX_CONFIRM_IDS + 1)]
        status, _ = self.confirm(ids)
        self.assertEqual(status, 400)

    def test_a_full_list_is_answered_in_one_request(self):
        # The lookup is chunked, so a list at the limit does not trip SQLite's
        # bound-parameter limit on older libraries.
        ids = [f"id-{n}" for n in range(imgsyncd.MAX_CONFIRM_IDS)]
        status, payload = self.confirm(ids)
        self.assertEqual(status, 200)
        self.assertEqual(payload["confirmed"], [])


class TestChunkedUpload(ServerTestCase):
    """POST /api/uploads, PUT /api/uploads/<id>, GET /api/uploads/<id> and
    POST /api/uploads/<id>/complete: files too large for a single request body.

    Every request stays under the body limit a proxy in front of the relay
    enforces (Cloudflare: 100 MB on Free and Pro), so a 2 GB video reaches the
    relay as a sequence of small ones and resumes where it stopped.
    """

    def start(self, filename="clip.mp4", size=10240, mime="video/mp4",
              mtime=1700000000, date_taken=None, device="phone-nosync", token=_UNSET):
        payload = {
            "filename": filename, "mime_type": mime, "size": size,
            "mtime_sec": mtime, "device": device,
        }
        if date_taken is not None:
            payload["date_taken_ms"] = date_taken
        return self.json_request("POST", "/api/uploads", body=json.dumps(payload).encode(), token=token)

    def chunk(self, upload_id, offset, data):
        return self.json_request(
            "PUT", f"/api/uploads/{upload_id}", body=data,
            headers={"X-Chunk-Offset": str(offset), "Content-Type": "application/octet-stream"},
        )

    def complete(self, upload_id):
        return self.json_request("POST", f"/api/uploads/{upload_id}/complete", body=b"")

    def progress(self, upload_id):
        return self.json_request("GET", f"/api/uploads/{upload_id}")

    def send_all(self, upload_id, data, step):
        offset = 0
        while offset < len(data):
            piece = data[offset:offset + step]
            status, payload = self.chunk(upload_id, offset, piece)
            self.assertEqual(status, 200)
            offset += len(piece)
            self.assertEqual(payload["received"], offset)
        return offset

    def part_path(self, upload_id):
        return os.path.join(self.data_dir, "tmp", f"upload-{upload_id}.part")

    def test_a_file_sent_in_chunks_reaches_google_photos(self):
        data = bytes(range(256)) * 40  # 10240 bytes
        status, started = self.start(date_taken=1699999999000)
        self.assertEqual(status, 201)
        upload_id = started["upload_id"]
        self.assertEqual(started["received"], 0)
        self.assertEqual(os.path.getsize(self.part_path(upload_id)), 0)

        self.send_all(upload_id, data, 3000)

        status, done = self.complete(upload_id)
        self.assertEqual(status, 201)
        self.assertEqual(done["duplicate"], False)
        row = self.row(done["id"])
        self.assertEqual(row["filename"], "clip.mp4")
        self.assertEqual(row["mime_type"], "video/mp4")
        self.assertEqual(row["size"], len(data))
        self.assertEqual(row["sha256"], hashlib.sha256(data).hexdigest())
        self.assertEqual(row["mtime_sec"], 1700000000)
        self.assertEqual(row["date_taken_ms"], 1699999999000)
        self.assertEqual(row["device"], "phone-nosync")
        self.assertEqual(row["state"], "pending")
        self.assertFalse(os.path.exists(self.part_path(upload_id)))
        self.assertEqual(self.progress(upload_id)[0], 404)

        self.assertTrue(self.worker.run_once())

        self.assertEqual(self.row(done["id"])["state"], "uploaded")
        self.assertEqual(self.google.upload_requests[0]["body"], data)

    def test_the_relay_reports_how_much_it_already_has(self):
        _, started = self.start(size=10)
        upload_id = started["upload_id"]

        self.assertEqual(self.chunk(upload_id, 0, b"12345")[1], {"received": 5})
        status, payload = self.progress(upload_id)

        self.assertEqual(status, 200)
        self.assertEqual(payload["received"], 5)
        self.assertEqual(payload["size"], 10)

    def test_a_chunk_at_the_wrong_offset_is_refused_with_the_real_offset(self):
        _, started = self.start(size=10)
        upload_id = started["upload_id"]
        self.chunk(upload_id, 0, b"12345")

        status, payload = self.chunk(upload_id, 0, b"abcde")

        self.assertEqual(status, 409)
        self.assertEqual(payload["received"], 5)
        self.assertEqual(os.path.getsize(self.part_path(upload_id)), 5)

    def test_a_chunk_beyond_the_announced_size_is_refused(self):
        _, started = self.start(size=10)
        upload_id = started["upload_id"]

        status, _ = self.chunk(upload_id, 0, b"12345678901")

        self.assertEqual(status, 400)
        self.assertEqual(self.progress(upload_id)[1]["received"], 0)

    def test_a_chunk_over_the_chunk_limit_is_refused(self):
        _, started = self.start(size=imgsyncd.MAX_CHUNK_BYTES + 1)
        upload_id = started["upload_id"]

        status, _ = self.json_request(
            "PUT", f"/api/uploads/{upload_id}", body=b"x",
            headers={
                "X-Chunk-Offset": "0",
                "Content-Length": str(imgsyncd.MAX_CHUNK_BYTES + 1),
            },
        )

        self.assertEqual(status, 413)
        self.assertEqual(self.progress(upload_id)[1]["received"], 0)

    def test_a_chunk_without_content_length_or_offset_is_refused(self):
        _, started = self.start(size=10)
        upload_id = started["upload_id"]

        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        try:
            conn.putrequest("PUT", f"/api/uploads/{upload_id}")
            conn.putheader("Authorization", f"Bearer {TOKEN}")
            conn.putheader("X-Chunk-Offset", "0")
            conn.endheaders()
            conn.send(b"no-length")
            status = conn.getresponse().status
        finally:
            conn.close()
        self.assertEqual(status, 411)

        status, _ = self.json_request("PUT", f"/api/uploads/{upload_id}", body=b"12345", headers={})
        self.assertEqual(status, 400)  # no X-Chunk-Offset

        status, _ = self.chunk(upload_id, 0, b"")
        self.assertEqual(status, 400)  # nothing in the chunk

    def test_an_incomplete_upload_cannot_be_completed(self):
        _, started = self.start(size=10)
        upload_id = started["upload_id"]
        self.chunk(upload_id, 0, b"12345")

        status, payload = self.complete(upload_id)

        self.assertEqual(status, 409)
        self.assertEqual(payload["received"], 5)
        self.assertEqual(payload["size"], 10)
        self.assertTrue(os.path.exists(self.part_path(upload_id)))
        _, listing = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual(listing["count"], 0)

    def test_a_chunk_body_that_stops_early_leaves_the_offset_unchanged(self):
        _, started = self.start(size=10)
        upload_id = started["upload_id"]
        self.chunk(upload_id, 0, b"12345")

        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        try:
            conn.putrequest("PUT", f"/api/uploads/{upload_id}")
            conn.putheader("Authorization", f"Bearer {TOKEN}")
            conn.putheader("X-Chunk-Offset", "5")
            conn.putheader("Content-Length", "5")
            conn.endheaders()
            conn.send(b"ab")  # three bytes short
        finally:
            conn.close()
        time.sleep(0.5)

        # The half-written chunk is rolled back: the next chunk may start at 5.
        self.assertEqual(self.progress(upload_id)[1]["received"], 5)
        self.assertEqual(os.path.getsize(self.part_path(upload_id)), 5)
        self.assertEqual(self.chunk(upload_id, 5, b"67890")[1], {"received": 10})
        self.assertEqual(self.complete(upload_id)[0], 201)

    def test_the_same_bytes_twice_are_reported_as_a_duplicate(self):
        data = b"same bytes" * 100
        _, first = self.start(size=len(data))
        self.send_all(first["upload_id"], data, 300)
        status, done = self.complete(first["upload_id"])
        self.assertEqual(status, 201)

        _, second = self.start(size=len(data))
        self.send_all(second["upload_id"], data, 300)
        status, again = self.complete(second["upload_id"])

        self.assertEqual(status, 200)
        self.assertEqual(again, {"id": done["id"], "duplicate": True})
        self.assertEqual(os.listdir(os.path.join(self.data_dir, "tmp")), [])
        _, listing = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual(listing["count"], 1)

    def test_bytes_already_in_google_photos_are_reported_as_a_duplicate(self):
        data = b"photo bytes"
        _, single = self.upload("p.jpg", data)
        self.assertTrue(self.worker.run_once())

        _, started = self.start(size=len(data))
        self.send_all(started["upload_id"], data, 4)
        status, done = self.complete(started["upload_id"])

        self.assertEqual(status, 200)
        self.assertEqual(done, {"id": single["id"], "duplicate": True})

    def test_an_unknown_upload_is_a_404(self):
        unknown = "0" * 32
        self.assertEqual(self.progress(unknown)[0], 404)
        self.assertEqual(self.chunk(unknown, 0, b"x")[0], 404)
        self.assertEqual(self.complete(unknown)[0], 404)
        self.assertEqual(self.json_request("GET", "/api/uploads/not-hex")[0], 404)

    def test_a_token_is_required(self):
        status, _ = self.start(token=None)
        self.assertEqual(status, 401)

    def test_metadata_that_is_not_usable_is_rejected(self):
        for payload in (
            {"size": 10},
            {"filename": "", "size": 10},
            {"filename": "a.mp4", "size": 0},
            {"filename": "a.mp4", "size": -1},
            {"filename": "a.mp4", "size": "big"},
            {"filename": "a.mp4", "size": 10, "mtime_sec": "soon"},
            {"filename": "a.mp4", "size": 10, "date_taken_ms": "yesterday"},
        ):
            with self.subTest(payload=payload):
                body = {"mime_type": "video/mp4", "device": "phone"}
                body.update(payload)
                status, _ = self.json_request(
                    "POST", "/api/uploads", body=json.dumps(body).encode()
                )
                self.assertEqual(status, 400)
        status, _ = self.json_request("POST", "/api/uploads", body=b"not json")
        self.assertEqual(status, 400)
        _, listing = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual(listing["count"], 0)
        self.assertEqual(os.listdir(os.path.join(self.data_dir, "tmp")), [])

    def test_the_filename_is_reduced_to_a_leaf_name(self):
        _, started = self.start(filename="../../etc/passwd", size=1)
        self.chunk(started["upload_id"], 0, b"x")
        _, done = self.complete(started["upload_id"])
        self.assertEqual(self.row(done["id"])["filename"], "passwd")

    def test_sessions_that_went_idle_are_dropped_when_a_new_one_starts(self):
        _, old = self.start(size=10)
        self.chunk(old["upload_id"], 0, b"12345")
        with self.server.db() as db:
            db.execute(
                "UPDATE uploads SET updated_at = ?",
                (imgsyncd._now_ms() - imgsyncd.UPLOAD_SESSION_TTL_MS - 1000,),
            )

        status, _ = self.start(size=10)

        self.assertEqual(status, 201)
        self.assertEqual(self.progress(old["upload_id"])[0], 404)
        self.assertFalse(os.path.exists(self.part_path(old["upload_id"])))

    def test_too_many_sessions_at_once_are_refused(self):
        for _ in range(imgsyncd.MAX_UPLOAD_SESSIONS):
            self.assertEqual(self.start(size=10)[0], 201)

        status, _ = self.start(size=10)

        self.assertEqual(status, 429)
        self.assertEqual(len(os.listdir(os.path.join(self.data_dir, "tmp"))),
                         imgsyncd.MAX_UPLOAD_SESSIONS)


class TestChunkedUploadSizeLimit(ServerTestCase):
    max_upload_bytes = 1000

    def test_a_file_over_the_size_limit_is_refused(self):
        status, _ = self.json_request(
            "POST", "/api/uploads",
            body=json.dumps({"filename": "big.mp4", "size": 2000}).encode(),
        )
        self.assertEqual(status, 413)
        self.assertEqual(os.listdir(os.path.join(self.data_dir, "tmp")), [])


class TestValidation(ServerTestCase):
    def test_upload_without_filename_is_rejected(self):
        status, _ = self.json_request(
            "POST", "/api/files", body=b"x", headers={"X-Mime-Type": "image/jpeg"}
        )
        self.assertEqual(status, 400)

    def test_upload_without_content_length_is_rejected(self):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        try:
            conn.putrequest("POST", "/api/files")
            conn.putheader("Authorization", f"Bearer {TOKEN}")
            conn.putheader("X-Filename", "x.jpg")
            conn.endheaders()
            conn.send(b"body-without-length")
            status = conn.getresponse().status
        finally:
            conn.close()
        self.assertEqual(status, 411)

    def test_non_integer_mtime_is_rejected(self):
        status, _ = self.json_request(
            "POST", "/api/files", body=b"x",
            headers={"X-Filename": "x.jpg", "X-Mtime-Sec": "soon"},
        )
        self.assertEqual(status, 400)

    def test_path_traversal_filename_is_reduced_to_a_leaf_name(self):
        status, up = self.upload("../../etc/passwd", b"x")
        self.assertEqual(status, 201)
        _, listing = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual(listing["files"][0]["filename"], "passwd")

    def test_percent_encoded_filename_is_decoded(self):
        status, up = self.json_request(
            "POST", "/api/files", body=b"x",
            headers={"X-Filename": "IMG%20%C3%A4%20%281%29.jpg",
                     "X-Mime-Type": "image/jpeg"},
        )
        self.assertEqual(status, 201)
        _, listing = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual(listing["files"][0]["filename"], "IMG ä (1).jpg")

    def test_truncated_body_leaves_no_trace(self):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        try:
            conn.putrequest("POST", "/api/files")
            conn.putheader("Authorization", f"Bearer {TOKEN}")
            conn.putheader("X-Filename", "short.jpg")
            conn.putheader("Content-Length", "1000")
            conn.endheaders()
            conn.send(b"only-ten-b")
        finally:
            conn.close()
        time.sleep(0.5)
        _, listing = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual(listing["count"], 0)
        self.assertEqual(os.listdir(os.path.join(self.data_dir, "tmp")), [])


class TestSizeLimit(ServerTestCase):
    max_upload_bytes = 10

    def test_oversized_upload_is_rejected(self):
        status, _ = self.upload("big.jpg", b"x" * 100)
        self.assertEqual(status, 413)
        _, listing = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual(listing["count"], 0)


class TestStats(ServerTestCase):
    def test_stats_counts_pending_uploaded_and_failed_files(self):
        self.upload("a.jpg", b"12345")
        self.google.queue_error(UPLOAD_PATH, 400, "Failed to upload: unsupported file type")
        self.upload("b.jpg", b"1234567890")
        self.assertTrue(self.worker.run_once())  # a.jpg, the oldest, goes through
        self.assertTrue(self.worker.run_once())  # b.jpg is rejected

        status, payload = self.json_request("GET", "/api/stats")

        self.assertEqual(status, 200)
        self.assertEqual(0, payload["pending"])
        self.assertEqual(0, payload["pending_bytes"])
        self.assertEqual(1, payload["uploaded"])
        self.assertEqual(1, payload["failed"])
        self.assertEqual("configured", payload["google_photos"])


OLD_SCHEMA = """
CREATE TABLE files (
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
"""


class TestMigration(ServerTestCase):
    """An index written by the download-era relay keeps working."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.data_dir = self._tmp.name
        os.makedirs(os.path.join(self.data_dir, "blobs"))
        conn = sqlite3.connect(os.path.join(self.data_dir, "index.db"))
        with conn:
            conn.executescript(OLD_SCHEMA)
            conn.execute(
                "INSERT INTO files VALUES ('old1','done.jpg','image/jpeg',4,'aa',1,NULL,"
                "'phone','delivered',1000,2000)"
            )
            conn.execute(
                "INSERT INTO files VALUES ('old2','queued.jpg','image/jpeg',6,'bb',2,NULL,"
                "'phone','pending',1100,NULL)"
            )
        conn.close()
        with open(os.path.join(self.data_dir, "blobs", "old2"), "wb") as out:
            out.write(b"queued")
        self.google = FakeGoogle()
        self._start_server()

    def test_files_from_the_download_era_are_never_reported_as_confirmed(self):
        # "Delivered" then meant the phone had fetched the file, not that Google
        # Photos has it. Without a media id the relay cannot confirm a file, so
        # the app must not delete the phone's copy.
        status, payload = self.json_request(
            "POST", "/api/confirmed", body=json.dumps({"ids": ["old1", "old2"]}).encode()
        )
        self.assertEqual(status, 200)
        self.assertEqual(payload["confirmed"], [])

    def test_delivered_files_count_as_uploaded_and_queued_files_are_pushed(self):
        _, listing = self.json_request("GET", "/api/files?state=uploaded")
        self.assertEqual([f["id"] for f in listing["files"]], ["old1"])
        self.assertEqual(2000, listing["files"][0]["uploaded_at"])

        self.assertTrue(self.worker.run_once())

        self.assertEqual(b"queued", self.google.upload_requests[0]["body"])
        self.assertEqual("uploaded", self.row("old2")["state"])
        self.assertEqual("queued.jpg",
                         self.google.create_requests[0]["json"]["newMediaItems"][0]
                         ["simpleMediaItem"]["fileName"])


class TestCommandLine(unittest.TestCase):
    """What an operator puts in the environment reaches the Google client."""

    def run_main(self, env, *argv):
        created: dict = {}

        class FakeClient:
            def __init__(self, client_id, client_secret, refresh_token, *, album_id=""):
                created["client"] = (client_id, client_secret, refresh_token, album_id)

        class FakeServer:
            def serve_forever(self):
                pass

            def server_close(self):
                pass

        def fake_create_server(host, port, **options):
            created["options"] = options
            return FakeServer()

        with tempfile.TemporaryDirectory() as data_dir, \
                mock.patch.dict(os.environ, env, clear=True), \
                mock.patch.object(imgsyncd.gphotos, "GooglePhotosClient", FakeClient), \
                mock.patch.object(imgsyncd, "create_server", fake_create_server):
            code = imgsyncd.main(["--host", "127.0.0.1", "--port", "0",
                                  "--data-dir", data_dir, *argv])
        self.assertEqual(0, code)
        return created

    def test_google_credentials_come_from_the_environment(self):
        created = self.run_main({
            "IMGSYNC_GOOGLE_CLIENT_ID": "cid",
            "IMGSYNC_GOOGLE_CLIENT_SECRET": "csecret",
            "IMGSYNC_GOOGLE_REFRESH_TOKEN": "rtoken",
            "IMGSYNC_GOOGLE_ALBUM_ID": "album-1",
        })

        self.assertEqual(("cid", "csecret", "rtoken", "album-1"), created["client"])
        self.assertIsNotNone(created["options"]["google_client"])
        self.assertFalse(created["options"]["keep_after_upload"])

    def test_incomplete_credentials_mean_no_google_client(self):
        created = self.run_main({"IMGSYNC_GOOGLE_CLIENT_ID": "cid"})

        self.assertNotIn("client", created)
        self.assertIsNone(created["options"]["google_client"])

    def test_keep_after_upload_is_a_flag(self):
        created = self.run_main({}, "--keep-after-upload")

        self.assertTrue(created["options"]["keep_after_upload"])


class TestPortInUse(unittest.TestCase):
    def test_a_busy_port_is_reported_as_such(self):
        blocker = socket.socket()
        blocker.bind(("127.0.0.1", 0))
        blocker.listen(1)
        port = blocker.getsockname()[1]
        try:
            with tempfile.TemporaryDirectory() as data_dir:
                with self.assertRaises(OSError) as caught:
                    imgsyncd.create_server("127.0.0.1", port, data_dir=data_dir)
            # The wording differs between C libraries; the errno does not.
            self.assertEqual(errno.EADDRINUSE, caught.exception.errno)
        finally:
            blocker.close()


if __name__ == "__main__":
    unittest.main()
