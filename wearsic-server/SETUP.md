# Server module

`wearsic-server/` is the actual server, not a wrapper around a checked-in
jar. It's a Kotlin/Ktor application using NewPipeExtractor, registered in the
root `settings.gradle.kts` as `:wearsic-server` next to `:app`. CI builds the
release zips (`wearsic-server-termux-<version>.zip`) from this source.

The dependency pins match the Termux deployment the original compiled server
used: Ktor 3.6.2, kotlinx-coroutines 1.10.2 and sqlite-jdbc 3.46.1.0.
NewPipeExtractor (v0.26.5) is the one pin that moves when YouTube breaks it;
the Extractor Hotfix workflow below bumps it. The build produces the `bin/` and
`lib/` layout that `run-termux.sh` looks for.

## Build

```bash
./gradlew :wearsic-server:build        # compile + assemble
./gradlew :wearsic-server:installDist  # build/install/wearsic-server/{bin,lib}
```

`run-termux.sh` checks `build/install/wearsic-server/bin/wearsic-server` as
its second discovery path, so after `installDist` you can start the source
build directly:

```bash
cd wearsic-server
./run-termux.sh
```

The port is `8080` by default. `PORT=9000 ./run-termux.sh` overrides it for one
run; `wearsic port 9000` saves it to `.env` and applies it on the next
`wearsic restart`. The Cloudflare/Funnel front doors, `url`, `pair` and
`status` all read the same setting.

## AOT cache on Java 25

Cold starts can be shortened with an ahead-of-time cache:

```bash
wearsic aot train     # record a training run, then build the archive
wearsic aot status    # built? current? in use?
wearsic restart       # next start loads it
```

It's an optimisation, nothing more. It only gets built and loaded on Java 25
or newer, it's tied to the exact engine jar set (an update invalidates it), and
a cache that makes a start fail is moved to `wearsic.aot.bad` and never loaded
again. Without it the server works exactly as before, just with a slightly
longer wait between `wearsic start` and the first answered request.

## Database

The DDL in `Database.kt` mirrors the deployed `wearsic.db`: favorites,
playlists, `playlist_tracks` with `ON DELETE CASCADE`, and settings. An
existing database keeps working. `CREATE TABLE IF NOT EXISTS` is a no-op on
the tables that already exist, and `settings` (used for the encrypted
YouTube cookie) is additive.

## Behaviour

- **Search.** YouTube Music comes first because it has official titles,
  artists, durations and directly playable video ids. NewPipeExtractor's
  general search runs only as the slow rescue when the YouTube Music shelves
  produced nothing usable. Streams for the top results are resolved in the
  background so taps start fast.
- **Stream resolution.** The lean VISIONOS client is the wall-safe primary
  (it needs the session visitor id); IOS and ANDROID_VR are queried in
  parallel as independent rotation sources, and a configured cookie unlocks
  the rest. `setFetchIosClient` is process-global, so it's treated as a
  per-process epoch: set once, never reset per call, and flipped only when a
  resolve comes back empty (with a 30-second cooldown). There's no global
  mutex, so extractions run concurrently. Background warms are lean-only and
  never enter the extractor.
- **Audio.** AAC-LC around 128 kbps is preferred because the watch's SoC
  decodes it in hardware. The rare Opus/WebM-only track is transcoded by
  ffmpeg on the server. If ffmpeg is missing, the response is a 503 that says
  to run `pkg install ffmpeg`; availability is re-probed while the server
  runs, so installing it later heals without a restart.
- **HTTP.** Outbound calls use tuned clients with explicit timeouts — never
  the unbounded stock CIO defaults on a hot path. `music.youtube.com`
  InnerTube POSTs (search, account) share one JDK `HttpClient`
  (`InnerTubeHttp`, 8 s connect timeout, browser cipher order — YouTube
  400-walls JVM TLS fingerprints). NewPipeExtractor's `Downloader` uses a
  Ktor CIO client with 12 s connect / 20 s request+socket timeouts, and the
  audio proxy/transcoder use a dedicated streaming client (no total-call
  cap; a 60 s socket-inactivity watchdog instead).
- **Compression and caching.** JSON responses are gzipped when the content
  type is on the allow-list and the body is at least 512 bytes; audio is never
  recompressed. GET read paths send `Cache-Control: private, max-age=300` for
  search/suggestions/related/playlist and `private, max-age=5` for
  favorites/playlists, on 2xx responses only. Details are in
  `API_CONTRACT.md`.
- **Cookies.** `WEARSIC_YOUTUBE_COOKIE` wins at boot; otherwise the value
  persisted in SQLite is used. It can be changed at runtime through
  `POST /api/config/youtube-cookie` and survives restarts. It's never logged
  or echoed by the API.
- **Concurrency and memory.** Per-key `SingleFlight` deduplication (entries
  removed when done), atomic `getOrPut` on bounded LRU caches with TTL'd
  stream targets, and zip verification that streams through the file instead
  of loading a 30 MB package into memory.
- **Self-healing.** Extraction failures are counted. When a canary confirms
  the engine is broken, the newest release is downloaded, verified and staged,
  and the supervisor applies it on restart. Health is checked every 60
  seconds, update discovery every 6 hours. A missing ffmpeg is re-probed every
  30 seconds, so a late install needs no restart.
- **Errors and auth.** Ktor StatusPages turns every failure into JSON
  (`{"error": "..."}`), and a malformed body gets a 400 instead of an empty
  500. The API key is compared with `MessageDigest.isEqual`, and startup warns
  loudly when the server is open.
- **Rate limits.** `/api/stream` is token-bucket limited per client at
  120/min with a burst of 60, sized for playback rather than browsing. Warmups
  and metadata have their own buckets, so an open server isn't a free YouTube
  proxy.
- Everything else (routes, response shapes, `TrackDto` fields) matches
  `API_CONTRACT.md`, so the Android client needs no changes. The
  delete-whole-playlist `videoId == "*"` sentinel still exists inside
  `Database.deletePlaylistTrack` for internal callers, but the HTTP route
  rejects `*` with `400`.

## Optional environment tuning

- `WEARSIC_AUDIO_BITRATE=64` (32–192 kbps, default 128): bitrate the
  format ranking aims at. On a constrained uplink or through the tunnel,
  64 picks ~48 kbps AAC (itag 139) — most songs still sound fine on a
  watch speaker and stop rebuffering.
- `WEARSIC_PASSTHROUGH_OPUS=1`: skip ffmpeg transcoding for Opus/WebM and
  let the watch decode it natively. Removes encoder latency/CPU and the
  seek-from-zero cost; trades hardware AAC decode for software Opus on
  the watch. Off by default — measure on your watch before leaving it on.

## Extractor hotfix

YouTube changing its player is the failure that keeps coming back, and the fix
is almost always a newer NewPipeExtractor. Run **Actions → Extractor Hotfix →
Run workflow** (`.github/workflows/extractor-hotfix.yml`; it has to exist on
`main` for the button to show).

That workflow does four things:

1. Resolves the target ref: the newest upstream release, or an exact one you
   type in (`v0.26.5`, a commit, `master-SNAPSHOT` when upstream has the fix
   but hasn't released it).
2. Rewrites the pin and versions with `scripts/bump-version.py`. The rewrite is
   pattern-exact and all-or-nothing: the server pin, `ServerVersion`, the app's
   `versionCode`/`versionName`, this file's pin token, and the living doc
   samples.
3. Runs the gates: `scripts/tests/bump-version-test.sh`, the full server unit
   suite, and the live dual-path smoke (`LiveExtractorSmokeTest`,
   `WEARSIC_LIVE_SMOKE=1`). The smoke extracts "Me at the zoo" through both
   NewPipeExtractor and the production resolver, then pulls real bytes from
   each CDN URL. If any gate fails, nothing is pushed.
4. Commits, tags `vX.Y.Z`, pushes, and dispatches Android CI on the tag. That
   publishes the release installed servers pick up automatically.

`dry_run` runs every gate and pushes nothing. `emergency_override` ships even
when the live smoke fails, which can happen because CI datacenter IPs hit
YouTube bot-walls; set the optional `YT_COOKIE` repo secret (the same cookie
string as `wearsic cookies`) to make the smoke cookie-backed. `mode=branch`
releases the current tip as-is, for fixes to our own resolver code. The offline
`scripts/tests/bump-version-test.sh` runs on every push, so pattern drift fails
a normal build instead of a release.

## Tests

```bash
./gradlew :wearsic-server:test
```

The suite runs offline and covers YTM parsing and durations, search fallback,
SingleFlight dedup, database CRUD (including wildcard playlist deletion), the
JSON contract, Ktor routes/auth/errors/rate limits, and transcoder plumbing.
CI runs it on every push. The release pipeline also boots the packaged server
and checks that `/health` reports the source version before publishing.
