# Running the server in Termux

The server is a small Ktor process that sits between the watch and YouTube.
An old Android phone running Termux is enough to host it; most of this guide
works the same on any Linux machine.

## What you need

Termux, preferably the F-Droid build, and about 200 MB of free space. The
installer brings in Java, curl, unzip and openssl, plus ffmpeg when a track
needs transcoding. You don't have to install those yourself.

## Install

Paste this into Termux:

```bash
curl -fsSL https://raw.githubusercontent.com/Aeroflash-r1/wearsic/main/install.sh | bash
```

The script installs the dependencies, downloads the newest release and checks
its checksum and signature, writes `.env` with a generated API key, installs
the `wearsic` command, and starts the server. First run takes a few minutes.

```bash
wearsic url
```

That prints the LAN address and API key to use on the watch.

If you don't want to pipe a script into bash, download
`wearsic-server-v1.0.2.sh` from the releases page and run it with
`./wearsic-server.sh install`.

## Everyday commands

```bash
wearsic start
wearsic stop
wearsic status
wearsic restart
wearsic url      # address and API key for pairing
wearsic logs     # follow the log
wearsic update   # latest release, verified, with rollback
```

The server listens on `0.0.0.0:8080` by default. `PORT=9000 wearsic start`
changes it for one run, and `wearsic port 9000` saves it to `.env` for next
time. The tunnel commands and `wearsic url` read the same setting.

## Pairing the watch

On the watch, open **Wearsic → Settings → Server URL / API key** and enter the
address and key from `wearsic url`.

To skip the typing, connect adb and run:

```bash
wearsic pair
```

It writes `wearsic-pairing.env` into the app's external files directory. The
app applies the file on its next launch and deletes it.

To install a release APK over adb:

```bash
wearsic sideload v1.0.2
```

`wearsic status` shows the running version, so you can confirm the update:

```
│   version     v1.0.2   │
```

## Reaching it from outside the LAN

A Cloudflare tunnel gives you a public HTTPS URL:

```bash
wearsic cloudflare
```

Tailscale is the quieter option. Install it on the phone, then use the
Tailscale IP (or the `--ts` flag) in the watch settings. The server stays on
the private mesh.

## When YouTube asks for a cookie

If searches or streams start failing with bot-challenge errors, give the
server a YouTube session cookie:

```bash
wearsic cookies
```

The cookie is stored locally and only sent to YouTube.

## Optional AI re-ranker

"Made for you" can be re-ranked by any OpenAI-compatible provider:

```bash
export WEARSIC_AI_API_KEY=gsk_...
export WEARSIC_AI_BASE_URL=https://api.groq.com/openai/v1
export WEARSIC_AI_MODEL=llama-3.3-70b-versatile
wearsic restart
```

If a call fails or times out, the server falls back to the normal ranking
without telling the app.

## Keeping it private

The installer already generates an API key in `.env`. If the server is
reachable from more than your own watch, replace it with something longer, or
rotate it later with `wearsic api-key`.

Don't put an unauthenticated server on the public internet. Treat the YouTube
cookie and the AI key like passwords.

## Troubleshooting

| What you see | What to try |
|---|---|
| Watch can't reach the server | Check both are on the same Wi-Fi, run `wearsic url`, check the firewall |
| Opus/WebM tracks return 503 | `pkg install ffmpeg`, then restart |
| Search or streaming hits bot checks | Add a cookie with `wearsic cookies` |
| Server won't start | Look at `wearsic-server.log`; check for JDK 17 or newer |
| Playback takes a while to start | The first request warms the CDN; prewarming on the watch helps |

More about the server itself: [wearsic-server/README.md](wearsic-server/README.md).
