# Changelog

All notable changes are documented here. Format roughly follows
[Keep a Changelog](https://keepachangelog.com/).

## [1.0.0] — 2026-11-23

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
