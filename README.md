# Wearsic

Wearsic plays YouTube audio on a Wear OS watch. The watch doesn't talk to
YouTube itself; it talks to a small server you run at home, on a phone or a
Linux box. No maintainer-run cloud sits in the middle, and there's no account
or subscription. The UI is built for round 40 to 44 mm screens.

The app is Apache-2.0. The server is GPL-3.0-only.

## Getting started

Set up the server first. In Termux (use the F-Droid build) or on any Linux
machine:

```bash
curl -fsSL https://raw.githubusercontent.com/Aeroflash-r1/wearsic/main/install.sh | bash
```

The script installs Java and the other tools it needs, downloads the latest
signed release, adds the `wearsic` command to your PATH, writes a config with
a generated API key, and starts the server. The first run takes a few minutes.

```bash
wearsic url
```

That prints the LAN address and API key for the watch.

Grab `Wearsic-v1.0.4.apk` from the
[latest release](https://github.com/Aeroflash-r1/wearsic/releases/latest) and
install it with `wearsic sideload v1.0.2` or `adb install -r`. Then open the
app, go to Settings → Server URL / API key, and enter both values.

Typing all that on a watch is no fun, so `wearsic pair` can push a pairing
file over adb instead. The app reads it on the next launch and deletes it.
Watch pairing was added in v1.0.0.

If you'd rather not pipe a script into bash, download
`wearsic-server-v1.0.4.sh` from the same release and run
`./wearsic-server.sh install`. It does the same thing.

To check that the server is alive:

```bash
curl http://localhost:8080/health
```

```json
{
  "status": "ok",
  "version": "1.0.4",
  "serverName": "Wearsic Engine"
}
```

## Features

- **Home** — a hero card that turns into the current track, shortcuts to
  downloads/playlists/albums/artists, and shuffle over your favorites.
- **Mix** — picks based on what you've been playing. Refresh gives you a
  different set, and Show more pages through the results.
- **Albums** — search, plus an "Albums for you" shelf.
- **Queue** — drag to reorder, clear without losing the current song, radio
  appends instead of replacing.
- **Now Playing** — progress ring around the play button, plain prev/next, a
  volume bar on the bottom edge, synced lyrics you can tap to seek.
- **Themes** — dark OLED by default ("Aurora Nocturne"), optional white theme
  in Settings. Type is set in Plus Jakarta Sans, Outfit and JetBrains Mono.
- **Offline** — downloaded tracks play without a connection.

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
OpenAI-compatible provider; it's off unless you configure it.

## Build

```bash
./gradlew :app:assembleDebug           # app APK
./gradlew :wearsic-server:installDist  # server distribution
./gradlew :app:testDebugUnitTest :wearsic-server:test
```

## Releases

Pushing a tag runs the release workflow:

```bash
git tag v1.0.4 && git push origin v1.0.4
```

The server archive is published as:

```
WEARSIC_ZIP_URL=https://github.com/Aeroflash-r1/wearsic/releases/download/v1.0.4/wearsic-server-termux-v1.0.4.zip
```

The updater and these docs refer to that exact asset name, so don't rename it.

## Docs

[API contract](API_CONTRACT.md) · [Termux server guide](TERMUX_SERVER_GUIDE.md)
· [Server README](wearsic-server/README.md) · [Contributing](CONTRIBUTING.md)

Legal and community: [Terms of Service](TERMS_OF_SERVICE.md) ·
[Privacy Policy](PRIVACY_POLICY.md) · [Code of Conduct](CODE_OF_CONDUCT.md) ·
[Security](SECURITY.md).

## Changelog

See [CHANGELOG.md](CHANGELOG.md).

## License

The app is Apache-2.0; the server is GPL-3.0-only. Third-party licenses are
listed in [NOTICE](NOTICE).
