# VERIFY.md — real-account verification of listening-history reporting

This page is both the result of the verification I could run here and the
exact procedure to finish it on a device that can actually play a song.

**Status in this environment: NOT fully verified.** The agent runs on the
server phone inside proot/Termux: no watch is connected over adb, and there
is no audio output device, so a *real* play cannot be produced. Sending a
play ping without playback would be fake data, which the feature explicitly
never does. What WAS verified is listed at the bottom.

## Prerequisites

1. The server runs a build with this feature and the real YouTube Music
   cookie is configured (`wearsic cookies` or Settings → Account).
2. The watch app is installed and connected to the server.
3. History is enabled on both sides:
   - server `.env`: `WEARSIC_SEND_HISTORY=1` (use `dry` for step 0), then restart
   - watch: Settings → "Listening sync" → On

## 0. Dry run (safe, nothing reaches YouTube)

With `WEARSIC_SEND_HISTORY=dry`, play any song for ~30 s. In the server log:

```
history start host=music.youtube.com pathLen=... params=[ver,c,cpn] status=dry-run
history watchtime host=... params=[ver,c,cpn,st,et] status=dry-run
```

No request leaves the server. This proves the tracking URLs resolved and the
parameters were built.

## 1. One full song, real send

With `WEARSIC_SEND_HISTORY=1`, play one song to the end. Then:

```bash
# queue/status counters (authenticated like the rest of the API)
curl -s -H "X-Wearsic-Key: $WEARSIC_API_KEY" http://127.0.0.1:8080/history/status
```

Expected: `activeSessions` back to 0, `sent` increased, `authExpired=false`,
and a log line per request with its HTTP status (204 = accepted):

```
history start   host=music.youtube.com pathLen=... params=[ver,c,cpn] status=204 ms=...
history watchtime ... params=[ver,c,cpn,st,et] status=204
history watchtime ... params=[ver,c,cpn,st,et] status=204
```

Then open <https://music.youtube.com/history> on another device and look for
the song. Allow a few minutes. Alternatively, the server can browse the
account history with the same cookie (`FEmusic_history`); check for the
videoId there.

## 2. Skip at ~20 s

Start a song, skip at ~20 s. Expect one watchtime ping with a short `st`/`et`
range (e.g. `st=0&et=20`) and no full-length ping. The song must appear as a
partial listen, with no error in the log.

## 3. Feature off sends nothing

Set `WEARSIC_SEND_HISTORY=0` (or toggle the watch setting off), restart, play
a song. Expect zero `history` request lines and an unchanged `sent` counter.

## 4. Server stops mid-song

Kill the server while a song plays. Expect either a final ping queued before
exit, or the queue file keeping the pending events for the next start
(`<state>/history-queue.jsonl`). After restart, `/history/status` must show no
stuck session (`activeSessions=0` after the 120 s watchdog at the latest).

## 5. If history does NOT update, check in this order

1. Watch history is not paused/cleared on the account
   (<https://myactivity.google.com/product/youtube>).
2. The player response carried `playbackTracking` (the log says
   `history resolve failed` if not).
3. The cookie is valid (`/api/account/status` → connected) and SAPISIDHASH is
   accepted (a 401/403 sets `authExpired=true` and pauses sends).
4. Parameters differ from the reference: compare the logged parameter NAMES
   (`ver,c,cpn,st,et`) with STUDY.md.
5. The cpn is constant for the whole play (16 URL-safe chars) and never
   regenerated between pings.

## 6. Recommendations over time

Immediate verification is impossible: recommendations adapt over days. To
observe it: watch the Home feed, "Listen again", "Mixed for you" and radio
seeds before/after a week of normal listening, and compare which artists
appear. Keep the feature on for the comparison.

---

## What was actually verified here

- Protocol grounded in real source: SimpMusic (`core` pinned commit) and
  ytmusicapi's `add_history_item` (see STUDY.md).
- Live with the real account: the authenticated VISIONOS player response
  contains `playbackTracking.videostatsPlaybackUrl`,
  `videostatsWatchtimeUrl` and `atrUrl` (host `s.youtube.com`, no cpn bound;
  the client adds `ver=2&c=WEB_REMIX&cpn=`).
- Unit + integration tests: cpn, played ranges (normal/seek/back/pause),
  completed vs skipped pings, queue persistence/cap/TTL, duplicate and
  out-of-order events, auth expiry, dry-run, and an exact wire-request test
  against a local recording endpoint (method, all query params, auth headers).
- Dry-run through the real server with real tracking URLs (see the final
  summary) — nothing was sent to YouTube.

## What was NOT verified

- A real play reaching YouTube and appearing in the account's history
  (no watch/adb and no audio output in this environment).
- Watch-time acceptance by YouTube's servers beyond the mocked 204.
- Whether recommendations actually change (cannot be verified immediately).
