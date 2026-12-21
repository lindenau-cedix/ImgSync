#!/usr/bin/env python3
"""One-time Google consent for imgsyncd: prints a refresh token.

Runs the OAuth 2.0 flow for desktop apps (PKCE, loopback redirect) against
the Google Photos Library API and asks for the `photoslibrary.appendonly`
scope only. Run it on a machine with a browser:

    python3 server/gphotos_auth.py --client-id ... --client-secret ...

It prints a consent URL, waits for Google to redirect back to
http://127.0.0.1:<port>, exchanges the code and prints the values for the
relay's IMGSYNC_GOOGLE_* environment variables.

Standard library only.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import secrets
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import webbrowser
from http.server import BaseHTTPRequestHandler, HTTPServer

import gphotos

AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
DEFAULT_PASTE_PORT = 8765


class ConsentError(Exception):
    """Google refused the consent or the code exchange."""


def new_code_verifier() -> str:
    """A fresh PKCE code verifier (43-128 unreserved characters)."""
    return secrets.token_urlsafe(64)


def code_challenge(verifier: str) -> str:
    digest = hashlib.sha256(verifier.encode("ascii")).digest()
    return base64.urlsafe_b64encode(digest).rstrip(b"=").decode("ascii")


def build_auth_url(client_id: str, redirect_uri: str, verifier: str, state: str) -> str:
    query = urllib.parse.urlencode(
        {
            "client_id": client_id,
            "redirect_uri": redirect_uri,
            "response_type": "code",
            "scope": gphotos.APPENDONLY_SCOPE,
            "access_type": "offline",
            "prompt": "consent",
            "code_challenge": code_challenge(verifier),
            "code_challenge_method": "S256",
            "state": state,
        }
    )
    return f"{AUTH_URL}?{query}"


class _CallbackHandler(BaseHTTPRequestHandler):
    server_version = "imgsync-consent/1.0"
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):  # noqa: A002 - stdlib signature
        pass

    def do_GET(self) -> None:  # noqa: N802 - stdlib signature
        listener = self.server.listener  # type: ignore[attr-defined]
        query = parse_query(self.path)
        error = query.get("error")
        code = query.get("code")
        state = query.get("state")

        if error:
            listener.result = ("error", error)
            self._respond(400, f"Google did not grant access: {error}. "
                               "You can close this tab.")
        elif not code or state != listener.expected_state:
            self._respond(400, "This response does not belong to the consent "
                               "request that is waiting. You can close this tab.")
        else:
            listener.result = ("code", code)
            self._respond(200, "Done. You can close this tab and go back to "
                               "the terminal.")

    def _respond(self, status: int, message: str) -> None:
        body = (
            "<!doctype html><html><head><meta charset='utf-8'>"
            "<title>ImgSync</title></head><body><p>"
            f"{message}</p></body></html>"
        ).encode()
        self.send_response(status)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def parse_query(path: str) -> dict:
    query = urllib.parse.parse_qs(urllib.parse.urlsplit(path).query)
    return {key: values[0] for key, values in query.items() if values}


class LoopbackListener:
    """Accepts the single redirect Google sends to http://127.0.0.1:<port>."""

    def __init__(self, port: int = 0) -> None:
        self._server = HTTPServer(("127.0.0.1", port), _CallbackHandler)
        self._server.listener = self  # type: ignore[attr-defined]
        self.expected_state: str | None = None
        self.result: tuple[str, str] | None = None

    @property
    def redirect_uri(self) -> str:
        return f"http://127.0.0.1:{self._server.server_address[1]}"

    def wait_for_code(self, state: str, timeout: float = 300.0) -> str:
        """Blocks until Google redirects back with the code, or time runs out."""
        self.expected_state = state
        self.result = None
        deadline = time.monotonic() + timeout
        while self.result is None:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError(
                    f"no response at {self.redirect_uri} within {timeout:g} seconds"
                )
            self._server.timeout = remaining
            self._server.handle_request()
        kind, value = self.result
        if kind == "error":
            raise ConsentError(f"Google did not grant access: {value}")
        return value

    def close(self) -> None:
        self._server.server_close()


def exchange_code(
    client_id: str,
    client_secret: str,
    code: str,
    verifier: str,
    redirect_uri: str,
    *,
    token_url: str = gphotos.TOKEN_URL,
    timeout: float = 60.0,
) -> dict:
    """Exchanges an authorization code for tokens; returns Google's JSON."""
    form = urllib.parse.urlencode(
        {
            "client_id": client_id,
            "client_secret": client_secret,
            "code": code,
            "code_verifier": verifier,
            "grant_type": "authorization_code",
            "redirect_uri": redirect_uri,
        }
    ).encode()
    request = urllib.request.Request(
        token_url, data=form, method="POST",
        headers={"Content-Type": "application/x-www-form-urlencoded"},
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            status, body = response.status, response.read()
    except urllib.error.HTTPError as error:
        try:
            status, body = error.code, error.read()
        finally:
            error.close()
    except (urllib.error.URLError, OSError) as error:
        raise ConsentError(f"could not reach Google's token endpoint: {error}") from error

    try:
        payload = json.loads(body)
    except ValueError:
        payload = {}
    if status != 200:
        detail = payload.get("error_description") or payload.get("error") or body.decode(
            errors="replace"
        )[:200]
        raise ConsentError(f"Google refused the authorization code (HTTP {status}): {detail}")
    if not payload.get("refresh_token"):
        raise ConsentError(
            "Google returned no refresh token; run the consent again and make "
            "sure the account grants access"
        )
    return payload


def parse_redirect(pasted: str, state: str) -> str:
    """Reads the authorization code out of the URL the browser ended up on.

    Used by --paste, where nothing listens on the loopback port: the browser
    shows a connection error there, and the address bar still holds the
    redirect with the code.
    """
    text = pasted.strip()
    if "://" in text:
        parts = urllib.parse.urlsplit(text)
        if parts.scheme != "http" or parts.hostname not in ("127.0.0.1", "::1"):
            raise ConsentError(
                "that is not a redirect to 127.0.0.1; copy the whole URL from "
                "the browser's address bar"
            )
        query = urllib.parse.parse_qs(parts.query)
    else:
        query = urllib.parse.parse_qs(text)
    error = query.get("error", [None])[0]
    if error:
        raise ConsentError(f"Google did not grant access: {error}")
    code = query.get("code", [None])[0]
    if not code:
        raise ConsentError(
            "that URL carries no authorization code; copy the whole URL from "
            "the browser's address bar"
        )
    if query.get("state", [None])[0] != state:
        raise ConsentError(
            "that URL belongs to a different consent request (state mismatch); "
            "open the URL this run printed and try again"
        )
    return code


def _print_tokens(client_id: str, client_secret: str, tokens: dict) -> None:
    print("\nAdd these to the relay's environment:\n")
    print(f"IMGSYNC_GOOGLE_CLIENT_ID={client_id}")
    print(f"IMGSYNC_GOOGLE_CLIENT_SECRET={client_secret}")
    print(f"IMGSYNC_GOOGLE_REFRESH_TOKEN={tokens['refresh_token']}")


def _paste_flow(args) -> int:
    """For when the browser is on another machine: nothing listens here."""
    port = args.port or DEFAULT_PASTE_PORT
    redirect_uri = f"http://127.0.0.1:{port}"
    verifier = new_code_verifier()
    state = secrets.token_urlsafe(16)
    url = build_auth_url(args.client_id, redirect_uri, verifier, state)
    print("Open this URL in a browser, pick the Google account whose Photos\n"
          "library should receive the uploads and grant access:\n")
    print(url + "\n")
    print(f"The browser will then end up on {redirect_uri} with a connection\n"
          "error. That is expected: nothing is listening there. Copy the whole\n"
          "URL from the address bar and paste it here.\n")
    try:
        code = parse_redirect(input("Redirected URL: "), state)
        tokens = exchange_code(
            args.client_id, args.client_secret, code, verifier, redirect_uri
        )
    except (ConsentError, EOFError, KeyboardInterrupt) as error:
        print(f"error: {error or 'aborted'}", file=sys.stderr)
        return 1
    _print_tokens(args.client_id, args.client_secret, tokens)
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Obtain a Google Photos refresh token for imgsyncd"
    )
    parser.add_argument("--client-id", default=os.environ.get("IMGSYNC_GOOGLE_CLIENT_ID", ""))
    parser.add_argument("--client-secret",
                        default=os.environ.get("IMGSYNC_GOOGLE_CLIENT_SECRET", ""))
    parser.add_argument("--port", type=int, default=0,
                        help="loopback port to listen on; 0 picks a free one")
    parser.add_argument("--timeout", type=float, default=300.0,
                        help="seconds to wait for the redirect")
    parser.add_argument("--no-browser", action="store_true",
                        help="only print the consent URL")
    parser.add_argument("--paste", action="store_true",
                        help="do not listen for the redirect: the browser will show "
                             "a connection error on 127.0.0.1, paste that URL here")
    args = parser.parse_args(argv)
    if not args.client_id or not args.client_secret:
        parser.error("--client-id and --client-secret are required "
                     "(or IMGSYNC_GOOGLE_CLIENT_ID / IMGSYNC_GOOGLE_CLIENT_SECRET)")
    if args.paste:
        return _paste_flow(args)

    verifier = new_code_verifier()
    state = secrets.token_urlsafe(16)
    listener = LoopbackListener(port=args.port)
    try:
        url = build_auth_url(args.client_id, listener.redirect_uri, verifier, state)
        print("Open this URL in a browser, pick the Google account whose Photos\n"
              "library should receive the uploads and grant access:\n")
        print(url + "\n")
        if not args.no_browser:
            try:
                webbrowser.open(url)
            except Exception:  # no browser here: the printed URL is enough
                pass
        print(f"Waiting for Google to redirect back to {listener.redirect_uri} ...")
        code = listener.wait_for_code(state, timeout=args.timeout)
        tokens = exchange_code(
            args.client_id, args.client_secret, code, verifier, listener.redirect_uri
        )
    except (ConsentError, TimeoutError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 1
    finally:
        listener.close()

    _print_tokens(args.client_id, args.client_secret, tokens)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
