# Fixing Wearsic when YouTube changes something

YouTube Music is unofficial: it changes its internal JSON without notice. This
page is the map from "what broke on the watch" to "where to fix it", so a
future breakage is a small, contained change instead of a hunt.

## 1. Where each piece lives

| Piece | File | What it talks to |
| --- | --- | --- |
| Search (YouTube Music songs/videos) | `wearsic-server/src/main/kotlin/com/wearsic/server/YTMusicService.kt` | `music.youtube.com/youtubei/v1/search` (with continuation tokens) as a guest |
| Suggestions, related, album search, playlist URL, stream target | `wearsic-server/src/main/kotlin/com/wearsic/server/YoutubeGateway.kt` | InnerTube endpoints + NewPipeExtractor fallback |
| Account (likes, mixes, home picks, artists, playlists, cookie) | `wearsic-server/src/main/kotlin/com/wearsic/server/YouTubeAccountService.kt` | the same endpoints, signed in with the cookie |
| HTTP session / cookie storage | `wearsic-server/src/main/kotlin/com/wearsic/server/YoutubeSession.kt` | cookie header + `SAPISIDHASH` |
| Audio stream URL | `wearsic-server/src/main/kotlin/com/wearsic/server/YoutubeGateway.kt` + `AudioProxy.kt` + NewPipeExtractor | `youtubei/v1/player` |
| Watch UI mapping | `app/src/main/java/com/wearsic/app/network/model/WearsicNetworkModels.kt` | the server's JSON |

All YouTube JSON parsing is **pure and unit-tested**:
`wearsic-server/src/test/kotlin/com/wearsic/server/YouTubeAccountServiceTest.kt`
(and the YTMusic tests next to it). Fixtures are trimmed real responses.

## 2. First response: is it YouTube, the cookie, or the network?

```bash
wearsic health          # server up? version?
wearsic doctor          # full checkup, exit 0 = READY
wearsic logs            # watch the request while you retry on the watch
```

- **HTTP 401/403 or "signed out"** → the cookie expired. `wearsic cookies`
  and paste a fresh one (the server verifies it now).
- **HTTP 429 / 5xx** → YouTube throttling. The server already retries with
  backoff (`UPSTREAM_MAX_RETRIES`); if it persists, wait and retry.
- **Everything empty but 200** → parsing changed. This is the common case;
  see below.
- **Server unreachable** → `wearsic status` / `wearsic restart`.

## 3. Common breakages and their fix

### The watch shows no songs, but the server answers 200
1. Find the endpoint the screen uses (`/api/search`, `/api/account/artist`,
   `/api/playlists/...`).
2. Run the matching test: `./gradlew :wearsic-server:test`.
3. Grab a fresh response from the real service and diff it with the fixture
   in the test. The renderer key usually moved or changed name
   (`musicResponsiveListItemRenderer`, `musicTwoRowItemRenderer`, …).
4. Fix the parser in `YouTubeAccountService.kt` (helpers at the bottom:
   `parseSongRow`, `parseTwoRowItem`, `thumbnail`, `findThumbnailRenderer`).
5. Add the new shape as a test fixture before fixing, so the old shape keeps
   working.

### Artist page lost its songs / albums / photo
- Songs: `artistPage` follows the "Top songs" shelf's `bottomEndpoint`
  playlist (`parseTopSongsPlaylistId`). If YouTube renames that shelf, the
  fallback is the visible 5-row preview (still better than nothing).
- Albums: only carousels titled "Albums" and "Singles & EPs" are treated as
  discography; other shelves ("Fans might also like") are not.
- Photo: the header thumbnail; `avatarAtSize` rewrites its `=s…` suffix.

### Thumbnails are missing on some lists
`thumbnail(renderer)` first tries the two classic paths, then searches the
whole row (`findThumbnailRenderer`). A new nesting shape is usually fixed
there, in one place.

### Playback fails with a stream 403
YouTube rotated its player. Update NewPipeExtractor:

```bash
# the pin lives in the server module build file
grep -n NewPipeExtractor wearsic-server/build.gradle.kts
```

Bump the version, rebuild, redeploy. This is the one dependency that must
track YouTube most closely.

### The cookie is rejected although it is fresh
- Paste a signed-in cookie from `music.youtube.com` (a full `Cookie:` header,
  a Netscape/JSON export and `wearsic cookies <file>` all work).
- It must look signed in: `normalizeCookie` accepts it only when it has
  `SID`/`SAPISID` (or `__Secure-1PSID`/`__Secure-3PSID`); a visitor-only
  cookie is rejected instead of silently showing a guest home feed.
- The server signs requests with `SAPISIDHASH`; a cookie from a different
  Google account index needs that index. The server records `authuser`
  automatically when you paste the cookie through `wearsic cookies` or
  `POST /api/account/cookie`.

## 4. Deploying the fix

The watch never talks to YouTube directly, so a parser fix needs **only a
server redeploy**:

```bash
./gradlew :wearsic-server:installDist
# copy build/install/wearsic-server/lib/*.jar into the server's lib/ dir
# copy bin/wearsic-server over the old one
# then restart so the supervisor picks it up
wearsic restart
```

(Or cut a release — `wearsic update` on the server installs it, verified,
with rollback.)

Only app-side changes (UI, player, networking model) need the APK rebuilt and
sideloaded.

## 5. Keeping it healthy

- `wearsic doctor` after every server update.
- Keep the account self-check in the Settings screen handy: it shows whether
  likes/mixes are actually coming back from YouTube.
- Prefer adding a fixture + test for every parser change; that is what makes
  the next YouTube change a ten-minute fix.

## 6. Capturing real fixtures (`WEARSIC_DUMP_FIXTURES`)

Parser changes are only as good as their fixtures, and hand-written ones go
stale. The server can capture raw InnerTube responses for you:

```bash
WEARSIC_DUMP_FIXTURES=1 wearsic restart   # or export it before wearsic start
```

- **Off by default.** With the flag unset (or anything other than `1`),
  nothing is written and request paths are untouched.
- Every real `search`, `browse`, `next` and player response body is written
  to `WEARSIC_FIXTURE_DIR` (default: `fixtures/raw` in the server's working
  directory) as `<epochMillis>-<seq>-<endpoint>.json`.
- Before writing, the body is scrubbed: `Cookie`/`Authorization`/
  `Set-Cookie` header lines, `SAPISIDHASH` proofs and `SID`/`SAPISID`/
  `HSID`-family cookie values, and every `visitorData` value are replaced
  with `<redacted>`. Dump failures are logged and swallowed — capture must
  never break the request it observes.
- Workflow: start the server with the flag on, reproduce the parser problem
  from the watch (search / open artist / play a mix), stop the server, then
  trim the newest capture down to the renderer under test and add it as a
  fixture next to a failing test.
- Even scrubbed, a raw response still contains account-linked metadata
  (titles, ids, thumbnails). Treat captures as private working material:
  review before committing any part of one.
