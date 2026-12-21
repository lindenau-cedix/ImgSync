"""Tests for the one-time Google consent helper.

Run from the repo root:
    python3 -m unittest discover -s server/tests -t server -v
"""

import base64
import contextlib
import hashlib
import io
import os
import re
import sys
import threading
import unittest
import urllib.error
import urllib.parse
import urllib.request
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import gphotos  # noqa: E402
import gphotos_auth  # noqa: E402
from tests.fake_google import TOKEN_PATH, FakeGoogle  # noqa: E402


class ConsentUrlTest(unittest.TestCase):
    def setUp(self):
        self.verifier = gphotos_auth.new_code_verifier()
        self.state = "state-123"

    def url(self, redirect_uri="http://127.0.0.1:8765"):
        return gphotos_auth.build_auth_url("client-id", redirect_uri, self.verifier, self.state)

    def params(self):
        return {k: v[0] for k, v in urllib.parse.parse_qs(urllib.parse.urlsplit(self.url()).query).items()}

    def test_the_url_points_at_googles_authorization_endpoint(self):
        self.assertEqual(
            "https://accounts.google.com/o/oauth2/v2/auth",
            urllib.parse.urlsplit(self.url()).scheme + "://" + urllib.parse.urlsplit(self.url()).netloc
            + urllib.parse.urlsplit(self.url()).path,
        )

    def test_the_url_asks_for_append_only_offline_access(self):
        params = self.params()

        self.assertEqual("client-id", params["client_id"])
        self.assertEqual("code", params["response_type"])
        self.assertEqual(gphotos.APPENDONLY_SCOPE, params["scope"])
        self.assertEqual("offline", params["access_type"])
        self.assertEqual("consent", params["prompt"])
        self.assertEqual("http://127.0.0.1:8765", params["redirect_uri"])
        self.assertEqual(self.state, params["state"])

    def test_the_code_challenge_is_the_sha256_of_the_verifier(self):
        params = self.params()

        expected = base64.urlsafe_b64encode(
            hashlib.sha256(self.verifier.encode("ascii")).digest()
        ).rstrip(b"=").decode("ascii")
        self.assertEqual("S256", params["code_challenge_method"])
        self.assertEqual(expected, params["code_challenge"])

    def test_the_verifier_is_long_enough_for_pkce(self):
        self.assertGreaterEqual(len(self.verifier), 43)
        self.assertLessEqual(len(self.verifier), 128)
        self.assertNotEqual(self.verifier, gphotos_auth.new_code_verifier())


class LoopbackListenerTest(unittest.TestCase):
    def setUp(self):
        self.listener = gphotos_auth.LoopbackListener(port=0)

    def tearDown(self):
        self.listener.close()

    def get(self, query):
        try:
            with urllib.request.urlopen(self.listener.redirect_uri + query, timeout=5) as response:
                return response.read()
        except urllib.error.HTTPError as error:
            error.close()
            raise

    def test_the_redirect_uri_is_a_loopback_address(self):
        self.assertRegex(self.listener.redirect_uri, r"^http://127\.0\.0\.1:\d+$")

    def test_the_code_comes_back_from_the_redirect(self):
        result = {}

        def wait():
            result["code"] = self.listener.wait_for_code("state-123", timeout=10)

        thread = threading.Thread(target=wait)
        thread.start()
        # Give the listener a moment to start waiting before redirecting.
        self.get("/?code=4/abc&state=state-123")
        thread.join(timeout=10)

        self.assertEqual("4/abc", result["code"])

    def test_a_redirect_with_the_wrong_state_is_ignored(self):
        result = {}

        def wait():
            result["code"] = self.listener.wait_for_code("state-123", timeout=10)

        thread = threading.Thread(target=wait)
        thread.start()
        with self.assertRaises(urllib.error.HTTPError):
            self.get("/?code=evil&state=other")
        self.get("/?code=4/abc&state=state-123")
        thread.join(timeout=10)

        self.assertEqual("4/abc", result["code"])

    def test_a_refused_consent_is_reported(self):
        result = {}

        def wait():
            try:
                self.listener.wait_for_code("state-123", timeout=10)
            except gphotos_auth.ConsentError as error:
                result["error"] = str(error)

        thread = threading.Thread(target=wait)
        thread.start()
        with self.assertRaises(urllib.error.HTTPError):
            self.get("/?error=access_denied")
        thread.join(timeout=10)

        self.assertIn("access_denied", result["error"])

    def test_waiting_times_out(self):
        with self.assertRaises(TimeoutError):
            self.listener.wait_for_code("state-123", timeout=0.2)


class ParseRedirectTest(unittest.TestCase):
    """The URL a browser ends up on when nothing listens on the loopback port."""

    def test_the_code_is_taken_from_the_redirect_url(self):
        code = gphotos_auth.parse_redirect(
            "http://127.0.0.1:8765/?code=4%2Fabc&state=state-123", "state-123"
        )

        self.assertEqual("4/abc", code)

    def test_a_bare_query_string_is_accepted(self):
        self.assertEqual("4/abc", gphotos_auth.parse_redirect("code=4/abc&state=s", "s"))

    def test_a_redirect_with_another_state_is_refused(self):
        with self.assertRaises(gphotos_auth.ConsentError) as caught:
            gphotos_auth.parse_redirect("http://127.0.0.1:8765/?code=4/abc&state=other", "state-123")

        self.assertIn("state", str(caught.exception))

    def test_a_refused_consent_is_reported(self):
        with self.assertRaises(gphotos_auth.ConsentError) as caught:
            gphotos_auth.parse_redirect("http://127.0.0.1:8765/?error=access_denied", "state-123")

        self.assertIn("access_denied", str(caught.exception))

    def test_a_redirect_without_a_code_is_refused(self):
        with self.assertRaises(gphotos_auth.ConsentError):
            gphotos_auth.parse_redirect("http://127.0.0.1:8765/", "state-123")

    def test_a_url_that_is_not_a_loopback_redirect_is_refused(self):
        with self.assertRaises(gphotos_auth.ConsentError) as caught:
            gphotos_auth.parse_redirect("https://example.com/?code=4/abc&state=state-123", "state-123")

        self.assertIn("127.0.0.1", str(caught.exception))


class PasteFlowTest(unittest.TestCase):
    """--paste: the helper is on another machine than the browser."""

    def run_paste(self, *argv, paste=None):
        out = io.StringIO()
        calls: dict = {}

        def fake_input(prompt=""):
            url = re.search(r"https://accounts\.google\.com/o/oauth2/v2/auth\?\S+", out.getvalue())
            state = urllib.parse.parse_qs(urllib.parse.urlsplit(url.group(0)).query)["state"][0]
            return paste(state) if paste else f"http://127.0.0.1:8765/?code=4/abc&state={state}"

        def fake_exchange(client_id, client_secret, code, verifier, redirect_uri, **kwargs):
            calls["exchange"] = (client_id, client_secret, code, redirect_uri)
            return {"refresh_token": "1//refresh"}

        with contextlib.redirect_stdout(out), \
                mock.patch("builtins.input", fake_input), \
                mock.patch.object(gphotos_auth, "exchange_code", fake_exchange), \
                mock.patch.object(gphotos_auth, "LoopbackListener",
                                  side_effect=AssertionError("must not listen in paste mode")):
            code = gphotos_auth.main(
                ["--paste", "--client-id", "cid", "--client-secret", "csecret", *argv]
            )
        return code, calls, out.getvalue()

    def test_the_pasted_url_completes_the_consent(self):
        code, calls, out = self.run_paste()

        self.assertEqual(0, code)
        self.assertEqual(("cid", "csecret", "4/abc", "http://127.0.0.1:8765"), calls["exchange"])
        self.assertIn("IMGSYNC_GOOGLE_REFRESH_TOKEN=1//refresh", out)
        self.assertIn("redirect_uri=http%3A%2F%2F127.0.0.1%3A8765", out)

    def test_the_port_can_be_chosen(self):
        _, calls, out = self.run_paste("--port", "9000", paste=lambda state:
                                       f"http://127.0.0.1:9000/?code=4/abc&state={state}")

        self.assertEqual("http://127.0.0.1:9000", calls["exchange"][3])

    def test_a_url_with_another_state_is_refused(self):
        code, calls, _ = self.run_paste(paste=lambda state: "http://127.0.0.1:8765/?code=4/abc&state=other")

        self.assertEqual(1, code)
        self.assertNotIn("exchange", calls)


class ExchangeTest(unittest.TestCase):
    def setUp(self):
        self.google = FakeGoogle()

    def tearDown(self):
        self.google.stop()

    def exchange(self):
        return gphotos_auth.exchange_code(
            "client-id",
            "client-secret",
            "4/abc",
            "verifier",
            "http://127.0.0.1:8765",
            token_url=self.google.token_url,
        )

    def test_the_code_is_exchanged_for_a_refresh_token(self):
        self.google.queue(TOKEN_PATH, 200, {
            "access_token": "access", "expires_in": 3600, "token_type": "Bearer",
            "refresh_token": "1//refresh",
        })

        tokens = self.exchange()

        self.assertEqual("1//refresh", tokens["refresh_token"])
        form = self.google.token_requests[0]["form"]
        self.assertEqual("authorization_code", form["grant_type"])
        self.assertEqual("4/abc", form["code"])
        self.assertEqual("verifier", form["code_verifier"])
        self.assertEqual("client-id", form["client_id"])
        self.assertEqual("client-secret", form["client_secret"])
        self.assertEqual("http://127.0.0.1:8765", form["redirect_uri"])

    def test_a_refused_exchange_reports_what_google_said(self):
        self.google.queue(TOKEN_PATH, 400, {"error": "invalid_grant",
                                            "error_description": "Bad Request"})

        with self.assertRaises(gphotos_auth.ConsentError) as caught:
            self.exchange()

        self.assertIn("Bad Request", str(caught.exception))

    def test_a_response_without_a_refresh_token_is_an_error(self):
        self.google.queue(TOKEN_PATH, 200, {"access_token": "access", "expires_in": 3600})

        with self.assertRaises(gphotos_auth.ConsentError):
            self.exchange()


if __name__ == "__main__":
    unittest.main()
