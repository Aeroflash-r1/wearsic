package com.wearsic.server

import io.ktor.client.HttpClient
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondFile
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Idle timeout for writes to a transcode client. A client that stops
 * reading must not park a global transcode slot forever; two such clients
 * would freeze ALL server-side conversion.
 */
private const val WRITE_IDLE_TIMEOUT_MS = 60_000L

/**
 * How long a healthy client may take to accept one 64 KiB chunk while the
 * request still holds a global transcode slot. A write that takes longer
 * releases the slot for the rest of the idle window (see writeBounded).
 */
private const val SLOT_HOLD_GRACE_MS = 500L

private val CACHE_KEY_UNSAFE_RE = Regex("[^A-Za-z0-9_-]")
private val RANGE_START_RE = Regex("bytes=(\\d+)-")

/**
 * On-the-fly Opus/Vorbis -> AAC-LC converter for songs YouTube doesn't offer
 * in AAC (rare — most videos ship itag 140 AAC-LC, which is passed through
 * untouched with zero CPU cost). The watch's SoC decodes AAC in hardware, so
 * converting the rare WebM-only song on the server keeps EVERY stream
 * hardware-decodable and battery-cheap on the watch.
 *
 * The transcode runs only when the resolved stream's MIME type is not
 * audio/mp4. It pipes the YouTube CDN bytes into an ffmpeg process and streams
 * the ADTS AAC output straight to the client — no temp files, no download
 * latency beyond the encoder's initial buffer.
 */
class Transcoder(
    private val client: HttpClient,
    private val ffmpegBinary: String = "ffmpeg",
    /**
     * Per-instance probe result — injectable so tests never mutate global
     * state and remain order-independent. Defaults to a one-shot probe of
     * [ffmpegBinary] at construction time (same behavior the static
     * `detect()` used to provide at server startup).
     */
    availability: Boolean = detectBinary(ffmpegBinary),
    /**
     * Completed transcodes are stored here (one .aac per cache key) so the
     * ~15 range requests ExoPlayer makes per song share ONE ffmpeg run
     * instead of each spawning its own full re-transcode — the actual cause
     * of mid-song stalls on transcoded tracks. Null disables caching
     * (tests). Bounded LRU, crash-safe (temp + atomic rename).
     */
    private val cacheDir: File? = null,
    private val maxCacheBytes: Long = 200L * 1024L * 1024L,
    /**
     * Throttle for re-probing a MISSING binary (see [ensureAvailability]).
     * 0 disables the throttle (tests).
     */
    private val recheckIntervalMs: Long = RECHECK_INTERVAL_MS,
    /**
     * Pass WebM/Ogg (Opus) through untouched instead of transcoding to AAC
     * (WEARSIC_PASSTHROUGH_OPUS=1). Wear OS decodes Opus natively, so this
     * removes the ffmpeg spawn and the seek-from-zero re-encode entirely —
     * at the cost of software Opus decode on the watch instead of
     * hardware AAC. Opt-in: measure battery/decoder behavior on the target
     * watch before defaulting it on.
     */
    private val passthroughOpus: Boolean = System.getenv("WEARSIC_PASSTHROUGH_OPUS") == "1",
) {

    private val logger = LoggerFactory.getLogger(Transcoder::class.java)

    /**
     * Latched once found. Starts from the construction-time probe but can
     * flip to true later via [ensureAvailability] when `ffmpeg` appears.
     */
    @Volatile
    private var availabilityState: Boolean = availability

    /** Last missing-binary probe attempt (throttles re-probing). */
    private val lastProbeMs = AtomicLong(System.currentTimeMillis())

    /** True when this instance's `ffmpeg` binary has been found. */
    val available: Boolean get() = availabilityState

    /**
     * Re-probes a MISSING binary (throttled + single-flight) so a
     * transiently failed boot probe — or an `ffmpeg` installed while the
     * server is already running — heals WITHOUT a restart. Before this,
     * one slow 5s probe at boot condemned every non-AAC song to a
     * "ffmpeg isn't installed" 503 for the whole process lifetime, and a
     * background install never took effect until the next restart.
     */
    suspend fun ensureAvailability(): Boolean {
        if (availabilityState) return true
        val now = System.currentTimeMillis()
        val last = lastProbeMs.get()
        if (now - last < recheckIntervalMs) return false
        // Lost the CAS: another request is already probing — report current state.
        if (!lastProbeMs.compareAndSet(last, now)) return false
        val found = withContext(Dispatchers.IO) { detectBinary(ffmpegBinary) }
        if (found) {
            availabilityState = true
            logger.info("ffmpeg found — server-side conversion is now ON (no restart needed)")
        }
        return found
    }

    companion object {
        /**
         * Instance-global transcode cap shared by every Transcoder created
         * with the default construction (production creates exactly one).
         * Declared here so repeated instantiations in tests cannot multiply
         * concurrent ffmpeg processes.
         */
        private val sharedSlots = Semaphore(2)

        /** Throttle for re-probing a missing ffmpeg while the server stays up. */
        internal const val RECHECK_INTERVAL_MS = 30_000L

        /** Probe [binary] without mutating any global state. */
        fun detectBinary(binary: String = "ffmpeg"): Boolean = runCatching {
            val p = ProcessBuilder(binary, "-version")
                .redirectErrorStream(true)
                .start()
            val exited = p.waitFor(5, TimeUnit.SECONDS)
            p.destroy()
            exited && p.exitValue() == 0
        }.getOrDefault(false)
    }

    /** WebM/Ogg (Opus/Vorbis) needs conversion unless passthrough is on (see ctor). */
    fun needsTranscode(mimeType: String): Boolean =
        !passthroughOpus && !mimeType.contains("mp4", ignoreCase = true)

    // ---------------- Transcode file cache ----------------

    /**
     * One transcoder slot per cache key: dedupes ExoPlayer's parallel range
     * requests, and distinguishes BACKGROUND warms (cancellable by a tap)
     * from FOREGROUND work (a tap waits for it).
     */
    private class InFlightTranscode(
        val done: CompletableDeferred<Boolean>,
        val background: Boolean,
        @Volatile var job: Job? = null,
    )

    /** In-flight transcodes by cache key. */
    private val ongoingTranscodes = ConcurrentHashMap<String, InFlightTranscode>()

    /** Hosts background cache warms; never joined by a request. */
    private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Cancels background warms (server shutdown / tests). */
    fun shutdown() {
        prefetchScope.cancel()
    }

    /**
     * Foreground playback demand supplier, wired in main from the search
     * orchestrator. Background warms (whole-song downloads) check it and
     * yield: a warm saturating the uplink while the tap's own stream
     * starts is measured to collapse both transfers (0.08 vs 0.30 MB/s).
     */
    var foregroundDemand: () -> Int = { 0 }

    /**
     * Background warm: transcode the WHOLE song into the cache file ahead of
     * the first tap.
     *
     * WHY: an Opus/WebM-only song used to start ffmpeg at byte 0 and stream the
     * encoder's output live — and every SEEK re-ran it from zero while
     * discarding `startByte` bytes of output. Seeking to 2:00 of a 4-minute
     * song therefore re-downloaded and re-encoded two minutes before the first
     * byte reached the watch. Warming at prewarm time means the tap, and every
     * seek after it, is served from a file by Ktor's range handling.
     *
     * Deduped through [ongoingTranscodes]. A foreground request never waits on
     * this warm: it CANCELS it and streams from byte 0 (see [handle]) — a tap
     * must not sit behind a whole-song background transcode it interrupted.
     */
    fun prefetch(cacheKey: String, sourceUrl: String, contentLength: Long = 0L) {
        if (cacheDir == null || !availabilityState) return
        // A tap is already waiting: warming now would compete with the very
        // stream it is meant to accelerate (see foregroundDemand).
        if (foregroundDemand() > 0) return
        val file = cacheFileFor(cacheKey) ?: return
        if (file.isFile && file.length() > 0) return
        val mine = InFlightTranscode(CompletableDeferred<Boolean>(), background = true)
        // LAZY: the holder is fully published before the body can run, so a
        // concurrent tap either cancels a job that has not started yet or sees
        // a running one. No window in which two jobs write the same key.
        val job = prefetchScope.launch(start = CoroutineStart.LAZY) {
            var ok = false
            try {
                ok = sharedSlots.withPermit { transcodeToFile(sourceUrl, file, contentLength) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                logger.info("Transcode warm failed for {}: {}", cacheKey, e.message)
            } finally {
                mine.done.complete(ok)
                ongoingTranscodes.remove(cacheKey, mine)
            }
        }
        mine.job = job
        // Lost the race: a foreground request (or an earlier warm) owns this
        // key already. Drop this warm and let the winner do the work.
        if (ongoingTranscodes.putIfAbsent(cacheKey, mine) != null) {
            job.cancel()
            return
        }
        job.start()
    }

    /**
     * Whole-song transcode straight into [cacheFile] (temp file + atomic
     * rename). Runs on its own IO coroutine; a failure leaves nothing behind
     * that could be mistaken for a complete song.
     */
    private suspend fun transcodeToFile(sourceUrl: String, cacheFile: File, contentLength: Long = 0L): Boolean =
        withContext(Dispatchers.IO) {
            // Same closed-range validation the streaming path does: an open
            // range would 403 on a throttled network and the feed would end
            // at byte 0. Skipped when the resolved target already knows its
            // length (the common lean/extractor case) — one CDN round trip
            // saved per warm.
            val (probeStatus, probeTotal) = if (contentLength > 0) {
                HttpStatusCode.PartialContent.value to contentLength
            } else {
                client.probeUpstreamLength(sourceUrl, 0)
            }
            if (probeStatus != HttpStatusCode.PartialContent.value || probeTotal == null) {
                return@withContext false
            }
            // UNIQUE per transcode: two transcodes for the same key can overlap
            // (a cancelled warm's cleanup racing a foreground worker), and
            // sharing one `.part` path meant one could delete the other's file.
            // The final rename is atomic, so the cache only ever holds whole
            // songs.
            val part = File(cacheFile.parentFile, "${cacheFile.name}.${System.nanoTime()}.part")
            cacheFile.parentFile?.mkdirs()
            val process = try {
                ProcessBuilder(
                    ffmpegBinary, "-hide_banner", "-loglevel", "error",
                    "-i", "pipe:0", "-vn", "-c:a", "aac", "-b:a", "128k", "-f", "adts", "pipe:1",
                ).start()
            } catch (e: Exception) {
                logger.info("ffmpeg could not start for a cache warm: {}", e.message)
                return@withContext false
            }
            var published = false
            try {
                val stdin: OutputStream = process.outputStream
                val stdout: InputStream = process.inputStream
                val complete = java.util.concurrent.atomic.AtomicBoolean(false)
                val pump = launch(Dispatchers.IO) {
                    try {
                        val outcome = client.fetchClosedChunks(sourceUrl, 0, probeTotal - 1) { buf, n ->
                            // A tap landed while warming: stop feeding
                            // ffmpeg so the uplink goes to the tap's stream.
                            // The partial file is rejected below, exactly
                            // like a cancelled warm.
                            if (foregroundDemand() > 0) {
                                throw java.io.IOException("Warm yielded to foreground playback")
                            }
                            stdin.write(buf, 0, n)
                        }
                        if (outcome is ChunkedUpstream.Done) complete.set(true)
                    } catch (_: Exception) {
                        // ffmpeg sees EOF and flushes what it has; the partial
                        // file is rejected below.
                    } finally {
                        runCatching { stdin.close() }
                    }
                }
                val drain = launch(Dispatchers.IO) {
                    runCatching { process.errorStream.copyTo(OutputStream.nullOutputStream()) }
                }
                var written = 0L
                part.outputStream().buffered().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = stdout.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                    }
                }
                pump.join()
                drain.join()
                if (!complete.get() || written <= 0L) {
                    return@withContext false
                }
                Files.move(part.toPath(), cacheFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                published = true
                evictCache()
                logger.info("Transcode cache warm complete: {} ({} bytes)", cacheFile.name, written)
                true
            } finally {
                runCatching { process.destroy() }
                if (process.isAlive) {
                    runCatching { process.destroyForcibly() }
                    runCatching { process.waitFor(5, TimeUnit.SECONDS) }
                }
                // Cancelled warm (a tap interrupted it) or a failed one: the
                // partial file must never linger as a half-song, and must
                // never be mistaken for a completed song.
                if (!published) runCatching { part.delete() }
            }
        }

    private fun cacheFileFor(cacheKey: String): File? {
        val dir = cacheDir ?: return null
        val safe = cacheKey.replace(CACHE_KEY_UNSAFE_RE, "_").take(64)
        if (safe.isBlank()) return null
        return File(dir, "$safe.aac")
    }

    /** Serves a COMPLETED cached transcode (ranges handled by Ktor). */
    private suspend fun serveCached(call: ApplicationCall, file: File): Boolean {
        if (!file.isFile || file.length() <= 0) return false
        return try {
            runCatching { file.setLastModified(System.currentTimeMillis()) }
            call.respondFile(file)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Evicts oldest files until the cache fits [maxCacheBytes]. */
    private fun evictCache() {
        val dir = cacheDir ?: return
        try {
            // A SIGKILL/OOM mid-transcode orphans its .aac.part file: the
            // in-flight cleanup never ran, and eviction below deliberately
            // ignores .part (an ACTIVE transcode must not be deleted).
            // Unbounded across crashes — so reclaim any .part older than an
            // hour: no live ffmpeg survives that long (the pipeline has
            // hard timeouts far below it).
            val now = System.currentTimeMillis()
            dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".part") && now - it.lastModified() > 3600_000L }
                ?.forEach { runCatching { it.delete() } }
            var total = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".part") }
                ?.sumOf { it.length() } ?: 0L
            if (total <= maxCacheBytes) return
            dir.listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".part") }
                ?.sortedBy { it.lastModified() }
                ?.forEach {
                    if (total <= maxCacheBytes) return@forEach
                    total -= it.length()
                    runCatching { it.delete() }
                }
        } catch (_: Exception) {
        }
    }

    /**
     * Transcode result — returned WITHOUT committing an error response for
     * upstream failures so the caller ([AudioProxy]) can still self-heal
     * (invalidate + retry once) before anything is sent to the watch.
     * Committing a 502 first would make the retry a double-respond.
     */
    sealed interface TranscodeResult {
        data object Streamed : TranscodeResult
        data class UpstreamError(val status: Int) : TranscodeResult
        data object Unavailable : TranscodeResult
        data object Aborted : TranscodeResult
    }

    suspend fun handle(
        call: ApplicationCall,
        sourceUrl: String,
        rangeHeader: String?,
        /**
         * Fresh-URL supplier for mid-stream throttle refusals (see
         * fetchClosedChunks): resume the ffmpeg feed from a new URL
         * instead of truncating the song. Null = end the feed where
         * it stands (callers without a resolver, e.g. tests).
         */
        refreshUrl: (suspend () -> String?)? = null,
        /**
         * Cache identity (normally the videoId): completed transcodes are
         * stored and re-served from disk, so ExoPlayer's ~15 range requests
         * per song share ONE ffmpeg run. Null disables caching (tests).
         */
        cacheKey: String? = null,
        /**
         * Total source length when the resolved target knows it: skips the
         * synchronous 1-byte probe round trip before the first audio byte.
         * 0 = unknown (probe as before).
         */
        contentLength: Long = 0L,
        /**
         * SSRF allow-list: re-checked for the source URL and for every
         * rotated URL inside fetchClosedChunks (defense in depth — the
         * caller already filtered the initial target).
         */
        urlAllowed: (String) -> Boolean = { true },
    ): TranscodeResult {
        if (!urlAllowed(sourceUrl)) {
            return TranscodeResult.UpstreamError(0)
        }
        if (!ensureAvailability()) {
            call.respond(
                HttpStatusCode.ServiceUnavailable,
                ErrorResponse("This song needs server-side AAC conversion, but ffmpeg isn't installed. In Termux run: pkg install ffmpeg")
            )
            return TranscodeResult.Unavailable
        }

        // Cache hit (or a concurrent transcode that just finished): serve
        // the file — ranges handled by Ktor, zero ffmpeg cost.
        val cacheFile = cacheKey?.let { cacheFileFor(it) }
        if (cacheFile != null) {
            ongoingTranscodes[cacheKey]?.let { inFlight ->
                if (inFlight.background) {
                    // A whole-song background warm (search/prewarm) must NEVER
                    // delay the tap the user is waiting on: cancelling it is
                    // the difference between "plays instantly" and "waits for
                    // a song-long transcode to finish".
                    //
                    // The takeover is IMMEDIATE. There is deliberately no
                    // grace wait: cancelling a blocking ffmpeg/CDN pump can
                    // take seconds to observe, and a tap must not pay for that.
                    // The warm's partial file is its own path (unique per
                    // job), so a still-draining warm can neither deliver a
                    // half-song nor corrupt this request's output — only its
                    // own `.part`, which its finally deletes whenever it ends.
                    val waited = System.currentTimeMillis()
                    // The cancelled warm's own remove() no longer matches this
                    // holder, so releasing the key here is race-free.
                    ongoingTranscodes.remove(cacheKey, inFlight)
                    inFlight.job?.cancel()
                    LatencyMetrics.record("transcode.cancelledWarm", System.currentTimeMillis() - waited)
                } else {
                    // FOREGROUND peer: ExoPlayer's parallel range requests
                    // for the same song. Wait for it (bounded) and serve the
                    // finished file rather than running a second ffmpeg for
                    // identical bytes.
                    val waited = System.currentTimeMillis()
                    val done = withTimeoutOrNull(5 * 60 * 1000L) { inFlight.done.await() } ?: false
                    LatencyMetrics.record("transcode.wait", System.currentTimeMillis() - waited)
                    if (done && serveCached(call, cacheFile)) return TranscodeResult.Streamed
                }
            }
            if (serveCached(call, cacheFile)) return TranscodeResult.Streamed
        }

        // Streaming conversion honors byte offsets by discarding that much
        // output (ADTS bytes are continuous), so ExoPlayer seeks and the app's
        // download-resume both stay correct even on transcoded songs.
        val startByte = parseRangeStart(rangeHeader)

        // Holds an upstream failure status so the caller can self-heal.
        // Null = streamed OK (or client aborted mid-stream — routine, no retry).
        var upstreamFailure: Int? = null
        var aborted = false

        // Validate the CDN URL with a 1-byte CLOSED probe BEFORE taking a
        // global transcode permit: a slow/dead CDN round trip must not
        // occupy one of the two ffmpeg slots.
        val (probeStatus, probeTotal) = if (contentLength > 0) {
            HttpStatusCode.PartialContent.value to contentLength
        } else {
            withContext(Dispatchers.IO) { client.probeUpstreamLength(sourceUrl, 0) }
        }
        if (probeStatus != HttpStatusCode.PartialContent.value || probeTotal == null) {
            // Don't respond here — let AudioProxy retry with a fresh URL
            // first (dead-URL self-heal). It sends the final 502 only if
            // the retry also fails.
            return TranscodeResult.UpstreamError(probeStatus)
        }

        // Permit bookkeeping is manual (not withPermit) so a stalled client
        // write can release the global slot while it waits: see writeBounded.
        var slotHeld = false
        suspend fun acquireSlot() {
            if (!slotHeld) {
                sharedSlots.acquire()
                slotHeld = true
            }
        }
        fun releaseSlot() {
            if (slotHeld) {
                slotHeld = false
                sharedSlots.release()
            }
        }
        acquireSlot()
        try {
            // Winner of the sliver race (see the pre-check above): only the
            // primary worker writes the cache file — a loser that slipped
            // through transcodes uncached rather than corrupting the part.
            var primaryWorker: InFlightTranscode? = null
            var cacheWriter: java.io.BufferedOutputStream? = null
            var cachePart: File? = null
            // A failed cache write must never publish a truncated .aac as a
            // complete song: writes are no longer swallowed by runCatching.
            var cacheWriteFailed = false
            if (cacheFile != null && cacheKey != null) {
                val mine = InFlightTranscode(
                    CompletableDeferred<Boolean>(),
                    background = false,
                )
                if (ongoingTranscodes.putIfAbsent(cacheKey, mine) == null) {
                    primaryWorker = mine
                    // Unique per worker: a cancelled background warm can still
                    // be unwinding (its cleanup deletes its OWN part), so the
                    // two must never share a path.
                    cachePart = File(cacheFile.parentFile, "${cacheFile.name}.${System.nanoTime()}.part")
                    cacheWriter = runCatching {
                        cacheFile.parentFile?.mkdirs()
                        cachePart!!.outputStream().buffered()
                    }.getOrNull()
                }
            }
            // True only when the upstream feed ran to a clean EOF (not a
            // refusal, not an abort): the file is complete and cacheable.
            // Written by the pump coroutine, read after pump.join().
            val upstreamDone = java.util.concurrent.atomic.AtomicBoolean(false)
            var process: Process? = null
            try {
                process = ProcessBuilder(
                    ffmpegBinary, "-hide_banner", "-loglevel", "error",
                    "-i", "pipe:0",
                    "-vn", "-c:a", "aac", "-b:a", "128k", "-f", "adts", "pipe:1"
                ).start()
                val active = process
                val stdin: OutputStream = active.outputStream
                val stdout: InputStream = active.inputStream

                val status = if (startByte > 0) {
                    HttpStatusCode.PartialContent
                } else {
                    HttpStatusCode.OK
                }
                if (startByte > 0) {
                    // KNOWN DEBT, deliberate: RFC 7233 has no legal encoding
                    // for "content begins at byte N, total unknown", and the
                    // transcoded AAC size cannot be known until ffmpeg winds
                    // down. We answer 206 with `bytes N-*/*` (strictly, the
                    // "unsatisfied-range" form may only be `bytes *` with a
                    // real total) rather than downgrade to 200 — a 200 here
                    // tells the client the body starts at byte 0, which
                    // corrupts byte accounting WORSE than a header the client
                    // ignores. ExoPlayer treats the 206 as "range honored
                    // from N" and reads the body accordingly; revisit if a
                    // client appears that rejects it.
                    call.response.header(HttpHeaders.ContentRange, "bytes $startByte-*/*")
                }
                call.response.header(HttpHeaders.AcceptRanges, "bytes")

                call.respondBytesWriter(
                    contentType = ContentType.parse("audio/aac"),
                    status = status
                ) {
                    abortOnFailure {
                        coroutineScope {
                            // Drain ffmpeg's stderr to nowhere on its own thread.
                            // A full OS pipe buffer would otherwise wedge ffmpeg
                            // forever while it holds a global transcode permit.
                            // (Never redirectErrorStream into stdout — that pipe
                            // carries the AAC bytes.)
                            val stderrDrain = launch(Dispatchers.IO) {
                                runCatching {
                                    active.errorStream.copyTo(OutputStream.nullOutputStream())
                                }
                            }
    
                            // Pump CDN bytes into ffmpeg's stdin in closed-range
                            // chunks (open upstream ranges 403 — see RangedUpstream).
                            // Bounded at the probed total: a pre-EOF connection
                            // death can then never masquerade as a clean feed end.
                            val pump = launch(Dispatchers.IO) {
                                try {
                                    val outcome: ChunkedUpstream = client.fetchClosedChunks(
                                        sourceUrl, 0, (probeTotal ?: 0L) - 1,
                                        refreshUrl = refreshUrl,
                                        maxRefreshes = 8,
                                        urlAllowed = urlAllowed,
                                    ) { buf: ByteArray, n: Int ->
                                        stdin.write(buf, 0, n)
                                    }
                                    when (outcome) {
                                        is ChunkedUpstream.Done -> upstreamDone.set(true)
                                        is ChunkedUpstream.Refused -> Unit
                                    }
                                } catch (e: Exception) {
                                    if (e is CancellationException) throw e
                                    // Upstream died; ffmpeg sees EOF and flushes what it has.
                                } finally {
                                    runCatching { stdin.close() }
                                }
                            }
    
                            // Read ffmpeg stdout, discard `startByte` bytes, stream the rest.
                            val buf = ByteArray(64 * 1024)

                            // Writes to the watch carry an idle watchdog (see
                            // WRITE_IDLE_TIMEOUT_MS): a client that stops
                            // reading must not hold the global transcode slot
                            // forever. On expiry the writer throws, the
                            // connection tears down, and the slot + ffmpeg
                            // process are released.
                            var flushedFirstWrite = false
                            suspend fun writeBounded(data: ByteArray, off: Int = 0, len: Int = data.size) {
                                // Run the write in its own job: while a healthy
                                // client drains a 64 KiB chunk in milliseconds the
                                // global slot stays held; a slow/stalled client
                                // releases the slot after a short grace so two
                                // stalled watches cannot freeze every transcode
                                // for the whole 60s idle window.
                                val writeJob = async {
                                    writeFully(data, off, off + len)
                                    // First frame out immediately (same rule
                                    // as the passthrough paths): ffmpeg's
                                    // first AAC frame must not sit in Ktor's
                                    // buffer while the pump keeps filling.
                                    if (!flushedFirstWrite) {
                                        flushedFirstWrite = true
                                        flush()
                                    }
                                }
                                val quick = withTimeoutOrNull(SLOT_HOLD_GRACE_MS) {
                                    writeJob.await()
                                    true
                                } ?: false
                                if (!quick) {
                                    // Slow or stalled client: hand the slot to
                                    // other transcode requests while we wait.
                                    releaseSlot()
                                    val done = withTimeoutOrNull(WRITE_IDLE_TIMEOUT_MS - SLOT_HOLD_GRACE_MS) {
                                        writeJob.await()
                                        true
                                    } ?: false
                                    if (!done) {
                                        writeJob.cancel()
                                        throw java.io.IOException("Client stalled while receiving transcoded audio")
                                    }
                                    acquireSlot()
                                }
                            }

                            fun writeCache(n: Int) {
                                val writer = cacheWriter ?: return
                                if (cacheWriteFailed) return
                                try {
                                    writer.write(buf, 0, n)
                                } catch (e: Exception) {
                                    cacheWriteFailed = true
                                    logger.warn("Transcode cache write failed: {}", e.message)
                                }
                            }

                            var skipped = 0L
                            while (skipped < startByte) {
                                val n = withContext(Dispatchers.IO) { stdout.read(buf) }
                                if (n < 0) break
                                writeCache(n)
                                skipped += n
                                if (skipped > startByte) {
                                    // Chunk straddles the offset: keep the tail.
                                    val tail = buf.copyOfRange(
                                        (n - (skipped - startByte)).toInt(),
                                        n
                                    )
                                    writeBounded(tail)
                                }
                            }
                            while (true) {
                                val n = withContext(Dispatchers.IO) { stdout.read(buf) }
                                if (n < 0) break
                                writeCache(n)
                                writeBounded(buf, 0, n)
                            }
                            pump.join()
                            stderrDrain.join()
                            // IMPORTANT: served songs must ALWAYS be whole or dead.
                            // An upstream feed that died mid-song (refusal/drop)
                            // leaves ffmpeg's flushed prefix as a shorter-than-song
                            // output; ending the response cleanly would make the
                            // watch believe the song ENDED here (the reported
                            // "stalls halfway, silently"). Abort the connection
                            // instead: OkHttp sees unexpected EOF, ExoPlayer
                            // retries the remaining range with a fresh request.
                            if (!upstreamDone.get()) throw UpstreamTruncatedException(startByte)
                        }
                    }
                }
            } catch (e: Exception) {
                // Client disconnected/skipped, or ffmpeg failed — routine on
                // skips. Cancellation is not a failure: rethrow it so the
                // caller's coroutine actually ends cancelled.
                if (e is CancellationException) throw e
                logger.info("Transcode proxy ended early: {}", e.message)
                aborted = true
            } finally {
                // destroy() alone can leave a wedged ffmpeg as a zombie:
                // escalate and reap so permits/threads never leak.
                runCatching { process?.destroy() }
                try {
                    if (process != null && process!!.isAlive) {
                        process!!.destroyForcibly()
                        process!!.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                } catch (_: Exception) {
                }
                // Publish the cache file ONLY on a provably complete run:
                // clean upstream EOF + no abort + no upstream failure.
                // Anything else leaves a partial file that must never pass
                // as a full song.
                val cacheCloseOk = runCatching { cacheWriter?.close() }.isSuccess
                if (cacheWriter == null) cacheWriteFailed = true
                if (primaryWorker != null && cacheFile != null && cachePart != null) {
                    var ok = false
                    try {
                        if (!aborted && upstreamFailure == null && upstreamDone.get() &&
                            !cacheWriteFailed && cacheCloseOk &&
                            cachePart.isFile && cachePart.length() > 0
                        ) {
                            Files.move(
                                cachePart.toPath(), cacheFile.toPath(),
                                StandardCopyOption.REPLACE_EXISTING
                            )
                            evictCache()
                            ok = true
                        } else {
                            runCatching { cachePart.delete() }
                        }
                    } catch (_: Exception) {
                        runCatching { cachePart.delete() }
                    }
                    primaryWorker.done.complete(ok)
                    ongoingTranscodes.remove(cacheKey, primaryWorker)
                }
            }
        } finally {
            releaseSlot()
        }

        return when {
            upstreamFailure != null -> TranscodeResult.UpstreamError(upstreamFailure!!)
            aborted -> TranscodeResult.Aborted
            else -> TranscodeResult.Streamed
        }
    }

        /** Parses "bytes=N-..." → N (0 when absent/malformed). Suffix ranges
         *  like "bytes=-500" are treated as 0 (serve from the start) — for a
         *  live transcode the total is unknowable, so the suffix window can
         *  never be resolved; serving the whole song is the least-wrong
         *  answer and keeps the response byte-consistent. */
    private fun parseRangeStart(rangeHeader: String?): Long {
        if (rangeHeader.isNullOrBlank()) return 0L
        val m = RANGE_START_RE.find(rangeHeader) ?: return 0L
        return m.groupValues[1].toLongOrNull() ?: 0L
    }
}
/**
 * User+system CPU of a live process from /proc/<pid>/stat (clock ticks →
 * milliseconds). -1 when unavailable. Used only by tracing.
 */
private fun readProcessCpuMs(process: Process): Long = try {
    val fields = File("/proc/${process.pid()}/stat").readText().substringAfterLast(')').split(' ')
    // After the comm field: state is index 0, utime 11, stime 12.
    val ticks = fields[11].toLong() + fields[12].toLong()
    ticks * 1000L / 100L // USER_HZ is 100 on Linux
} catch (_: Throwable) {
    -1L
}
