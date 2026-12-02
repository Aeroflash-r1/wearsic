# Server API

JSON over HTTP. When `WEARSIC_API_KEY` is set, everything under `/api` needs
it, either as `X-Wearsic-Key: <key>` or `Authorization: Bearer <key>`.
`/health`, `/ready` and `/` stay public; `/diag` is public only in open mode.

`/ready` also reports `engineVersion`. These samples are rewritten by the
release tooling, so don't edit them by hand:

```json
{ "status": "ok", "version": "1.0.2", "engineVersion": "1.0.2" }
```

Tracks use the same shape everywhere:

```json
{ "videoId": "…", "title": "…", "uploader": "…", "durationMs": 0,
  "thumbnailUrl": "…", "albumName": "…", "uploadAgeText": "3 months ago",
  "streamUrl": "…", "mimeType": "audio/mp4" }
```

`albumName` and `uploadAgeText` are optional and come back as null when the
source doesn't have them. `uploadAgeText` is YouTube's own text ("17y ago")
and only feeds the recommendation engine's recency boost.

## Health and status

| Method | Path | What it's for |
|---|---|---|
| GET | `/health` | Liveness plus extraction/update stats |
| GET | `/ready` | Can it serve music now (database, extractor, ffmpeg) |
| GET | `/diag` | Verbose diagnostics; key-gated when a key is set |
| GET | `/` | Small status page |
| GET | `/api/frontdoor/probe` | Probe used by the Cloudflare front door |

## Music

| Method | Path | What it's for |
|---|---|---|
| GET | `/api/search?q=&limit=&offset=` | Search tracks. `limit` is 1–25, default 15 |
| GET | `/api/suggestions?q=` | Search suggestions |
| GET | `/api/related/{videoId}` | Related tracks |
| GET | `/api/search/albums?q=` | Search albums |
| GET | `/api/albums/resolve?trackId=` | Find a track's album |
| GET | `/api/lyrics?videoId=` | Lyrics, synced when available |
| GET | `/api/playlist?url=` | Import a public playlist by URL |
| GET | `/api/prewarm/{videoId}` | Resolve and warm the CDN edge (lean path only) |
| GET | `/api/stream/{videoId}` | Audio stream, supports partial content |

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

At least one seed is required. `limit` of 0 uses the engine default of 25;
larger values are clamped to 100. `refreshNonce` comes from the watch's
refresh button and rotates the seed order, so each refresh returns different
picks. `genres` are optional hints (chill, focus, workout, party, jazz,
throwback, sad, love, happy, and so on).

The response is `{ "results": [TrackDto…] }`. If an AI provider is
configured, it can re-order those results, but it never adds tracks. On a
timeout or error the classic ranking is used.

### POST `/api/ai/playlist`

Request:
`{ "name": "…", "genres": [], "seedTrackIds": [], "topArtists": [], "limit": 15 }`

Response:
`{ "name": "…", "tracks": [TrackDto…], "aiUsed": true|false }`

The playlist is created and saved. Without an AI key you get the normal
classic picks and `aiUsed` is false.

## Favorites and playlists

| Method | Path | What it's for |
|---|---|---|
| GET | `/api/favorites` | List favorites |
| POST | `/api/favorites` | Add one (body is a TrackDto) |
| DELETE | `/api/favorites/{videoId}` | Remove one |
| GET | `/api/playlists` | List playlists |
| POST | `/api/playlists` | Create one (`{ "name": "…" }`) |
| GET | `/api/playlists/{id}` | Tracks in a playlist |
| POST | `/api/playlists/{id}/tracks` | Add a track |
| DELETE | `/api/playlists/{id}/tracks/{videoId}` | Remove a track |

### POST `/api/mood`

Request: `{ "mood": "chill", "seedTrackIds": [], "excludeTrackIds": [] }`

Response: `{ "tracks": [TrackDto…] }`

## YouTube cookie

Both endpoints are key-gated, even when the rest of the server is open.

- GET `/api/config/youtube-cookie` → `{ "hasCookie": true|false }`
- POST `/api/config/youtube-cookie` with `{ "cookie": "…" }` to set it. The
  value is persisted and survives restarts.

## Rate limits

Search, suggestions, related, albums and recommendations share a metadata
bucket of 120 requests per minute with a burst of 40. Streams get their own
120/min bucket (burst 60), and prewarms get 240/min (burst 60), so playback
isn't starved by browsing.

Over the limit returns `429` with `Retry-After`. The app waits that long and
retries. `503` means something upstream is unavailable, not that you're going
too fast. Failed auth attempts are throttled separately: 10 quick failures per
peer, then roughly one attempt every two seconds.

## Errors

```json
{ "error": "human-readable message" }
```

Bad input or auth gets 4xx, missing resources 404, rate limits 429, and
upstream failures 502 or 503.
