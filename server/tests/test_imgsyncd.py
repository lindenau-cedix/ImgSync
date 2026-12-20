"""Tests for the imgsyncd relay server.

Run from the repo root:
    python3 -m unittest discover -s server/tests -t server -v
"""

import hashlib
import http.client
import json
import os
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import imgsyncd  # noqa: E402

TOKEN = "s3cr3t-token"
_UNSET = object()


class ServerTestCase(unittest.TestCase):
    """Starts a real imgsyncd on an ephemeral port against a temp data dir."""

    delete_on_ack = True
    max_upload_bytes = imgsyncd.DEFAULT_MAX_UPLOAD_BYTES
    token = TOKEN
    require_cloudflare = False

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.data_dir = self._tmp.name
        self.server = imgsyncd.create_server(
            "127.0.0.1",
            0,
            data_dir=self.data_dir,
            token=self.token,
            require_cloudflare=self.require_cloudflare,
            delete_on_ack=self.delete_on_ack,
            max_upload_bytes=self.max_upload_bytes,
        )
        self.port = self.server.server_address[1]
        self.base = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=5)
        self._tmp.cleanup()

    # -- helpers ---------------------------------------------------------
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
        self.assertEqual(payload, {"pending": 0, "pending_bytes": 0, "delivered": 0})

    def test_media_round_trips_without_a_token(self):
        content = b"photo-bytes"
        status, up = self.upload("p.jpg", content)
        self.assertEqual(status, 201)
        status, _, body = self.request("GET", f"/api/files/{up['id']}/content")
        self.assertEqual(status, 200)
        self.assertEqual(body, content)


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
        status, _ = self.json_request(
            "GET", "/api/health", token=None,
            headers={imgsyncd.CLOUDFLARE_JWT_HEADER: "header.payload.signature"},
        )
        self.assertEqual(status, 401)

    def test_token_and_header_are_served(self):
        status, payload = self.json_request(
            "GET", "/api/health",
            headers={imgsyncd.CLOUDFLARE_JWT_HEADER: "header.payload.signature"},
        )
        self.assertEqual(status, 200)
        self.assertEqual(payload, {"ok": True})


class TestUploadAndDownload(ServerTestCase):
    def test_uploaded_file_appears_in_pending_list_with_metadata(self):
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

    def test_download_returns_the_exact_uploaded_bytes(self):
        content = bytes(range(256)) * 512
        _, payload = self.upload("clip.mp4", content, mime="video/mp4")
        file_id = payload["id"]

        status, headers, body = self.request("GET", f"/api/files/{file_id}/content")
        self.assertEqual(status, 200)
        self.assertEqual(body, content)
        self.assertEqual(headers["Content-Length"], str(len(content)))
        self.assertEqual(headers["X-Sha256"], hashlib.sha256(content).hexdigest())

    def test_pending_list_is_oldest_first(self):
        _, first = self.upload("a.jpg", b"aaaa")
        _, second = self.upload("b.jpg", b"bbbb")
        _, listing = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual([f["id"] for f in listing["files"]], [first["id"], second["id"]])


class TestDelivery(ServerTestCase):
    def test_ack_marks_delivered_and_removes_the_blob(self):
        content = b"photo-bytes"
        _, up = self.upload("p.jpg", content)
        file_id = up["id"]
        blob = os.path.join(self.data_dir, "blobs", file_id)
        self.assertTrue(os.path.exists(blob))

        status, payload = self.json_request("POST", f"/api/files/{file_id}/ack", body=b"")
        self.assertEqual(status, 200)
        self.assertEqual(payload["state"], "delivered")
        self.assertTrue(payload["deleted"])
        self.assertFalse(os.path.exists(blob))

        _, pending = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual(pending["count"], 0)
        _, delivered = self.json_request("GET", "/api/files?state=delivered")
        self.assertEqual(delivered["count"], 1)
        self.assertEqual(delivered["files"][0]["id"], file_id)

        status, _, _ = self.request("GET", f"/api/files/{file_id}/content")
        self.assertEqual(status, 410)

    def test_ack_can_keep_the_blob(self):
        _, up = self.upload("p.jpg", b"keep-me")
        file_id = up["id"]
        status, payload = self.json_request(
            "POST", f"/api/files/{file_id}/ack",
            body=json.dumps({"delete": False}).encode(),
            headers={"Content-Type": "application/json"},
        )
        self.assertEqual(status, 200)
        self.assertFalse(payload["deleted"])
        self.assertTrue(os.path.exists(os.path.join(self.data_dir, "blobs", file_id)))
        status, _, body = self.request("GET", f"/api/files/{file_id}/content")
        self.assertEqual(status, 200)
        self.assertEqual(body, b"keep-me")

    def test_ack_of_unknown_id_is_404(self):
        status, _ = self.json_request("POST", "/api/files/deadbeef/ack", body=b"")
        self.assertEqual(status, 404)

    def test_ack_is_idempotent(self):
        _, up = self.upload("p.jpg", b"twice")
        file_id = up["id"]
        first = self.json_request("POST", f"/api/files/{file_id}/ack", body=b"")[1]
        status, second = self.json_request("POST", f"/api/files/{file_id}/ack", body=b"")
        self.assertEqual(status, 200)
        self.assertEqual(second["state"], "delivered")
        self.assertFalse(second["deleted"])
        self.assertTrue(first["deleted"])

    def test_duplicate_upload_reuses_the_pending_file(self):
        content = b"same-bytes"
        _, first = self.upload("one.jpg", content)
        status, second = self.upload("two.jpg", content)
        self.assertEqual(status, 200)
        self.assertTrue(second["duplicate"])
        self.assertEqual(second["id"], first["id"])
        _, listing = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual(listing["count"], 1)

    def test_reupload_after_delivery_becomes_pending_again(self):
        content = b"round-trip"
        _, first = self.upload("one.jpg", content)
        self.json_request("POST", f"/api/files/{first['id']}/ack", body=b"")
        status, second = self.upload("one.jpg", content)
        self.assertEqual(status, 201)
        self.assertFalse(second["duplicate"])
        self.assertNotEqual(second["id"], first["id"])


class TestKeepOnAck(ServerTestCase):
    delete_on_ack = False

    def test_server_config_keeps_blobs_by_default(self):
        _, up = self.upload("p.jpg", b"stay")
        status, payload = self.json_request("POST", f"/api/files/{up['id']}/ack", body=b"")
        self.assertEqual(status, 200)
        self.assertFalse(payload["deleted"])
        self.assertTrue(os.path.exists(os.path.join(self.data_dir, "blobs", up["id"])))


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
        status, _ = self.json_request(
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

    def test_unknown_file_download_is_404(self):
        status, _, _ = self.request("GET", "/api/files/nosuchid/content")
        self.assertEqual(status, 404)

    def test_unknown_route_is_404(self):
        status, _ = self.json_request("GET", "/api/nope")
        self.assertEqual(status, 404)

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


class TestSizeLimit(ServerTestCase):
    max_upload_bytes = 10

    def test_oversized_upload_is_rejected(self):
        status, _ = self.upload("big.jpg", b"x" * 100)
        self.assertEqual(status, 413)
        _, listing = self.json_request("GET", "/api/files?state=pending")
        self.assertEqual(listing["count"], 0)


class TestStats(ServerTestCase):
    def test_stats_counts_pending_and_delivered_files(self):
        self.upload("a.jpg", b"12345")
        _, b = self.upload("b.jpg", b"1234567890")
        self.json_request("POST", f"/api/files/{b['id']}/ack", body=b"")
        status, payload = self.json_request("GET", "/api/stats")
        self.assertEqual(status, 200)
        self.assertEqual(payload, {"pending": 1, "pending_bytes": 5, "delivered": 1})
