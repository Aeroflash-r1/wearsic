# Security policy

## Supported versions

| Version | Supported |
|---|---|
| 1.x (current release line) | ✅ |
| 0.x and unversioned builds | ❌ |

Releases come from the `v1.x` tag line. The current release is **v1.0.2**.
Some comments in the code mention pre-release markers from the private history
(`matcher_version_wipe` set to "1.4.4", the legacy `it:` id migration, tests
naming 1.5.x/1.6.x). Those never shipped as public releases and aren't
supported versions.

Security fixes land on the current release line. Older published versions are
expected to update.

## Reporting a vulnerability

If you find a security issue, **don't open a public issue**. Send a private
report to the maintainers through a GitHub issue with the "security" label, or
contact them through the repository's GitHub profile.

Please include:

- the affected component (App or Server) and its version;
- a minimal reproduction;
- the impact, if you know it.

You should get an initial response within a week. We keep reports confidential
until a fix is available.

## Running your own server

The Server is meant for a private LAN or a private tunnel.

- **Keep `WEARSIC_API_KEY` set.** The installer generates one into `.env`.
  Replace it with a longer key if the Server is reachable by anyone other than
  you.
- Don't expose the administrative endpoints to the public internet without
  authentication.
- Treat the YouTube cookie and the AI API key as passwords.
- Keep the Server updated to get security fixes.

## Update authenticity

Auto-update checks each release package's **SHA-256** (integrity) and a
detached **Ed25519 signature** against one of the public keys pinned in the
server binary (authenticity). `install.sh` verifies the same signature on the
first install, so trust starts at bootstrap instead of only on later updates.
A release with no signature, or one that doesn't verify, is refused and the
running engine is left alone.

The signing private keys are GitHub Actions secrets (`WEARSIC_SIGN_KEY` for
the primary). They never ship in the repository; only the public keys do. The
emergency private key is stored offline in an encrypted backup, deliberately
not in GitHub, so compromising the GitHub account can't expose both keys.

Installed servers trust the primary and the emergency public key. If the
primary private key leaks, a build signed with the emergency key can remove the
compromised key from the trusted list; the offline backup proves the
revocation to every installed server. The full procedure is in `CREDENTIALS.md`
in that backup.

The installer's `WEARSIC_SIGN_PUBKEY` override replaces the primary public key
only. The emergency key stays trusted. If you want full control of the trusted
set, edit the embedded key list.

If you publish your own releases, generate your own keypair and replace the
pinned public keys in
`wearsic-server/src/main/kotlin/com/wearsic/server/EngineUpdater.kt`
(`DEFAULT_PUBLIC_KEYS_BASE64`), plus the matching keys in the `wearsic` CLI and
`install.sh`. Store the private keys as the `WEARSIC_SIGN_KEY` and
`WEARSIC_SIGN_KEY_EMERGENCY` Actions secrets.

## Dependencies

The server depends on `NewPipeExtractor` (a JitPack build of the TeamNewPipe
repo) and a Kotlin-lang `sqlite-jdbc`. Versions are pinned in
`wearsic-server/build.gradle.kts`, but the repo doesn't ship full Gradle
dependency-verification metadata. That's an accepted trade-off for a personal
server; for a hardened public deployment, generate metadata with
`./gradlew --write-verification-metadata sha256` and commit it.

The Gradle wrapper distribution is pinned by SHA-256
(`distributionSha256Sum`), so the wrapper is verified on first run.
