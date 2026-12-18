# ImgSync

Moves photos and videos from an Android user profile **without** Google
services to a VPS, and back down into the profile **with** Google services, so
Google Photos can back them up.

    googleless profile                VPS                      Google profile
    ┌───────────────┐   upload    ┌──────────┐   download   ┌────────────────┐
    │ ImgSync       │ ──────────► │ imgsyncd │ ───────────► │ ImgSync        │
    │ (uploader)    │             │  relay   │              │ (downloader)   │
    │ MediaStore    │             └──────────┘              │ MediaStore     │
    └───────────────┘                                       └───────┬────────┘
                                                                    │ folder backup
                                                                    ▼
                                                            Google Photos

Android keeps every user profile isolated: the two profiles cannot see each
other's files, so the VPS is the bridge. One APK is installed in both
profiles; each one is set to *uploader* or *downloader*.

## Server (VPS)

Python 3 standard library only — nothing to install, whether you run it in a
container or directly.

### Docker Compose

```bash
cp server/.env.example .env        # then put a real token in it
docker compose up -d --build
docker compose ps                  # imgsync should show (healthy)
```

- The container runs as an unprivileged user, keeps its SQLite index and blobs
  in the `imgsync-data` volume, and publishes `127.0.0.1:8730` on the host only.
- `IMGSYNC_TOKEN` is required; Compose refuses to start without it. The same
  token goes into the Android app.
- TLS: `docker compose --profile tls up -d` adds a Caddy container that
  terminates HTTPS on 80/443 for `IMGSYNC_DOMAIN` and proxies to the relay.
  It gets a Let's Encrypt certificate on its own for a public domain, and uses
  its internal CA for `localhost`. The Caddyfile is baked into the image, so
  nothing is bind-mounted from the host. Or point your own nginx/Caddy at
  `127.0.0.1:8730`.
- Blobs are deleted once the Google profile acks delivery. Add
  `--keep-on-ack` to the container command if you want the VPS to keep a copy.

### Without Docker (systemd)

```bash
sudo install -d /opt/imgsync /var/lib/imgsync
sudo cp server/imgsyncd.py /opt/imgsync/
sudo useradd --system --home /var/lib/imgsync --shell /usr/sbin/nologin imgsync
sudo chown -R imgsync:imgsync /var/lib/imgsync
sudo sh -c 'umask 077; echo "IMGSYNC_TOKEN=$(openssl rand -hex 32)" > /etc/imgsync.env'
sudo cp server/imgsync.service /etc/systemd/system/
sudo systemctl daemon-reload && sudo systemctl enable --now imgsync
```

`imgsyncd` listens on 127.0.0.1:8730 and expects TLS from a reverse proxy, so
photos and the token never cross the internet in the clear. Minimal Caddy
config (`server/Caddyfile.example`):

```
photos.example.com {
    reverse_proxy 127.0.0.1:8730
}
```

### API

All routes need `Authorization: Bearer <token>`.

| Method | Path | Purpose |
| --- | --- | --- |
| `POST` | `/api/files` | Upload. Body is the raw file; metadata in headers: `X-Filename` (percent-encoded), `X-Mime-Type`, `X-Mtime-Sec`, `X-Date-Taken-Ms` (optional), `X-Device`. Requires `Content-Length`. → `201 {"id","duplicate":false}`, or `200 {"id","duplicate":true}` when the same checksum is already pending |
| `GET` | `/api/files?state=pending\|delivered\|all&limit=N` | Listing, oldest first |
| `GET` | `/api/files/<id>/content` | Download bytes (`X-Sha256` header) |
| `POST` | `/api/files/<id>/ack` | Mark delivered; optional body `{"delete": false}` keeps the blob |
| `GET` | `/api/stats` | `{"pending", "pending_bytes", "delivered"}` |
| `GET` | `/api/health` | `{"ok": true}` |

## Android app

Build:

```bash
cd android
ANDROID_HOME=$HOME/Android/Sdk ./gradlew :app:assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

Install the same APK in **both** profiles (`adb install` while the profile is
active, or copy the APK and install it from the profile itself).

In each profile open ImgSync and set:

| Field | Googleless profile | Google profile |
| --- | --- | --- |
| Mode | Uploader | Downloader |
| Server URL | `https://photos.example.com` | same |
| Token | from `/etc/imgsync.env` | same |
| Device name | e.g. `phone-nosync` | e.g. `phone-google` |
| Download folder | – | `DCIM/Camera` (default) |

The mode is pre-selected on first launch from whether Play Services is
installed, so check it matches the profile you are in.

Uploader: scans MediaStore for images and videos it has not uploaded yet
(tracked per file size + modification time, so edits are re-sent), oldest
first, and streams them to the server. App-private media under `Android/` is
skipped.

Downloader: pulls everything pending, verifies the SHA-256 against the
server's value, writes it into shared storage through MediaStore with the
original name and capture date, then acks so the server can drop it.

Press **Sync now**, or wait: a 15-minute periodic job runs whenever the
profile is active and has network. Large backlogs chain extra passes.

### Google Photos

Files land in `DCIM/Camera` by default, which Google Photos backs up without
extra setup. If you pick another folder, enable it once in Google Photos:
*Library → Photos on device → Manage folder settings → <folder> → Back up*.
Images go under `Pictures/<name>` and videos under `Movies/<name>`, because
MediaStore only accepts those roots.

## Limits worth knowing

- **Android freezes background users.** A profile that is not the active one
  does not run its apps, so nothing syncs while you are in the other profile.
  Switch in, let the pass finish (or tap Sync now), switch back.
- **The relay is not a backup.** With the default settings the server deletes
  each file after the Google profile confirms it. The originals stay in the
  googleless profile until you delete them there.
- **Full media access is required.** Android 14's "selected photos" grant is
  not enough for the uploader; choose "Allow all".
- **The token is stored in SharedPreferences**, unencrypted. Use a device
  screen lock; do not reuse a valuable password as the token.
- **`http://` is accepted** for testing on a trusted network only; the app
  warns when you use it.
- If the app is killed between writing a file and recording it, the next run
  stores that file a second time (MediaStore renames it `(1)`). Nothing is
  lost, but you may see a duplicate in Google Photos.

## Tests

```bash
# relay server
python3 -m unittest discover -s server/tests -t server

# Android core + HTTP client
cd android && ./gradlew :app:testDebugUnitTest

# end-to-end: real client code against a real imgsyncd
python3 server/imgsyncd.py --port 8730 --data-dir /tmp/imgsync-e2e --token secret &
cd android && ./gradlew :app:testDebugUnitTest \
  -PimgsyncE2eUrl=http://127.0.0.1:8730 -PimgsyncE2eToken=secret

# ...or against the container
IMGSYNC_TOKEN=secret docker compose up -d --build
cd android && ./gradlew :app:testDebugUnitTest \
  -PimgsyncE2eUrl=http://127.0.0.1:8730 -PimgsyncE2eToken=secret

# the relay's own suite, run inside the image (root, because a bind mount from
# a mode-700 home directory is unreadable for the container user)
docker run --rm --user 0 --entrypoint python3 \
  -v "$PWD/server/tests:/app/tests:ro,z" imgsync-relay:latest \
  -m unittest discover -s tests -t .
```

The MediaStore, SQLite and WorkManager adapters are Android-framework code and
are covered by compilation and the APK build, not by JVM unit tests.
