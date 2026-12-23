package com.wearsic.app.media.download

import android.content.Context
import android.net.Uri
import android.os.StatFs
import com.wearsic.app.data.WearsicDownloadRepository
import com.wearsic.app.data.db.WearsicDownloadEntity
import com.wearsic.app.model.Track
import com.wearsic.app.model.displayMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlin.coroutines.coroutineContext

/**
 * ONE-PHYSICAL-FILE-PER-TRACK download manager.
 *
 * Every unique track id maps to exactly one completed file:
 * `wearsic_downloads/<sanitized-trackId>.m4a`. Ownership (AUTO = evictable,
 * MANUAL = permanent) lives ONLY in the Room row's `autoCached` flag — never
 * in separate directories or duplicated files.
 *
 * Ownership transitions:
 *  - AUTO -> MANUAL ("Download" on an auto-cached song): metadata-only flip,
 *    the existing file is reused, 0 bytes written, no second HTTP request.
 *  - MANUAL -> AUTO (auto-cache on a manual song): refused — manual is never
 *    downgraded back to evictable.
 *  - Download while an AUTO download is in flight: the SAME job is upgraded so
 *    its completed file lands as MANUAL (no second download).
 *
 * Eviction (15/50/100-song AutoCache cap) only ever touches rows that are
 * still AUTO, not currently downloading and not the currently-playing local
 * file — re-checked under a mutex so a concurrent promotion cannot race a
 * delete. Manual downloads are never evicted.
 */
class WearsicDownloadManager(
    private val context: Context,
    private val repository: WearsicDownloadRepository = WearsicDownloadRepository(context),
    // Derived from the shared pool: longer read tolerance and NO whole-
    // call budget. OkHttp's callTimeout spans reading the response body,
    // so the base client's 45s cap would abort a multi-megabyte song
    // download partway through (a slow-but-steady watch connection keeps
    // each read well under 30s; stalled sockets fail fast so the
    // resumable download retries instead of hanging).
    private val okHttpClient: OkHttpClient = com.wearsic.app.network.WearsicHttp.client.newBuilder()
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Active download per track id. The value is mutable so a MANUAL request
     * can upgrade an in-flight AUTO job (the final row is then written MANUAL)
     * without ever launching a second HTTP request for the same track.
     */
    private class ActiveDownload(
        @Volatile var autoCached: Boolean,
        var job: Job? = null
    )

    private val activeJobs = ConcurrentHashMap<String, ActiveDownload>()

    /**
     * Tracks admitted but not yet started because the concurrency cap is
     * full. FIFO; drained as soon as a live job finishes. Previously an
     * over-cap request was silently dropped — a "Download all" batch of 10
     * started 2 songs and lost the other 8. Queued items keep their
     * MANUAL-intent entry in [manualPromotionRequests] until they start, so
     * eviction never removes them while they wait.
     */
    private data class PendingDownload(val track: Track, val autoCached: Boolean)

    private val pendingQueue = java.util.concurrent.ConcurrentLinkedQueue<PendingDownload>()

    /**
     * Track ids for which a MANUAL "Download" request was admitted but the
     * promotion write has not landed yet. Set SYNCHRONOUSLY on the calling
     * thread before any coroutine work, so eviction/Clear-auto that runs a
     * moment later treats the row as MANUAL-intent and never deletes the file
     * out from under a promotion. Cleared once the flip has been applied.
     */
    private val manualPromotionRequests = ConcurrentHashMap.newKeySet<String>()

    /**
     * Serializes every ownership decision + eviction delete. Downloading the
     * bytes happens OUTSIDE the lock; only DB transitions (queue, complete,
     * promote, evict) and the protected-file checks run inside, so eviction
     * can never delete a file whose row was promoted to MANUAL mid-eviction.
     *
     * DEFERRED DELETION is persisted on the row itself (`pendingDeletion`, see
     * the entity): a COMPLETED AUTO row whose deletion was requested while its
     * file was in use keeps the row + file and carries the flag, so the intent
     * survives process death and is deterministically discovered on restart.
     * There is deliberately NO separate in-memory registry to drift or lose.
     */
    private val stateMutex = Mutex()

    companion object {
        private const val DOWNLOAD_DIR_NAME = "wearsic_downloads"
        private const val MIN_REQUIRED_STORAGE_BYTES = 15L * 1024L * 1024L // 15 MB
        // 1 (was 2): a playing mix already streams, and N background
        // downloads on top keep the WiFi radio + flash at full power —
        // the sustained heat users feel on the wrist. Sequential
        // downloads move the same bytes at lower peak power; manual
        // single-track downloads are unaffected.
        private const val MAX_CONCURRENT_DOWNLOADS = 1
    }

    /** How many auto-cached songs to keep; evicted oldest-first. Configurable
     *  from Settings ("Offline Audio"), synced by the ViewModel. Only AUTO
     *  songs count toward this — manual downloads are never evicted. */
    @Volatile
    var maxAutoCachedTracks: Int = 15

    /**
     * Called before evicting an AUTO file; return true for a track that must
     * not be deleted right now (e.g. it is the currently-playing local file).
     * Wired by the ViewModel to the playback controller.
     */
    @Volatile
    var isTrackProtected: (String) -> Boolean = { false }

    val allDownloadsFlow = repository.allDownloadsFlow
    val completedTracksFlow = repository.completedTracksFlow

    fun getDownloadDir(): File {
        return File(context.filesDir, DOWNLOAD_DIR_NAME).apply {
            if (!exists()) mkdirs()
        }
    }

    /** Deterministic, collision-safe physical path for a track (stable id). */
    private fun getTargetFile(trackId: String): File {
        val sanitizedId = trackId.replace("[^a-zA-Z0-9_-]".toRegex(), "_")
        return File(getDownloadDir(), "$sanitizedId.m4a")
    }

    private fun getPartFile(targetFile: File): File {
        return File(getDownloadDir(), "${targetFile.name}.part")
    }

    fun isDownloading(trackId: String): Boolean {
        return activeJobs.containsKey(trackId)
    }

    /** Reads the persisted row for a track (used to preserve ownership on retry). */
    suspend fun downloadEntityFor(trackId: String): WearsicDownloadEntity? =
        runCatching { repository.getDownloadEntity(trackId) }.getOrNull()

    /**
     * Startup hygiene, invoked by the ViewModel once the manager exists:
     *
     * 1. QUEUED/DOWNLOADING rows with no live job (a killed process left them)
     *    are removed with their orphaned .part bytes, so the Downloads list
     *    never shows a frozen download and no dead partial file keeps
     *    consuming storage.
     * 2. Legacy CANCELLED rows (older builds whose cancel path left the row
     *    behind) are reconciled: a CANCELLED row that still has a real
     *    completed file is RESCUED to COMPLETED (its ownership flag is kept) —
     *    valid media is never deleted; a CANCELLED row with no file is dead
     *    and is removed along with any .part leftover.
     *
     * Idempotent and safe to run repeatedly. Every live download has already
     * registered its activeJobs entry (admission happens before the job body
     * can write a row), so a real download is never touched. AUTO, MANUAL,
     * COMPLETED, FAILED (retryable) and in-progress rows are never deleted.
     */
    suspend fun cleanupInterruptedDownloads() {
        try {
            stateMutex.withLock {
                // 1. Crashed-process leftovers.
                repository.getIncompleteDownloads().forEach { row ->
                    if (!activeJobs.containsKey(row.trackId)) {
                        repository.deleteDownload(row.trackId)
                    }
                }
                // 2. Legacy CANCELLED rows.
                repository.getCancelledDownloads().forEach { row ->
                    if (activeJobs.containsKey(row.trackId)) return@forEach
                    val file = File(row.localFilePath)
                    if (file.isFile && file.length() > 0L) {
                        // The full file exists (cancel/complete race in old
                        // builds): preserve it — the row becomes COMPLETED
                        // with its original ownership (AUTO/MANUAL) intact.
                        repository.markCompleted(row.trackId, file.length(), row.autoCached)
                    } else {
                        // Dead record: no media behind it. Remove row + part.
                        repository.deleteDownload(row.trackId)
                    }
                }
            }
        } catch (_: Exception) {
            // Startup cleanup is best-effort.
        }
    }

    /**
     * Requests a download for [track].
     *
     * [autoCached] describes the REQUEST's intent (true = AutoCache, false =
     * manual "Download"). The resulting file's ownership is decided as:
     *
     *  request      existing state                        action
     *  -----------  ------------------------------------  -------------------------
     *  MANUAL       already MANUAL (completed file)       no-op (no re-download)
     *  MANUAL       already AUTO (completed file)         PROMOTE: flag flip only
     *  MANUAL       AUTO download in flight               upgrade the same job
     *  MANUAL       nothing / incomplete row              new MANUAL download
     *  AUTO         already AUTO or MANUAL (file exists)  no-op (manual never downgraded)
     *  AUTO         nothing / incomplete row              new AUTO download
     */
    fun startDownload(track: Track, autoCached: Boolean = false) {
        val existing = activeJobs[track.id]
        if (existing != null) {
            if (!autoCached) {
                // Upgrade an in-flight AUTO job to MANUAL — and repair the row
                // if it already completed as AUTO before this request landed.
                applyManualPromotion(track.id)
            }
            return
        }
        if (!autoCached) {
            // Record the promotion intent on the CALLING thread, before any
            // coroutine runs: an eviction/Clear-auto racing this tap must see
            // MANUAL intent for this track and defer/refuse the delete.
            manualPromotionRequests.add(track.id)
        }

        val holder = ActiveDownload(autoCached = autoCached)
        // Atomic admission: putIfAbsent turns the check-then-register into a
        // single operation. Two simultaneous callers previously could BOTH
        // pass the `existing == null` read and later `put`, overwriting each
        // other's holder and launching two jobs writing the SAME .part file
        // (interleaved/resumed garbage audio).
        if (activeJobs.putIfAbsent(track.id, holder) != null) {
            // Lost the race: a job is already registered — behave exactly
            // like the pre-existing-job path above.
            if (!autoCached) applyManualPromotion(track.id)
            return
        }
        if (activeJobs.size > MAX_CONCURRENT_DOWNLOADS) {
            // Over the live-job cap. NOTE: this job is already registered
            // (putIfAbsent above), so `size > MAX` means at most MAX jobs are
            // running and any beyond that queue — e.g. with MAX=2 the third
            // concurrent request queues while two run. Un-register so the
            // slot stays free for what is actually running, then queue. The
            // request stays pending (with its MANUAL-intent set) until a slot
            // frees; draining re-admits it through the normal path.
            activeJobs.remove(track.id, holder)
            pendingQueue.add(PendingDownload(track, autoCached))
            return
        }

        val targetFile = getTargetFile(track.id)
        val partFile = getPartFile(targetFile)
        // Registered atomically BEFORE launching the body: any QUEUED/
        // DOWNLOADING row that appears in the DB is then guaranteed to have
        // this entry, so startup cleanup can never mistake a live download
        // for a crashed one.
        val job = scope.launch {
            // Whether the completed file must be marked AUTO. Starts from the
            // request intent, but a MANUAL request arriving mid-download can
            // flip it (holder.autoCached) — the completion write reads it
            // under the state mutex so the flip cannot race the DB write.
            var effectiveAutoCached = autoCached

            try {
                stateMutex.withLock {
                    // 0. Ownership check BEFORE any network or disk work.
                    //    A completed file may already exist from an earlier
                    //    session (or finished while this job was queued).
                    val row = repository.getDownloadEntity(track.id)
                    val completedFile = row?.let { entity ->
                        if (entity.downloadState == "COMPLETED") {
                            val file = File(entity.localFilePath)
                            if (file.isFile && file.length() > 0L) file else null
                        } else null
                    }
                    if (completedFile != null) {
                        if (!autoCached && row!!.autoCached) {
                            // AUTO -> MANUAL promotion: reuse the file, flip
                            // ownership. 0 new bytes, 0 new HTTP requests. A
                            // persisted deferred deletion is cancelled — a
                            // MANUAL file is never evictable or deletable by
                            // auto cleanup.
                            repository.updateOwnership(track.id, autoCached = false)
                            repository.markDeletionPending(track.id, false)
                        }
                        // else: already MANUAL (manual request = no-op) or
                        // AUTO request on any completed file (manual is never
                        // downgraded). Nothing to do either way.
                        if (!autoCached) manualPromotionRequests.remove(track.id)
                        return@launch
                    }

                    // 1. Queue the row. If a COMPLETED row exists but its file
                    //    is gone (corrupted/evicted externally), re-download
                    //    WITHOUT losing the user's ownership intent: a MANUAL
                    //    track that lost its file still comes back MANUAL.
                    if (row?.downloadState == "COMPLETED") {
                        effectiveAutoCached = autoCached && row.autoCached
                    }
                    // A fresh download is queued (nothing to promote), so the
                    // eviction-guard intent is no longer needed.
                    if (!autoCached) manualPromotionRequests.remove(track.id)
                    repository.recordQueued(track, targetFile.absolutePath, effectiveAutoCached)
                }

                // 2. Storage safety check (manual downloads may never blindly
                //    consume the watch's storage).
                val stat = StatFs(getDownloadDir().path)
                val availableBytes = stat.availableBytes
                if (availableBytes < MIN_REQUIRED_STORAGE_BYTES) {
                    repository.markFailed(track.id, "Storage full (<15MB free)")
                    return@launch
                }

                // 3. Download (HTTP with resume, or local Android Resource)
                val uri = Uri.parse(track.mediaUri)
                val scheme = uri.scheme?.lowercase()

                if (scheme == "http" || scheme == "https") {
                    downloadWithResume(track, partFile)
                } else {
                    // Local resource/test stream
                    val inputStream = context.contentResolver.openInputStream(uri)
                        ?: throw Exception("Cannot open stream from $uri")
                    if (partFile.exists()) partFile.delete()
                    FileOutputStream(partFile).use { outputStream ->
                        inputStream.use { it.copyTo(outputStream, 8192) }
                    }
                }

                // A cancelled job must never publish its partial .part as
                // the final .m4a. downloadWithResume rethrows
                // CancellationException, and this guard covers cancellation
                // that lands between the last byte and the rename.
                coroutineContext.ensureActive()

                // 4. Atomic completion: rename temp -> final, only then mark
                //    COMPLETED in Room. A failed/cancelled download never
                //    leaves a COMPLETED record without a real file.
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    // Fallback copy if rename fails
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }

                stateMutex.withLock {
                    // A cancelled job (cancelDownload/deleteDownload/
                    // clearAllDownloads all run under this mutex too) must not
                    // resurrect a row + file after one of those paths already
                    // deleted it. Either their delete wins and this write is
                    // suppressed, or this write landed first and their delete
                    // removes it — never a stale COMPLETED row + orphan file.
                    if (!coroutineContext.isActive) return@launch
                    // Read the (possibly promoted mid-flight) ownership under
                    // the lock that promotion also uses.
                    val finalAuto = holder.autoCached && effectiveAutoCached
                    repository.markCompleted(track.id, targetFile.length(), finalAuto)
                    if (finalAuto) {
                        // Keep the auto-cache footprint within its cap.
                        evictLocked(maxAutoCachedTracks)
                    }
                }
            } catch (e: CancellationException) {
                // Cancelled (cancel / delete / clear / release): never mark
                // the row FAILED and never rename the .part over the target.
                // The cancelling path removes the row and the partial file.
                throw e
            } catch (e: Exception) {
                if (partFile.exists()) partFile.delete()
                // A cancelled job must not scribble FAILED over the row the
                // cancel path is removing.
                if (coroutineContext.isActive) {
                    repository.markFailed(track.id, e.displayMessage("Download failed"))
                }
            } finally {
                activeJobs.remove(track.id)
                // A slot just freed — start any queued downloads.
                drainPending()
            }
        }

        holder.job = job
    }

    /**
     * Starts queued downloads while the concurrency cap has room. Called
     * after every job finishes (and on clear/cancel paths). Each start goes
     * through the same atomic admission as a direct request, so races
     * between concurrent drains can at worst momentarily add one extra job;
     * the cap check is re-read each iteration.
     */
    private fun drainPending() {
        if (pendingQueue.isEmpty()) return
        while (activeJobs.size < MAX_CONCURRENT_DOWNLOADS) {
            val next = pendingQueue.poll() ?: break
            startDownload(next.track, next.autoCached)
        }
    }

    /**
     * MANUAL request while a job is (or just finished) active: upgrade the
     * in-flight job and repair a row that already completed as AUTO.
     */
    private fun applyManualPromotion(trackId: String) {
        scope.launch {
            try {
                stateMutex.withLock {
                    activeJobs[trackId]?.autoCached = false
                    val row = repository.getDownloadEntity(trackId)
                    val file = row?.let {
                        if (it.downloadState == "COMPLETED") {
                            val f = File(it.localFilePath)
                            if (f.isFile && f.length() > 0L) f else null
                        } else null
                    }
                    if (row != null && file != null && row.autoCached) {
                        repository.updateOwnership(trackId, autoCached = false)
                        repository.markDeletionPending(trackId, false)
                    }
                    manualPromotionRequests.remove(trackId)
                    // A promotion that just landed may unblock a deferred
                    // deletion (the row is now MANUAL and must never be cut).
                    flushPendingDeletionsLocked()
                }
            } catch (_: Exception) {
                // Best-effort promotion; the download path re-checks ownership.
            }
        }
    }

    /**
     * Streams the remote track into [partFile], resuming from any bytes already
     * written via open-ended Range requests. Tunnel connections drop frequently,
     * so each failure restarts the request from the last written offset instead
     * of restarting the whole download.
     */
    private suspend fun downloadWithResume(track: Track, partFile: File) {
        var downloaded = if (partFile.exists()) partFile.length() else 0L
        // Rough initial guess for the progress bar (≈16 kB/s); authoritative
        // total replaces it on the first Content-Range header. 0 keeps the UI
        // at "unknown" instead of a fake 99% (the old coerceAtLeast(1) made
        // zero-duration tracks clamp instantly).
        var totalLength = (track.durationMs * 16).takeIf { it > 0L } ?: 0L
        var consecutiveFailures = 0
        // Times the server/proxy ignored or mismatched the Range contract.
        // Beyond 2, a resume-based download can never make forward progress
        // without risking the partial file — abort with a real error instead
        // of silently restarting the whole song forever.
        var rangeContractViolations = 0

        while (coroutineContext.isActive) {
            var response: Response? = null
            try {
                val request = Request.Builder()
                    .url(track.mediaUri)
                    .header("Range", "bytes=$downloaded-")
                    .get()
                    .build()

                // Blocking OkHttp calls ignore coroutine cancellation unless
                // run on an interruptible block: a cancelled job otherwise
                // kept the socket open until the read timeout.
                response = runInterruptible { okHttpClient.newCall(request).execute() }
                if (!response.isSuccessful) {
                    response.close()
                    throw Exception("HTTP error ${response.code}")
                }

                // RESUME INTEGRITY: a resumed attempt (offset > 0) MUST answer
                // `206 Partial Content` and start writing at exactly the
                // resumed offset. A plain 200 means the server (or a proxy /
                // tunnel hop in front of it) ignored the Range header and is
                // sending the FULL body — appending that would duplicate the
                // first `downloaded` bytes and yield a silently corrupted,
                // still-"COMPLETED", unplayable file. Same for a Content-Range
                // that disagrees with the offset we asked for. In both cases,
                // drop the partial bytes and restart from zero (clean data),
                // until the violation repeats enough times to prove resume is
                // impossible on this path, then fail with a real message.
                val statusCode = response.code
                val contentRangeHeader = response.header("Content-Range")
                var rangeStart: Long? = null
                var rangeTotal: Long? = null
                if (contentRangeHeader != null) {
                    val startRaw = contentRangeHeader.substringBefore('/')
                        .removePrefix("bytes ")
                        .substringBefore('-')
                        .trim()
                    rangeStart = startRaw.toLongOrNull()
                    rangeTotal = contentRangeHeader.substringAfter('/').trim().toLongOrNull()
                }
                val resumeContractBroken =
                    (statusCode != 206 && downloaded > 0L) ||
                        (rangeStart != null && rangeStart != downloaded)
                if (resumeContractBroken) {
                    response.close()
                    partFile.delete()
                    downloaded = 0L
                    if (++rangeContractViolations > 2) {
                        throw Exception("Server does not honour Range resume — aborted")
                    }
                    continue
                }
                if (rangeTotal != null && rangeTotal > 0) {
                    totalLength = rangeTotal
                }

                val body = response.body ?: throw Exception("Empty response body")

                FileOutputStream(partFile, true).use { outputStream ->
                    // 32KB buffer (was 8KB): 4x fewer write() syscalls per
                    // song (~125 vs ~500 for 4MB), less CPU wake per MB.
                    val buffer = ByteArray(32 * 1024)
                    var bytesRead: Int
                    var lastReportedProgress = 0
                    var lastReportTime = System.currentTimeMillis()

                    body.byteStream().use { inputStream ->
                        while (true) {
                            // Interruptible read: cancelling the job interrupts
                            // the socket read instead of waiting for data.
                            val read = runInterruptible { inputStream.read(buffer) }
                            if (read == -1) break
                            bytesRead = read
                            if (!coroutineContext.isActive) {
                                throw CancellationException("Download cancelled")
                            }

                            outputStream.write(buffer, 0, bytesRead)
                            downloaded += bytesRead

                            val now = System.currentTimeMillis()
                            val currentProgress = if (totalLength > 0) {
                                ((downloaded * 100) / totalLength).toInt().coerceIn(0, 99)
                            } else {
                                50
                            }

                            // Battery & performance friendly UI update throttle (every 10% or 500ms)
                            if (currentProgress - lastReportedProgress >= 10 || (now - lastReportTime) >= 500) {
                                repository.updateProgress(track.id, currentProgress, downloaded)
                                lastReportedProgress = currentProgress
                                lastReportTime = now
                            }
                        }
                    }
                    outputStream.flush()
                }

                // Full file written
                coroutineContext.ensureActive()
                return
            } catch (e: CancellationException) {
                response?.close()
                throw e
            } catch (e: Exception) {
                response?.close()
                // An interrupted blocking read surfaces as IOException: check
                // cancellation first so it is never retried or returned as a
                // normal (successful) finish.
                coroutineContext.ensureActive()
                if (consecutiveFailures >= 3) throw e
                consecutiveFailures++
                delay(1000L * consecutiveFailures)
                // Resume from the offset already written on the next attempt
            }
        }
        // Only reachable when the loop exited because the job was cancelled.
        coroutineContext.ensureActive()
    }

    /**
     * Re-checks the cap now (used when the user lowers 100 -> 15, or after an
     * AUTO download completes). Never touches MANUAL rows.
     */
    fun trimAutoCache() {
        scope.launch {
            try {
                stateMutex.withLock {
                    evictLocked(maxAutoCachedTracks)
                }
            } catch (_: Exception) {}
        }
    }

    /** "Clear auto-saved": removes every AUTO song (file + row), keeping all
     *  MANUAL downloads. Runs under the state mutex with per-row re-checks so
     *  a song promoted to MANUAL mid-operation survives. */
    fun clearAutoCachedDownloads() {
        scope.launch {
            try {
                stateMutex.withLock {
                    evictLocked(cap = 0)
                }
            } catch (_: Exception) {}
        }
    }

    /**
     * Evicts AUTO tracks beyond [cap] (0 = evict everything AUTO), oldest
     * first. Caller must hold [stateMutex]. Every victim is re-checked
     * immediately before deletion:
     *  - still COMPLETED + AUTO (a concurrent promotion keeps the file),
     *  - not an active download,
     *  - not protected (currently-playing local file) and not the target of a
     *    just-admitted MANUAL promotion — those are DEFERRED instead, and the
     *    deletion is retried once the file is released.
     * Manual files never appear in the AUTO query, so they are unreachable
     * from eviction by construction.
     */
    private suspend fun evictLocked(cap: Int) {
        if (cap < 0) return
        // getAutoCachedCompleted() is newest-first (ORDER BY createdAt DESC):
        // dropping the cap keeps the newest `cap` songs, evicting the oldest.
        val victims = repository.getAutoCachedCompleted()
            .let { if (cap == 0) it else it.drop(cap) }

        for (entity in victims) {
            val live = repository.getDownloadEntity(entity.trackId) ?: continue
            if (!live.autoCached) continue
            if (live.downloadState != "COMPLETED") continue
            if (activeJobs.containsKey(live.trackId)) continue
            if (isTrackProtected(live.trackId) || manualPromotionRequests.contains(live.trackId)) {
                // File currently in use by playback (or a promotion is about to
                // make it MANUAL): keep row + file for now, persist the
                // deferred-deletion intent on the row, delete after release.
                repository.markDeletionPending(live.trackId, true)
                continue
            }
            repository.deleteDownload(live.trackId)
        }
        // Retry any deferred deletions whose file has been released meanwhile.
        flushPendingDeletionsLocked()
    }

    /**
     * Retries deferred deletions. Caller must hold [stateMutex]. The pending
     * set lives in the DATABASE (`pendingDeletion` on COMPLETED rows), so a
     * deferred request survives process death and this pass is safe to run
     * any number of times. The flag carries its reason (`pendingDeletionUser`):
     *  - AUTO-eviction cleanup (user flag FALSE): deleted only while the row is
     *    STILL AUTO + COMPLETED. A row promoted to MANUAL since gets the flag
     *    cleared instead — auto cleanup never deletes a manual file,
     *  - user-requested delete (user flag TRUE): deleted regardless of
     *    ownership once the file is released,
     *  - row gone / file missing  -> nothing left to delete,
     *  - row downloading again    -> flag kept until the download settles,
     *  - still protected/in use    -> flag kept, retried at the next release.
     */
    private suspend fun flushPendingDeletionsLocked() {
        val pending = repository.getPendingDeletionDownloads()
        if (pending.isEmpty()) return
        for (entity in pending) {
            val live = repository.getDownloadEntity(entity.trackId) ?: continue
            if (live.downloadState != "COMPLETED") {
                // Mid-download: keep the flag until the download settles.
                continue
            }
            if (activeJobs.containsKey(live.trackId)) continue
            if (isTrackProtected(live.trackId) || manualPromotionRequests.contains(live.trackId)) continue
            if (!live.pendingDeletionUser && !live.autoCached) {
                // AUTO-eviction intent on a row that is now MANUAL: cancel it.
                repository.markDeletionPending(live.trackId, false)
                continue
            }
            val file = File(live.localFilePath)
            if (!file.isFile || file.length() <= 0L) {
                // File already gone; drop the stale row too.
                repository.deleteDownload(live.trackId)
                continue
            }
            repository.deleteDownload(live.trackId)
        }
    }

    /**
     * Attempts every deferred deletion now (called when playback releases a
     * local file: track change, queue clear, or after startup once playback
     * state is known). Idempotent — flagged rows whose file is still in use
     * simply keep their flag for the next pass.
     */
    fun flushPendingDeletions() {
        scope.launch {
            try {
                stateMutex.withLock {
                    flushPendingDeletionsLocked()
                }
            } catch (_: Exception) {}
        }
    }

    /** Cancels an in-progress download and removes its row + partial bytes. */
    fun cancelDownload(trackId: String) {
        activeJobs.remove(trackId)?.job?.cancel()
        pendingQueue.removeIf { it.track.id == trackId }
        manualPromotionRequests.remove(trackId)
        scope.launch {
            try {
                // Serialize with the job's completion write (also under this
                // mutex): either their COMPLETED write landed first and this
                // removes row + file, or this delete wins and the cancelled
                // job's completion write is suppressed by the isActive guard
                // in the job body. Previously the delete ran WITHOUT the
                // mutex, so a racing completion could write a COMPLETED row
                // for a file that had just been deleted (permanent orphan).
                stateMutex.withLock {
                    repository.deleteDownload(trackId)
                }
            } catch (_: Exception) {}
        }
    }

    /**
     * User delete. Incomplete downloads are removed immediately. A COMPLETED
     * file currently in use by playback (AUTO or MANUAL) is DEFERRED — the
     * persisted `pendingDeletion` flag is set on the row and the deletion is
     * retried once the file is released (same playback-safety rule as
     * eviction and Clear auto-saved, and survives process death).
     */
    fun deleteDownload(trackId: String) {
        activeJobs.remove(trackId)?.job?.cancel()
        pendingQueue.removeIf { it.track.id == trackId }
        scope.launch {
            try {
                stateMutex.withLock {
                    val row = repository.getDownloadEntity(trackId)
                    // Defer deletion of ANY completed file currently in use by
                    // playback (AUTO or MANUAL): unlinking it would break the
                    // active session on its next reopen. The persisted flag
                    // survives process death and is honored by the flush pass.
                    val inUse = row != null &&
                        row.downloadState == "COMPLETED" &&
                        (isTrackProtected(trackId) || manualPromotionRequests.contains(trackId))
                    if (inUse) {
                        // User-requested delete: applies to MANUAL rows too.
                        repository.markDeletionPending(trackId, true, userRequested = true)
                    } else {
                        repository.deleteDownload(trackId)
                        manualPromotionRequests.remove(trackId)
                    }
                }
            } catch (_: Exception) {}
        }
    }

    fun clearAllDownloads() {
        activeJobs.values.forEach { it.job?.cancel() }
        activeJobs.clear()
        pendingQueue.clear()
        scope.launch {
            try {
                stateMutex.withLock {
                    // Same playback-safety rule the per-row path enforces: a
                    // COMPLETED file the player is currently streaming from is
                    // only FLAGGED (the pendingDeletion intent survives
                    // process death and is deleted once the file is released)
                    // instead of deleted out from under the reader —
                    // previously this wiped ALL rows and files with no mutex
                    // and no in-use check, which could pull the bytes out of
                    // the file the active session was reading. Every other
                    // row is deleted now, along with its .part leftovers.
                    for (entity in repository.getAllDownloadEntities()) {
                        if (isTrackProtected(entity.trackId) && entity.downloadState == "COMPLETED") {
                            // User-requested clear: applies to MANUAL rows too.
                            repository.markDeletionPending(entity.trackId, true, userRequested = true)
                        } else {
                            repository.deleteDownload(entity.trackId)
                        }
                    }
                    manualPromotionRequests.clear()
                }
            } catch (_: Exception) {}
        }
    }

    fun release() {
        activeJobs.values.forEach { it.job?.cancel() }
        activeJobs.clear()
        pendingQueue.clear()
        scope.cancel()
    }
}
