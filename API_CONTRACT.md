# Server API

JSON over HTTP. When `WEARSIC_API_KEY` is set, everything under `/api` needs
it, either as `X-Wearsic-Key: <key>` or `Authorization: Bearer <key>` (both
trimmed; the header wins when both are sent).

Outside `/api`:

- `/health` and `/ready` always answer, but with a key configured an
  unauthenticated caller only gets the minimal liveness shape
  (`{"status":"ok"}` / `{"ready":true}`).
- `/diag` and the `/` dashboard are public only in open mode; with a key they
  answer `401` unless the key is supplied.
- `/setup` is a static HTML page; every action it performs is key-gated.

`/health` reports `status` and `version`; `/ready` adds `engineVersion`.
These samples are rewritten by the release tooling, so don't edit them by
hand:

```json
{ "status": "ok", "version": "1.0.18", "engineVersion": "1.0.18" }
```

Tracks use the same shape everywhere:

```json
{ "videoId": "…", "title": "…", "uploader": "…", "durationMs": 0,
  "thumbnailUrl": "…", "albumName": "…", "uploadAgeText": "3 months ago" }
```

`durationMs` defaults to 0. `thumbnailUrl`, `albumName` and `uploadAgeText`
are optional and come back as null when the source doesn't have them.
`uploadAgeText` is YouTube's own text ("17y ago") and only feeds the
recommendation engine's recency boost. The watch synthesizes `streamUrl` from
the server URL + `videoId`; the server never sends it.

## Protobuf list payloads

The big list endpoints can answer compact binary Protobuf instead of JSON
when the client asks for it in `Accept`:

- `GET /api/search`, `GET /api/related/{videoId}`, `GET /api/search/albums`,
  `GET /api/playlist`, `GET /api/playlists/{id}`, `POST /api/recommendations`,
  `POST /api/mood`, `POST /api/ai/playlist`
- `Accept: application/x-protobuf, application/json;q=0.9, */*;q=0.1` →
  `Content-Type: application/x-protobuf` on success.
- The JSON/wildcard fallbacks are required, not decorative: they keep
  JSON-only servers answering JSON (clients decode by the *response*
  Content-Type, so mixed-version pairs work) and stop negotiation from
  answering `406` on error responses. Every error stays JSON
  (`application/json`) regardless.
- Field numbers are a wire contract shared with the watch's mirror DTOs
  (`TrackDto`: videoId 1, title 2, uploader 3, durationMs 4, thumbnailUrl 5,
  albumName 6, uploadAgeText 7; the watch's legacy `album` alias holds 8 on
  its side only). Numbers are never renumbered or reused; new fields append.
- Album search wraps its binary form in a `results` message (a bare list
  has no Protobuf root); its JSON form stays a bare `AlbumDto` array.
- Audio is untouched: `/api/stream` still serves raw AAC-first bytes over
  byte-range HTTP. Protobuf changes only the metadata/list payloads.

## Health and status

| Method | Path | What it's for |
|---|---|---|
| GET | `/health` | Liveness plus extraction/update stats (minimal for unauthenticated callers when a key is configured) |
| GET | `/ready` | Can it serve music now (database, extractor, ffmpeg); unauthenticated callers get only `ready` when a key is configured |
| GET | `/diag` | Verbose diagnostics; key-gated when a key is set |
| GET | `/` | Status dashboard; key-gated when a key is set |
| GET | `/setup` | Static cookie-paste page |
| GET | `/api/frontdoor/probe` | Probe used by the Cloudflare front door (under `/api`, so key-gated) |

## Music

| Method | Path | What it's for |
|---|---|---|
| GET | `/api/search?q=&limit=&offset=` | Search tracks. `limit` is 1–25, default 15; `offset` ≥ 0 |
| GET | `/api/suggestions?q=` | Search suggestions |
| GET | `/api/related/{videoId}?artist=&title=` | Related tracks; hints improve same-artist ranking |
| GET | `/api/search/albums?q=` | Search albums (returns an `AlbumDto` array) |
| GET | `/api/albums/resolve?v=&t=&a=&d=` | Find a track's album. `v` is the 11-char video id (required); `t`/`a`/`d` are title/artist/duration hints |
| GET | `/api/lyrics?v=&t=&a=&d=` | Lyrics, synced when available. `v` must be valid and `t` or `a` non-empty |
| GET | `/api/playlist?url=` | Import a public YouTube playlist/album URL (YouTube hosts only) |
| GET | `/api/prewarm/{videoId}` | Resolve and warm the CDN edge (lean path only) → `{ "ready": true }` |
| GET | `/api/stream/{videoId}` | Audio stream, supports partial content |

`/api/playlist` answers `400` for a missing or non-YouTube URL and `404` when
the playlist can't be resolved.

`/api/lyrics` responds with:

```json
{ "mode": "synced|plain|unavailable", "source": "…",
  "lines": [ { "timeMs": 1000, "text": "…" } ], "plainText": "…" }
```

### POST `/api/recommendations`

The "Made for you" feed.

```json
{
  "seedTrackIds": ["…"],
  "topArtists": ["…"],
  "excludeTrackIds": ["…"],
  "limit": 25,
  "refreshNonce": 0,
  "genres": ["chill"]
}
```

At least one seed is required (`400` otherwise). `limit` of 0 uses the engine
default of 25; larger values are clamped to 100. `refreshNonce` comes from the
watch's refresh button and rotates the seed order, so each refresh returns
different picks. `genres` are optional hints (chill, focus, workout, party,
jazz, throwback, sad, love, happy, and so on).

The response is `{ "results": [TrackDto…] }`. If an AI provider is
configured, it can re-order those results, but it never adds tracks. On a
timeout or error the classic ranking is used.

### POST `/api/mood`

Request:

```json
{ "mood": "chill", "seedTrackIds": ["…"], "excludeTrackIds": ["…"] }
```

Response: `{ "mood": "chill", "results": [TrackDto…] }`.

### POST `/api/ai/playlist`

Request:
`{ "name": "…", "genres": [], "seedTrackIds": [], "topArtists": [], "limit": 15 }`

Response:
`{ "name": "…", "tracks": [TrackDto…], "aiUsed": true|false }`

The playlist is created and saved (`201`). `limit` is clamped to 5–40.
Without an AI key you get the normal classic picks and `aiUsed` is false.
An empty pool answers `404`.

## Favorites and playlists

| Method | Path | What it's for |
|---|---|---|
| GET | `/api/favorites` | List favorites |
| POST | `/api/favorites` | Add one (body is a TrackDto) → `201` |
| DELETE | `/api/favorites/{videoId}` | Remove one → `204` |
| GET | `/api/playlists` | List playlists (`PlaylistSummaryDto`) |
| POST | `/api/playlists` | Create one (`{ "name": "…" }`) → `201` |
| GET | `/api/playlists/{id}` | Tracks in a playlist |
| PATCH | `/api/playlists/{id}` | Rename (`{ "name": "…" }`) → `204`; `404` unknown id |
| DELETE | `/api/playlists/{id}` | Delete the playlist and its tracks → `204`; `404` unknown id |
| POST | `/api/playlists/{id}/tracks` | Add a track → `201` |
| DELETE | `/api/playlists/{id}/tracks/{videoId}` | Remove a track → `204`; `*` is rejected with `400` |

`GET /api/playlists/{id}` also accepts these account references (all require
an API key to be configured):

- `account:liked` → liked songs;
- `account-mix:<browseId>` → a YouTube mix;
- `account-playlist:<browseId>` → an account playlist;
- `account-album:<browseId>` → an album opened from an artist page.

Each answers `PlaylistTracksResponse`:
`{ "id": "…", "name": "…", "tracks": [TrackDto…] }`.

## YouTube account

These routes always require `WEARSIC_API_KEY` to be configured, even on an
otherwise open server (the cookie is a full account credential). Without a key
they answer `403`.

| Method | Path | Notes |
|---|---|---|
| GET | `/api/account/status` | `hasCookie`, `connected`, `accountName`, `accountThumbnail`, `checkedAtMillis`, `error`, `authUser` |
| POST | `/api/account/cookie` | `{ "cookie": "…" }`; validated before replacing a working login |
| DELETE | `/api/account/cookie` | Sign out and clear the cookie |
| GET | `/api/account/liked?limit=` | 1–100, default 50 |
| GET | `/api/account/home-feed?shelves=&limit=` | 1–12 shelves (default 6), 1–30 per shelf (default 20) |
| POST | `/api/account/rate` | `{ "videoId": "…", "rating": "LIKE\|DISLIKE\|INDIFFERENT" }` |
| GET | `/api/account/home?limit=&refresh=` | 1–100, default 25; `refresh=1` bypasses the 60s Home page cache |
| GET | `/api/account/mixes?limit=` | 1–100, default 10 |
| GET | `/api/account/mix?id=&limit=` | 1–100, default 50 |
| GET | `/api/account/playlists?limit=` | 1–100, default 25 |
| GET | `/api/account/artists?limit=` | 1–100, default 25 |
| GET | `/api/account/artist?id=&limit=` | `id` is a channel id or artist name; limit 1–200, default 100 |
| GET | `/api/account/recommended-playlists?limit=` | 1–30, default 10 |
| POST | `/api/account/playlist/edit` | `{ "playlistId": "…", "action": "add\|remove", "videoIds": [] }` |
| POST | `/api/account/library` | `{ "action": "add\|remove", "type": "song\|album\|playlist\|artist", "id": "…" }` |

`/api/account/artist` returns `AccountArtistDetailDto`
(`id`, `name`, `subtitle`, `thumbnailUrl`, `tracks`, `albums`) or `404`.

## YouTube cookie

Both endpoints are key-gated, even when the rest of the server is open
(`403` if no API key is configured).

- GET `/api/config/youtube-cookie` → `{ "hasCookie": true|false }`
- POST `/api/config/youtube-cookie` with `{ "cookie": "…" }` to set it. The
  value is persisted and survives restarts.

## App self-update

| Method | Path | Notes |
|---|---|---|
| GET | `/api/app/version` | `available`, `versionName`, `versionCode`, `sizeBytes`, `sha256`, `notes`, `error` |
| GET | `/api/app/download` | Serves the APK; sends `X-Wearsic-Sha256` and `Content-Disposition` |
| GET | `/api/updates/manifest` | Unified view: `serverVersion`, `watch`, `phone` (each with version, sha256, size, `downloadPath`) |
| GET | `/api/updates/phone/download` | Serves the phone APK from `<state>/phone/`; sends `X-Wearsic-Sha256` |
| GET | `/api/tunnel` | Tunnel address recorded by the `wearsic cloudflare` CLI: `url` (Worker), `origin` (Quick Tunnel), `worker`, `status`, `updatedAtMillis`; nulls when none. `Cache-Control: no-store` |

Both app-download routes sit behind the normal `/api` key check. The watch
APK comes from `<state>/app/` or the newest GitHub release; the phone APK is
an optional deployment artifact dropped into `<state>/phone/` (optionally
with a `<apk>.json` sidecar for `versionCode`/`notes`). Clients read the
manifest, download over the same authenticated connection, verify SHA-256,
and hand the APK to Android's installer.

`GET /api/tunnel` reads `<state>/cloudflare.json` (written by the CLI's
supervisor); a missing or corrupt file answers 200 with null fields.

## Device pairing (Wear OS Data Layer)

Not HTTP — messages between the phone and watch apps over the Data Layer:

| Path | Sender | Payload | Receiver behaviour |
|---|---|---|---|
| `/wearsic/pairing` | phone | `"<url>\n<key>"` UTF-8 (blank key allowed for keyless LAN servers) | watch sets server URL + key |
| `/wearsic/v1/profiles` | phone | `WatchProfilesPayload` JSON (LAN + public profiles, `activate`) | watch upserts profiles and switches when `activate` |
| `/wearsic/v1/pair-request` | watch | empty | phone replies to that node with the two messages above |
| `/wearsic/v1/handoff` | either | `HandoffPayload` JSON | receiver queues the tracks at `index`/`positionMs`, pauses when `playing=false` |

## Listening history (opt-in)

Watch → server events for reporting **real** playback back to YouTube Music.
These live outside `/api` (the documented paths are `/history/*`) but carry
the same key check when `WEARSIC_API_KEY` is configured, plus their own
120/min limiter. Whether anything is forwarded to YouTube is governed
server-side by `WEARSIC_SEND_HISTORY`: unset/`0` = off, `dry` = build and
log only, `start_only` = register the play only, `1` = full reporting
(watch-time interval 20 s of real playback, 24 h queue TTL). The watch has
its own Settings → "Listening sync" toggle; both gates must be on. See
`VERIFY.md` for the end-to-end verification procedure and results.

| Method | Path | Notes |
|---|---|---|
| POST | `/history/start` | `{ "videoId": "…", "lengthSec": 0 }` → `{ "accepted": …, "reason": …, "queued": … }` |
| POST | `/history/progress` | `{ "videoId": "…", "positionSec": 0.0, "state": "playing\|paused\|buffering" }` |
| POST | `/history/end` | `{ "videoId": "…", "positionSec": 0.0, "reason": "completed\|skipped\|stopped" }` |
| GET | `/history/status` | `enabled`, `mode`, `authExpired`, `activeSessions`, `queued`, `sent`, `failed`, `dropped`, `recent[]` (last 20 attempts; never contains URLs, cookies or tokens) |

## Cache administration

Operator surface for the server's in-memory metadata caches (sizes and
removal counts only — never cache keys or values). Disk caches such as
transcoded audio files are not covered. The CLI form is
`wearsic cache [status|clear [name]]`.

| Method | Path | Notes |
|---|---|---|
| GET | `/api/cache/status` | `{ "caches": { "<name>": { "size": 0, "maxSize": 0 } } }` for every registered cache |
| POST | `/api/cache/clear` | Flush all caches → `{ "cleared": { "<name>": 0 }, "total": 0 }` |
| POST | `/api/cache/clear?name=<cache>` | Flush one cache; unknown name → `400` listing the valid set |

Valid names are whatever `/api/cache/status` reports (route caches such as
`album-search`, `related`, `recommendations`, plus service caches such as
`streams`, `ytmusic-search`, `lyrics`). Flushing forces fresh upstream
work on the next read, so clears share a small rate-limit bucket
(30/min, burst 10).

## Rate limits

Search, suggestions, related, albums, lyrics, playlist, recommendations, mood
and AI playlist share a metadata bucket of 120 requests per minute with a
burst of 40. Streams get their own 120/min bucket (burst 60), and prewarms get
240/min (burst 60), so playback isn't starved by browsing. Cache clears have
their own 30/min bucket (burst 10).

Over the limit returns `429` with `Retry-After`. The app waits that long and
retries. `503` means something upstream is unavailable, not that you're going
too fast. Failed auth attempts are throttled separately: 10 quick failures per
peer, then roughly one attempt every two seconds.

## Errors

```json
{ "error": "human-readable message" }
```

Bad input or auth gets 4xx (401 for a missing/wrong key, 403 for account
routes on an open server), missing resources 404, rate limits 429, and
upstream failures 502 or 503. Unknown routes answer `404` with
`{"error":"Endpoint not found"}` and never echo the request URI.
