package com.wearsic.app.update

import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.wearsic.app.BuildConfig
import com.wearsic.app.network.WearsicHttp
import com.wearsic.app.util.ServerUrlPolicy
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * In-app updater for the Wear OS APK.
 *
 * Flow: `/api/app/version` on the server the watch already uses -> download
 * the APK over the SAME authenticated connection -> verify the published
 * SHA-256 -> hand the file to Android's package installer. No adb, no
 * browser, no second URL to configure.
 *
 * The manager owns an application-lifetime scope: leaving Settings must not
 * cancel a 30 MB download. Only one check and one download run at a time.
 */
class AppUpdateManager(context: Context) {

    private val appContext = context.applicationContext

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Shared pool (auth header, cache policy, 429 retry) with the whole-call
     * timeout lifted: a 30 MB APK on a slow Tailscale link legitimately runs
     * for minutes, while a dead socket still trips the 60s read timeout.
     */
    private val downloadClient: OkHttpClient = WearsicHttp.client.newBuilder()
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.MINUTES)
        .build()

    private val _state = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    /** The verified APK ready for [install]. */
    private var downloadedFile: File? = null

    /** Version of [downloadedFile], used to restore ReadyToInstall on recheck. */
    private var downloadedVersion: String? = null

    /** Latest server answer; kept so a retry need not re-fetch metadata. */
    private var latestInfo: AppUpdateInfoDto? = null

    /**
     * Asks the server what it can offer. Safe to call every time Settings
     * opens: the server caches its GitHub lookup, and this returns early
     * while a download/install is in progress.
     */
    fun check(baseUrl: String) {
        if (downloadJob?.isActive == true) return
        // An APK already downloaded and verified stays actionable until it is
        // installed; a recheck must not send the user back to "Tap to download".
        if (_state.value is AppUpdateState.ReadyToInstall) return
        checkJob?.cancel()
        checkJob = scope.launch {
            _state.value = AppUpdateState.Checking

            // An installer failure from a previous attempt is more useful
            // than immediately re-checking and hiding it.
            consumeInstallError()?.let {
                _state.value = AppUpdateState.Error(it)
                return@launch
            }

            val base = normalize(baseUrl)
            if (base == null) {
                _state.value = AppUpdateState.Error("Set the server URL first")
                return@launch
            }

            val info = try {
                fetchInfo(base)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = AppUpdateState.Error(
                    when (e) {
                        is UpdateHttpException -> e.message ?: "Update check failed"
                        else -> e.message?.take(120) ?: "Could not reach the server"
                    }
                )
                return@launch
            }
            latestInfo = info

            if (!info.available || info.versionName.isNullOrBlank()) {
                _state.value = AppUpdateState.Error(
                    info.error?.takeIf { it.isNotBlank() } ?: "No app update is available yet"
                )
                return@launch
            }

            val newer = AppUpdateVersion.isNewer(info.versionName, AppUpdateVersion.current) ||
                (info.versionCode > 0 && info.versionCode > BuildConfig.VERSION_CODE)
            val cachedReady = newer &&
                downloadedVersion == info.versionName &&
                downloadedFile?.isFile == true
            _state.value = when {
                cachedReady -> AppUpdateState.ReadyToInstall(info.versionName)
                newer -> AppUpdateState.Available(
                    versionName = info.versionName,
                    sizeBytes = info.sizeBytes,
                    sha256 = info.sha256,
                )
                else -> AppUpdateState.UpToDate
            }
        }
    }

    /** Downloads the APK advertised by the last successful [check]. */
    fun download(baseUrl: String) {
        val available = _state.value as? AppUpdateState.Available ?: return
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            val base = normalize(baseUrl)
            if (base == null) {
                _state.value = AppUpdateState.Error("Set the server URL first")
                return@launch
            }

            val dir = File(appContext.cacheDir, "app-updates").apply { mkdirs() }
            val target = File(dir, "Wearsic-v${safeToken(available.versionName)}.apk")
            val expected = available.sha256?.lowercase()?.takeIf { it.isNotBlank() }

            _state.value = AppUpdateState.Downloading(available.versionName, 0)

            // A previous attempt may have completed; hashing the cached file
            // is far cheaper than re-downloading it.
            if (expected != null && target.isFile) {
                val cached = runCatching { sha256Of(target) }.getOrNull()
                if (cached.equals(expected, ignoreCase = true)) {
                    downloadedFile = target
                    downloadedVersion = available.versionName
                    _state.value = AppUpdateState.ReadyToInstall(available.versionName)
                    return@launch
                }
                target.delete()
            }

            if (available.sizeBytes > MAX_APK_BYTES) {
                _state.value = AppUpdateState.Error("Update is larger than the supported maximum")
                return@launch
            }
            if (available.sizeBytes > 0 &&
                dir.usableSpace < available.sizeBytes + 5L * 1024 * 1024
            ) {
                _state.value = AppUpdateState.Error("Not enough free space for the update")
                return@launch
            }

            val temp = File(target.path + ".part")
            try {
                withContext(Dispatchers.IO) {
                    downloadTo(base, temp, available, expected)
                }
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
                // Keep only the current APK: old versions in the cache are
                // dead weight on a watch with a few GB of storage.
                dir.listFiles()
                    ?.filter { it.name != target.name }
                    ?.forEach { runCatching { it.delete() } }
                downloadedFile = target
                downloadedVersion = available.versionName
                _state.value = AppUpdateState.ReadyToInstall(available.versionName)
            } catch (e: CancellationException) {
                // Keep the .part: a cancelled download resumes next time.
                throw e
            } catch (e: Exception) {
                // Keep the .part on a network failure too (resume), drop it on
                // a checksum mismatch or an oversized body so a corrupt/absurd
                // prefix never poisons the next attempt.
                val fatal = e.message?.let {
                    it.contains("checksum", true) || it.contains("maximum APK size", true)
                } == true
                if (e is UpdateHttpException && fatal) {
                    runCatching { temp.delete() }
                }
                _state.value = AppUpdateState.Error(
                    e.message?.take(160) ?: "Download failed — tap to retry"
                )
            }
        }
    }

    /**
     * Hands the verified APK to the system installer. The watch shows the
     * standard "install this update?" confirmation; the app is replaced in
     * place, keeping its data.
     */
    fun install() {
        val ready = _state.value as? AppUpdateState.ReadyToInstall ?: return
        val file = downloadedFile
        if (file == null || !file.isFile) {
            _state.value = AppUpdateState.Error("Update file is missing — download it again")
            return
        }

        // Test builds (`com.wearsic.app.test`, `.minified`) are signed with
        // the debug key; the release APK cannot install over them.
        if (BuildConfig.APPLICATION_ID != "com.wearsic.app") {
            _state.value = AppUpdateState.Error(
                "In-app updates only work in the release app — install the release build"
            )
            return
        }

        if (!appContext.packageManager.canRequestPackageInstalls()) {
            openUnknownSourcesSettings()
            _state.value = AppUpdateState.Error(
                "Allow installs for Wearsic, then tap Install again"
            )
            return
        }

        try {
            commitInstallSession(file)
            _state.value = AppUpdateState.Installing(ready.versionName)
        } catch (e: Exception) {
            _state.value = AppUpdateState.Error(
                "Could not open the installer: ${e.message?.take(120) ?: "unknown error"}"
            )
        }
    }

    // ------------------------------------------------------------------
    // Network
    // ------------------------------------------------------------------

    private suspend fun fetchInfo(base: String): AppUpdateInfoDto = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$base/api/app/version")
            .get()
            .build()
        WearsicHttp.client.newCall(request).execute().use { response ->
            when {
                response.code == 404 -> throw UpdateHttpException(
                    "Server has no app-update endpoint — update the server first"
                )
                !response.isSuccessful -> throw UpdateHttpException(
                    "Server returned HTTP ${response.code}"
                )
            }
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) throw UpdateHttpException("Server returned an empty update response")
            json.decodeFromString<AppUpdateInfoDto>(body)
        }
    }

    private suspend fun downloadTo(
        base: String,
        temp: File,
        available: AppUpdateState.Available,
        expectedSha: String?,
    ) {
        // Resume: the watch's WiFi drops often, and throwing away 3 MB of a
        // nearly-complete APK turns one dropped packet into a full restart.
        // The .part prefix is hashed first so the final checksum still covers
        // the WHOLE file, then the rest is fetched with a Range request.
        var resumeFrom = if (temp.isFile) temp.length() else 0L
        if (available.sizeBytes > 0 && resumeFrom >= available.sizeBytes) {
            temp.delete()
            resumeFrom = 0L
        }
        val digest = MessageDigest.getInstance("SHA-256")
        if (resumeFrom > 0) {
            temp.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) digest.update(buf, 0, n)
                }
            }
        }

        val request = Request.Builder()
            .url("$base/api/app/download")
            .get()
            // Byte-identical body for Range resume + checksum: never let the
            // server gzip the APK.
            .header("Accept-Encoding", "identity")
            .apply { if (resumeFrom > 0) header("Range", "bytes=$resumeFrom-") }
            .build()
        downloadClient.newCall(request).execute().use { response ->
            if (response.code == 416) {
                // The cached .part no longer matches the file on the server
                // (a new release was published). Drop it; the retry starts
                // from zero.
                temp.delete()
                throw UpdateHttpException("Update changed on the server — tap to retry")
            }
            if (response.code != 200 && response.code != 206) {
                throw UpdateHttpException("Server returned HTTP ${response.code} for the update")
            }
            val body = response.body ?: throw UpdateHttpException("Update download had no body")
            // The checksum advertised by /api/app/version (expectedSha) is
            // authoritative. The response header may only CONFIRM it: a
            // server/proxy header must never be able to override the pinned
            // value, and with no advertised checksum we fail closed instead
            // of trusting an unverified header alone.
            val sha = updateChecksum(expectedSha, response.header("X-Wearsic-Sha256"))

            // The server ignored the Range and sent the whole file: restart
            // cleanly instead of appending a duplicate prefix.
            var written = resumeFrom
            if (resumeFrom > 0 && response.code == 200) {
                temp.delete()
                digest.reset()
                written = 0L
            }

            val total = when {
                body.contentLength() > 0 -> written + body.contentLength()
                available.sizeBytes > 0 -> available.sizeBytes
                else -> 0L
            }
            var lastPercent = -1
            var lastEmitAt = 0L

            body.byteStream().use { input ->
                java.io.FileOutputStream(temp, written > 0).use { output ->
                    copyApkStreaming(
                        input = input,
                        output = output,
                        digest = digest,
                        alreadyWritten = written,
                    ) { nowWritten ->
                        val percent = if (total > 0) {
                            ((nowWritten * 100) / total).toInt().coerceIn(0, 100)
                        } else {
                            -1
                        }
                        val now = SystemClock.elapsedRealtime()
                        if (percent != lastPercent && (percent == 100 || now - lastEmitAt >= 250)) {
                            lastPercent = percent
                            lastEmitAt = now
                            _state.value = AppUpdateState.Downloading(available.versionName, percent)
                        }
                    }.also { written = it }
                }
            }

            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(sha, ignoreCase = true)) {
                throw UpdateHttpException("Update is corrupt (checksum mismatch) — try again")
            }
        }
    }

    // ------------------------------------------------------------------
    // Installer
    // ------------------------------------------------------------------

    private fun commitInstallSession(file: File) {
        val installer = appContext.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                file.inputStream().use { input ->
                    session.openWrite("base.apk", 0, file.length()).use { output ->
                        input.copyTo(output, 64 * 1024)
                        session.fsync(output)
                    }
                }
                val result = Intent(appContext, InstallResultReceiver::class.java)
                    .setAction(ACTION_INSTALL_RESULT)
                    // Keep the result broadcast inside this app.
                    .setPackage(appContext.packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        // PackageInstaller fills in extras, so the intent must
                        // be mutable on Android 12+.
                        PendingIntent.FLAG_MUTABLE
                    } else {
                        0
                    }
                val pending = PendingIntent.getBroadcast(
                    appContext, sessionId, result, flags,
                )
                session.commit(pending.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(sessionId) }
            throw e
        }
    }

    private fun openUnknownSourcesSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${appContext.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            appContext.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            runCatching {
                appContext.startActivity(
                    Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    /** One-shot install failure written by [InstallResultReceiver]. */
    private fun consumeInstallError(): String? {
        val prefs = appContext.getSharedPreferences(APP_UPDATE_PREFS, Context.MODE_PRIVATE)
        val error = prefs.getString(KEY_INSTALL_ERROR, null)
        if (error != null) prefs.edit().remove(KEY_INSTALL_ERROR).apply()
        return error
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun normalize(baseUrl: String): String? =
        baseUrl.trim().trimEnd('/').takeIf { it.isNotEmpty() }
            ?.toHttpUrlOrNull()
            ?.takeIf { ServerUrlPolicy.isCleartextAllowed(it.scheme, it.host) }
            ?.toString()?.trimEnd('/')

    /** Version names become file names; never trust them as paths. */
    private fun safeToken(version: String): String =
        version.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64)

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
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
}

/**
 * Hard ceiling for one APK download, matching the server's
 * `AppUpdateService.MAX_APK_BYTES`. Enforced while streaming so a hostile or
 * broken server cannot fill the watch's disk before the checksum runs.
 */
internal const val MAX_APK_BYTES = 300L * 1024L * 1024L

/**
 * Resolves the checksum a download must match.
 *
 * [expectedSha] (from the authenticated `/api/app/version` metadata) is
 * authoritative. [headerSha] may only CONFIRM it; a header can never replace
 * it, and a missing expected checksum fails closed instead of trusting an
 * unverified header alone.
 */
internal fun updateChecksum(expectedSha: String?, headerSha: String?): String {
    val expected = expectedSha?.lowercase()?.takeIf { it.isNotBlank() }
        ?: throw UpdateHttpException("Server did not publish an update checksum")
    val header = headerSha?.lowercase()?.takeIf { it.isNotBlank() }
    if (header != null && header != expected) {
        throw UpdateHttpException("Server checksum header does not match the advertised update")
    }
    return expected
}

/**
 * Streams an APK body into [output] while hashing it, enforcing
 * [MAX_APK_BYTES] (including an already-downloaded resume prefix).
 * Returns the total bytes written.
 */
internal suspend fun copyApkStreaming(
    input: java.io.InputStream,
    output: java.io.OutputStream,
    digest: MessageDigest,
    alreadyWritten: Long = 0L,
    maxBytes: Long = MAX_APK_BYTES,
    onProgress: (Long) -> Unit = {},
): Long {
    var written = alreadyWritten
    val buffer = ByteArray(64 * 1024)
    while (true) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val read = input.read(buffer)
        if (read < 0) break
        if (read == 0) continue
        written += read
        if (written > maxBytes) {
            throw UpdateHttpException(
                "Update exceeds the maximum APK size (${maxBytes / (1024 * 1024)} MB)"
            )
        }
        output.write(buffer, 0, read)
        digest.update(buffer, 0, read)
        onProgress(written)
    }
    return written
}

/** A failure with a message intended for the Settings row. */
internal class UpdateHttpException(message: String) : Exception(message)
