# Wearsic Terms of Service

Last updated: 2026-12-07

These terms govern your use of the Wearsic Wear OS application ("App") and
the self-hosted Wearsic server ("Server").

## 1. Acceptance

By installing or using the App, or running the Server, you agree to these
terms and the [Privacy Policy](PRIVACY_POLICY.md). If you do not agree, do
not use the software.

## 2. Software license

- The App is licensed under **Apache-2.0**.
- The Server is licensed under **GPL-3.0** (it bundles the GPLv3
  NewPipeExtractor; see `wearsic-server/LICENSE`).
- Third-party components keep their own licenses (see `LICENSE` and
  `NOTICE`).

## 3. Use of the service

Wearsic is a **client for YouTube content you do not own or license**. You
are solely responsible for:

- ensuring your playback of any track complies with YouTube's Terms of
  Service and the rights of the content owners;
- any audio you download or cache through the App;
- the devices and networks you run the Server on, including securing it
  against unauthorized access (see `SECURITY.md`).

## 4. Self-hosted server

The Server is **self-hosted by you**. We do not operate any cloud service.
Optional relays you may choose to set up yourself (Cloudflare Tunnel/Worker,
Tailscale Funnel, or a reverse proxy) are operated by you or by those providers
under their own terms, not by the Wearsic maintainers. You are responsible for:

- keeping your Server, API key, and any YouTube cookie secret;
- not exposing an unauthenticated Server to the public internet;
- using HTTPS for any Server reachable from outside your local network (plain
  HTTP is only appropriate on a LAN);
- the availability and security of your own infrastructure.

## 5. Acceptable use

You agree not to:

- use Wearsic to infringe copyright or bypass lawful access controls;
- sell or resell the service or its content;
- probe, overload, or interfere with YouTube's services beyond normal
  personal use;
- collect data about other users without consent.

## 6. YouTube, content ownership, and supporting artists

**Wearsic is an independent client; it is not affiliated with, endorsed by,
or sponsored by Google or YouTube.** "YouTube" and "YouTube Music" are
trademarks of Google LLC, and all music, videos, artwork, and metadata
streamed through the App remain the property of their respective owners,
artists, and labels.

When you use the App, the Server plays media **through YouTube's own
services** on your behalf. That means your use is also subject to the
[YouTube Terms of Service](https://www.youtube.com/t/terms) and Google's
[Privacy Policy](https://policies.google.com/privacy), which you accepted
when you created your Google/YouTube account.

Wearsic exists to make listening to music you already have access to more
convenient on a watch. It does **not**:

- host, re-upload, or redistribute any content;
- bypass paywalls, monetization, or access controls that YouTube applies to
  a video;
- provide a way to download content you do not have rights to use;
- replace the channels through which artists are compensated.

We encourage you to **support the artists and creators you listen to**:
stream through official channels, buy music and merchandise, and attend
shows. Downloads via the App are for personal, offline listening of content
you are already entitled to access, and must not be shared or redistributed.

**Content owners:** if you believe your content is surfaced in a way that
violates your rights, that is a matter between you and YouTube (and the
person running the Server). Wearsic itself does not curate or host content;
it only fetches what YouTube returns for a given search or request.

## 7. No warranty

The software is provided **"as is"** without warranty of any kind, express
or implied, including merchantability or fitness for a particular purpose.

## 8. Limitation of liability

To the maximum extent permitted by law, the maintainers are not liable for
any damages arising from use of the App or Server, including loss of data
or playback interruption.

## 9. Changes

These terms may be updated. Material changes will be reflected in this file
and in release notes.

## 10. Contact

Open an issue at https://github.com/Aeroflash-r1/wearsic/issues for any
questions about these terms.
