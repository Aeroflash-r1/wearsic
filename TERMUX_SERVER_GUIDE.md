# Wearsic Server — Termux Guide

This guide covers running the Wearsic server on an Android phone with
Termux. The server is a small Ktor process that bridges your watch to
YouTube.

## Requirements

Only **Termux** (F-Droid version recommended) and ~200 MB free space. The
installer handles everything else — Java, curl, unzip, openssl and ffmpeg
are installed automatically when needed.

## Install — one line

Paste this into Termux and press enter:

```bash
curl -fsSL https://raw.githubusercontent.com/Aeroflash-r1/wearsic/main/install.sh | bash
```

That's it. It installs the dependencies, downloads the latest verified
release (checksum + signature checked), installs the `wearsic` command,
creates your config with an auto-generated API key, and starts the server.
First run takes a few minutes; afterwards it's instant.

> Alternative: download the release installer and run it the same way:
> ```bash
> curl -fsSL https://github.com/Aeroflash-r1/wearsic/releases/latest/download/wearsic-server-v1.0.1.sh -o wearsic-server.sh
> chmod +x wearsic-server.sh && ./wearsic-server.sh install
> ```

When it's done, find your connection details:

```bash
wearsic url    # prints the LAN address and the auto-generated API key
```

Use those two values in the watch app to pair. That's the whole setup.

## Everyday commands

```bash
wearsic start
wearsic stop
wearsic status
wearsic restart
wearsic url    # LAN address + API key (pairing)
wearsic logs   # watch the server log live
wearsic update # update to the latest release (verified + rollback)
```

The server listens on `0.0.0.0:8080` by default. Override with
`PORT=9000 wearsic start`.

## Pair the watch

1. On the watch, open **Wearsic → Settings → Server URL / API key**.
2. Use the address from `wearsic url`.

Or push the pairing file over adb (no typing on the watch):

```bash
wearsic pair
```

Sideload a release APK with the CLI:

```bash
wearsic sideload v1.0.1
```

Health panel shows the running engine version (CLI box):

```
│   version     v1.0.1   │
```

This writes `wearsic-pairing.env` into the app's external files directory;
the app applies and deletes it on next launch.

## Optional: expose beyond your LAN

- **Cloudflare tunnel** (public HTTPS URL):
  ```bash
  wearsic cloudflare
  ```
- **Tailscale** (private mesh): install Tailscale on the phone, then use
  the Tailscale IP/`--ts` flag. The server URL stays private.

## YouTube cookie (bot-wall workaround)

If searches/streams fail with "bot challenge" style errors, add a YouTube
session cookie:

```bash
wearsic cookies
```

The cookie is stored locally and sent only to YouTube.

## AI re-ranker (optional)

Any OpenAI-compatible provider can personalize "Made for you":

```bash
export WEARSIC_AI_API_KEY=gsk_...
export WEARSIC_AI_BASE_URL=https://api.groq.com/openai/v1
export WEARSIC_AI_MODEL=llama-3.3-70b-versatile
wearsic restart
```

If any AI call fails the server silently falls back to classic ranking.

## Self-hosted security

- The installer already generates `WEARSIC_API_KEY` into `.env`; set a
  longer one (or rotate it with `wearsic api-key`) if the server is reachable
  beyond your phone.
- Never expose an unauthenticated server to the public internet.
- Keep the YouTube cookie and AI key secret.

## Troubleshooting

| Symptom | Likely fix |
|---|---|
| Watch can't reach server | Same Wi-Fi; check `wearsic url`; firewall |
| Opus/WebM songs 503 | `pkg install ffmpeg` then restart |
| Search/stream bot challenges | Add a YouTube cookie (`wearsic cookies`) |
| Server not starting | Check `wearsic-server.log`; JDK 17+ |
| Streaming is slow | Prewarm on the watch improves first-byte |

Full server details: [wearsic-server/README.md](wearsic-server/README.md).
