package com.wearsic.server

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Serves the phone app's own APK from `<state>/phone/` so the phone can update
 * itself through the server it already trusts (the same pattern
 * [AppUpdateService] uses for the watch).
 *
 * Operators or CI drop `Wearsic-phone-v<version>.apk` there; an optional
 * `<apk>.json` sidecar supplies `versionCode`, `versionName` and notes. The
 * newest semantic version wins. Nothing is fetched from GitHub here: the
 * phone APK is a deployment artifact, and serving only local files keeps the
 * trust chain simple. Android still enforces the APK signature on install, so
 * a build signed with a different key is refused by the system.
 */
class PhoneAppUpdateService(private val stateDir: File) {

    data class Release(
        val versionName: String,
        val versionCode: Int,
        val sha256: String,
        val sizeBytes: Long,
        val notes: String?,
        val file: File,
    )

    @Serializable
    private data class LocalMetadata(
        val versionName: String? = null,
        val versionCode: Int = 0,
        val notes: String? = null,
    )

    private val json = Json { ignoreUnknownKeys = true }

    /** Last scan failure, surfaced by the manifest (never secrets). */
    @Volatile
    var lastError: String? = null
        private set

    /** Last hashed file + digest; the manifest is polled from the phone. */
    @Volatile
    private var hashed: Pair<HashKey, String>? = null

    private data class HashKey(val path: String, val length: Long, val modifiedAt: Long)

    val phoneDir: File get() = File(stateDir, "phone")

    /** Newest installable phone APK, or null when none has been deployed. */
    fun latest(): Release? {
        val candidates = phoneDir.listFiles { f ->
            f.isFile && f.name.endsWith(".apk", ignoreCase = true) &&
                f.length() >= AppUpdateService.MIN_APK_BYTES && !f.name.startsWith(".")
        } ?: return null
        var best: Release? = null
        for (file in candidates) {
            val release = runCatching { read(file) }.getOrElse { e ->
                lastError = (e.message ?: e.javaClass.simpleName).take(200)
                null
            } ?: continue
            if (best == null || EngineUpdater.isNewerVersion(release.versionName, best.versionName)) {
                best = release
            }
        }
        return best
    }

    private fun read(file: File): Release {
        val meta = readMetadata(file)
        val versionName = meta?.versionName?.trim()?.takeIf { it.isNotEmpty() }
            ?: AppUpdateService.versionFromFileName(file.name)
            ?: error("cannot infer a version from ${file.name} (add ${file.name}.json)")
        return Release(
            versionName = versionName.removePrefix("v"),
            versionCode = meta?.versionCode ?: 0,
            sha256 = sha256OfCached(file),
            sizeBytes = file.length(),
            notes = meta?.notes,
            file = file,
        )
    }

    private fun readMetadata(apk: File): LocalMetadata? = runCatching {
        val sidecar = File(apk.path + ".json")
        if (sidecar.isFile) json.decodeFromString<LocalMetadata>(sidecar.readText()) else null
    }.getOrNull()

    private fun sha256OfCached(file: File): String {
        val key = HashKey(file.path, file.length(), file.lastModified())
        hashed?.let { (known, sha) -> if (known == key) return sha }
        return EngineUpdater.sha256Of(file).also { hashed = key to it }
    }
}
