# Changelog

Notable changes, newest first. The format is close to
[Keep a Changelog](https://keepachangelog.com/).

The current app and server are both **1.0.18** (`app/build.gradle.kts`,
`ServerVersion.kt`).

## 1.0.18 - 2026-12-23

### Fixed

- Server entry point references after the route refactor moved `main` to
  `com.wearsic.server.MainKt`. The `wearsic` CLI, the installer, the Termux
  AOT trainer and the installer smoke test still matched the old
  `ApplicationKt` class. That broke `wearsic status`, `wearsic stop` and
  update rollback (the old engine was never seen or stopped), failed the
  Java 25 AOT training step, and made the installer smoke test fail.
- Process matching now accepts `MainKt` and keeps accepting `ApplicationKt`
  for servers installed before the refactor.

## 1.0.17 - 2026-12-19

### Added

- Short server setup command:
  `curl -fsSL https://aeroflash-r1.github.io/wearsic/install | bash`.
  A free GitHub Pages launcher (`gh-pages` branch) fetches and runs
  `install.sh` from `main`; the raw URL remains available as a fallback.

### Changed

- Watch performance/battery: listening-history queue writes and delivery
  run off the main thread; the position ticker drops to a 5 s cadence while
  the UI is hidden; spatial audio reuses scratch buffers and takes a
  passthrough path when dry; the sleep timer uses the monotonic clock.
- Server robustness: `SingleFlight` joins and cleanup are atomic (a newcomer
  can no longer have shared work cancelled underneath it), request
  cancellation propagates instead of being logged as an upstream failure,
  warm scopes are cancelled on shutdown, the audio read buffer is reused,
  and 500 responses carry a short log reference.
- The on-device `minified` diagnostic build resolves `:shared` through its
  release variant again.

### Fixed

- Playback crash (`The source buffer is this buffer`) when the audio pipeline
  handed the spatial processor's own output buffer back as input.

### Removed

- Phone-only actions are no longer shown in the public watch UI: the
  Settings "Pair with phone" row and the Now Playing "Send to phone" action.
  The phone app is not part of public releases. Server pairing via
  `wearsic pair` / `wearsic://setup` deep links still works.

## 1.0.16 - 2026-12-19

### Added

- **Watch pairing over adb actually works now:** `wearsic pair` and the new
  standalone `scripts/pair-watch-adb.sh` deliver the
  `wearsic://setup?url=…&key=…` deep link, auto-detect side-by-side builds
  (`com.wearsic.app`, `.test`, `.minified`), accept keyless LAN servers, and
  support `--reverse` (`adb reverse`) when the watch cannot reach the phone's
  Wi-Fi address. The watch validates the link and confirms "Paired with
  server"; older builds still get the pairing-file fallback.
- Wear OS Data Layer pairing and queue handoff on the watch
  (`PairingMessageService`, `PairRequestClient`, `HandoffClient`), server
  profiles with failover, saved queue persistence, and the watch-side
  "Pair with phone" action.
- Server: `GET /api/tunnel` exposes the address recorded by
  `wearsic cloudflare`; `GET /api/updates/manifest` plus watch/phone APK
  download routes; pinned `cloudflared` downloader
  (`scripts/get-cloudflared.sh`) and `wearsic cloudflare` support.
- Server: split HTTP layer (`ServerHttp`, `YoutubeClients`,
  `YoutubeGatewayParsing`), OkHttp transport, JDBC database layer,
  configurable baseline security headers, and an embedded-engine entry point
  so the same engine can run outside Termux.
- Docker: runs as an unprivileged `wearsic` user via
  `docker-entrypoint.sh`, uses digest-pinned base images, and
  `docker-compose.yml` now refuses to start without `WEARSIC_API_KEY`.
- Watch UI/offline work: compact offline indicator, cached Home/Library/
  favorites, persistent hosting notification with Stop, improved Now Playing
  controls (always-visible previous/next, buffering indicator, immediate
  tap-to-play), and a spinner while lyrics load.

### Fixed

- Watch pairing regressions: keyless servers no longer fail validation,
  explicit pairing activates the pushed server profile, and inbound handoff
  actually starts playback on the watch.
- Server streaming and range-proxy edge cases, history tracking queue
  durability, and engine self-heal/update staging.
- Lyrics: AI-first translation on the server when an OpenAI-compatible
  provider is configured, with alignment-preserving fallback; implausible
  synced timing falls back to plain lines.

### Changed

- Shared wire/domain/validation code moved to the `:shared` module used by
  the watch app.
- `codemagic.yaml` and CI now verify the pinned Android command-line tools
  archive and run the signing-keys and watch-connect CLI test suites.
- Performance work: faster database queries and history writes, fewer
  allocations in audio/download paths, and reduced watch cold-start work.

## 1.0.15 - 2026-12-14

### Fixed

- Splash-screen freeze on Galaxy Watch: the process-wide media controller
  was never released and the media service never idle-stopped, so the
  process lingered connected-and-idle until Samsung's freezer froze it;
  relaunching then attached to the frozen process, hung ~10s on the splash
  icon, and auto-closed. The controller now idle-releases when the UI is
  hidden and nothing is playing, and the service stops on last disconnect.
- Play button dead after swiping the app from recents: the stop-on-remove
  clears the player timeline while the UI still shows the previous song;
  play now restores the saved queue into the empty timeline first (and
  buffers taps made while disconnected) instead of no-oping.
- Songs stuck "buffering" forever with a Source error: saved queues replay
  stream URLs baked in under an older server profile (e.g. a public-IP
  address) that the LAN cleartext guard refuses. `/api/stream/` requests
  are now re-pointed at the currently configured server.
- Artist-page tracks failing with an empty-path file error: the account
  artist endpoint never attached stream URLs; fixed at the source, plus a
  playback-side synthesis fallback for already-saved blank rows.
- Lyrics completely out of sync on some songs: a bunched auto-synced
  LRCLIB entry (all lines crammed into the first 45s) is now rejected by a
  plausibility check (span + gap density), the server falls back to a
  sane search entry, and both server and watch downgrade implausible
  timings to untimed plain lines instead of wrong karaoke highlighting.
- Theme colour changing on every open: the dynamic artwork accent now
  persists and seeds the first frame (no default-colour flash/pop),
  Player-saved artwork accents are honoured across opens, and picking a
  fixed colour turns the dynamic override off.

### Added

- Lyrics sync-mode caption ("Synced" / "Untimed lyrics") so timed vs
  untimed lyrics are tellable at a glance.
- AI-first lyrics translation on the server when an OpenAI-compatible
  provider is configured (`WEARSIC_AI_*`): natural, contextual
  translation per chunk with exact line alignment, falling back to
  Google/MyMemory MT when AI is unconfigured or fails.
- `codemagic.yaml` CI workflow (compile and tests as separate steps;
  signed release only when signing secrets are configured).

### Changed

- Thermal: spatial-audio DSP bulk-copies untouched samples when disabled
  (no per-sample allocation loop) and rotates gains by recurrence instead
  of per-sample cos/sin; downloads run one at a time on the watch.

## 1.0.14 - 2026-12-13

### Added

- Optional fixture capture (`WEARSIC_DUMP_FIXTURES=1`) for parser work.
- Slash shortcuts (`/status`, `/connect`, …) auto-installed by setup.

### Changed

- Faster queue drag reorder and edge auto-scroll.
- History progress reports every 30s instead of 15s.
- Home page extraction reused for 5 minutes.
- Web dashboard is opt-in (`WEARSIC_DASHBOARD=1`).
- All-green download animation; API key masked in routine CLI output.

### Fixed

- Radio/mix metadata: clean artist, album, artist id, runs-based durations.
- Mixes follow continuations past the first page, and return collected
  songs if a later page fails.
- Stream resolve hedges after 1.5s instead of waiting out a stalled client.
- Search warms the top 5 results (lean-only, rate-limited, yields to taps).
- Spatial toggle no longer overridden by headphone connects.
- Cloudflare first start waits longer instead of failing to a retype.
- Mix loading shows shimmer rows instead of a spinner.

## 1.0.13 - 2026-12-12

### Fixed

- Server retries app-release discovery 10 minutes after a failure
  (was 6 hours) and logs failures, so a timed-out GitHub check no
  longer delays watch updates.

## 1.0.12 - 2026-12-12

### Added

- Optional “Allow public HTTP” in Settings for servers behind your own
  port forwarding (off by default; the API key travels unencrypted).

### Changed

- Smoother UI: cached glass and progress-ring drawing, no permanent
  full-screen layer on the player.

### Fixed

- Wear OS tile picker shows the current tile icon.

## 1.0.11 - 2026-12-12

### Added

- Black & White mode (pure-black surfaces) in Appearance.
- Optional liquid glass surfaces (Settings toggle, on by default).
- YouTube Music playlists merged into the Playlists list.
- Rose Quartz app colour and White text colour.

### Changed

- Lyrics: tap the "Lyrics" heading for the translation pill; English
  lyrics show a green pill, and tapping a line only seeks.
- Statistics: most-played card shows the song artwork.
- Queue Radio builds a fresh queue on every tap.
- Dialogs and sheets aligned; shorter scroll tails on Home and lists.

### Fixed

- Album songs opened from an artist page showed no artist. They now
  carry the album's artist, name, and artwork.
- Wear OS tile now appears in Add tiles (moved to the current tile API).

## 1.0.10 - 2026-12-11

### Added

- Equalizer with tuned sound modes (Bass, Vocal, Treble, Rock, Pop, Jazz,
  Classical, Late Night, Speech) applied live on the device EQ bands,
  plus EBU R128 loudness normalization to −14 LUFS (measured server-side,
  cached per track).
- Wear OS tile: now-playing title/artist with prev/play-pause/next.
- Statistics screen: plays, top artists, and an animated weekly digest.
- Lyrics translation toggle in the lyrics header (tap translates, long-
  press cycles language; timestamps and sync are preserved).
- Docker deployment (`Dockerfile` + `docker-compose.yml`) for Linux/NAS/Pi.
- Setup wizard upgrades: API-key generation and watch pairing deep link
  (`wearsic://setup?...`) on the setup page, `wearsic pair` launches it
  on the watch.
- Bluetooth: auto-pause on disconnect, Spatial effect auto-enables when
  headphones connect, and media-button prev matches the UI (first press
  restarts the song, second press goes to the previous track).

### Changed

- Artist opens are faster end to end: lean playlist browse for albums,
  SAPISIDHASH-authenticated lean resolves, prefetch-all warms, an
  artists-filtered resolve search with search-row channel hints, and the
  watch now sends the UC channel id directly (proto field 9, Room v8).
- Search speculatively warms the dominant artist's page in the background,
  so opening that artist is usually a cache hit.
- Now Playing page indicator shows only while the screen is touched.
- Lyrics failures from connectivity show the calm Offline state (no raw
  URL-bearing error text).
- Settings: tapping a server profile now reliably fills the URL/key
  fields (guarded-field focus sync fix).
- `wearsic doctor` gains port-owner, firewall, cookie, and setup-page rows.

## 1.0.9 - 2026-12-11

### Changed

- Playback perf batch 1: first-chunk flush, 12s stall timeout,
  `expire=`-aware stream TTL, probe/yield cuts for background work.
- Playback perf batch 2: classified extraction flip, HTTP/2 NewPipe
  downloader with split foreground/metadata slots, extractor boot warm,
  `WEARSIC_AUDIO_BITRATE` + `WEARSIC_PASSTHROUGH_OPUS` knobs.
- Playback perf batch 3: pooled streaming buffers; the watch now
  prefers its LAN server profile when reachable at home.

## 1.0.8 - 2026-12-09

### Added

- Protobuf list payloads (search, related, albums, playlists,
  recommendations, mood, AI playlist) with JSON fallback; audio unchanged.
- `wearsic cache [status|clear [name]]` + `/api/cache/*` for the server's
  in-memory caches. Shell completions (`wearsic completions bash|zsh`).

### Changed

- Ktor 3.6.2, Media3 1.11.1, serialization 1.11.0, logback 1.6.8.
- Account check probes candidates in parallel (worst case ~5.7s → ~2 rounds).
- CLI: single-hue styling, RAM tiers for rendering weight and JVM heap.
- Now Playing page indicator: curved segments on the bottom bezel.

### Removed

- Automatic liking after 45s of playback — the heart tap is the only like.

## 1.0.7 - 2026-12-08

### Added

- `wearsic device` lists adb endpoints, and `wearsic device delete` removes
  the stale ones (offline entries or an old watch port). `wearsic shortcuts`
  now also installs `/slash` commands in the shell (`/connect`, `/status`,
  `/device delete`, …), so the `wearsic` prefix can be dropped.

### Fixed

- `wearsic connect` now finds the watch on adb builds without mDNS support
  (Termux's adb is one), remembers the last working address, and falls back to
  the pairing prompt (or the address shown on the watch) when the device has
  to be paired again.
- The like heart no longer silently writes a local-only favorite after one
  failed account check: a stale account status is re-checked, and a missing
  status is retried when the app returns to the foreground.

### Changed

- The account setup page states the accepted cookie formats and that a
  signed-in cookie (`SID`, `SAPISID`, …) is required.

## 1.0.6 - 2026-12-08

### Added

- Opt-in listening-history sharing: finished real plays are reported back to
  the connected YouTube Music account (Settings → "Listening sync"). Only
  genuine playback is sent, never simulated plays.
- Mix screen uses YouTube Music's own "Mix for you" cards (with cover collages)
  when an account is connected, and pages through them with Show more.
- Home "New for you" shelf: the picks carousel now ends with a Show more
  card, and a Settings toggle turns the whole shelf off.
- "Grey surfaces" appearance option: black canvas with glossy neutral grey
  cards, the familiar Google-app dark look. Accent and text colours still
  come from Settings. The app-colour list gained pure White, which is now
  the default, and the default text tint is Orchid.

### Changed

- Account data (liked songs, mixes, playlists, artists, Home shelves) loads
  in parallel instead of one request after another.
- The server caches the "Mixed for you" page for 60 seconds, so opening Mix
  and then Show more no longer repeats the same YouTube request.

### Fixed

- Queue never seeds itself from search results, and related tracks are
  deduplicated by song title, so the same song cannot repeat from a
  different artist upload.
- Home picks retry after the next real play instead of being pinned by a
  failed fetch, and no longer loop-retry.
- The New releases shelf was removed from Home and the server API.
- `run-termux.sh` now detects the JDK that actually launches the server
  (`JAVA_HOME` first), so a newer `java` on PATH can no longer make every
  start fail with an unknown VM option.

## 1.0.5 - 2026-12-07

### Added

- `wearsic connect`: finds the watch over wireless debugging (adb mDNS),
  asks for the on-watch pairing code when needed, and connects it.
  `wearsic sideload` and `wearsic pair` now try this automatically instead of
  telling you to copy IP:port by hand.
- `wearsic cookies <file>`: read a cookie from an exported file, tolerate a
  `Cookie:` header prefix or wrapping quotes, and check the account right
  after pasting so an expired cookie is caught immediately.
- YouTube Music account support across the server and watch: liked songs,
  home feed, mixes, playlists, artists and account sign-in, plus playlist and
  library edits.
- In-app Wear OS updates: the server serves the newest APK and the watch
  verifies its checksum before handing it to the installer.
- `docs/youtube-maintenance.md`: a map from "what broke" to the parser/file
  that fixes it, so a future YouTube change is a small contained edit.

### Changed

- Server latency: artist-page work runs in parallel, each upstream page is
  parsed once, all YouTube Music calls share one HTTP client, and artist /
  album / mix / playlist pages use stale-while-revalidate caches (a re-open
  answers instantly while refreshing in the background).
- Watch UI: the Aurora Nocturne redesign across Home, Library, Search, Mix,
  Albums, Artists, Playlists, Settings and Now Playing, with a new account
  screen.
- New launcher icon: a violet disc with the waveform cut out, replacing the
  five-bar mountain mark; the `wearsic` CLI header uses the disc mark too.
- Faster, brighter terminal shimmer: 60 ms frames (~1.2 s per pass) on a
  lighter gray-to-white palette.
- Slightly larger clock at the top of every screen.
- Fewer background WiFi wakeups: the server health probe runs every 60s
  (was 20s) while the Hub is visible, with a 120s backoff when unreachable.
- Server: transient YouTube failures (429/5xx/dropped socket) are retried
  with exponential backoff, and artist pages are cached for five minutes.

### Security

- An open server (no `WEARSIC_API_KEY`) now binds `127.0.0.1` by default;
  `WEARSIC_ALLOW_UNAUTHENTICATED_LAN=1` restores LAN exposure.
  `WEARSIC_REQUIRE_KEY` accepts `1`/`true`/`yes`.
- With a key configured, `/health` and `/ready` return only minimal liveness
  fields to unauthenticated callers, and the `/` dashboard is key-gated like
  `/diag`; 404 responses no longer reflect the request URI.
- `CF-Connecting-IP` / `X-Forwarded-For` are trusted only from a loopback peer
  with `WEARSIC_TRUST_PROXY`, and `X-Forwarded-For` uses the rightmost hop.
  The Cloudflare Worker overwrites the forwarded chain with the real client IP.
- Audio-proxy SSRF guard (public https upstreams only), AI provider URLs must
  be https unless loopback, and `*` is rejected as a single-track delete id.
- Wear app: plain `http://` is accepted only for local-network servers, and
  APK downloads cannot be redirected by a response header and are bounded in
  size.

### Fixed

- Album track lists opened from an artist had no thumbnails (the parser only
  looked at two fixed JSON paths).
- Re-opening an album or playlist re-fetched it every time; it now comes from
  an in-memory cache.
- The artist name appeared twice while the portrait faded out; the compact
  title now waits until the hero is mostly gone.
- In-app update downloads resume after a dropped WiFi connection instead of
  starting the 3 MB APK over, and stale APKs are cleaned from the cache.

## 1.0.4 - 2026-12-04

Battery work for the screen-off case. The detailed notes were consolidated
into the 1.0.5 entry.

## 1.0.3 - 2026-12-03

In-app Wear OS updates. The detailed notes were consolidated into the 1.0.5
entry.

## 1.0.2 - 2026-12-01

### Fixed

- Album search ranking. A search for "Starboy" could put an auto-generated
  single from an uploader also named "Starboy" above The Weeknd's album.
  Uploader matches that only echo the query are now ignored, so the real
  artist's release wins the cross-reference. A tiebreak moves those echo
  uploaders below the uploader-share comparison as well.
- Removed the ⋯ button from search rows. Long-press already opened the action
  sheet, so the button was a dead tap target; dropping it gives the title
  more width.
- Queue no longer drops a track when it ends during auto-advance, which is
  what broke Previous. The one-retry replay guard for truncated streams is
  unchanged.

## 1.0.1 - 2026-11-29

- Version bump. The fixes below first went out under the `1.0.0` tag without a
  version change, and the updater only installs strictly newer versions, so
  installed servers would never have received them.
- `install.sh` now verifies the release's detached Ed25519 signature against
  the pinned public key. Before, it only checked a SHA-256 fetched from the
  same release, which is trust-on-first-use. `openssl` is installed as a
  dependency.
- `wearsic update` requires `openssl` and refuses to install when the
  signature can't be verified. There is no checksum-only fallback.
- CI log scrubbing now looks at file content, so `gradle.out` and any other
  log are cleaned of credential-like strings before going to `ci-logs`.
- The server, CLI and installer trust two Ed25519 keys: primary and
  emergency. A build signed with the emergency key can revoke a leaked
  primary in-band. The emergency private key lives only in the offline
  credentials backup, not in a GitHub secret.
- Docs and release tooling: corrected the rate-limit section (429 +
  Retry-After, not 503), fixed the auth-limiter comment to match the real
  10-burst / 30-per-minute setting, and made `ReleaseSigner` validate its
  arguments.

### Security

- Rate-limited requests return 429 with `Retry-After`; the app retries only
  on 429 and honors the header.
- Failed auth attempts are throttled per peer. Authenticated buckets are
  keyed by peer + key.

## 1.0.0 - 2026-11-29

First public release. Internal markers (`matcher_version_wipe` = 1.4.4, the
legacy `it:` id migration, tests mentioning 1.5.x/1.6.x) predate the public
releases and are not installable versions. See `SECURITY.md`.

### Fixed

- Search latency. `/search` returns once the page contains the queried song
  instead of always filling the requested window. A good page now finishes in
  about 0.5 s; before, it was sent to the rescue path and cost 2–5 s.
- Search rescue uses YouTube Music's Video shelf (one InnerTube POST, about
  0.5 s) and only falls back to NewPipe's 2–4 s scrape when that shelf is
  empty.
- Mid-song stalls. A cancelled search prefetch was recorded as a failed
  visitor-id fetch, which armed a 5-minute backoff and pinned resolves to
  `c=IOS` URLs. YouTube cuts those off at 1 MB, roughly 64 seconds into a
  128 kbps song. The fetch is cancellation-safe now and warmed at boot.
- Tapping a track whose AAC transcode was warming in the background cancels
  the warm and streams from byte 0 instead of waiting for the conversion.
- AutoCache no longer starts a second download of the song that is currently
  playing. It waits until playback pauses or the track ends.
- Security:
  - 429 + Retry-After instead of 503, so a throttled watch sheds load instead
    of retrying three requests at once.
  - Failed auth attempts are throttled per peer (10 burst), where before key
    guessing didn't consume a permit.
  - Rate-limit buckets are per (peer + key), so sharing one key in a
    household doesn't share one stream budget.
  - Auto-update verifies a detached Ed25519 signature and rejects unsigned
    releases. `wearsic update` does the same when `openssl` is available.
  - SQLite calls run on `Dispatchers.IO`, so a WAL checkpoint on slow storage
    can't stall other requests.
  - The Gradle wrapper is pinned by `distributionSha256Sum`, and
    `isNewerVersion` no longer treats `1.0.0-rc1` as newer than `1.0.0`.
  - CI logs are scrubbed before publication to the public `ci-logs` branch.

### Added

- The app: Wear OS player with the Aurora Nocturne dark OLED theme and an
  optional white theme, Now Playing with a progress ring and synced lyrics,
  Home, Mix, Albums, Queue and offline downloads.
- Server: single-flight stream resolution, retries, visitor-id refresh,
  cancellation-aware extraction, and an optional AI re-ranker with
  `POST /api/ai/playlist`.
- Cloudflare Worker front door for a stable public URL.
- Terms, privacy policy, contributing guide and security policy.
