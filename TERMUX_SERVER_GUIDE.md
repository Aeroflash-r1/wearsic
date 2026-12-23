# Running the server in Termux

The server is a small Ktor process that sits between the watch and YouTube.
An old Android phone running Termux is enough to host it; most of this guide
works the same on any Linux machine.

## What you need

Termux, preferably the F-Droid build, and about 200 MB of free space. The
installer brings in Java, curl, unzip and openssl. ffmpeg is optional: install
it (`pkg install ffmpeg`) only if a track needs transcoding to AAC.

## Install

Paste this into Termux:

```bash
curl -fsSL https://aeroflash-r1.github.io/wearsic/install | bash
```

The short link runs the canonical `install.sh` from `main` (raw fallback:
`https://raw.githubusercontent.com/Aeroflash-r1/wearsic/main/install.sh`).

The script installs the dependencies, downloads the newest release and checks
its checksum and signature, writes `.env` with a generated API key, installs
the `wearsic` command, and starts the server. First run takes a few minutes.

```bash
wearsic url
```

That prints the LAN address and API key to use on the watch.

If you don't want to pipe a script into bash, download
`wearsic-server-v1.0.18.sh` from the releases page, make it executable and run
`./wearsic-server-v1.0.18.sh install`.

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

The installer generates an API key, so the server listens on `0.0.0.0:8080`
and the watch on your Wi-Fi can reach it. An OPEN server (no key) binds
`127.0.0.1` only unless you opt in with
`WEARSIC_ALLOW_UNAUTHENTICATED_LAN=1`. `PORT=9000 wearsic start` changes the
port for one run, and `wearsic port 9000` saves it to `.env` for next time.
The tunnel commands and `wearsic url` read the same setting.

If `wearsic url` can't detect your address (Android hides network interfaces
from apps), read it from Settings → Wi-Fi and save it with
`wearsic ip 192.168.x.y`.

## Pairing the watch

On the watch, open **Wearsic → Settings → Server URL / API key** and enter the
address and key from `wearsic url`.

To skip the typing, connect adb and run:

```bash
wearsic pair
```

If no watch is connected yet, `wearsic connect` finds it over wireless
debugging first (asking for the on-watch pairing code when needed).

It opens the watch app's `wearsic://setup?url=…&key=…` deep link with the
package actually installed (release `com.wearsic.app`, debug
`com.wearsic.app.test`, or `.minified`), so the watch lands on Settings with
the server applied and "Paired with server". The pairing file in the app's
external files directory is still written as a fallback for older builds.
A keyless LAN server pairs too (`key` is omitted).

For watches that cannot reach this phone's Wi-Fi address (client isolation or
USB-only adb), `wearsic pair --reverse` sets up
`adb reverse tcp:<port> tcp:<port>` and pairs the watch with
`http://127.0.0.1:<port>`. It works while adb stays connected.

No `wearsic` CLI on the adb machine? Use the standalone script:

```bash
scripts/pair-watch-adb.sh http://192.168.x.y:8080 <api-key>
scripts/pair-watch-adb.sh --reverse --device <serial> http://192.168.x.y:8080
```

Don't have a key yet? Omit the key argument or pass `--key ""` for a keyless
(and public, on shared Wi-Fi) LAN server.

To install a release APK over adb:

```bash
wearsic sideload v1.0.18
```

`wearsic status` shows the running version, so you can confirm the update:

```
│   version     v1.0.18   │
```

## Reaching it from outside the LAN

A Cloudflare front door gives you a permanent public HTTPS URL: a Worker
(`wearsic-cloudflare-worker.js`) sits in front of a Quick Tunnel and proxies to
the engine.

```bash
wearsic cloudflare
```

It deploys the Worker, points it at the current tunnel, and prints the
permanent address plus the API key for the watch. Because the tunnel connects
from the phone itself, set `WEARSIC_TRUST_PROXY=1` in `.env` if you want rate
limits bucketed by the real client address rather than the loopback peer.

Tailscale is the quieter option. Install it on the phone, then use the
Tailscale IP in the watch settings. The server stays on the private mesh.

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
