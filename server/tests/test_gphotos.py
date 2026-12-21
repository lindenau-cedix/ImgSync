"""Tests for the Google Photos Library API client.

Run from the repo root:
    python3 -m unittest discover -s server/tests -t server -v
"""

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import gphotos  # noqa: E402
from tests.fake_google import (  # noqa: E402
    BATCH_CREATE_PATH,
    TOKEN_PATH,
    UPLOAD_PATH,
    FakeGoogle,
)


class GooglePhotosClientTest(unittest.TestCase):
    def setUp(self):
        self.google = FakeGoogle()
        self._tmp = tempfile.TemporaryDirectory()
        self.blob = os.path.join(self._tmp.name, "IMG_0001.jpg")
        with open(self.blob, "wb") as out:
            out.write(b"\xff\xd8\xff\xe0 fake jpeg" * 100)

    def tearDown(self):
        self.google.stop()
        self._tmp.cleanup()

    def client(self, **kwargs) -> "gphotos.GooglePhotosClient":
        return gphotos.GooglePhotosClient(
            "client-id",
            "client-secret",
            "refresh-token",
            upload_url=self.google.upload_url,
            batch_create_url=self.google.batch_create_url,
            token_url=self.google.token_url,
            **kwargs,
        )

    # -- uploading bytes -------------------------------------------------
    def test_upload_sends_the_file_bytes_with_the_required_headers(self):
        token = self.client().upload_bytes(self.blob, "image/jpeg")

        self.assertEqual("upload-token-1", token)
        self.assertEqual(1, len(self.google.upload_requests))
        request = self.google.upload_requests[0]
        self.assertEqual("Bearer access-1", request["headers"]["authorization"])
        self.assertEqual("application/octet-stream", request["headers"]["content-type"])
        self.assertEqual("image/jpeg", request["headers"]["x-goog-upload-content-type"])
        self.assertEqual("raw", request["headers"]["x-goog-upload-protocol"])
        self.assertEqual(str(os.path.getsize(self.blob)), request["headers"]["content-length"])
        with open(self.blob, "rb") as src:
            self.assertEqual(src.read(), request["body"])

    def test_the_access_token_comes_from_the_refresh_token_and_is_reused(self):
        client = self.client()

        client.upload_bytes(self.blob, "image/jpeg")
        client.upload_bytes(self.blob, "image/jpeg")

        self.assertEqual(1, len(self.google.token_requests))
        form = self.google.token_requests[0]["form"]
        self.assertEqual("refresh_token", form["grant_type"])
        self.assertEqual("client-id", form["client_id"])
        self.assertEqual("client-secret", form["client_secret"])
        self.assertEqual("refresh-token", form["refresh_token"])

    def test_an_expiring_access_token_is_refreshed(self):
        self.google.queue(TOKEN_PATH, 200, {
            "access_token": "short-lived", "expires_in": 1, "token_type": "Bearer",
        })
        client = self.client()

        client.upload_bytes(self.blob, "image/jpeg")
        client.upload_bytes(self.blob, "image/jpeg")

        self.assertEqual(2, len(self.google.token_requests))

    def test_a_rejected_access_token_is_refreshed_and_the_upload_retried(self):
        self.google.queue_error(UPLOAD_PATH, 401, "Invalid Credentials")
        client = self.client()

        token = client.upload_bytes(self.blob, "image/jpeg")

        self.assertEqual("upload-token-1", token)
        self.assertEqual(2, len(self.google.token_requests))
        self.assertEqual("Bearer access-2", self.google.upload_requests[1]["headers"]["authorization"])

    def test_a_revoked_refresh_token_raises_a_credentials_error(self):
        self.google.queue(TOKEN_PATH, 400, {"error": "invalid_grant",
                                            "error_description": "Token has been expired or revoked."})

        with self.assertRaises(gphotos.CredentialsError) as caught:
            self.client().upload_bytes(self.blob, "image/jpeg")

        self.assertIn("Token has been expired or revoked", str(caught.exception))

    def test_a_quota_error_is_retryable(self):
        self.google.queue_error(UPLOAD_PATH, 429, "Quota exceeded")

        with self.assertRaises(gphotos.GooglePhotosError) as caught:
            self.client().upload_bytes(self.blob, "image/jpeg")

        self.assertTrue(caught.exception.retryable)
        self.assertIn("Quota exceeded", str(caught.exception))

    def test_a_server_error_is_retryable(self):
        self.google.queue_error(UPLOAD_PATH, 503, "Backend Error")

        with self.assertRaises(gphotos.GooglePhotosError) as caught:
            self.client().upload_bytes(self.blob, "image/jpeg")

        self.assertTrue(caught.exception.retryable)

    def test_a_rejected_file_is_not_retryable(self):
        self.google.queue_error(UPLOAD_PATH, 400, "Failed to upload: unsupported file type")

        with self.assertRaises(gphotos.GooglePhotosError) as caught:
            self.client().upload_bytes(self.blob, "image/jpeg")

        self.assertFalse(caught.exception.retryable)
        self.assertIn("unsupported file type", str(caught.exception))

    def test_a_connection_failure_is_retryable(self):
        self.google.stop()

        with self.assertRaises(gphotos.GooglePhotosError) as caught:
            self.client().upload_bytes(self.blob, "image/jpeg")

        self.assertTrue(caught.exception.retryable)

    def test_redirects_are_not_followed(self):
        # Following this would hand the bearer token to whatever it points at.
        self.google.queue(UPLOAD_PATH, 302, b"", {"Location": "/login"})

        with self.assertRaises(gphotos.GooglePhotosError) as caught:
            self.client().upload_bytes(self.blob, "image/jpeg")

        self.assertFalse(caught.exception.retryable)
        self.assertEqual(1, len(self.google.upload_requests))

    # -- creating the media item -----------------------------------------
    def test_create_media_item_sends_the_upload_token_and_file_name(self):
        media_id = self.client().create_media_item("upload-token-1", "IMG_0001.jpg")

        self.assertEqual("media-1", media_id)
        request = self.google.create_requests[0]
        self.assertEqual("Bearer access-1", request["headers"]["authorization"])
        self.assertEqual("application/json", request["headers"]["content-type"])
        self.assertEqual(
            {
                "newMediaItems": [
                    {"simpleMediaItem": {"uploadToken": "upload-token-1",
                                         "fileName": "IMG_0001.jpg"}}
                ]
            },
            request["json"],
        )

    def test_create_media_item_adds_the_album_when_one_is_configured(self):
        self.client(album_id="album-42").create_media_item("upload-token-1", "IMG_0001.jpg")

        self.assertEqual("album-42", self.google.create_requests[0]["json"]["albumId"])

    def test_a_multi_status_response_with_a_created_item_is_a_success(self):
        self.google.queue(BATCH_CREATE_PATH, 207, {
            "newMediaItemResults": [
                {"uploadToken": "upload-token-1", "status": {"message": "Success"},
                 "mediaItem": {"id": "media-9"}}
            ]
        })

        self.assertEqual("media-9", self.client().create_media_item("upload-token-1", "a.jpg"))

    def test_an_internal_item_error_is_retryable(self):
        self.google.queue(BATCH_CREATE_PATH, 200, {
            "newMediaItemResults": [
                {"uploadToken": "upload-token-1", "status": {"code": 13, "message": "Internal error"}}
            ]
        })

        with self.assertRaises(gphotos.GooglePhotosError) as caught:
            self.client().create_media_item("upload-token-1", "a.jpg")

        self.assertTrue(caught.exception.retryable)
        self.assertIn("Internal error", str(caught.exception))

    def test_an_invalid_item_is_not_retryable(self):
        self.google.queue(BATCH_CREATE_PATH, 200, {
            "newMediaItemResults": [
                {"uploadToken": "upload-token-1", "status": {"code": 3, "message": "Invalid media item"}}
            ]
        })

        with self.assertRaises(gphotos.GooglePhotosError) as caught:
            self.client().create_media_item("upload-token-1", "a.jpg")

        self.assertFalse(caught.exception.retryable)

    def test_a_response_without_a_result_is_an_error(self):
        self.google.queue(BATCH_CREATE_PATH, 200, {})

        with self.assertRaises(gphotos.GooglePhotosError) as caught:
            self.client().create_media_item("upload-token-1", "a.jpg")

        self.assertFalse(caught.exception.retryable)


if __name__ == "__main__":
    unittest.main()
