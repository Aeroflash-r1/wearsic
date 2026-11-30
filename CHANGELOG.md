# Changelog

All notable changes are documented here. Format roughly follows
[Keep a Changelog](https://keepachangelog.com/).

## [1.0.2] — 2026-12-01

### Fixed
- **Album search ranking.** A bare song-title album search ("Starboy")
  could rank a same-named auto-single page above the canonical release
  (`"Starboy"` by an uploader also named `"Starboy"` beat The Weeknd's
  album). The ranker now ignores uploader matches that merely echo the
  query — they no longer suppress the dominant-artist cross-reference, and
  the canonical artist's album leads. A `thenByAscending`-style tiebreak
  demotes echoing uploaders ahead of the uploader-share comparison.
- **Search rows no longer show a More (⋯) button.** Long-press already
  opens the action sheet; dropping the inline button frees width for the
  title and removes a dead tap target from search results.
- **Queue keeps finished songs — Previous works again.** When a track
  ended and the player auto-advanced, the finished track was removed from
  the queue, so Previous could not return to it (the song "vanished" and
  Previous restarted/jumped instead). Finished tracks now stay in the
  queue; the truncated-stream replay guard (one retry per track) is
  unchanged.

## [1.0.1] — 2026-11-30

### Fixed
- **Version bump for updatability.** The hardening below was first shipped
  under the `1.0.0` tag without a version change; because the updater only
  moves to a strictly-newer version, already-installed `1.0.0` servers would
  never have received any of it. This release exists so every installed
  server and watch actually gets the fixes.
- **Bootstrap authenticity.** The one-command installer (`install.sh`)
  previously verified only a SHA-256 fetched from the same release — trust
  on first use. It now verifies the release's detached Ed25519 signature
  against the pinned public key (and installs `openssl` as a dependency), so
  a compromised release cannot install cleanly on a fresh machine.
- **CLI verifies or refuses.** `wearsic update` previously fell back to a
  checksum-only check when `openssl` was absent. It now requires `openssl`
  and refuses to install if the signature cannot be verified — no silent
  downgrade.
- **CI log scrubbing** now detects text artifacts by content, so `gradle.out`
  (previously missed by the extension list) and any other log are scrubbed of
  credentials before being published to `ci-logs`.
- **Key rotation/revocation plan.** The server, CLI and installer now trust
  TWO pinned Ed25519 keys (primary + emergency). If the primary key leaks, a
  build signed with the emergency key can revoke it in-band. The emergency
  key is stored ONLY in the offline credentials backup — deliberately not as
  a GitHub secret, so one account compromise cannot expose both keys.
- Docs: `API_CONTRACT` rate-limit section corrected (429 + Retry-After, not
  503); auth-limiter comment matches the real 10-burst/30-per-minute config;
  `ReleaseSigner` CLI validates its arguments.

### Security (from the audit, now actually shippable)
- Rate limiting answers 429 + Retry-After; the app retries only 429 and
  honors the header (was: 503 + app auto-retry amplification).
- Failed auth attempts throttled per peer; authenticated rate-limit buckets
  are per (peer + key).

## [1.0.0] — 2026-11-23

### Provenance
- First public release. The repository is a squashed snapshot of a longer
  private development history: internal code markers reference pre-release
  lineage (e.g. `matcher_version_wipe` = 1.4.4, legacy `it:`-id migration,
  tests naming 1.5.x/1.6.x) that never shipped as public releases. Those are
  historical internals, not released versions, and are not part of this
  change record. See `SECURITY.md` → Supported versions.

### Fixed
- Search latency: `/search` now answers as soon as a page actually contains
  the queried song instead of always filling the requested window. A usable
  page ends the search in ~0.5 s; the previous criterion sent perfectly good
  pages (e.g. the exact song at row 1, other tracks by the same artist below
  it) into the slow rescue path, which cost 2–5 s.
- Search rescue is now cheap: exact-name misses are rescued from YouTube
  Music's Video shelf (one ~0.5 s InnerTube POST) instead of NewPipe's
  2–4 s scrape, and the scrape only runs if the video shelf is unavailable.
- Mid-song stalls: a cancelled search prefetch was recorded as a failed
  visitor-id fetch, arming a 5-minute backoff that pinned every lean resolve
  to `c=IOS` URLs — which YouTube answers with 403 at exactly 1 MB
  (≈64 s into a song at 128 kbps). The fetch is now cancellation-safe and
  warmed at boot.
- Transcode warms no longer delay playback: a tap on a track whose full-song
  AAC conversion is warming in the background cancels the warm and streams
  from byte 0 instead of waiting for it.
- AutoCache no longer starts a second download of the song that is playing
  right now. It caches a song once it ends or playback pauses, so playback
  doubles no radio traffic.
- Security hardening (rate limiting, auth, supply chain):
  - Rate-limited requests now answer **429 + Retry-After**, not 503. The
    app honors the header and auto-retries only 429, so a throttled watch
    sheds load instead of amplifying it (it previously fired 3 requests at
    the server under contention).
  - Failed auth attempts are throttled per peer (10 burst, then 429). Key
    guessing previously consumed no rate-limit permit at all.
  - Authenticated rate-limit buckets are now per (peer + key), so a
    household sharing one key no longer shares one stream budget.
  - Auto-update now also verifies a detached Ed25519 signature against a
    pinned public key (integrity + authenticity), and unsigned releases are
    refused. The `wearsic update` CLI does the same when openssl is present.
  - SQLite calls run on `Dispatchers.IO` instead of Ktor call threads, so a
    WAL checkpoint on slow storage can't stall other DB-touching requests.
  - Gradle wrapper now pins `distributionSha256Sum`; `isNewerVersion` no
    longer treats a prerelease tag (`1.0.0-rc1`) as newer than its release.
  - CI failure logs are scrubbed of credential-shaped strings before being
    published to the public `ci-logs` branch.

### Added
- Wearsic 1.0.0 — first public release: a modern music streaming app for
  Wear OS with a self-hosted server bridging the watch to YouTube.
- Aurora Nocturne dark OLED theme + optional white ("light") theme in
  Settings, tuned for 40/44 mm round watch faces.
- Now Playing: centered artwork-colored play button with progress ring,
  plain aligned prev/next, edge volume bar with 10% steps, tap-to-seek
  synced lyrics.
- Home: "Made for this moment" hero, Browse pills, selectable Shuffle.
- Mix: genre-personalized "Made for you" with refresh + Show more.
- Albums: personalized "Albums for you" shelf.
- Queue: radio appends, clear keeps the current song, completed songs are
  removed automatically.
- Server: single-flight stream resolution, retries, visitor-id refresh,
  cancellation-aware extraction, optional AI re-ranker (any
  OpenAI-compatible provider, throttled) and `POST /api/ai/playlist`.
- Cloudflare Worker front door for a permanent public server URL.
- Legal & community docs: TOS, Privacy, Contributing, Security.
