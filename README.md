# ImgSync

Moves photos and videos from an Android user profile **without** Google
services to a VPS, which uploads them straight into Google Photos.

    googleless profile                VPS                      Google Photos
    ┌───────────────┐   upload    ┌──────────┐   Library API   ┌────────────────┐
    │ ImgSync       │ ──────────► │ imgsyncd │ ──────────────► │ Google Photos  │
    │ MediaStore    │             │  queue   │                │ (your account) │
    └───────────────┘             └──────────┘                └────────────────┘

Nothing has to run in the Google profile. The relay keeps each file only
until Google Photos confirms it, then deletes its copy.

## Server (VPS)

Python 3 standard library only — nothing to install, whether you run it in a
container or directly.

### Google Photos access

The relay uploads with the Google Photos Library API as *you*: the API has no
service accounts, so it needs an OAuth client and a refresh token for the
account whose library should receive the photos.

1. In the [Google Cloud console](https://console.cloud.google.com/) create a
   project and enable the **Photos Library API** (APIs & services → Library).
2. Configure the OAuth consent screen (APIs & services → OAuth consent
   screen): user type *External*, and add your Google account as a test user.
   While the publishing status is *Testing*, refresh tokens expire after
   **7 days**; set the status to *In production* for a token that lasts until
   you revoke it (Google will show an "unverified app" warning, which is fine
   for your own client).
3. APIs & services → Credentials → **Create credentials → OAuth client ID →
   Desktop app**. Copy the Client ID and the Client secret.
4. Run the consent helper on a machine with a browser:

   ```bash
   python3 server/gphotos_auth.py --client-id <id> --client-secret <secret>
   ```

   It prints a consent URL, waits for the redirect to `127.0.0.1` and prints
   the three `IMGSYNC_GOOGLE_*` values. From a headless VPS, forward the port
   first: `ssh -L 8765:127.0.0.1:8765 vps`, then add `--port 8765`. If you
   cannot forward a port, add `--paste`: nothing listens, the browser ends on
   `127.0.0.1` with a connection error, and you copy that URL from the address
   bar into the helper's prompt. The helper is also in the image:

   ```bash
   docker run --rm -p 127.0.0.1:8765:8765 --entrypoint python3 imgsync-relay:latest \
     /app/gphotos_auth.py --port 8765 --client-id <id> --client-secret <secret>
   ```
5. Put those values into `.env` (Docker Compose) or `/etc/imgsync.env`
   (systemd).

Only the `photoslibrary.appendonly` scope is requested: the relay can add
media, and it cannot read, list or delete anything in your library.

### Docker Compose

```bash
cp server/.env.example .env        # then edit it
docker compose up -d --build
docker compose ps                  # imgsync should show (healthy)
```

- The container runs as an unprivileged user, keeps its SQLite index and blobs
  in the `imgsync-data` volume, and publishes `127.0.0.1:8730` on the host only.
- `IMGSYNC_TOKEN` is optional. Leave it empty behind Cloudflare Access: the app
  authenticates with a Cloudflare service token, and the relay serves whatever
  Access forwards. Set it to a long random string only when nothing else is in
  front — the Android app does not send a bearer token.
- `IMGSYNC_REQUIRE_CLOUDFLARE=1` makes the relay reject requests without the
  `Cf-Access-Jwt-Assertion` header that Access adds to everything it forwards.
  It catches traffic that bypassed Access; it does not replace keeping the
  origin unreachable from the internet.
- TLS: `docker compose --profile tls up -d` adds a Caddy container that
  terminates HTTPS on 80/443 for `IMGSYNC_DOMAIN` and proxies to the relay.
  It gets a Let's Encrypt certificate on its own for a public domain, and uses
  its internal CA for `localhost`. The Caddyfile is baked into the image, so
  nothing is bind-mounted from the host. Or point your own nginx/Caddy at
  `127.0.0.1:8730`. None of this is needed when Cloudflare is the front door.
- Blobs are deleted once Google Photos has the file. Add
  `--keep-after-upload` to the container command if you want the VPS to keep a
  copy.

### Cloudflare Access

The app authenticates with a Cloudflare Access **service token** — a Client ID
and a Client Secret — on every request. Access checks it at the edge, and the
relay behind it needs no token of its own.

1. Zero Trust → **Access controls → Applications → Add an application →
   Self-hosted and private → Add public hostname**, with the same hostname you
   put in the app's *Server URL* (`photos.example.com`).
2. Add a policy whose action is **Service Auth**. An *Allow* policy would send
   the app to an identity-provider login page instead.
3. Zero Trust → **Access controls → Service credentials → Service Tokens →
   Create Service Token**. Copy the Client ID and the Client Secret; the secret
   is shown once.
4. Put both into the app.
5. Point Cloudflare at the relay. A Cloudflare Tunnel published application to
   `http://127.0.0.1:8730` is the simplest, because the origin then has no
   public port at all. With a proxied DNS record instead, firewall the origin
   so only Cloudflare can reach it.

Requests Access rejects never reach the relay; the app reports them as an
authentication failure ("check the Client ID and Client Secret"). Cloudflare
also caps the size of a single request body (100 MB on Free and Pro, 200 MB on
Business), so the app sends anything over 50 MiB in pieces and the relay puts
it back together.

### Without Docker (systemd)

```bash
sudo install -d /opt/imgsync /var/lib/imgsync
sudo cp server/imgsyncd.py server/gphotos.py /opt/imgsync/
sudo useradd --system --home /var/lib/imgsync --shell /usr/sbin/nologin imgsync
sudo chown -R imgsync:imgsync /var/lib/imgsync
sudo sh -c 'umask 077; printf "IMGSYNC_GOOGLE_CLIENT_ID=...\nIMGSYNC_GOOGLE_CLIENT_SECRET=...\nIMGSYNC_GOOGLE_REFRESH_TOKEN=...\nIMGSYNC_REQUIRE_CLOUDFLARE=1\n" > /etc/imgsync.env'
sudo cp server/imgsync.service /etc/systemd/system/
sudo systemctl daemon-reload && sudo systemctl enable --now imgsync
```

Behind Cloudflare Access that is the whole configuration. Without it, put
`IMGSYNC_TOKEN=$(openssl rand -hex 32)` in `/etc/imgsync.env` instead and
remember that the app no longer sends a token, so it cannot reach a relay that
requires one.

`imgsyncd` listens on 127.0.0.1:8730 and expects TLS from whatever is in front
(Cloudflare, or a reverse proxy), so photos and credentials never cross the
internet in the clear. Minimal Caddy config (`server/Caddyfile.example`), for
when Cloudflare is not the front door:

```
photos.example.com {
    reverse_proxy 127.0.0.1:8730
}
```

### API

With `IMGSYNC_TOKEN` set, all routes need `Authorization: Bearer <token>` (the
Android app does not send one). With no token the relay serves every request
that reaches it, which is the setup behind Cloudflare Access.

| Method | Path | Purpose |
| --- | --- | --- |
| `POST` | `/api/files` | Upload. Body is the raw file; metadata in headers: `X-Filename` (percent-encoded), `X-Mime-Type`, `X-Mtime-Sec`, `X-Date-Taken-Ms` (optional), `X-Device`. Requires `Content-Length`. → `201 {"id","duplicate":false}`, or `200 {"id","duplicate":true}` when the same checksum is already waiting or already in Google Photos |
| `GET` | `/api/files?state=pending\|uploaded\|failed\|all&limit=N` | Listing, oldest first; entries carry `attempts`, `error` and `google_media_id` |
| `POST` | `/api/confirmed` | Body `{"ids": [...]}` with at most 1000 relay ids → `{"confirmed": [...], "count": N}`: the subset Google Photos has confirmed (`uploaded` with a `google_media_id`). Pending, failed and unknown ids are left out. The app asks before it deletes anything from the phone, so nothing else counts. |
| `POST` | `/api/uploads` | Start a chunked upload for a file too large for one request body. JSON body `{"filename","mime_type","size","mtime_sec","date_taken_ms"?,"device"}` → `201 {"upload_id","received":0}` |
| `PUT` | `/api/uploads/<id>` | Send the next chunk. Body is the raw bytes (at most 64 MiB), `X-Chunk-Offset` says where they belong and must equal what the relay has → `200 {"received":N}`; a wrong offset is `409 {"received":N}` |
| `GET` | `/api/uploads/<id>` | How much the relay holds: `{"upload_id","received","size"}`, for resuming |
| `POST` | `/api/uploads/<id>/complete` | Once every byte is there: queues the file exactly like `POST /api/files` → `201 {"id","duplicate":false}` or `200 {"id","duplicate":true}`; `409` while bytes are missing |
| `GET` | `/api/stats` | `{"pending", "pending_bytes", "uploaded", "failed", "google_photos"}`; `google_photos` is `configured`, `missing` or `auth_failed` |
| `GET` | `/api/health` | `{"ok": true}` |

### What the relay does with a file

1. The upload is stored and queued (`pending`).
2. A single worker sends the bytes to Google, then creates the media item
   with the upload token. Google Photos has the file → `uploaded`, the blob is
   deleted.
3. Rate limits, quota errors and 5xx are retried with exponential backoff
   (30 s, 60 s, 120 s … up to an hour, 8 attempts).
4. Anything Google refuses for good (an unsupported file type, for instance)
   marks the file `failed` with Google's message. Its blob is **kept** so the
   file is not lost; requeue it after fixing the cause with
   `sqlite3 /var/lib/imgsync/index.db "UPDATE files SET state='pending', attempts=0, next_attempt_at=0 WHERE state='failed'"`.
5. If Google refuses the refresh token, nothing is uploaded and
   `/api/stats` reports `auth_failed`; run `gphotos_auth.py` again.

An index written by the older download-era relay is migrated on first start:
files it had marked delivered count as uploaded, and files still pending are
pushed to Google Photos.

A chunked upload is assembled on disk before it is queued. One that stops
halfway keeps its bytes for 24 hours, so the app can go on where it stopped;
after that the relay drops it and the app starts over.

## Android app

Build:

```bash
cd android
ANDROID_HOME=$HOME/Android/Sdk ./gradlew :app:assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

Install the APK in the **googleless profile** only (`adb install` while the
profile is active, or copy the APK and install it from the profile itself) and
set:

| Field | Value |
| --- | --- |
| Server URL | `https://photos.example.com` |
| Cloudflare Client ID | service token Client ID |
| Cloudflare Client Secret | service token Client Secret |
| Device name | e.g. `phone-nosync` |

The app scans MediaStore for images and videos it has not uploaded yet
(tracked per file size + modification time, so edits are re-sent), oldest
first, and streams them to the server. Nothing is filtered by folder or by
storage volume: the query runs against MediaStore's synthetic "external"
volume, which merges internal shared storage, the SD card and USB drives, so
`DCIM`, `Pictures`, `Movies`, `Download` and other apps' shared media (WhatsApp
and Telegram under `Android/media/...`) all go up. Only `Android/data` and
`Android/obb` are left out, because Android refuses to open those for other
apps. Media that MediaStore has not indexed (folders with a `.nomedia` file,
hidden folders) is invisible to any app and cannot be uploaded.

Press **Sync now**, or wait: a 15-minute periodic job runs whenever the
profile is active and has network. Large backlogs chain extra passes. The
status line shows what was sent and what the server reports about its queue
(`waiting` = not in Google Photos yet).

Files over 50 MiB are sent in 50 MiB pieces, because Cloudflare and most
proxies refuse a bigger request body: a 2 GB video never reaches the server in
one piece. The server keeps what it has, so a pass that is cut off — by a
dropped connection or by Android stopping the job — goes on where it stopped
on the next pass instead of starting over.

A **permanent status notification** stays in the shade: how many files Google
Photos has confirmed, how many are still waiting on the relay, and — when the
photo/video permission is granted — how many this device has not sent yet. It
is refreshed after every sync pass and at least every six hours, cannot be
swiped away, and needs the notification permission. Like syncing it only runs
while the profile is active.

**Delete uploaded media** frees the phone: it removes the files Google Photos
has confirmed, and only those. The app asks the server which of its uploads
Google Photos has (`POST /api/confirmed`), shows how many files and how much
space that is, and deletes them after you say so. Nothing is ever deleted in
the background, and nothing else goes: files not sent yet, files the relay is
still waiting to push, files Google refused, and files whose upload the server
cannot confirm all stay. Android shows its own confirmation before media that
other apps created is deleted; without that confirmation those files stay too.
Deleting is permanent on the phone — the copy in Google Photos is the one that
remains.

## Google Photos

- Uploads are stored in **original quality** and count toward your Google
  account storage.
- The API accepts photos up to 200 MB and videos up to 20 GB, in the formats
  listed in [Upload media](https://developers.google.com/photos/library/guides/upload-media#file-types-sizes).
  Anything else ends up `failed`.
- The relay sends each file to Google in one request, which for a multi-GB
  video takes minutes. If Google drops it, the file stays pending with a
  backoff and is sent again; its blob is kept until Google confirms it.
- Quota is 10,000 Library API requests per project per day (two per file:
  bytes, then media item). A big first sync can hit it; the relay backs off
  and the queue drains the next day.
- `IMGSYNC_GOOGLE_ALBUM_ID` adds every upload to an album as well as to the
  library. With the append-only scope that has to be an album this OAuth
  client created.
- The relay cannot delete anything. To remove a photo, delete it in Google
  Photos.
- The same bytes are uploaded once: a file whose checksum the relay already
  has pending or uploaded comes back as a duplicate and is not sent again.

## Limits worth knowing

- **Android freezes background users.** A profile that is not the active one
  does not run its apps, so nothing syncs while you are in another profile.
  Switch in and let the pass finish (or tap Sync now).
- **The relay is not a backup.** With the default settings it deletes each
  file as soon as Google Photos confirms it. The originals stay in the
  googleless profile until you delete them there, with *Delete uploaded media*
  or by hand.
- **The refresh token is the weak point.** It lives in the relay's
  environment, and whoever can read it can add photos to your library (and
  nothing else). Revoke it in your
  [Google account permissions](https://myaccount.google.com/permissions) if the
  VPS is compromised.
- **Full media access is required.** Android 14's "selected photos" grant is
  not enough for the uploader; choose "Allow all".
- **The Cloudflare Client Secret is stored in SharedPreferences**, unencrypted.
  Use a device screen lock, scope the service token to this one Access
  application, and revoke it in Zero Trust if a phone goes missing.
- **`http://` is accepted** for testing on a trusted network only; the app
  warns when you use it.
- Without Google Photos credentials the relay still accepts uploads and keeps
  them pending; the app says so in its status line.

## Tests

```bash
# relay server, Google Photos client and consent helper (Google is faked)
python3 -m unittest discover -s server/tests -t server

# Android core + HTTP client
cd android && ./gradlew :app:testDebugUnitTest

# end-to-end: real client code against a real imgsyncd. The relay runs without
# Google Photos credentials, as the unit tests do; the Cloudflare credentials
# are sent, not checked.
python3 server/imgsyncd.py --port 8730 --data-dir /tmp/imgsync-e2e &
cd android && ./gradlew :app:testDebugUnitTest --rerun-tasks \
  -PimgsyncE2eUrl=http://127.0.0.1:8730 \
  -PimgsyncE2eClientId=abc123.access -PimgsyncE2eClientSecret=secret

# ...or against the container
IMGSYNC_TOKEN= IMGSYNC_REQUIRE_CLOUDFLARE=0 docker compose up -d --build
cd android && ./gradlew :app:testDebugUnitTest --rerun-tasks \
  -PimgsyncE2eUrl=http://127.0.0.1:8730 \
  -PimgsyncE2eClientId=abc123.access -PimgsyncE2eClientSecret=secret

# the relay's own suite, run inside the image (root, because a bind mount from
# a mode-700 home directory is unreadable for the container user)
docker run --rm --user 0 --entrypoint python3 \
  -v "$PWD/server/tests:/app/tests:ro,z" imgsync-relay:latest \
  -m unittest discover -s tests -t .
```

The MediaStore, SQLite and WorkManager adapters are Android-framework code and
are covered by compilation and the APK build, not by JVM unit tests.
