# Changelog

Notable changes, newest first. The format is close to
[Keep a Changelog](https://keepachangelog.com/).

## 1.0.2 — 2026-12-01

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

## 1.0.1 — 2026-11-30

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

## 1.0.0 — 2026-11-23

First public release. The repository is a squashed snapshot of a longer
private history. Internal markers (`matcher_version_wipe` = 1.4.4, the legacy
`it:` id migration, tests mentioning 1.5.x/1.6.x) predate the public releases
and are not installable versions. See `SECURITY.md`.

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
