package com.wearsic.server

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("app-update")

/** True when [signature] verifies against ANY of [publicKeysBase64]. */
internal fun verifyApkSignature(
    apk: File,
    signature: ByteArray,
    publicKeysBase64: List<String>,
): Boolean = publicKeysBase64.any { ReleaseSigner.verify(apk, signature, it) }

/**
 * Serves the Wear OS app's own APK to watches so a new build can be installed
 * from the wrist instead of over adb (`adb install` / `wearsic sideload`).
 *
 * ## Where the APK comes from
 *
 *  1. **A local file wins.** Put the build in `<state>/app/` (any
 *     `Wearsic-*.apk`; the newest semantic version is used) or point
 *     `WEARSIC_APP_APK` at one file. This is the development path: the watch
 *     updates from the server you already run, with no GitHub release.
 *  2. **Otherwise GitHub Releases.** The newest stable release that publishes
 *     both `Wearsic-<tag>.apk` and its `.sha256` is downloaded to the state
 *     dir once and cached. The phone fetches it; watches never touch GitHub.
 *
 * ## Integrity
 *
 * The SHA-256 published next to the APK is verified on the phone before a
 * file is cached, and the watch verifies it again after downloading. Android
 * itself then enforces the APK signature on install — an update signed with a
 * different key is refused, so a tampered APK cannot replace the app.
 *
 * ## Version shape
 *
 * GitHub tags give the version (`v1.0.3` -> `1.0.3`). Local files do too
 * (`Wearsic-v1.0.3.apk`), or a sidecar `Wearsic-v1.0.3.apk.json` supplies
 * `versionName`, `versionCode` and optional notes. The watch compares the
 * version name semantically; `versionCode` is used when present.
 */
class AppUpdateService(
    private val client: HttpClient,
    private val stateDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Injectable for tests: a local server can stand in for GitHub. */
    private val releasesApiUrl: String = RELEASES_API,
    /** Explicit local APK (`WEARSIC_APP_APK`); wins over [stateDir]/app. */
    private val configuredApk: File? = System.getenv("WEARSIC_APP_APK")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let(::File),
    private val runningVersion: String = ServerVersion.VERSION,
    /**
     * Ed25519 public keys trusted for APK signatures (base64, raw 32-byte or
     * X.509 DER). Empty by default: SHA-256-only releases keep working, but a
     * release that publishes a `.apk.sig` is then refused (nothing to verify
     * it with), and once a key is pinned every remote APK must be signed.
     * Configure with WEARSIC_APP_SIGN_PUBLIC_KEY (comma-separated).
     */
    private val releasePublicKeysBase64: List<String> = DEFAULT_PUBLIC_KEYS_BASE64,
) {
    /** One installable APK: metadata + the file that will be served. */
    data class Release(
        val versionName: String,
        val versionCode: Int,
        val sha256: String,
        val sizeBytes: Long,
        val notes: String?,
        /** GitHub download URL; null for an APK already on this machine. */
        val remoteUrl: String?,
        val file: File,
        /** Where the published SHA-256 lives (GitHub releases only). */
        internal val checksumUrl: String? = null,
        /** Detached Ed25519 signature over the APK, when the release ships one. */
        internal val signatureUrl: String? = null,
    )

    @Serializable
    private data class GithubAsset(
        val name: String? = null,
        val browser_download_url: String? = null,
        val size: Long = 0,
    )

    @Serializable
    private data class GithubRelease(
        val tag_name: String? = null,
        val assets: List<GithubAsset> = emptyList(),
        val prerelease: Boolean = false,
        val draft: Boolean = false,
        val body: String? = null,
    )

    /** Optional metadata travelling with a manually deployed APK. */
    @Serializable
    private data class LocalMetadata(
        val versionName: String? = null,
        val versionCode: Int = 0,
        val notes: String? = null,
    )

    private val json = Json { ignoreUnknownKeys = true }

    /** Last hashed file + digest; `/api/app/version` runs on every Settings open. */
    @Volatile
    private var hashed: Pair<HashKey, String>? = null

    private data class HashKey(val path: String, val length: Long, val modifiedAt: Long)

    /** Guards metadata discovery; downloads have their own lock below. */
    private val checkLock = Mutex()
    private val downloadLock = Mutex()

    @Volatile
    private var cachedGithub: Release? = null

    @Volatile
    private var githubCheckedAtMillis: Long = 0L

    /** Last discovery failure, surfaced by `/api/app/version` (never secrets). */
    @Volatile
    var lastError: String? = null
        private set

    val appDir: File get() = File(stateDir, "app")

    /**
     * Newest installable release, or null when neither a local file nor a
     * verified GitHub download exists. Cheap after the first call: GitHub
     * metadata is cached for [GITHUB_CHECK_INTERVAL_MS].
     *
     * A local APK is authoritative for the request, but not forever: a build
     * dropped into `<state>/app/` must not shadow a later GitHub release. The
     * background [prefetch] therefore passes [forceGithubCheck], so the cache
     * is refreshed on startup and every few hours; interactive requests then
     * pick the newer of the two without waiting on GitHub.
     */
    suspend fun latest(forceGithubCheck: Boolean = false): Release? = checkLock.withLock {
        val local = localRelease()
        val cached = cachedGithub
        val known = newest(local, cached)
        val cacheWindow = if (cached != null) GITHUB_CHECK_INTERVAL_MS else GITHUB_FAILURE_BACKOFF_MS
        val cacheFresh = clock() - githubCheckedAtMillis < cacheWindow
        // A local build answers immediately; GitHub is consulted in the
        // background (prefetch), never on the watch's critical path.
        if (!forceGithubCheck && (local != null || cacheFresh)) return known
        val discovered = runCatching { discoverGithubRelease() }.getOrElse { e ->
            lastError = (e.message ?: e.javaClass.simpleName).take(200)
            // Never silent: a timed-out startup check used to strand a new
            // app release for hours with no trace in the log.
            log.warn("app release discovery failed: {}", lastError)
            null
        }
        githubCheckedAtMillis = clock()
        if (discovered != null) {
            cachedGithub = discovered
            lastError = null
        }
        // A failed refresh must not hide the APK downloaded by an earlier
        // successful check: watches can still install that build offline.
        newest(localRelease(), discovered ?: cached)
    }

    private fun newest(a: Release?, b: Release?): Release? = when {
        a == null -> b
        b == null -> a
        EngineUpdater.isNewerVersion(b.versionName, a.versionName) -> b
        else -> a
    }

    /**
     * A verified APK on local disk, downloading it from GitHub if needed.
     * Returns null when there is no release or the transfer/verification
     * failed (the failure is reported through [lastError]).
     */
    suspend fun resolve(): Release? {
        val release = latest() ?: return null
        if (release.file.isFile && release.file.length() > 0) return release
        val url = release.remoteUrl ?: return release.takeIf { it.file.isFile }
        return downloadLock.withLock {
            if (release.file.isFile && release.file.length() > 0) return@withLock release
            runCatching { download(release, url) }.getOrElse { e ->
                lastError = ("APK download failed: " + (e.message ?: e.javaClass.simpleName)).take(200)
                log.error("app APK download failed: {}", e.message)
                null
            }
        }
    }

    /**
     * Background warm-up: make the next watch request an instant file serve
     * instead of a 30 MB GitHub fetch. Never throws.
     */
    suspend fun prefetch() {
        runCatching {
            // Force the metadata pass even when a local APK exists; otherwise
            // a stale local build would hide every future GitHub release.
            latest(forceGithubCheck = true)
            resolve()
        }
    }

    // ------------------------------------------------------------------
    // Local APK (development / offline deployment)
    // ------------------------------------------------------------------

    private fun localRelease(): Release? {
        val candidates = buildList {
            configuredApk?.takeIf { it.isFile }?.let { add(it) }
            // `configuredApk` is an explicit override; scanning the app dir
            // as well could serve a different build than the one requested.
            if (configuredApk == null) {
                appDir.listFiles { f ->
                    f.isFile && f.name.endsWith(".apk", ignoreCase = true) &&
                        f.length() >= MIN_APK_BYTES && !f.name.startsWith(".")
                }?.let { addAll(it) }
            }
        }
        if (candidates.isEmpty()) return null

        var best: Release? = null
        for (file in candidates) {
            val release = runCatching { readLocal(file) }.getOrNull() ?: continue
            if (best == null || EngineUpdater.isNewerVersion(release.versionName, best.versionName)) {
                best = release
            }
        }
        return best
    }

    private fun readLocal(file: File): Release {
        val meta = readLocalMetadata(file)
        val versionName = meta?.versionName?.trim()?.takeIf { it.isNotEmpty() }
            ?: versionFromFileName(file.name)
            ?: error("cannot infer a version from ${file.name} (add ${file.name}.json)")
        // Optional detached signature next to the APK: a sidecar is always
        // verified (and needs a pinned key); a bad signature makes this
        // candidate unusable (latest() skips it through its runCatching).
        val sigFile = File(file.path + ".sig")
        if (sigFile.isFile) {
            require(releasePublicKeysBase64.isNotEmpty()) {
                "APK signature present for ${file.name} but no signing key is configured"
            }
            val sig = sigFile.readBytes()
            require(sig.size == 64) { "malformed APK signature for ${file.name}" }
            require(verifyApkSignature(file, sig, releasePublicKeysBase64)) {
                "APK signature verification failed for ${file.name}"
            }
        }
        return Release(
            versionName = versionName.removePrefix("v"),
            versionCode = meta?.versionCode ?: 0,
            sha256 = sha256OfCached(file),
            sizeBytes = file.length(),
            notes = meta?.notes,
            remoteUrl = null,
            file = file,
        )
    }

    private fun sha256OfCached(file: File): String {
        val key = HashKey(file.path, file.length(), file.lastModified())
        hashed?.let { (known, sha) -> if (known == key) return sha }
        return EngineUpdater.sha256Of(file).also { hashed = key to it }
    }

    private fun readLocalMetadata(apk: File): LocalMetadata? = try {
        val sidecar = File(apk.path + ".json")
        if (sidecar.isFile) json.decodeFromString<LocalMetadata>(sidecar.readText()) else null
    } catch (_: Exception) {
        null
    }

    // ------------------------------------------------------------------
    // GitHub Releases
    // ------------------------------------------------------------------

    private suspend fun discoverGithubRelease(): Release {
        val body = client.get(releasesApiUrl) {
            header(HttpHeaders.Accept, "application/vnd.github+json")
            header(HttpHeaders.UserAgent, "wearsic-server/$runningVersion")
        }.bodyAsText()
        val releases = json.decodeFromString<List<GithubRelease>>(body)

        var best: Release? = null
        for (rel in releases) {
            if (rel.prerelease || rel.draft) continue
            val tag = rel.tag_name?.removePrefix("v") ?: continue
            // The tag becomes a file name below; it comes from this project's
            // releases, but never let a malformed tag traverse the state dir.
            if (!tag.matches(Regex("[0-9A-Za-z._-]+"))) continue
            // Only the asset that matches this release's tag. A stray older
            // APK attached to a newer release must never be advertised.
            val apk = rel.assets.firstOrNull { asset ->
                val n = asset.name ?: return@firstOrNull false
                n.equals("Wearsic-v$tag.apk", ignoreCase = true) ||
                    n.equals("Wearsic-$tag.apk", ignoreCase = true)
            } ?: continue
            val apkUrl = apk.browser_download_url ?: continue
            val shaAsset = rel.assets.firstOrNull {
                it.name.equals(apk.name + ".sha256", ignoreCase = true)
            } ?: continue
            val shaUrl = shaAsset.browser_download_url ?: continue
            // Optional detached Ed25519 signature over the APK. When present
            // (or when a key is pinned) download() verifies it in addition to
            // the checksum; a release can never satisfy a pinned key with a
            // checksum it published itself.
            val sigUrl = rel.assets
                .firstOrNull { it.name.equals(apk.name + ".sig", ignoreCase = true) }
                ?.browser_download_url

            // Asset URLs come from API JSON: only GitHub asset hosts are
            // ever fetched (EngineUpdater.isAllowedGithubDownloadUrl).
            if (!EngineUpdater.isAllowedGithubDownloadUrl(apkUrl) ||
                !EngineUpdater.isAllowedGithubDownloadUrl(shaUrl) ||
                (sigUrl != null && !EngineUpdater.isAllowedGithubDownloadUrl(sigUrl))
            ) {
                continue
            }

            if (best == null || EngineUpdater.isNewerVersion(tag, best.versionName)) {
                best = Release(
                    versionName = tag,
                    // GitHub releases carry no versionCode; the watch falls
                    // back to semantic versionName comparison.
                    versionCode = 0,
                    sha256 = "", // filled after the checksum asset is read
                    sizeBytes = apk.size,
                    notes = EngineUpdater.previewReleaseNotes(rel.body),
                    remoteUrl = apkUrl,
                    file = File(appDir, "Wearsic-v$tag.apk"),
                    checksumUrl = shaUrl,
                    signatureUrl = sigUrl,
                )
            }
        }
        val winner = best ?: error("no release publishes Wearsic-v*.apk with a .sha256")
        val sha = readPublishedSha(
            winner.checksumUrl ?: error("release v${winner.versionName} has no checksum asset")
        )
        return winner.copy(sha256 = sha)
    }

    private suspend fun readPublishedSha(url: String): String {
        val text = client.get(url) {
            header(HttpHeaders.UserAgent, "wearsic-server/$runningVersion")
        }.bodyAsText()
        return EngineUpdater.parseSha256(text)
            ?: error("checksum asset is malformed (no SHA-256 found)")
    }

    /**
     * Ed25519 authenticity gate for a downloaded APK.
     *
     * - No signature asset and no pinned key: legacy SHA-256-only release.
     * - Signature asset but no pinned key: refused (cannot verify it).
     * - Pinned key but no signature asset: refused (unsigned release).
     * - Otherwise the signature must verify against ANY pinned key.
     */
    private suspend fun verifyApkSignatureIfRequired(release: Release, apk: File) {
        val sigUrl = release.signatureUrl
        val keys = releasePublicKeysBase64
        if (sigUrl == null && keys.isEmpty()) return
        if (sigUrl == null) {
            error("release v${release.versionName} publishes no .apk.sig signature")
        }
        if (keys.isEmpty()) {
            error("APK signature is published but no signing key is configured")
        }
        val sigBytes = client.prepareGet(sigUrl) {
            header(HttpHeaders.UserAgent, "wearsic-server/$runningVersion")
        }.execute { resp ->
            if (resp.status.value != 200) error("HTTP ${resp.status.value} downloading APK signature")
            val channel = resp.bodyAsChannel()
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            while (true) {
                val n = channel.readAvailable(buffer, 0, buffer.size)
                if (n == -1) break
                if (n > 0) {
                    // An Ed25519 signature is exactly 64 bytes: never buffer an
                    // unbounded response just to reject it afterwards.
                    if (out.size() + n > 64) error("APK signature asset is larger than 64 bytes")
                    out.write(buffer, 0, n)
                }
            }
            out.toByteArray()
        }
        if (sigBytes.size != 64) {
            error("APK signature asset is malformed (expected 64 bytes, got ${sigBytes.size})")
        }
        if (!verifyApkSignature(apk, sigBytes, keys)) {
            error("APK signature verification failed against all trusted keys")
        }
    }

    private suspend fun download(release: Release, url: String): Release {
        appDir.mkdirs()
        val tmp = File(appDir, "${release.file.name}.tmp")
        val bytes = client.prepareGet(url) {
            header(HttpHeaders.UserAgent, "wearsic-server/$runningVersion")
        }.execute { response ->
            if (response.status.value != 200) {
                error("HTTP ${response.status.value} downloading Wearsic-v${release.versionName}.apk")
            }
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(64 * 1024)
            var written = 0L
            tmp.outputStream().use { out ->
                while (true) {
                    val n = channel.readAvailable(buffer, 0, buffer.size)
                    if (n == -1) break
                    if (n > 0) {
                        written += n
                        if (written > MAX_APK_BYTES) {
                            error("APK exceeds the ${MAX_APK_BYTES / (1024 * 1024)} MB sanity cap")
                        }
                        out.write(buffer, 0, n)
                    }
                }
            }
            written
        }
        try {
            if (bytes < MIN_APK_BYTES) error("downloaded APK is too small ($bytes bytes)")
            val expected = readPublishedSha(
                release.checksumUrl
                    ?: error("lost the checksum URL for v${release.versionName}")
            )
            val actual = EngineUpdater.sha256Of(tmp)
            if (!actual.equals(expected, ignoreCase = true)) {
                error("APK checksum mismatch: published ${expected.take(12)}…, got ${actual.take(12)}…")
            }
            // Authenticity: a checksum published by the same (possibly
            // compromised) release cannot prove WHO built the APK. When a
            // signature asset exists or a key is pinned, the Ed25519
            // signature must verify too.
            verifyApkSignatureIfRequired(release, tmp)
            // Atomic swap only after the bytes are proven correct: a killed
            // download or a corrupted transfer can never be served.
            try {
                Files.move(
                    tmp.toPath(), release.file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                Files.move(
                    tmp.toPath(), release.file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            log.info(
                "Wearsic app v{} cached ({} bytes, sha256 verified)",
                release.versionName, release.file.length(),
            )
            return release.copy(sha256 = actual, sizeBytes = release.file.length())
        } finally {
            runCatching { tmp.delete() }
        }
    }

    companion object {
        /** Same repository + newest-first list as the engine updater. */
        private const val RELEASES_API =
            "https://api.github.com/repos/Aeroflash-r1/wearsic/releases?per_page=10"

        /** GitHub metadata TTL: enough for a release day, cheap otherwise. */
        private const val GITHUB_CHECK_INTERVAL_MS = 10 * 60 * 1000L

        /** After a failed discovery, don't hammer the unauthenticated API. */
        private const val GITHUB_FAILURE_BACKOFF_MS = 60 * 1000L

        /** A real APK is ~25-40 MB. Reject obvious truncations and bombs. */
        internal const val MIN_APK_BYTES = 1_000_000L
        internal const val MAX_APK_BYTES = 300L * 1024L * 1024L

        /**
         * Ed25519 keys trusted for APK signatures, base64. Unset/empty env
         * falls back to the pinned project release keys below, so remote
         * APKs MUST be signed by the release workflow — SHA-256-only is
         * NOT the default. Operators publishing their own builds set
         * WEARSIC_APP_SIGN_PUBLIC_KEY (comma-separated) to replace the
         * trust set; there is deliberately no empty-means-unsigned mode.
         */
        val DEFAULT_PUBLIC_KEYS_BASE64: List<String> =
            System.getenv("WEARSIC_APP_SIGN_PUBLIC_KEY")
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.takeIf { it.isNotEmpty() }
                // Pinned by default: the release workflow signs the APK with
                // the same Ed25519 key as the server package. The override
                // exists for deployments that publish their own builds.
                ?: EngineUpdater.DEFAULT_PUBLIC_KEYS_BASE64

        /**
         * `Wearsic-v1.2.3.apk` / `Wearsic-1.2.3.apk` -> `1.2.3`. Returns null
         * for a name with no semantic version so the caller can demand a
         * sidecar instead of inventing one.
         */
        fun versionFromFileName(name: String): String? =
            Regex("""[vV]?(\d+(?:\.\d+){1,3})(?=[-.])""")
                .find(name)
                ?.groupValues
                ?.get(1)
    }
}
