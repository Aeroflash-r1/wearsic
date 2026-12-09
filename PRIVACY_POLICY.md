# Wearsic Privacy Policy

Last updated: 2026-12-07

## 1. Overview

Wearsic is a music player for Wear OS that streams content from YouTube via
a **self-hosted server that you run**. No cloud service operated by the
maintainers is involved. This policy describes what data is handled, where
it lives, and how it is shared.

## 2. Data stored on your watch

The App stores the following **locally on your device**:

- your server address and API key (DataStore);
- favorites, recently played tracks, downloads and lyrics cache (Room
  database on the watch);
- downloaded audio under the app's files directory, plus playback and image
  caches;
- app preferences (theme, accent, crossfade, etc.);
- a local diagnostics journal (`wearsic_diagnostics/`) written by the startup
  logger.

This data never leaves your watch except in the requests described below.
Android cloud backup and device-to-device transfer exclude the settings file
(which holds the server URL and API key), downloaded audio and the
diagnostics journal, as declared in `backup_rules.xml` and
`data_extraction_rules.xml`.

## 3. Data stored on your server

The Server stores, on your own machine:

- in SQLite (`wearsic.db`): your favorites and playlists, surrogate-ID
  matches, cached stream target URLs (with expiry), YouTube account settings
  (authuser index, throttle markers, and the YouTube cookie — encrypted at
  rest with AES-256-GCM; see `WEARSIC_COOKIE_ENCRYPTION_KEY` in
  `.env.example`);
- in its state directory (`wearsic-state/` by default): staged engine updates
  and update state, a cached Wear OS APK for in-app updates, temporary
  transcoded audio, and up to 20 crash reports;
- in `.env`: the API key (and any optional provider keys you add).

This database and state live on your own machine and are never transmitted
to us.

## 4. Network connections

The App talks to **your** Server. The Server (and in some cases the watch)
then talks to:

- **YouTube / YouTube Music** (`music.youtube.com`, `youtube.com`,
  `googlevideo.com`): search queries and video IDs are sent to resolve and
  stream tracks. Artwork thumbnails (`ytimg.com`, `googleusercontent.com`)
  are loaded by the watch's image loader.
- **LRCLIB** (`lrclib.net`): when lyrics are requested, the track title,
  artist, duration and video ID are sent to look them up.
- **GitHub Releases** (`api.github.com`, `objects.githubusercontent.com`):
  the Server checks for and downloads engine/app updates. As with any HTTPS
  request, GitHub sees the server's IP address, but no account or listening
  data is sent.
- **Your chosen AI provider** (optional, see section 6).
- **Cloudflare or Tailscale** only if you set them up yourself to reach the
  Server remotely; that traffic is between you and those services under
  their terms.

Wearsic does **not** upload your favorites list or personal data to YouTube
beyond the specific track or query you request. Your use of YouTube's
services is additionally governed by Google's privacy policy and the YouTube
Terms of Service (see `TERMS_OF_SERVICE.md`).

## 5. Optional: YouTube cookie

If you configure a YouTube cookie (a bot-challenge workaround), it is used
only to authenticate requests from your Server to YouTube. It is stored
locally on your Server and never logged or transmitted anywhere else.

## 6. Optional: AI provider

If you configure an OpenAI-compatible API key (`WEARSIC_AI_API_KEY`), song
titles and artist names from your recommendation pool are sent to that
provider **only** to re-rank suggestions. This is disabled by default. You
are responsible for the provider you choose and its privacy terms. Plain
HTTP is only accepted for a loopback provider on the same machine.

## 7. Audio content

The Server **relays** audio streams from YouTube to your watch. It does not
permanently store audio you stream; a bounded, temporary transcode cache may
hold converted audio under the state directory. Downloaded tracks are stored
only on your watch when you explicitly download them.

## 8. Analytics

Wearsic does **not** include analytics, advertising SDKs, or remote
telemetry. The Server keeps local counters and latency statistics for its own
`/health` and dashboard.

## 9. Your choices

- You can delete your server database and state directory to erase
  server-side state.
- You can clear App data on the watch to erase local state.
- You can disable the AI provider or remove the YouTube cookie at any time.

## 10. Contact

For privacy questions, open an issue at
https://github.com/Aeroflash-r1/wearsic/issues.
