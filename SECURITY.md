# Security Policy

## Supported versions

| Version | Supported |
|---|---|
| 1.x (current release line) | ✅ |
| 0.x and any unversioned builds | ❌ |

The project ships its releases from the `v1.x` tag line, and the current
release is **v1.0.1**. The codebase's internal lineage comments
reference pre-release markers from a private history (e.g. the
`matcher_version_wipe` key set to "1.4.4", legacy `it:`-id migration) that
never shipped as public releases; they are historical internals, not
supported versions. Support means: security fixes land on the current
release line, and older published versions are expected to update.

## Reporting a vulnerability

If you find a security issue, **do not open a public issue**. Send a
private report to the maintainers via a GitHub issue with the "security"
label, or contact them through the repository's GitHub profile.

Please include:

- the affected component (App or Server) and version;
- a minimal reproduction;
- the impact, if you know it.

You should receive an initial response within one week. We treat security
reports as confidential until a fix is available.

## Self-hosted deployment notes

The Server is designed to run on a private LAN or behind a private tunnel.

- **Keep `WEARSIC_API_KEY` set** — the installer auto-generates one into
  `.env`; replace it with a longer key when the Server is reachable by more
  than yourself.
- Never expose the Server's administrative endpoints to the public internet
  without authentication.
- The YouTube cookie and the AI API key are secrets: protect them like
  passwords.
- Keep the Server up to date to receive security fixes.

## Supply-chain / update authenticity

- Auto-update verifies each release package's **SHA-256** (integrity) **and**
  a detached **Ed25519 signature** against one of the public keys pinned in
  the server binary (authenticity). The one-command installer (`install.sh`)
  verifies the same signature on FIRST install, so trust is established at
  bootstrap, not just on later updates. A release that lacks a signature, or
  whose signature does not verify, is refused; the running engine is never
  touched.
- The signing private keys are private GitHub Actions secrets
  (`WEARSIC_SIGN_KEY` primary). They never ship in the repository; only the
  public keys do. The **emergency** private key is stored **offline only**
  (encrypted backup), deliberately not in GitHub, so a GitHub-account
  compromise cannot expose both keys at once.
- **Rotation/revocation:** installed servers trust the primary AND the
  emergency public key. If the primary private key leaks, a build signed with
  the emergency key (retrieved from offline storage) can remove the
  compromised key from the trusted list — the backup proves the revocation to
  every installed server. See `CREDENTIALS.md` in the offline credentials
  backup for the full procedure.
- The installer's `WEARSIC_SIGN_PUBKEY` override replaces the PRIMARY public
  key only; the emergency key remains trusted regardless. A deployment that
  wants full control of the trusted set edits the embedded key list.
- If you build and publish your own releases, generate your own keypair and
  replace the pinned public keys in
  `wearsic-server/src/main/kotlin/com/wearsic/server/EngineUpdater.kt`
  (`DEFAULT_PUBLIC_KEYS_BASE64`) and the matching keys in the `wearsic` CLI
  and `install.sh`. The private keys must be stored as the
  `WEARSIC_SIGN_KEY` (and `WEARSIC_SIGN_KEY_EMERGENCY`) Actions secrets.

## Dependency provenance

- The server depends on `NewPipeExtractor` (a JitPack build of the
  TeamNewPipe repo) and a Kotlin-lang `sqlite-jdbc`. Dependency versions are
  pinned in `wearsic-server/build.gradle.kts`, but the repository does not
  ship full Gradle dependency-verification metadata. This is an accepted
  trade-off for a personal server; if you harden a public deployment,
  generate verification metadata with
  `./gradlew --write-verification-metadata sha256` and commit it.
- The Gradle wrapper distribution is pinned by SHA-256
  (`distributionSha256Sum`), so the wrapper itself is verified at first run.
