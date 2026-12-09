# VERIFY.md - real-account verification of listening-history reporting

This page records what the verification run in this environment found, and
how to finish it on a watch that can actually play a song.

**Status: verified with real plays (2026-12-08).** The start, watch-time
and ATR pings below were each sent from real watch playback and the played
songs appeared in the account's YouTube Music history exactly once (see
"Step 2c" and the entries under it). What cannot be verified immediately is
the downstream effect on recommendations, which adapts over days. The
procedure below is how to re-verify on an account; the dated entries are
the record of the verification runs. Sending a play ping without playback
would be fake data, and this feature never does that.

## Prerequisites

1. Server runs a build with this feature; the real YouTube Music cookie is set
   (`wearsic cookies` or Settings → Account).
2. Watch app installed and connected; Settings → "Listening sync" → On.
3. The server env decides what is forwarded; restart the engine after changing it.

## Reading `/history/status`

```bash
curl -s -H "X-Wearsic-Key: $WEARSIC_API_KEY" http://<server>:8080/history/status
```

```json
{
  "enabled": true, "mode": "live", "authExpired": false,
  "activeSessions": 1, "queued": 0, "sent": 3, "failed": 0, "dropped": 0,
  "recent": [
    {"kind": "start",    "status": "204", "latencyMs": 210, "queueLen": 0},
    {"kind": "watchtime","status": "204", "latencyMs": 180, "queueLen": 0},
    {"kind": "watchtime","status": "204", "latencyMs": 175, "queueLen": 0}
  ]
}
```

`recent` keeps the last 20 attempts (newest last): kind, HTTP status (or
`dry-run` / `auth-expired` / `timeout` / `error`), latency, queue length and a short
reason. It never contains URLs, cookies or tokens.

## Step 0 - start-only (confirm the song appears before watch time)

1. Server `.env`: `WEARSIC_SEND_HISTORY=start_only`, restart.
2. Play one song on the watch for ~30 s.
3. `history/status` → `"mode": "start_only"` and one `{"kind":"start","status":"204"}`
   in `recent`. No `watchtime` entries.
4. Open <https://music.youtube.com/history> on another device. The song should
   appear within a few minutes.

If it does not, stop and use the diagnosis order at the bottom.

## Step 1 - full mode (watch time)

1. `.env`: `WEARSIC_SEND_HISTORY=1`, restart.
2. Play a song for at least 60 s (keep it playing).
3. `history/status` → `start` 204, then `watchtime` 204 entries roughly every 20 s
   of *real played media* (pauses and buffering do not produce pings).
4. Server log (redacted names only):
   ```
   history start    host=s.youtube.com pathLen=… params=[ver,c,cpn] status=204
   history watchtime host=… params=[ver,c,cpn,st,et,cmt] status=204   (+final=1 on the closing ping)
   history atr      host=… params=[cpn] status=204
   ```

## Step 2 - skip test

Play ~25 s and skip to the next song. Expected in `recent`: a `watchtime` 204 with
`st=0&et≈25` and `final=1`, and no full-length ping. No errors.

## Step 3 - feature off sends nothing

Set `WEARSIC_SEND_HISTORY=0` (or toggle the watch setting off), restart, play a song.
`history/status` shows `"enabled": false`; `sent` does not change; no `history`
request lines.

## Step 4 - server stops mid-song

Kill the engine while a song plays. Either a final ping was queued before exit, or
the pending events survive in `<state>/history-queue.jsonl`. After restart,
`activeSessions` must return to 0 (the 120 s watchdog at the latest) with no stuck
session.

## If history does NOT update, check in this order

1. Watch history paused/cleared on the account
   (<https://myactivity.google.com/product/youtube>).
2. The player response carried `playbackTracking` (log: `history resolve failed`).
3. Cookie valid (`/api/account/status` → connected) and SAPISIDHASH accepted
   (`authExpired: true` means a 401/403 and sends are paused until the cookie changes).
4. Parameter names differ from the reference (`ver,c,cpn,st,et,cmt`, plus
   `final` on the closing ping; `len`
   is already in the tracking URL).
5. `cpn` is constant for the whole play (16 URL-safe chars).

## Recommendations over time

Immediate verification is impossible: recommendations adapt over days. Watch the
Home feed, "Listen again", "Mixed for you" and radio seeds before/after a week of
normal listening with the feature on.

---

## Step 2c (2026-12-08) - ATR after the first watch-time ping

Real playback sent the ATR ping right after a watch-time ping:

```
atr host=s.youtube.com pathLen=14 params=[cpn]  HTTP 204
```

Five songs were streamed in this window (7Pqli0jTnSI, XmN4pI0oD88, Eorjaf0n-Gg,
3_g2un5M350, mLaQwQHpP6A); every one appears in Today exactly once (15
occurrences each). Full shape is now verified with real plays:

- start:     `ver,c,cpn`
- watchtime: `ver,c,cpn,st,et,cmt` (+ `final=1` on the closing ping)
- atr:       `POST cpn`

The start and ATR shapes match the reference client, and so do the `st`/`et`
watch-time pairs. The extra `cmt` and the closing `final=1` are additions made
here and verified with real plays. `rt` was dropped.

## Step 2b (2026-12-08) - final=1 on the closing ping

Real play of "Dhundhala" (Yashraj / Talwiinder, AnAs45V8CEg), not in this or
last week's history:

```
watchtime ... params=[ver,c,cpn,st,et,cmt,final]  HTTP 204   (closing ping)
```

Periodic watch-time pings carry no `final` param (checked in the unit test);
every closing ping in this run did. The song appears in Today exactly once
(15 occurrences, same as the control). ATR still off.

## Step 2a (2026-12-08) - watch-time with st, et, cmt

`rt` was dropped, the `final` param was removed
and the ATR ping disabled, so only the new watch-time params were under test.
Real plays through the test build sent:

```
watchtime host=s.youtube.com pathLen=20 params=[ver,c,cpn,st,et,cmt]  HTTP 204
```

Both songs played in that window - "Heartless" (s40BTpfAELs) and
"DRAKE - QUEBEC" (-Ldb5xmtVEo) - appear in the Today shelf exactly once
(15 occurrences in the browse response, the same count as the control's
single entry). No duplication, no missing entry.

## Step 1 (2026-12-08) - control-exact start ping REGISTERS history

Code: `54b39f3` (WEB_REMIX tracking resolve with a current signatureTimestamp,
`s.youtube.com` used as returned, SAPISIDHASH in seconds, X-Goog-Visitor-Id,
start ping params `ver,c,cpn` only).

- `signatureTimestamp` = days since the Unix epoch minus one, computed per
  call from the clock (ytmusicapi's `get_datestamp() - 1`); never hardcoded.
  A stale value is what made WEB_REMIX answer UNPLAYABLE.
- Real watch play of "Headlines" (Drake, Sn3SUnL44w4), absent from this and
  last week's history, through the debug test build:
  `start host=s.youtube.com pathLen=19 params=[ver,c,cpn] status=204`.
- The song appeared in the "Today" history shelf within about a minute and
  was still there after 5 minutes. The shelf repeats the same entry many
  times in the browse response (the ytmusicapi control did exactly the same),
  so that is response shape, not multiple plays.

## Control experiment (2026-12-08) - the account and cookie DO work

`ytmusicapi.add_history_item` for "Meaningless Love" (1nonly, SOTIrT6Io68), a
song absent from this week's and last week's history, returned 204 and the
song appeared in the "Today" history shelf within ~1 minute. So the account,
the cookie and the watch-history setting are fine; the problem is Wearsic's
request or the tracking URLs it uses.

Captured control request (empirical, secrets redacted):

| Aspect | ytmusicapi control | Wearsic start ping |
|---|---|---|
| URL host | `s.youtube.com` (as returned) | `music.youtube.com` (rewritten) |
| Params | `ver,c,cpn` (+ `docid,len` from the URL) | `ver,c,cpn,cmt,rt,final` |
| Headers | `authorization (SAPISIDHASH)`, `cookie`, `origin`, `user-agent`, `x-goog-authuser`, `x-goog-visitor-id` | `authorization (SAPISIDHASH)`, `cookie`, `origin`, `user-agent`, `x-goog-authuser`, `x-youtube-client-name/version` |
| SAPISIDHASH timestamp | seconds | milliseconds |

## WEB_REMIX player: needs a CURRENT signatureTimestamp, not a PO token

Probed with the real cookie against `music.youtube.com/youtubei/v1/player`:
WEB_REMIX answers `UNPLAYABLE: "The page needs to be reloaded."` unless
`playbackContext.contentPlaybackContext.signatureTimestamp` is a current
value. Measured: `20794` (days since epoch) → OK with `playbackTracking`;
`25000` → OK; `20073` → UNPLAYABLE; `19000` → UNPLAYABLE. VISIONOS/IOS
streaming is unaffected and stays the streaming client.

## Earlier real-account run (2026-12-08) - history did NOT update with Wearsic's pings

A real watch (SM-L310, debug build beside the release app) played songs through
the real server. The watch -> server half worked: real Media3 positions
produced sessions, and every ping was accepted:

```
start     params=[ver,c,cpn,cmt,rt,final]   HTTP 204  (141 ms)
watchtime params=[ver,c,cpn,st,et,cmt,rt,final] HTTP 204
atr       params=[cpn]                     HTTP 204
```

14 requests across several songs, 0 failures, no auth expiry. Yet:

- the songs did not appear in the account's YouTube Music history
  (`FEmusic_history`: "This week"/"Last week" shelves, newest entry from
  before the test), checked repeatedly over several minutes;
- they did not appear in the plain YouTube watch history (`FEhistory`) either;
- adding the cpn to the player call (so the tracking URLs are bound to the
  session cpn, as the reference client does) and retrying changed nothing: all pings 204,
  no history row.

So the pings are accepted but the play is not attributed to the account. The
remaining differences from the references are: they use a WEB_REMIX player
response (this server's WEB_REMIX player answers UNPLAYABLE "The page needs to
be reloaded", likely a PO-token requirement), and the account's history setting
could not be inspected directly from here (the existing "This week" entries
suggest it is on, but a recent pause cannot be ruled out). **The feature is not
proven to work end to end.**

## What was verified in this environment

- Protocol grounded in real implementations: ytmusicapi `add_history_item`,
  Metrolist + innertubex (`registerPlayback` / `registerWatchtime`, params
  `ver,c,cpn,st,et,cmt,rt,final,fmt`).
- Live with the real account: the authenticated VISIONOS player response contains
  `playbackTracking.videostatsPlaybackUrl`, `videostatsWatchtimeUrl` and `atrUrl`
  (host `s.youtube.com`, `len` already present, no `cpn`; the client adds it).
- Unit + integration tests: cpn, real played ranges (normal/seek/seek-back/pause/
  buffering), dedup against already-reported ranges, completed vs skipped final
  pings, `final=0/1`, `cmt`/`rt`, queue persistence/cap/TTL, duplicates,
  out-of-order, auth expiry, dry-run, start-only, a hanging send that never blocks
  the event API, and an exact wire-request test against a local recording endpoint.
- Feature off: no tracking resolve and no queue writes (tested).
- Dry run through the real server with real tracking URLs (nothing sent to YouTube).

## What was NOT verified

- A real play reaching YouTube and appearing in the account's history: this
  FAILED in the earlier run documented above and was then fixed and verified
  (Step 2c). Recommendation effects still cannot be verified immediately.
- Watch-time acceptance by YouTube beyond the mocked 204.
- Whether recommendations change (cannot be verified immediately).
