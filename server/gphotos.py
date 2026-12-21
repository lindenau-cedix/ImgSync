"""Google Photos Library API client for imgsyncd.

Standard library only. Creating a media item is the two-step dance the API
requires: the bytes go to the uploads endpoint, which answers with an upload
token, and the token is then turned into a media item with
mediaItems:batchCreate.

Only the `photoslibrary.appendonly` scope is used: it allows uploading and
nothing else (no reading, no listing, no deleting). Service accounts are not
supported by the API, so the client authenticates as a user with an OAuth
refresh token.
"""

from __future__ import annotations

import http.client
import json
import os
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

APPENDONLY_SCOPE = "https://www.googleapis.com/auth/photoslibrary.appendonly"
TOKEN_URL = "https://oauth2.googleapis.com/token"
UPLOAD_URL = "https://photoslibrary.googleapis.com/v1/uploads"
BATCH_CREATE_URL = "https://photoslibrary.googleapis.com/v1/mediaItems:batchCreate"

# google.rpc.Code values that mean "the same request may work later":
# DEADLINE_EXCEEDED, RESOURCE_EXHAUSTED, ABORTED, INTERNAL, UNAVAILABLE.
_RETRYABLE_ITEM_CODES = {4, 8, 10, 13, 14}

# Refresh this long before the access token actually expires.
_TOKEN_SAFETY_MARGIN_SEC = 60


class GooglePhotosError(Exception):
    """A Google Photos or OAuth request failed.

    `retryable` says whether sending the same request again can succeed.
    """

    def __init__(self, message: str, *, retryable: bool = False) -> None:
        super().__init__(message)
        self.retryable = retryable


class CredentialsError(GooglePhotosError):
    """Google refused the refresh token: consent has to be given again."""


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """Keeps a redirect from carrying the bearer token somewhere else."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _error_detail(body: bytes) -> str:
    text = body.decode(errors="replace").strip()
    try:
        payload = json.loads(text)
    except ValueError:
        return text[:300]
    if isinstance(payload, dict):
        error = payload.get("error")
        if isinstance(error, dict):
            return str(error.get("message") or error.get("status") or error)[:300]
        if isinstance(error, str):
            return str(payload.get("error_description") or error)[:300]
    return text[:300]


def _is_retryable_item_code(code) -> bool:
    try:
        return int(code) in _RETRYABLE_ITEM_CODES
    except (TypeError, ValueError):
        return False


class GooglePhotosClient:
    """Uploads files into one Google Photos library."""

    def __init__(
        self,
        client_id: str,
        client_secret: str,
        refresh_token: str,
        *,
        album_id: str = "",
        timeout: float = 300.0,
        token_url: str = TOKEN_URL,
        upload_url: str = UPLOAD_URL,
        batch_create_url: str = BATCH_CREATE_URL,
    ) -> None:
        self.client_id = client_id
        self.client_secret = client_secret
        self.refresh_token = refresh_token
        self.album_id = album_id
        self.timeout = timeout
        self.token_url = token_url
        self.upload_url = upload_url
        self.batch_create_url = batch_create_url
        self._opener = urllib.request.build_opener(_NoRedirect)
        self._lock = threading.Lock()
        self._access_token = ""
        self._token_expires_at = 0.0

    # -- public API ------------------------------------------------------
    def upload_bytes(self, path: str, mime_type: str) -> str:
        """Sends the file at `path` to Google and returns its upload token."""
        size = os.path.getsize(path)

        def attempt(token: str):
            headers = {
                "Authorization": f"Bearer {token}",
                "Content-Type": "application/octet-stream",
                "X-Goog-Upload-Content-Type": mime_type or "application/octet-stream",
                "X-Goog-Upload-Protocol": "raw",
                "Content-Length": str(size),
            }
            with open(path, "rb") as src:
                return self._send(self.upload_url, src, headers)

        status, body = self._with_fresh_token(attempt)
        if status != 200:
            raise self._api_error("upload", status, body)
        upload_token = body.decode(errors="replace").strip()
        if not upload_token:
            raise GooglePhotosError(
                "Google Photos returned an empty upload token", retryable=True
            )
        return upload_token

    def create_media_item(self, upload_token: str, filename: str) -> str:
        """Turns an upload token into a media item and returns its id."""
        payload: dict = {
            "newMediaItems": [
                {"simpleMediaItem": {"uploadToken": upload_token, "fileName": filename}}
            ]
        }
        if self.album_id:
            payload["albumId"] = self.album_id
        data = json.dumps(payload).encode()

        def attempt(token: str):
            headers = {
                "Authorization": f"Bearer {token}",
                "Content-Type": "application/json",
            }
            return self._send(self.batch_create_url, data, headers)

        status, body = self._with_fresh_token(attempt)
        # 207 is a partial success; with a single item it reads like a 200.
        if status not in (200, 207):
            raise self._api_error("media item creation", status, body)
        try:
            result = json.loads(body)
        except ValueError:
            raise GooglePhotosError(
                "Google Photos returned a malformed media item response", retryable=True
            ) from None
        results = result.get("newMediaItemResults") or []
        if not results:
            raise GooglePhotosError(
                "Google Photos created no media item: the response carried no result"
            )
        first = results[0]
        item_status = first.get("status") or {}
        code = item_status.get("code")
        if code not in (None, 0, "0"):
            message = item_status.get("message") or "unknown error"
            raise GooglePhotosError(
                f"Google Photos rejected the media item (code {code}): {message}",
                retryable=_is_retryable_item_code(code),
            )
        media_id = (first.get("mediaItem") or {}).get("id")
        if not media_id:
            raise GooglePhotosError(
                "Google Photos reported success without a media item id"
            )
        return str(media_id)

    # -- tokens ----------------------------------------------------------
    def _with_fresh_token(self, attempt):
        """Runs `attempt(access_token)`, once more with a new token after a 401."""
        status, body = attempt(self._token())
        if status == 401:
            status, body = attempt(self._token(force=True))
        return status, body

    def _token(self, force: bool = False) -> str:
        with self._lock:
            if not force and self._access_token and time.monotonic() < self._token_expires_at:
                return self._access_token
            self._refresh()
            return self._access_token

    def _refresh(self) -> None:
        form = urllib.parse.urlencode(
            {
                "client_id": self.client_id,
                "client_secret": self.client_secret,
                "refresh_token": self.refresh_token,
                "grant_type": "refresh_token",
            }
        ).encode()
        status, body = self._send(
            self.token_url, form, {"Content-Type": "application/x-www-form-urlencoded"}
        )
        if status != 200:
            detail = _error_detail(body)
            if status in (400, 401, 403):
                raise CredentialsError(
                    f"Google refused the refresh token (HTTP {status}): {detail}"
                )
            raise GooglePhotosError(
                f"Google token refresh failed (HTTP {status}): {detail}", retryable=True
            )
        try:
            payload = json.loads(body)
        except ValueError:
            raise GooglePhotosError(
                "Google token refresh returned a malformed response", retryable=True
            ) from None
        token = payload.get("access_token")
        if not token:
            raise GooglePhotosError("Google token refresh returned no access token")
        try:
            expires_in = int(payload.get("expires_in", 3600))
        except (TypeError, ValueError):
            expires_in = 3600
        self._access_token = str(token)
        self._token_expires_at = time.monotonic() + max(expires_in - _TOKEN_SAFETY_MARGIN_SEC, 0)

    # -- plumbing --------------------------------------------------------
    def _send(self, url: str, data, headers: dict) -> tuple[int, bytes]:
        """POSTs `data` (bytes or a file object) and returns (status, body)."""
        request = urllib.request.Request(url, data=data, method="POST")
        for key, value in headers.items():
            request.add_header(key, value)
        try:
            with self._opener.open(request, timeout=self.timeout) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as error:
            try:
                return error.code, error.read()
            finally:
                error.close()
        except (urllib.error.URLError, http.client.HTTPException, OSError) as error:
            host = urllib.parse.urlsplit(url).netloc
            raise GooglePhotosError(
                f"request to {host} failed: {error}", retryable=True
            ) from error

    @staticmethod
    def _api_error(action: str, status: int, body: bytes) -> GooglePhotosError:
        retryable = status in (408, 429) or status >= 500
        return GooglePhotosError(
            f"Google Photos {action} failed (HTTP {status}): {_error_detail(body)}",
            retryable=retryable,
        )
