# STUDY.md - sending real listening history back to YouTube Music

> **Historical note:** this is the Phase-0 study written *before* the feature
> was implemented. File:line references are as of that writing and no longer
> match the tree, section A describes the pre-feature state (since changed),
> and section C lists what "Phase 1" set out to do. For the shipped design
> see the README's "Listening history" section and `VERIFY.md`.

Notes from reading this repository on branch `feature/send-history`,
ytmusicapi (`sigma67/ytmusicapi`) and the scraper core of a public open-source
YouTube Music client (commit `36db877b583b`) before writing any code.

---

## A. Wearsic today

### A.1 Server stack and layout

- Kotlin/JVM, Ktor 2.3.12 (CIO engine), kotlinx.serialization, SQLite JDBC, NewPipeExtractor
  0.26.5. Entry point `wearsic-server/src/main/kotlin/com/wearsic/server/Application.kt`.
- Routes live under `route("/api")` (`Application.kt:840`), plus top-level `/health`
  (`:709`), `/blob` (tracing only, `:721`), `/`, `/setup`, `/diag`, `/ready`.
- Existing API endpoints relevant here (`Application.kt`): `/api/stream/{videoId}` (`:1108`),
  `/api/prewarm/{videoId}` (`:1134`), `/api/search` (`:1149`), `/api/related/{videoId}`
  (`:1185`), `/api/account/status` (`:1606`), `/api/account/cookie` (`:1610`/`:1640`),
  `/api/account/rate` (`:1662`), `/api/config/youtube-cookie` (`:1570`/`:1583`).
- API auth: `X-Wearsic-Key` or `Authorization: Bearer` checked by the plugin-phase
  interceptor (`Application.kt:860-890`); failures hit a 30/min limiter.

### A.2 Cookie storage and loading

- `wearsic-server/src/main/kotlin/com/wearsic/server/YoutubeSession.kt`
  - Env `WEARSIC_YOUTUBE_COOKIE` first, then the SQLite `settings` row `youtube_cookie`
    (`:16-34`); runtime updates are written back to SQLite (`:37-43`).
  - `authUser` (browser account index) persisted as `youtube_authuser` (`:49-70`).
- Cookie paste/validation/normalization: `YouTubeAccountService.kt`
  - `normalizeCookie()` (`:97-130`) accepts bare cookie, DevTools header, JSON export,
    Netscape file; rejects visitor-only cookies.
  - `authUser` discovery (`:266`).
- Settings table: `Database.kt:201`.

### A.3 SAPISIDHASH / authenticated Google requests today

- `YouTubeAccountService.sapisidHash(cookie, origin, nowMs)` (`:67-79`):
  `SAPISIDHASH <ms>_<sha1("<ms> <SAPISID> <origin>")>`.
- `postOnceAttempt()` (`:1637-1661`) is the existing authenticated-JSON helper for
  `music.youtube.com`: `Content-Type`, `Origin: https://music.youtube.com`, browser UA,
  `X-Goog-AuthUser`, `X-YouTube-Client-Name: 67`, `X-YouTube-Client-Version`
  (`YTMusicService.clientVersion()`, `YTMusicService.kt:107-110`), `Cookie`, and
  `Authorization: SAPISIDHASH …`. It is the natural basis for the tracking calls.
- The Innertube player call (`YoutubeGateway.kt:203`, `fetchLeanFormats` ~`:1845-1885`)
  currently uses VISIONOS/IOS/ANDROID_VR client identities and attaches the cookie
  (`:1861`) but does **not** compute SAPISIDHASH and does **not** parse
  `playbackTracking` from the response. It only reads `streamingData`/formats.

### A.4 How play events reach the server from the watch

**They do not.** There is no `/history`, `/playback` or scrobble endpoint, and the app's
API client (`WearsicHttpApiClient.kt`) has no progress/event call. The only
listening-derived signal today is the opt-in auto-like:

- `WearsicPlayerViewModel.kt:126-165`: after 45 s of continuous playback (skip cancels),
  when `shareListening` is on and the account is connected, it calls
  `accountViewModel.rate(track.id, "LIKE")` → `POST /api/account/rate`.
- The comment at `:128` states the previous assumption: "YouTube's API accepts no raw
  play history, so what we CAN send is a like." That assumption is what this feature
  revisits: real clients do post playback and watch-time pings.

### A.5 Watch app state available for real events

`PlaybackUiState` (`app/src/main/java/com/wearsic/app/model/WearsicModels.kt:109-124`):
`currentTrack`, `isPlaying`, `isBuffering`, `currentPositionMs`, `durationMs`,
`playbackError`, queue fields. Exposed as `PlaybackViewModel.uiState`
(`PlaybackViewModel.kt:22`), fed by `WearsicPlaybackController` (Media3/ExoPlayer).
This is enough to emit real start/progress/pause/seek/end events with true positions.

### A.6 Existing user toggle and storage

- DataStore key `share_listening_with_account` (`WearsicPreferencesRepository.kt:75`),
  `shareListeningFlow` / `setShareListening` (`:298-305`).
- UI: "Listening sync" pill, subtitle "On · auto-likes"/"Off · not shared"
  (`SettingsScreen.kt:880-890`, wiring `WearsicNavigation.kt:626,711`,
  `SettingsViewModel.kt:99`).
- Server-side there is no matching setting yet; the new feature adds
  `WEARSIC_SEND_HISTORY` (off unless `1`, `dry` for dry-run) and the watch toggle.

---

## B. How the reference client does it

Its scraper lives in a pinned `core` module (commit `36db877b`); the paths
below are relative to that module.

### B.1 Where the tracking URLs come from

- `PlayerResponse.playbackTracking` is parsed by the scraper's models. The URLs used are:
  - `playbackTracking.videostatsPlaybackUrl.baseUrl` (start/registration ping)
  - `playbackTracking.videostatsWatchtimeUrl.baseUrl` (watch-time pings)
  - `playbackTracking.atrUrl.baseUrl` (ATR ping)
- `data/src/commonMain/.../repository/StreamRepositoryImpl.kt:61-73` and `:266-278`
  store them after rewriting `https://s.youtube.com` → `https://music.youtube.com`.
- The `/player` call that returns them is made by
  `service/kotlinYtmusicScraper/.../YouTube.kt:1614-1738` (`player()`), using
  **`WEB_REMIX`** (`:1637`) and an **authenticated** client (cookie + SAPISIDHASH via
  `Ytmusic.kt:232-262`). It passes the **cpn into the player call** (`:1625-1635`), so the
  returned tracking URLs are bound to that cpn.

### B.2 cpn generation

`YouTube.kt:1625-1635`: 16 characters, each from
`abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_` via
`Random.nextInt(0, 64)`. ytmusicapi uses the same alphabet and length
(`ytmusicapi/mixins/library.py:337-339`).

### B.3 The calls and their parameters

`Ytmusic.kt:974-1040` (HTTP layer):

- `initPlayback(url, cpn, customParams, playlistId)` = **GET** `<trackingUrl>`
  with `ver=2`, `c=WEB_REMIX`, `cpn=<cpn>`, then every custom param, and when a
  playlist is known `list=<playlistId>&referrer=https://music.youtube.com/playlist?list=<id>`.
  Headers added: `X-Goog-Event-Time` and `X-Goog-Request-Time` (epoch ms) on top of the
  authenticated `ytClient` headers (cookie, `Authorization: SAPISIDHASH`, `x-origin`,
  `X-Goog-AuthUser`, `X-YouTube-Client-Name/Version`, UA).
- `atr(url, cpn, …)` = **POST** with `cpn`, same headers/params.

Sequence in `YouTube.kt:1791-1830` (`initPlayback`):

1. GET playback URL (`ver=2&c=WEB_REMIX&cpn=…`) → expects **204**.
2. GET watch-time URL with `st=0&et=5.54` → 204.
3. `delay(5000)`; POST ATR URL with `cpn` → 204.
4. `delay(500)`; GET watch-time URL with `st=0,5.54&et=5.54,<second>`.

Cadence in `data/src/androidMain/.../mediaservice/MediaServiceHandlerImpl.kt:808-886`:

- `initPlayback()` (`:808-831`) starts the sequence when the feature is on
  (`:533-536`, `dataStoreManager.sendBackToGoogle == TRUE`).
- `updateWatchTime()` (`:833-886`) collects real player progress; every time the
  position advances ~20.23 s it adds `second + 20.23` and sends
  `st=<previous pair>&et=<next pair>`; near the end it clears the list and sends the
  full ping (`updateWatchTimeFull`, `st=len&et=len`, where `len` is read from the
  watch-time URL with `Regex("len=([^&]+)")`, `YouTube.kt:1759-1779`).
- Everything runs in a coroutine (`jobWatchtime`), cancelled on track change.

### B.4 ytmusicapi's minimal version

`ytmusicapi/mixins/library.py:323-345` (`add_history_item`):

- Takes a song dict from `get_song`, reads
  `playbackTracking.videostatsPlaybackUrl.baseUrl`.
- Generates a 16-char cpn from the same alphabet (`randint(0,256) & 63`).
- GET with `ver=2`, `c=WEB_REMIX`, `cpn=<cpn>`; **204 = success**.
- Requires the same authenticated `YTMusic` instance that did `get_song` (same
  cookie/SAPISIDHASH context).

### B.5 What this proves and what depends on the client

- Posting the playback URL is enough to register a history item (ytmusicapi does only
  that); watch-time and ATR pings add the watched-duration/telemetry detail that
  improves the "listened" signal.
- The tracking URLs are only returned by an authenticated player response. Wearsic's
  current VISIONOS lean call is for stream URLs; a separate authenticated WEB_REMIX
  player call is needed for tracking.

---

## C. Implications for the Wearsic design (for Phase 1, not implemented)

1. **New TrackingService on the server**, off the audio path. It needs its own bounded
   queue and HTTP calls (≈5 s timeout), reusing the `YouTubeAccountService` auth helpers.
2. **Background authenticated `/player` call** per play (WEB_REMIX + cookie +
   SAPISIDHASH + cpn) to obtain `playbackTracking`; never on the `/api/stream` hot path.
3. **Watch → server events**: `POST /history/start|progress|end` (no such endpoints
   exist today), authenticated like the rest, feeding the session object.
4. **Real positions only**: `PlaybackUiState.currentPositionMs`/`durationMs` are the
   truth source; seek/pause/skip must shape `st`/`et` ranges, and the final ping uses
   the true last position.
5. **Feature gate**: server `WEARSIC_SEND_HISTORY=1` (off by default, `dry` for dry-run)
   plus the existing watch toggle (`share_listening_with_account`), extended from
   "auto-likes" to "send listening history".
6. **Persistent retry queue**: SQLite is already available; events must survive
   restarts and be dropped after a TTL.

Open questions to settle in Phase 1: whether the `/player` tracking call can reuse the
existing lean response when it already carries `playbackTracking`; exact ping cadence
(the reference client sends about every 20 s; the 10-30 s range was requested); whether to send ATR; and how the
watch toggle should be surfaced now that the server has an env gate too.
