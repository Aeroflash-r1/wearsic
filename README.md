# Wearsic

Wearsic plays YouTube audio on a Wear OS watch. The watch never talks to
YouTube itself. It talks to a small server you run at home, on a phone or a
Linux box, so there is no hosted service in the middle and nothing to
subscribe to. The interface is made for round 40 to 44 mm screens.

The app is Apache-2.0; the server is GPL-3.0 (it bundles the GPLv3 NewPipeExtractor).

## Getting started

Set up the server first. In Termux (use the F-Droid build) or on any Linux
machine:

```bash
curl -fsSL https://aeroflash-r1.github.io/wearsic/install | bash
```

The short link is a tiny launcher that runs
[`install.sh`](https://github.com/Aeroflash-r1/wearsic/blob/main/install.sh)
from `main` (raw fallback:
`https://raw.githubusercontent.com/Aeroflash-r1/wearsic/main/install.sh`).

The script installs Java and the other tools it needs, downloads the latest
signed release, adds the `wearsic` command to your PATH, writes a config with
a generated API key, and starts the server. The first run takes a few
minutes.

```bash
wearsic url
```

That prints the LAN address and API key for the watch.

Grab `Wearsic-v1.0.17.apk` from the
[latest release](https://github.com/Aeroflash-r1/wearsic/releases/latest) and
install it with `wearsic sideload v1.0.17` or `adb install -r`. Then open the
app, go to Settings → Server URL / API key, and enter both values.

Typing all that on a watch is no fun, so `wearsic pair` sends the address +
key over adb instead (`wearsic connect` finds the watch over wireless
debugging first). The watch opens its Settings with the server applied and
confirms "Paired with server". Debug and minified side-by-side builds
(`com.wearsic.app.test` / `.minified`) are detected automatically, and a
keyless LAN server pairs too. `wearsic pair --reverse` uses
`adb reverse tcp:<port> tcp:<port>` when the watch cannot reach the phone's
Wi-Fi address. Watch pairing was added in v1.0.0.

Without the Wearsic CLI, any machine with adb can do the same:

```bash
scripts/pair-watch-adb.sh http://192.168.1.20:8080 <api-key>   # or --reverse
# or the raw deep link:
adb shell am start -a android.intent.action.VIEW \
  -d 'wearsic://setup?url=http%3A%2F%2F192.168.1.20%3A8080&key=<api-key>'
```

To make the watch work away from home, run a tunnel (`wearsic cloudflare`
on the server prints a permanent HTTPS address) and add that address as a
server profile in the watch's Settings. The server exposes the recorded
address at `GET /api/tunnel` (key-gated). `scripts/get-cloudflared.sh`
downloads the pinned `cloudflared` binary for the current host into
`dist/tools/` if you want to pre-provision it; `wearsic cloudflare`
downloads its own copy when needed.

If you'd rather not pipe a script into bash, download the single-file bundle
`wearsic-server-v1.0.17.sh` from the same release, make it executable, and run
it with the `install` argument. It does the same thing.

Prefer Docker (any Linux box, NAS, or Raspberry Pi)?

```bash
echo "WEARSIC_API_KEY=$(openssl rand -hex 24)" > .env   # once — compose requires it
docker compose up -d --build
```

That builds the engine image (Java + ffmpeg included, digest-pinned bases,
engine runs as an unprivileged user) and starts it on port 8080 with
persistent data and engine volumes — no Java/dependency wrangling. Signed
auto-updates stay on (staged releases apply at boot, just like the Termux
self-heal path); rebuild the image only to pin or downgrade. Then open
`http://<host>:8080/setup` for the guided setup (YouTube Music cookie +
watch pairing) using the key from `.env`.

To check that the server is alive:

```bash
curl http://localhost:8080/health
```

```json
{ "status": "ok", "version": "1.0.17", "serverName": "Wearsic Engine" }
```

The real response carries more fields (extraction health, update state,
latency), so the snippet above is trimmed. When `WEARSIC_API_KEY` is set, an
unauthenticated caller only gets `{"status":"ok"}`.

## Features

- **Home**: a hero card that turns into the current track, shortcuts to
  downloads, playlists, albums and artists, and shuffle over your favorites.
- **Search**: tracks, suggestions and album search against the server.
- **Mix**: picks based on what you've been playing. Refresh gives you a
  different set, and Show more pages through the results.
- **Albums & Artists**: search, plus an "Albums for you" shelf and artist
  pages with their catalog.
- **Library**: playlists, favorites and downloads in one place.
- **Queue**: drag to reorder, clear without losing the current song, radio
  appends instead of replacing.
- **Now Playing**: progress ring around the disc, plain prev/next, a
  side volume bar (bezel/crown works too), synced lyrics you can tap to seek.
- **Account**: optional YouTube Music sign-in for liked songs, the home
  feed, mixes and playlists.
- **Listening sync** (opt-in): real plays, watch time and skips are reported
  back to YouTube Music through the server, so recommendations learn from
  what you actually listen to.
- **Themes**: dark OLED by default ("Aurora Nocturne"), an optional white
  theme, and a black and glossy grey surface style in Settings. Type is set
  in Plus Jakarta Sans, Outfit and JetBrains Mono.
- **Offline**: downloaded tracks play without a connection.

## Screenshots

![Home](docs/screenshots/01-home.png) ![Home with Now Playing card](docs/screenshots/02-home-now-playing.png)
![Now Playing](docs/screenshots/03-now-playing.png) ![Search](docs/screenshots/04-search.png)
![Albums](docs/screenshots/05-albums.png) ![Downloads](docs/screenshots/06-downloads.png) ![Lyrics](docs/screenshots/07-lyrics.png)

Home, Home with the current track, Now Playing, Search, Albums, Downloads and
Lyrics, captured on a 480×480 watch.

## How it fits together

```
Wear OS app (Compose, Media3, Room, DataStore)
        │  /api/* (search, stream, favorites, playlists, lyrics…)
        ▼
Self-hosted server (Ktor, NewPipeExtractor, SQLite)
        │
        ▼
YouTube / YouTube Music
```

The app is in `app/` (Compose, Wear Compose Material3, Media3/ExoPlayer). The
server is in `wearsic-server/` (Ktor, NewPipeExtractor, SQLite JDBC). There's
an optional AI re-ranker for "Made for you" that works with any
OpenAI-compatible provider. It stays off unless you configure it.

## Listening history (opt-in)

YouTube Music recommendations improve from real listening, not only likes.
When this is enabled, the watch reports the true ExoPlayer position to the
server, and the server registers the play and sends watch-time pings to
YouTube with your existing account cookie.

- **Off by default.** Server: `WEARSIC_SEND_HISTORY=1` (full), `start_only`
  (register the play only, for a first history check), or `dry` (build and
  log the requests, send nothing). Watch: Settings → "Listening sync".
- Both gates must be on. The watch toggle controls event reporting, and the
  server env decides whether anything is forwarded to YouTube.
- Only real data goes out. Positions come from Media3, seeks, pauses and
  skips shape the reported ranges, and a completed play is reported as such.
- The server queues events durably (state dir), retries with backoff, and
  drops anything older than 24 h. Sends are serialized and never touch the
  audio path.
- Watch to server API: `POST /history/start`, `POST /history/progress`,
  `POST /history/end`, `GET /history/status` (same `X-Wearsic-Key` auth as
  the rest of the API).

This uses YouTube's private playback-tracking endpoints, which can change
without notice. See `VERIFY.md` for how to confirm it works on your account.

## Build

```bash
./gradlew :app:assembleDebug           # app APK
./gradlew :wearsic-server:installDist  # server distribution
./gradlew :app:testDebugUnitTest :wearsic-server:test
```

## Releases

The repository currently carries the tags `v1.0.0` through `v1.0.17`.
Pushing a new tag runs the release workflow:

```bash
git tag v1.0.17 && git push origin v1.0.17
```

A release publishes `Wearsic-v<tag>.apk` (plus `.sha256`) and the server
archive:

```
WEARSIC_ZIP_URL=https://github.com/Aeroflash-r1/wearsic/releases/download/v1.0.17/wearsic-server-termux-v1.0.17.zip
```

There is also a single-file server bundle with the same version in its name.
The updater and these docs refer to those exact asset names, so don't rename
them.

## Docs

[API contract](API_CONTRACT.md) · [Termux server guide](TERMUX_SERVER_GUIDE.md)
· [Server README](wearsic-server/README.md) · [Contributing](CONTRIBUTING.md)

Legal and community: [Terms of Service](TERMS_OF_SERVICE.md) ·
[Privacy Policy](PRIVACY_POLICY.md) · [Code of Conduct](CODE_OF_CONDUCT.md) ·
[Security](SECURITY.md).

## Changelog

See [CHANGELOG.md](CHANGELOG.md).

## License

The Wearsic app is Apache-2.0. The server is GPL-3.0 because it
bundles the GPLv3 NewPipeExtractor. Third-party licenses are listed
in [NOTICE](NOTICE).

Built with vibe coding.
