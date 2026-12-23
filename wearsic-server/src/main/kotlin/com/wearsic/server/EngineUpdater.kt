package com.wearsic.server

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipInputStream
import org.slf4j.LoggerFactory

/** Logger tag "update": engine release checks and staging. */
private val log = LoggerFactory.getLogger("update")

/**
 * A newer engine release discovered on GitHub. [sha256Url] is the release's
 * published checksum asset (`.zip.sha256`) and [sigUrl] is its detached
 * Ed25519 signature asset (`.zip.sig`) — auto-update NEVER installs a
 * release that does not ship both, and refuses one whose signature does not
 * verify against the embedded project public key.
 */
data class RemoteUpdate(
    val version: String,
    val zipUrl: String,
    val sha256Url: String? = null,
    /** Detached Ed25519 signature asset (`.zip.sig`) over the whole ZIP. */
    val sigUrl: String? = null,
    /** Trimmed notes preview from the release's GitHub body (null if none). */
    val notes: String? = null,
)

/**
 * What [SelfHealOrchestrator] needs from the update pipeline. An interface so
 * tests can fake the whole pipeline without network or filesystem.
 */
interface EngineUpdateController {
    fun hasStagedUpdate(): Boolean
    suspend fun checkForUpdate(): RemoteUpdate?
    suspend fun downloadAndStage(update: RemoteUpdate): String?

    /**
     * Last discovery error (transport failures, unsigned releases). The
     * orchestrator uses it to choose the next retry cadence: a transport
     * error retries in minutes, not hours.
     */
    val lastCheckError: String? get() = null
}

/**
 * Self-healing engine updater.
 *
 * YouTube changes their site/API regularly, which breaks the embedded
 * extraction engine (NewPipeExtractor) — the server process stays "healthy"
 * while every search/extract dies. The real fix is shipping a NEW build, so
 * this component:
 *
 *  1. checks this project's GitHub Releases for a newer
 *     `wearsic-server-termux-vX.Y.Z.zip`,
 *  2. downloads it to the state dir and verifies the zip is complete
 *     (central-directory walk — catches truncated downloads),
 *  3. extracts it into `state/staging/` with zip-slip protection,
 *  4. writes `state/update.json` for the supervisor.
 *
 * The JVM process never replaces its own running jar. Instead
 * [run-termux.sh] detects the staged update on exit/restart, swaps
 * `bin/` + `lib/` atomically (keeping the old version as `.bak` for
 * rollback), and boots the new engine. If the new build fails to become
 * healthy, the supervisor's existing crash handling plus the `.bak` copy
 * give a one-command rollback path.
 */
class EngineUpdater(
    private val client: HttpClient,
    private val stateDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Injectable for tests: a local server can stand in for GitHub. */
    private val releasesApiUrl: String = RELEASES_API,
    /** Injectable for tests: real packages are ~30MB, tests use tiny zips. */
    private val minZipBytes: Long = MIN_ZIP_BYTES,
    private val runningVersion: String = ServerVersion.VERSION,
    /**
     * Ed25519 public keys (raw 32 bytes each, base64) that release signatures
     * must verify against. A signature is accepted if it verifies against ANY
     * listed key. Defaults to the shipped project keys; tests inject keys they
     * can sign with.
     *
     * Keeping a SECOND key is the rotation/revocation plan: if the primary
     * private key ever leaks, the maintainer can sign a build with the
     * emergency key that REMOVES the compromised one from this list. Until
     * then both are trusted, so either family can sign a valid release.
     */
    private val releasePublicKeysBase64: List<String> = DEFAULT_PUBLIC_KEYS_BASE64,
) : EngineUpdateController {
    @Serializable
    private data class GithubAsset(val name: String? = null, val browser_download_url: String? = null)

    @Serializable
    private data class GithubRelease(
        val tag_name: String? = null,
        val assets: List<GithubAsset> = emptyList(),
        // GitHub's releases LIST includes pre-releases and drafts; only
        // releases/latest excludes them. Because this class reads the list,
        // it MUST honour both flags itself or a pre-release would quietly
        // auto-install onto every user's phone. The Termux CLI does not need
        // this: it reads releases/latest, which GitHub already filters.
        val prerelease: Boolean = false,
        val draft: Boolean = false,
        // The release body (the author's notes markdown). Surfaced through
        // /health so the user can see WHAT a staged update contains before
        // the supervisor applies it — an auto-update should never be a black
        // box merely because nobody is reading a terminal right now.
        val body: String? = null,
    )

    /** Supervisor-facing state written to `state/update.json`. */
    @Serializable
    data class UpdateState(
        val status: String, // "staged"
        val version: String,
        val previousVersion: String? = null,
        val stagedAtMillis: Long = 0,
        /** SHA-256 the staged zip was verified against (hex, lowercase). */
        val sha256: String? = null,
        /** How many times this target version has been staged (loop guard). */
        val updateAttempt: Int = 1,
        /** Preview of the target release's notes, persisted with the state. */
        val releaseNotes: String? = null,
    )

    /**
     * Rollback record written by the Termux supervisor when it restores the
     * previous known-good engine (interrupted swap, or the new engine failed
     * startup/health validation). Surfaced in /health and /ready.
     */
    @Serializable
    data class RollbackInfo(
        val version: String? = null,
        val reason: String? = null,
        val atMillis: Long = 0,
    )

    private val json = Json { ignoreUnknownKeys = true }

    // Observability for /health.
    @Volatile var lastCheckAtMillis: Long = 0
        private set
    @Volatile override var lastCheckError: String? = null
        private set
    @Volatile var latestKnownVersion: String? = null
        private set

    /**
     * Trimmed notes of the newest installable release named by the last
     * discovery run (the staged target when one exists, else the newest
     * release GitHub listed). Cleared to null when discovery has never run,
     * failed, or a release ships no body — /health treats it as absent.
     */
    @Volatile var latestReleaseNotes: String? = null
        private set

    private val stateFile: File get() = File(stateDir, "update.json")
    private val attemptsFile: File get() = File(stateDir, "update-attempts.json")
    private val rollbackFile: File get() = File(stateDir, "rollback.json")
    val stageDir: File get() = File(stateDir, "staging")

    init {
        // Kill-window orphans: a SIGKILL between "download" and "verify",
        // or between "extract to staging/" and the update.json status flip,
        // left tens of MB behind FOREVER (nothing ever cleaned them).
        // Remove them at startup — NEVER when a verified staged update is
        // waiting for the supervisor to apply it.
        try {
            File(stateDir, "update.zip.tmp").delete()
            val state = readState()
            if (state == null || state.status != "staged") {
        stageDir.deleteRecursively()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * How many times [version] has been staged by this updater. Persisted
     * OUTSIDE the staged state (survives supervisor cleanup) so a
     * stage → apply → rollback → stage loop can never run forever.
     */
    fun attemptsFor(version: String): Int = readAttempts()[version] ?: 0

    /** Attempt count for the currently staged (or latest known) version. */
    fun currentAttemptCount(): Int {
        val version = stagedState()?.version ?: latestKnownVersion ?: return 0
        return readAttempts()[version] ?: 0
    }

    /**
     * One consistent snapshot of everything /health reports about updates.
     * /health is probed every 5-30s and used to read update.json up to
     * THREE times per request (hasStagedUpdate + stagedState +
     * currentAttemptCount) — on a phone's proot filesystem those reads are
     * the bulk of /health's measured 9-20ms. One read per request instead.
     */
    data class UpdateSnapshot(
        val staged: Boolean,
        val stagedVersion: String?,
        val attemptCount: Int,
        val rollbackReason: String?,
        /** Notes preview of the target release (null when none). */
        val latestNotes: String? = null,
    )

    fun updateSnapshot(): UpdateSnapshot {
        val state = readState()
        val attempts = readAttempts()
        val version = state?.version ?: latestKnownVersion
        val rollback = rollbackInfo()
        return UpdateSnapshot(
            staged = state?.status == "staged",
            stagedVersion = state?.version,
            attemptCount = version?.let { attempts[it] } ?: 0,
            rollbackReason = rollback?.reason,
            latestNotes = latestReleaseNotes,
        )
    }

    /** Supervisor-recorded rollback info, if a rollback ever happened. */
    fun rollbackInfo(): RollbackInfo? = try {
        if (rollbackFile.isFile) json.decodeFromString<RollbackInfo>(rollbackFile.readText()) else null
    } catch (_: Exception) {
        null
    }

    private fun readAttempts(): Map<String, Int> = try {
        if (attemptsFile.isFile) json.decodeFromString(attemptsFile.readText()) else emptyMap()
    } catch (_: Exception) {
        emptyMap()
    }

    private fun recordAttempt(version: String) {
        val all = readAttempts().toMutableMap()
        all[version] = (all[version] ?: 0) + 1
        // Bound the map so months of updates cannot grow it forever.
        val bounded = all.entries.sortedByDescending { it.value }.take(16)
        attemptsFile.writeAtomically(json.encodeToString(bounded.associate { it.key to it.value }))
    }

    /**
     * Crash-safe write: tmp file + atomic rename, so SIGTERM/power loss can
     * never leave a half-written JSON behind (readers would see corrupt state
     * and silently drop a verified staged update + reset the loop guard).
     */
    private fun File.writeAtomically(text: String) {
        val tmp = File(parentFile, "$name.tmp")
        tmp.writeText(text)
        try {
            Files.move(tmp.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            // Filesystem without atomic-move support: same-dir rename is
            // still atomic on POSIX, just not guaranteed by the API.
            Files.move(tmp.toPath(), toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    override fun hasStagedUpdate(): Boolean = readState()?.status == "staged"
    fun stagedState(): UpdateState? = readState()

    /**
     * Looks for a newer release. Returns [RemoteUpdate] when a strictly newer
     * version with a Termux ZIP asset AND its published `.zip.sha256`
     * checksum AND `.zip.sig` signature exists, null otherwise (up to date,
     * any error, or a release that ships no checksum/signature — unverified
     * auto-update is never offered).
     */
    override suspend fun checkForUpdate(): RemoteUpdate? = try {
        val body = client.get(releasesApiUrl) {
            header(HttpHeaders.Accept, "application/vnd.github+json")
            header(HttpHeaders.UserAgent, "wearsic-server/$runningVersion")
        }.bodyAsText()
        val releases = json.decodeFromString<List<GithubRelease>>(body)
        var skippedUnsigned: String? = null
        // Only real, published, stable releases are installable. Anything
        // else (a draft, or a pre-release like the v1.6 betas) is skipped
        // entirely: users stay on the last stable build until the release is
        // marked final.
        val installable = releases.filterNot { it.prerelease || it.draft }
        val candidates = installable.asSequence().mapNotNull { rel ->
            val tag = rel.tag_name ?: return@mapNotNull null
            val version = tag.removePrefix("v")
            val asset = rel.assets.firstOrNull {
                val n = it.name ?: return@firstOrNull false
                n.startsWith(ZIP_ASSET_PREFIX) && n.endsWith(".zip") && !n.endsWith(".sha256") && !n.endsWith(".sig")
            }
            val url = asset?.browser_download_url ?: return@mapNotNull null
            // Authenticity: the release MUST publish the zip's SHA-256 AND a
            // detached Ed25519 signature. A release without either is never
            // auto-installed (see class docs — old servers keep running and
            // update manually).
            val checksumUrl = rel.assets
                .firstOrNull { it.name == asset.name + ".sha256" }
                ?.browser_download_url
            if (checksumUrl == null) {
                if (isNewerVersion(version, runningVersion) && skippedUnsigned == null) {
                    skippedUnsigned = "v$version"
                }
                return@mapNotNull null
            }
            val sigUrl = rel.assets
                .firstOrNull { it.name == asset.name + ".sig" }
                ?.browser_download_url
            if (sigUrl == null) {
                if (isNewerVersion(version, runningVersion) && skippedUnsigned == null) {
                    skippedUnsigned = "v$version"
                }
                return@mapNotNull null
            }
            // Download URLs come from API JSON: only GitHub asset hosts are
            // ever fetched (see isAllowedGithubDownloadUrl).
            if (!isAllowedGithubDownloadUrl(url) ||
                !isAllowedGithubDownloadUrl(checksumUrl) ||
                !isAllowedGithubDownloadUrl(sigUrl)
            ) {
                return@mapNotNull null
            }
            rel to RemoteUpdate(
                version = version,
                zipUrl = url,
                sha256Url = checksumUrl,
                sigUrl = sigUrl,
                notes = previewReleaseNotes(rel.body),
            )
        }.toList()
        val update = candidates
            .firstOrNull { (_, candidate) -> isNewerVersion(candidate.version, runningVersion) }
            ?.second
        // The notes shown on the wrist travel with the release we point at:
        // the staged target when an update was found, else the newest
        // installable release (potentially the same as running version's
        // own successor — "this is what you'd move to").
        val notesSource = update
            ?.let { u -> candidates.firstOrNull { it.second.version == u.version }?.first }
            ?: installable.firstOrNull()

        lastCheckAtMillis = clock()
        lastCheckError = skippedUnsigned?.let {
            "release $it publishes no checksum or signature — refusing unverified auto-update"
        }
        latestKnownVersion = update?.version
            ?: installable.firstNotNullOfOrNull { it.tag_name?.removePrefix("v") }
        latestReleaseNotes = previewReleaseNotes(notesSource?.body)

        if (update != null) {
            log.info("New engine available: v{} (running v{})", update.version, runningVersion)
        }
        update
    } catch (e: Exception) {
        lastCheckAtMillis = clock()
        lastCheckError = (e.message ?: e.javaClass.simpleName).take(160)
        null
    }

    /**
     * Downloads, VERIFIES and stages the given release ZIP. Returns the
     * staged version on success, null on any failure (everything is cleaned
     * up; the running server is never touched).
     *
     * Verification is mandatory and in this order:
     *  1. the release must publish a `.zip.sha256` checksum AND a detached
     *     `.zip.sig` Ed25519 signature ([RemoteUpdate.sha256Url/.sigUrl]),
     *  2. the downloaded bytes must match the checksum exactly (SHA-256),
     *  3. the signature must verify against the embedded project public key
     *     (authenticity — not just corruption),
     *  4. the zip must pass structural integrity (central-directory walk),
     *  5. extraction is zip-slip-safe with a strict entry allowlist,
     *  6. the extracted package must contain bin/wearsic-server, a non-empty
     *     lib/ and run-termux.sh before anything is staged.
     *
     * A modified, truncated, unsigned, mis-signed or malformed package is
     * rejected BEFORE staging — the running engine is never at risk.
     */
    override suspend fun downloadAndStage(update: RemoteUpdate): String? = try {
        stateDir.mkdirs()

        // --- loop protection: a stage → apply → rollback cycle must not run
        // forever. Attempts persist across supervisor cleanups. ---
        val attempt = attemptsFor(update.version) + 1
        if (attempt > MAX_UPDATE_ATTEMPTS) {
            error(
                "update/rollback loop protection: v${update.version} already attempted " +
                    "${attempt - 1} times — update manually (wearsic-server-termux zip + install)"
            )
        }

        // --- authenticity: no checksum AND no signature -> no update. Never
        // "proceed anyway". ---
        val checksumUrl = update.sha256Url
            ?: error("release v${update.version} publishes no .sha256 checksum — refusing unverified update")
        val sigUrl = update.sigUrl
            ?: error("release v${update.version} publishes no .sig signature — refusing unverified update")

        val tmpZip = File(stateDir, "update.zip.tmp")
        val finalZip = File(stateDir, "update.zip")

        // --- download (streamed, no size surprises) ---
        val bytes = client.prepareGet(update.zipUrl) {
            header(HttpHeaders.UserAgent, "wearsic-server/$runningVersion")
        }.execute { resp ->
            if (resp.status.value != 200) error("HTTP ${resp.status.value} downloading update")
            val channel = resp.bodyAsChannel()
            val buffer = ByteArray(64 * 1024)
            var written = 0L
            tmpZip.outputStream().use { out ->
                while (true) {
                    val n = channel.readAvailable(buffer, 0, buffer.size)
                    if (n == -1) break
                    if (n > 0) {
                        written += n
                        // Abort BEFORE writing a hostile/oversized asset to
                        // disk: 4 GiB cap (MAX_ZIP_BYTES) — real packages are
                        // ~30MB, and the SHA-256 check happens AFTER the
                        // download, so without this the write loop was the
                        // only unbounded step.
                        if (written > MAX_ZIP_BYTES) {
                            error("Update package exceeds MAX_ZIP_BYTES (>4 GiB) — refusing download")
                        }
                        out.write(buffer, 0, n)
                    }
                }
            }
            tmpZip.length()
        }
        if (bytes < minZipBytes) error("Downloaded zip too small ($bytes bytes)")

        // --- SHA-256 authenticity: published hash vs downloaded bytes ---
        val published = parseSha256(
            client.get(checksumUrl) {
                header(HttpHeaders.UserAgent, "wearsic-server/$runningVersion")
            }.bodyAsText()
        ) ?: error("checksum asset is malformed (no SHA-256 found)")
        val actual = sha256Of(tmpZip)
        if (!actual.equals(published, ignoreCase = true)) {
            error("checksum mismatch: published ${published.take(12)}…, got ${actual.take(12)}…")
        }

        // --- Authenticity (Ed25519): the signature must verify against the
        // embedded project public key. This is what makes a compromised
        // account or malicious release detectable even when it publishes its
        // own matching checksum. Signature is over the whole ZIP, verified by
        // streaming so a ~30MB package never loads fully into heap. ---
        val sigBytes = client.prepareGet(sigUrl) {
            header(HttpHeaders.UserAgent, "wearsic-server/$runningVersion")
        }.execute { resp ->
            if (resp.status.value != 200) error("HTTP ${resp.status.value} downloading signature")
            val channel = resp.bodyAsChannel()
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            while (true) {
                val n = channel.readAvailable(buffer, 0, buffer.size)
                if (n == -1) break
                if (n > 0) {
                    // An Ed25519 signature is exactly 64 bytes: never buffer an
                    // unbounded response just to reject it afterwards.
                    if (out.size() + n > 64) error("signature asset is larger than 64 bytes")
                    out.write(buffer, 0, n)
                }
            }
            out.toByteArray()
        }
        if (sigBytes.size != 64) error("signature asset is malformed (expected 64 bytes, got ${sigBytes.size})")
        // Verify against ANY trusted key (primary or emergency). The first
        // match wins; fail only when none verify.
        val sigValid = releasePublicKeysBase64.any { pubB64 ->
            try {
                val verifier = java.security.Signature.getInstance("Ed25519")
                verifier.initVerify(
                    java.security.KeyFactory.getInstance("Ed25519").generatePublic(
                        java.security.spec.X509EncodedKeySpec(
                            byteArrayOf(
                                0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70,
                                0x03, 0x21, 0x00,
                            ) + java.util.Base64.getDecoder().decode(pubB64)
                        )
                    )
                )
                tmpZip.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (n > 0) verifier.update(buffer, 0, n)
                    }
                }
                verifier.verify(sigBytes)
            } catch (_: Exception) {
                false
            }
        }
        if (!sigValid) {
            error("signature verification failed against all trusted keys — refusing unsigned/tampered update")
        }

        // --- verify: a truncated download must NEVER replace the engine ---
        verifyZipIntegrity(tmpZip)

        // --- stage: wipe previous staging, extract safely + strictly ---
        stageDir.deleteRecursively()
        stageDir.mkdirs()
        val root = safeExtract(tmpZip, stageDir)
        val pkgDir = if (root != null) File(stageDir, root) else stageDir
        validateStagedPackage(pkgDir)

        // --- hand off to the supervisor ---
        val state = UpdateState(
            status = "staged",
            version = update.version,
            previousVersion = runningVersion,
            stagedAtMillis = clock(),
            sha256 = actual,
            updateAttempt = attempt,
            releaseNotes = update.notes,
        )
        stateFile.writeAtomically(json.encodeToString(state))
        recordAttempt(update.version)
        finalZip.delete()
        tmpZip.delete()
        log.info(
            "Engine v{} staged (attempt {}, sha256 verified) — supervisor will apply it on next restart",
            update.version, attempt
        )
        update.version
    } catch (e: Exception) {
        lastCheckError = ("stage failed: " + (e.message ?: e.javaClass.simpleName)).take(200)
        log.error("staging engine update failed: {}", e.message)
        // Never leave a rejected download behind.
        runCatching { File(stateDir, "update.zip.tmp").delete() }
        null
    }

    /**
     * The staged package must look like a real engine release before the
     * supervisor is allowed to swap it in. A valid ZIP alone is not enough.
     */
    private fun validateStagedPackage(pkgDir: File) {
        require(File(pkgDir, "bin/wearsic-server").isFile) {
            "Staged zip missing bin/wearsic-server"
        }
        val libDir = File(pkgDir, "lib")
        require(libDir.isDirectory && (libDir.listFiles()?.isNotEmpty() == true)) {
            "Staged zip missing lib/ contents"
        }
        require(File(pkgDir, "run-termux.sh").isFile) {
            "Staged zip missing run-termux.sh"
        }
    }

    private fun readState(): UpdateState? = try {
        if (stateFile.isFile) json.decodeFromString<UpdateState>(stateFile.readText()) else null
    } catch (_: Exception) {
        null
    }

    companion object {
        /** Releases of this project, newest first. */
        private const val RELEASES_API =
            "https://api.github.com/repos/Aeroflash-r1/wearsic/releases?per_page=10"
        private const val ZIP_ASSET_PREFIX = "wearsic-server-termux-"
        private const val MIN_ZIP_BYTES = 1_000_000L // real packages are ~30MB

        /**
         * The ONLY Ed25519 public keys auto-update trusts. Raw 32 bytes each,
         * base64.
         *
         * [DEFAULT_PUBLIC_KEYS_BASE64] holds the primary key and an emergency
         * key. The private keys are GitHub Actions secrets (`WEARSIC_SIGN_KEY`
         * primary; the emergency key is stored offline / as
         * `WEARSIC_SIGN_KEY_EMERGENCY`), used by the release workflow to sign
         * each release ZIP (`openssl pkeyutl -sign -rawin`). A release whose
         * `.sig` does not verify against ANY key here is refused even if its
         * checksum matches — that is the authenticity guarantee the SHA-256
         * check alone cannot provide.
         *
         * Rotation/revocation: if the primary private key leaks, sign a build
         * with the emergency key that removes the compromised key from this
         * list and republishes — the emergency key proves the revocation to
         * every installed server.
         */
        const val PUBLIC_KEY_BASE64: String = "ogKAqDsRfWhTskiNDv7TpA5bbKPpf89kBW1SXBZAovI="
        const val EMERGENCY_PUBLIC_KEY_BASE64: String = "ag9Oe3u0+uXIQVg/nHscngAfaHx1/ydrYtAkKgdB900="
        val DEFAULT_PUBLIC_KEYS_BASE64: List<String> =
            listOf(PUBLIC_KEY_BASE64, EMERGENCY_PUBLIC_KEY_BASE64)

        private val GITHUB_DOWNLOAD_HOSTS = setOf(
            "github.com",
            "objects.githubusercontent.com",
            "codeload.github.com",
            "githubusercontent.com",
        )

        /**
         * Host allowlist for release-asset URLs taken from GitHub API JSON.
         * The asset URLs are data from a network response: without this
         * check a compromised/mitm'd API response could point the updater
         * at an arbitrary host (the download is size-capped and the Ed25519
         * signature still gates staging, but the server should never fetch
         * update bytes from an unrelated origin in the first place).
         * HTTPS only; exact host or a true subdomain of an allowed host.
         */
        fun isAllowedGithubDownloadUrl(raw: String): Boolean {
            val uri = runCatching { java.net.URI(raw.trim()) }.getOrNull() ?: return false
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            val host = uri.host?.lowercase() ?: return false
            return host in GITHUB_DOWNLOAD_HOSTS ||
                GITHUB_DOWNLOAD_HOSTS.any { host.endsWith(".$it") }
        }
        // Upper sanity bound for a staged package: a hostile or runaway
        // release asset must not be able to fill the phone's disk before the
        // checksum step runs. Real packages are ~30MB; 4 GiB covers any
        // plausible future release with a huge margin.
        internal const val MAX_ZIP_BYTES = 4L * 1024L * 1024L * 1024L

        /**
         * Stage → apply → rollback attempts allowed per target version.
         * After this many, auto-update refuses and a manual update is
         * required — this is what stops infinite update/rollback loops.
         */
        internal const val MAX_UPDATE_ATTEMPTS = 3

        /**
         * The ONLY top-level names allowed inside a release package (below
         * the package root folder). Anything else — executables, scripts,
         * unexpected config — aborts staging before the supervisor can see
         * the package.
         */
        internal val ALLOWED_TOP_LEVEL = setOf(
            "bin", "lib", "run-termux.sh", "wearsic", "install.sh",
            "README.md", "SETUP.md", ".env.example",
            // The Cloudflare Worker source rides in every release zip (the
            // front door deploys it verbatim); licence texts travel too.
            "wearsic-cloudflare-worker.js", "LICENSE", "LICENSE.apache-2.0",
            "NOTICE",
        )

        /** Extracts the first 64-hex token from a `.sha256` checksum file. */
        fun parseSha256(text: String): String? =
            Regex("[a-fA-F0-9]{64}").find(text)?.value?.lowercase()

        /**
         * Shapes a release body for on-device consumption. GitHub bodies are
         * light markdown; the watch (and the web dashboard) want short plain
         * paragraphs. Drops badge images (`![...](...)`), link references
         * (`[x]: https://...`) and HTML comment noise, unhashes headings, and
         * clamps to ~400 chars with an ellipsis. Null in, null out; a blank
         * or media-only body is also null ("no notes").
         */
        fun previewReleaseNotes(raw: String?, maxChars: Int = 400): String? {
            if (raw.isNullOrBlank()) return null
            // A whole line that is nothing but a badge image: `![b](u)` or a
            // badge wrapped in a link `[![b](u)](v)`. Regex, because the
            // "starts with ![" / "ends with ]" shape test let the wrapped
            // form through (it ends with a paren).
            val badgeLine = Regex("""^\s*\[?!\[[^\]]*\]\([^)]*\)(?:\]\([^)]*\))?\s*$""")
            val cleaned = raw.lines()
                .map { it.trim() }
                .filter { line ->
                    when {
                        line.isBlank() -> true // blank lines separate paragraphs
                        badgeLine.matches(line) -> false
                        // Link definition blocks.
                        line.startsWith("[") && line.contains("]:") -> false
                        // GitHub per-release body never uses these, but a
                        // stray diff banner shouldn't reach the watch.
                        line.startsWith("<") || line.startsWith("<!--") -> false
                        else -> true
                    }
                }
                .joinToString("\n") { line ->
                    // Unhash markdown headings ("### Title" -> "Title"). NOTE:
                    // it is not removePrefix("#") — that would strip exactly
                    // one hash and leave "##" behind for every h2/h3 heading.
                    line.replaceFirst(Regex("^#+\\s*"), "")
                }
                .trim()
            if (cleaned.isEmpty()) return null
            return if (cleaned.length <= maxChars) cleaned
            else cleaned.take(maxChars).trimEnd() + "…"
        }

        /** Streaming SHA-256 of [file], lowercase hex. */
        fun sha256Of(file: File): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n > 0) digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /**
         * True when [candidate] is strictly newer than [current] (semver-ish).
         *
         * Only the numeric CORE is compared: the first `-` segment (the
         * prerelease tag, e.g. `rc1`) is dropped. Without this,
         * `1.0.0-rc1` parsed as [1,0,0,1] > [1,0,0] and a release candidate
         * was treated as newer than its own release. GitHub's prerelease flag
         * filters RCs from the installable set, but the explicit numeric
         * comparison must not be the thing that silently downgrades/upgrades
         * if that ever changes.
         */
        fun isNewerVersion(candidate: String, current: String): Boolean {
            fun core(v: String): List<Int> =
                v.removePrefix("v").split('-')[0].split('.').map { it.toIntOrNull() ?: 0 }
            val a = core(candidate)
            val b = core(current)
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }
                val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return false
        }

        /**
         * Verifies [zip] is a complete archive by walking its central
         * directory: EOCD present, every entry's header + data inside the
         * file. Throws [IllegalStateException] on any truncation/corruption.
         *
         * Streams through the file with [RandomAccessFile] instead of
         * loading it whole — real packages are ~30MB and the updater runs
         * on a phone, where a full in-memory copy is a pointless heap
         * spike for a one-shot check.
         */
        fun verifyZipIntegrity(zip: File) {
            java.io.RandomAccessFile(zip, "r").use { raf ->
                val size = raf.length()
                if (size < 22) error("zip: file too small to be a zip archive")

                // End Of Central Directory: scan the last 64KB+22 (bounded
                // window, never the whole archive) for its signature.
                val tailSize = minOf(size, 65_536L + 22L).toInt()
                val tail = ByteArray(tailSize)
                raf.seek(size - tailSize)
                raf.readFully(tail)
                var eocdIndex = -1
                var i = tailSize - 22
                while (i >= 0) {
                    if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4b.toByte() &&
                        tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
                    ) {
                        eocdIndex = i
                        break
                    }
                    i--
                }
                if (eocdIndex < 0) error("zip: missing End Of Central Directory (truncated download?)")
                val eocd = size - tailSize + eocdIndex

                val scratch2 = ByteArray(2)
                fun u16(off: Long): Int {
                    raf.seek(off)
                    raf.readFully(scratch2)
                    return (scratch2[0].toInt() and 0xFF) or ((scratch2[1].toInt() and 0xFF) shl 8)
                }
                fun u32(off: Long): Long =
                    (u16(off).toLong() and 0xFFFF) or ((u16(off + 2).toLong() and 0xFFFF) shl 16)

                val entryCount = u16(eocd + 10)
                val cdSize = u32(eocd + 12)
                val cdOffset = u32(eocd + 16)
                if (cdOffset + cdSize > size) error("zip: central directory beyond end of file")

                var pos = cdOffset
                repeat(entryCount) {
                    if (pos + 46 > size || u32(pos) != 0x02014b50L) error("zip: corrupt central directory entry")
                    val compressedSize = u32(pos + 20)
                    val nameLen = u16(pos + 28).toLong()
                    val extraLen = u16(pos + 30).toLong()
                    val commentLen = u16(pos + 32).toLong()
                    val localOffset = u32(pos + 42)
                    val entryEnd = pos + 46 + nameLen + extraLen + commentLen
                    if (entryEnd > size) error("zip: central directory entry overruns file")

                    // Local header must exist with its data fully inside the file.
                    if (localOffset + 30 > size || u32(localOffset) != 0x04034b50L) {
                        error("zip: missing/corrupt local header (truncated download?)")
                    }
                    val localNameLen = u16(localOffset + 26).toLong()
                    val localExtraLen = u16(localOffset + 28).toLong()
                    val dataStart = localOffset + 30 + localNameLen + localExtraLen
                    if (dataStart + compressedSize > size) {
                        error("zip: entry data beyond end of file (truncated download?)")
                    }
                    pos = entryEnd
                }
                if (entryCount == 0) error("zip: archive has no entries")
            }
        }

        /**
         * Zip-slip-safe, STRICT extraction:
         *
         *  - every entry name must be a clean relative POSIX path (no `..`,
         *    no `.` segments, no absolute paths, no backslashes / Windows
         *    drive letters, no NULs),
         *  - duplicate entry names abort the extraction (zip parser
         *    confusion attacks rely on repeats),
         *  - the resolved output must stay inside [destDir] (canonicalized),
         *  - every entry must live under the single package root and its
         *    top-level name must be in [ALLOWED_TOP_LEVEL] — unexpected
         *    files abort staging entirely.
         *
         * Returns the root folder name found inside the zip (packages
         * extract as `wearsic-server/...`), or null when the zip has files
         * at its root.
         */
        fun safeExtract(zip: File, destDir: File): String? {
            destDir.mkdirs()
            val destCanon = destDir.canonicalPath + File.separator
            var rootFolder: String? = null
            val seen = HashSet<String>()
            ZipInputStream(BufferedInputStream(zip.inputStream().buffered())).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val name = entry.name
                    validateEntryName(name)
                    if (!seen.add(name)) error("zip: duplicate entry: $name")

                    val out = File(destDir, name)
                    if (!out.canonicalPath.startsWith(destCanon)) {
                        error("zip: entry escapes target dir: $name")
                    }

                    // Package-root + top-level allowlist enforcement.
                    val trimmed = name.trimEnd('/')
                    val top = trimmed.substringBefore('/')
                    val rest = if (trimmed.contains('/')) trimmed.substringAfter('/') else ""
                    if (rootFolder == null && rest.isNotEmpty() &&
                        rest.substringBefore('/') in ALLOWED_TOP_LEVEL
                    ) {
                        rootFolder = top
                    }
                    when {
                        // The package-root directory entry itself ("wearsic-server/").
                        rest.isEmpty() && entry.isDirectory && rootFolder == null -> Unit
                        // Stray FILE at the package root level of a rooted zip.
                        top == rootFolder && rest.isEmpty() && !entry.isDirectory ->
                            error("zip: unexpected entry in release package: $name")
                        top == rootFolder && rest.isNotEmpty() -> {
                            if (rest.substringBefore('/') !in ALLOWED_TOP_LEVEL) {
                                error("zip: unexpected entry in release package: $name")
                            }
                        }
                        // Rootless layout: the top-level name itself must be allowed.
                        rootFolder == null -> {
                            if (top !in ALLOWED_TOP_LEVEL) {
                                error("zip: unexpected entry in release package: $name")
                            }
                        }
                        else -> error("zip: entry outside the package root: $name")
                    }

                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        out.outputStream().use { zis.copyTo(it) }
                    }
                    zis.closeEntry()
                }
            }
            // Keep the packaged launcher executable through Java's unzip.
            val pkgRoot = rootFolder?.let { File(destDir, it) } ?: destDir
            File(pkgRoot, "bin/wearsic-server").setExecutable(true, false)
            File(pkgRoot, "run-termux.sh").setExecutable(true, false)
            return rootFolder
        }

        /** Rejects every path shape that has ever been used to escape a zip. */
        private fun validateEntryName(name: String) {
            if (name.isBlank()) error("zip: blank entry name")
            if (name.any { it.code == 0 }) error("zip: NUL byte in entry name")
            if (name.startsWith("/") || name.startsWith("\\")) {
                error("zip: absolute entry path: $name")
            }
            if (name.contains('\\')) error("zip: backslash in entry path: $name")
            if (Regex("^[A-Za-z]:").containsMatchIn(name)) {
                error("zip: drive-letter entry path: $name")
            }
            // A trailing slash is a directory marker; every other segment must
            // be a clean single name (no empty, no dot, no dot-dot).
            val segments = name.removeSuffix("/").split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
                error("zip: path traversal in entry: $name")
            }
        }
    }
}
