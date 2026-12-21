"""A stand-in for Google's OAuth 2.0 and Photos Library endpoints.

Serves real HTTP on a loopback port, so the client under test exercises its
actual request building, streaming and error handling. Every endpoint answers
with a queued response when one was queued, and with a plausible success
otherwise.
"""

from __future__ import annotations

import json
import threading
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

TOKEN_PATH = "/token"
UPLOAD_PATH = "/v1/uploads"
BATCH_CREATE_PATH = "/v1/mediaItems:batchCreate"


class FakeGoogle:
    """Records every request and lets a test queue responses per endpoint."""

    def __init__(self) -> None:
        self.token_requests: list[dict] = []
        self.upload_requests: list[dict] = []
        self.create_requests: list[dict] = []
        self._queued: dict[str, deque] = {
            TOKEN_PATH: deque(),
            UPLOAD_PATH: deque(),
            BATCH_CREATE_PATH: deque(),
        }
        self._tokens = 0
        self._uploads = 0
        self._media = 0
        self._server = ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
        self._server.fake = self  # type: ignore[attr-defined]
        self._thread = threading.Thread(
            target=self._server.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True
        )
        self._thread.start()
        self.base_url = f"http://127.0.0.1:{self._server.server_address[1]}"
        self.token_url = self.base_url + TOKEN_PATH
        self.upload_url = self.base_url + UPLOAD_PATH
        self.batch_create_url = self.base_url + BATCH_CREATE_PATH

    def stop(self) -> None:
        self._server.shutdown()
        self._server.server_close()
        self._thread.join(timeout=5)

    # -- scripting -------------------------------------------------------
    def queue(self, path: str, status: int, body, headers: dict | None = None) -> None:
        """Queues one response. body may be bytes, str (sent as text) or a
        dict/list (sent as JSON)."""
        self._queued[path].append((status, body, headers or {}))

    def queue_error(self, path: str, status: int, message: str) -> None:
        self.queue(path, status, {"error": {"code": status, "message": message}})

    # -- defaults --------------------------------------------------------
    def _next(self, path: str, default):
        if self._queued[path]:
            return self._queued[path].popleft()
        return 200, default(), {}

    def _access_token(self) -> dict:
        self._tokens += 1
        return {
            "access_token": f"access-{self._tokens}",
            "expires_in": 3600,
            "token_type": "Bearer",
        }

    def _upload_token(self) -> str:
        self._uploads += 1
        return f"upload-token-{self._uploads}"

    def _created(self, request: dict) -> dict:
        results = []
        for item in request.get("newMediaItems", []):
            self._media += 1
            simple = item.get("simpleMediaItem", {})
            results.append(
                {
                    "uploadToken": simple.get("uploadToken"),
                    "status": {"message": "Success"},
                    "mediaItem": {
                        "id": f"media-{self._media}",
                        "filename": simple.get("fileName"),
                        "mimeType": "image/jpeg",
                    },
                }
            )
        return {"newMediaItemResults": results}


class _Handler(BaseHTTPRequestHandler):
    server_version = "FakeGoogle/1.0"
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):  # noqa: A002 - stdlib signature
        pass

    def do_GET(self) -> None:  # noqa: N802 - stdlib signature
        # Somewhere a wrongly followed redirect would land.
        self._respond(200, "login-page", {})

    def do_POST(self) -> None:  # noqa: N802 - stdlib signature
        fake = self.server.fake  # type: ignore[attr-defined]
        path = urlsplit(self.path).path
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else b""
        headers = {key.lower(): value for key, value in self.headers.items()}
        extra: dict = {}

        if path == TOKEN_PATH:
            form = {k: v[0] for k, v in parse_qs(body.decode()).items()}
            fake.token_requests.append({"headers": headers, "form": form})
            status, payload, extra = fake._next(path, fake._access_token)
        elif path == UPLOAD_PATH:
            fake.upload_requests.append({"headers": headers, "body": body})
            status, payload, extra = fake._next(path, fake._upload_token)
        elif path == BATCH_CREATE_PATH:
            request = json.loads(body.decode() or "{}")
            fake.create_requests.append({"headers": headers, "json": request})
            status, payload, extra = fake._next(path, lambda: fake._created(request))
        else:
            status, payload = 404, {"error": {"code": 404, "message": "not found"}}

        self._respond(status, payload, extra)

    def _respond(self, status: int, payload, extra: dict) -> None:
        if isinstance(payload, (dict, list)):
            data = json.dumps(payload).encode()
            content_type = "application/json"
        elif isinstance(payload, str):
            data = payload.encode()
            content_type = "text/plain"
        else:
            data = payload
            content_type = "application/octet-stream"
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        for key, value in extra.items():
            self.send_header(key, value)
        self.end_headers()
        self.wfile.write(data)
