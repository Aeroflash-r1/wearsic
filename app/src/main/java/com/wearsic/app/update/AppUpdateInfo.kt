package com.wearsic.app.update

import com.wearsic.app.BuildConfig
import kotlinx.serialization.Serializable

/**
 * `/api/app/version` response from the self-hosted server.
 *
 * Every field is optional/defaulted so a watch pointed at an older server
 * (which answers 404 instead) fails into the normal "update check failed"
 * path instead of a decode error.
 */
@Serializable
data class AppUpdateInfoDto(
    val available: Boolean = false,
    val versionName: String? = null,
    val versionCode: Int = 0,
    val sizeBytes: Long = 0,
    val sha256: String? = null,
    val notes: String? = null,
    val error: String? = null,
)

/** What the Settings row is currently showing. */
sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState

    /** Server has an APK, but it is this build (or older). */
    data object UpToDate : AppUpdateState

    data class Available(
        val versionName: String,
        val sizeBytes: Long,
        val sha256: String?,
    ) : AppUpdateState

    data class Downloading(
        val versionName: String,
        /** 0..100, or -1 while the total size is unknown. */
        val progress: Int,
    ) : AppUpdateState

    data class ReadyToInstall(val versionName: String) : AppUpdateState

    /** Installer opened; the watch's system UI asks for confirmation. */
    data class Installing(val versionName: String) : AppUpdateState

    data class Error(val message: String) : AppUpdateState
}

/**
 * Semantic-version comparison shared by the check + tests. Android's
 * versionCode is authoritative when the server supplies one, but GitHub
 * releases only carry a tag, so the name must be comparable too.
 */
object AppUpdateVersion {
    /** This build's version without a variant suffix (`-minified`). */
    val current: String get() = BuildConfig.VERSION_NAME.substringBefore('-')

    /**
     * True when [candidate] is strictly newer than [current]. Only the numeric
     * core is compared, mirroring the server's release logic.
     */
    fun isNewer(candidate: String, current: String): Boolean {
        fun core(v: String): List<Int> =
            v.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = core(candidate)
        val b = core(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}
