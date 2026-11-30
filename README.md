# Wearsic — Wear OS music app

**Wearsic** is a lightweight music-streaming app for Wear OS smartwatches
(optimized for round faces, 40–44 mm). Audio is streamed from YouTube
through a **self-hosted server** that you run on a phone or any Linux
machine — no cloud service, no subscription.

- App: Apache-2.0 (see [LICENSE](LICENSE))
- Server: GPL-3.0-only (see [wearsic-server/LICENSE](wearsic-server/LICENSE))

## Quick start

**The whole setup is one line — in Termux (or any Linux box):**

```bash
curl -fsSL https://raw.githubusercontent.com/Aeroflash-r1/wearsic/main/install.sh | bash
```

That single command does everything:

- installs the dependencies (Java, curl, unzip, openssl)
- downloads the latest **verified** release (checksum + signature checked)
- installs the `wearsic` command
- creates your config and auto-generates your API key
- starts the server

Then just two more:

```bash
wearsic url    # prints your LAN address + API key — use these to pair the watch app
```

Done. Search and play.

> Prefer a manual download? The release installer works the same way:
> ```bash
> curl -fsSL https://github.com/Aeroflash-r1/wearsic/releases/download/v1.0.1/wearsic-server-v1.0.2.sh -o wearsic-server.sh
> chmod +x wearsic-server.sh && ./wearsic-server.sh install
> ```

See [TERMUX_SERVER_GUIDE.md](TERMUX_SERVER_GUIDE.md) for pairing, ports and
the Cloudflare-funnel option.

**2. Install the watch app** — grab `Wearsic-v1.0.2.apk` from the
[latest release](https://github.com/Aeroflash-r1/wearsic/releases/latest)
and sideload it (`wearsic sideload v1.0.1`, or `adb install -r`).

**3. Pair** — open the app → Settings → Server URL + API key (or push the
pairing file with `wearsic pair`). Done — search and play.

> The installer **auto-generates** the API key into `.env` on first install —
> `wearsic url` prints it for pairing. Change it any time with
> `wearsic api-key <key>`.

Health check (the version line is kept live by the release bumper):

```json
{
  "status": "ok",
  "version": "1.0.2",
}
```

## Features

- **Home** — "Made for this moment" hero that becomes the Now Playing card
  while a track is loaded; Browse pills (Downloads, Playlists, Albums,
  Artists); selectable Shuffle favorites
- **Mix** — taste-ranked "Made for you" with refresh and "Show more"
  (paginated via `limit`; a manual refresh rotates picks so you see
  different songs)
- **Albums** — search plus a personalized "Albums for you" shelf
- **Queue** — drag-to-reorder, clear keeps the current song, completed
  songs are removed automatically, radio appends instead of replacing
- **Now Playing** — centered play button with a progress ring, plain
  prev/next, a vertical volume bar from the bottom edge, synced lyrics
- **Design** — "Aurora Nocturne" dark OLED theme with an optional **white**
  theme in Settings; " Plus Jakarta Sans / Outfit / JetBrains Mono
- **Offline** — downloaded tracks play with no network

## Screenshots

![Home](docs/screenshots/01-home.png) ![Home with Now Playing card](docs/screenshots/02-home-now-playing.png)
![Now Playing](docs/screenshots/03-now-playing.png) ![Search](docs/screenshots/04-search.png)
![Albums](docs/screenshots/05-albums.png) ![Downloads](docs/screenshots/06-downloads.png) ![Lyrics](docs/screenshots/07-lyrics.png)

*From left to right: Home, Home with the Now Playing card, Now Playing, Search,
Albums, Downloads, Lyrics. These are real captures from a 480×480 Wear OS
screen.*

## Architecture

```
Wear OS app (Compose, Media3, Room, DataStore)
        │  /api/* (search, stream, favorites, playlists, lyrics…)
        ▼
Self-hosted server (Ktor, NewPipeExtractor, SQLite)
        │
        ▼
YouTube / YouTube Music
```

- **App** (`app/`): Jetpack Compose, Wear Compose Material3, Media3/ExoPlayer
- **Server** (`wearsic-server/`): Ktor 2.x, NewPipeExtractor, SQLite JDBC
- Optional **AI re-ranker**: any OpenAI-compatible provider can re-rank
  recommendations (see server README; disabled by default)

## Build & test

```bash
./gradlew :app:assembleDebug          # app APK
./gradlew :wearsic-server:installDist # server distribution
./gradlew :app:testDebugUnitTest :wearsic-server:test
```

## Releasing (tag)

```bash
git tag v1.0.2 && git push origin v1.0.2
```

Installable server zip: `WEARSIC_ZIP_URL=https://github.com/Aeroflash-r1/wearsic/releases/download/v1.0.2/wearsic-server-termux-v1.0.2.zip`
(see the release assets; auto-update tools rely on these pins).
> Note: watch pairing was added in v1.0.0.

## Documentation

- [API contract](API_CONTRACT.md)
- [Server setup (Termux)](TERMUX_SERVER_GUIDE.md)
- [Server README](wearsic-server/README.md)
- [Terms of Service](TERMS_OF_SERVICE.md) · [Privacy](PRIVACY_POLICY.md)
- [Contributing](CONTRIBUTING.md) · [Code of Conduct](CODE_OF_CONDUCT.md) · [Security](SECURITY.md)

## Changelog

See [CHANGELOG.md](CHANGELOG.md) for version history.

## License

The app is Apache-2.0; the server is GPL-3.0-only. Third-party licenses are
noted in [NOTICE](NOTICE).
