# Fixing Wearsic when YouTube changes something

YouTube Music is unofficial: it changes its internal JSON without notice. This
page is the map from "what broke on the watch" to "where to fix it", so a
future breakage is a small, contained change instead of a hunt.

## 1. Where each piece lives

| Piece | File | What it talks to |
| --- | --- | --- |
| Search (YouTube Music songs/videos) | `wearsic-server/src/main/kotlin/com/wearsic/server/YTMusicService.kt` | `music.youtube.com/youtubei/v1/search` (with continuation tokens) as a guest |
| **InnerTube client identities (versions/UAs/profiles)** | `wearsic-server/src/main/kotlin/com/wearsic/server/YoutubeClients.kt` | **edit this first when YouTube rejects a client or rotates one** |
| Suggestions, related, album search, playlist URL, stream target | `wearsic-server/src/main/kotlin/com/wearsic/server/YoutubeGateway.kt` | InnerTube endpoints + NewPipeExtractor fallback |
| Lean JSON parsing/ranking helpers | `wearsic-server/src/main/kotlin/com/wearsic/server/YoutubeGatewayParsing.kt` | pure functions over already-fetched bodies (visitorData, tickets, album ranking) |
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

### Stream resolve returns LOGIN_REQUIRED / 400, or URLs die ~1 MB in
Client identities in `YoutubeClients.kt` are the first thing to check —
YouTube rotates/rejects them without notice:

- **1 MB wall (403 at exactly 1,048,576 bytes):** iOS-client URLs die here
  on throttled networks; VISIONOS URLs survive. `LEAN_CLIENTS` is ranked
  for exactly this — if a new client takes over, re-probe which family's
  URLs pull whole songs and re-order the list.
- **LOGIN_REQUIRED:** that client needs a session `visitorData`
  (`wantsVisitorData = true`, sourced from `sw.js_data`); without it the
  player call is rejected before any formats come back.
- **HTTP 400 / ciphered URLs:** the client version or UA is stale (or the
  client was dropped upstream — ex-ANDROID/TVHTML5 already were). Bump the
  version/UA in `YoutubeClients.kt` from a current official client, or
  drop the profile if YouTube no longer serves it.
- The gateway hedges (VISIONOS head start, then the rest) and rotates
  pooled tickets per client family, so one dead client degrades latency
  before it degrades playback — check `/health` extraction stats and the
  server log (`Lean player … via <client>`) to see which family is answering.

### Related rail empty but search/playback fine
`parseRelatedJson` distinguishes **null** (shape not recognised → caller
falls back to full extraction) from **empty** (shape recognised, every row
filtered as short/playlist → real answer, no extractor spend). If the rail
is empty *and* extraction is slow, the shape probably changed:

1. `relatedRail` first tries the known nestings, then a bounded deep
   search for a `results` array whose rows contain
   `lockupViewModel`/`compactVideoRenderer` — keyed on row content, not
   path, so renames usually self-heal. If even that fails it returns null
   and the extractor path takes over (correct, just slow).
2. Capture a fixture (§6), diff the row renderer keys, extend
   `parseLockup`/`parseVideoRenderer` in `YoutubeGateway.kt`, and pin the
   new shape in `RelatedRailParseTest` before fixing.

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

- **Self-heal:** the server counts consecutive extraction failures; at 6+
  it probes a canary video, and if that also fails it checks for a signed
  release, stages it, and restarts (10-minute cooldown, per-version attempt
  cap). A YouTube-side breakage therefore often fixes itself within minutes
  via the one-button `extractor-hotfix` workflow — check `wearsic health`
  (extraction health + update state fields) before debugging by hand.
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
