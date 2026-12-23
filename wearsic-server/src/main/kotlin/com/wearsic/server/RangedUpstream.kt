package com.wearsic.server

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Closed-range chunk size for upstream CDN fetches.
 *
 * WHY THIS EXISTS: YouTube's CDN answers open-ended ranges (`bytes=N-`,
 * no end byte) with 403 from throttled networks while closed ranges
 * (`bytes=N-M`) return 206 — verified live: `bytes=0-`/`100-`/giant-end
 * all 403, `bytes=0-100000`/`100-100000` all 206. So every upstream fetch
 * is a bounded chunk; callers stitch chunks into one continuous stream.
 * 1 MB keeps per-chunk overhead to one RTT while staying far under any
 * CDN response-size tripwire.
 */
internal const val UPSTREAM_CHUNK_BYTES: Long = 1024L * 1024L

/**
 * Throttle visibility: every upstream range refusal (throttle 403s, dead
 * 404/410s) increments [rangeRefusals]. Surfaced in /health so `doctor`
 * can tell "YouTube is throttling this network" apart from "engine broken"
 * — the remedies differ (cookie/wait vs update).
 */
internal object UpstreamStats {
    val rangeRefusals = java.util.concurrent.atomic.AtomicInteger()

    /** Open-ended (`bytes=N-`) refusals — see [OpenRangeCapability]. */
    val openRangeRefusals = java.util.concurrent.atomic.AtomicInteger()
}

/**
 * Learns, per CDN host, that OPEN-ENDED ranges (`bytes=N-`) are refused.
 *
 * On a throttled network googlevideo answers `bytes=N-` with 403 while
 * `bytes=N-M` returns 206. The proxy prefers the open form (one request for the
 * whole remainder is the cheapest possible stream) and falls back to stitched
 * closed chunks — but "prefers" meant EVERY stream and EVERY seek paid a
 * doomed round trip first: a full RTT of first-byte latency, on the exact path
 * the listener is waiting on. This remembers the refusal per host, so only the
 * first stream from that host pays it and the rest go straight to chunks.
 */
internal object OpenRangeCapability {
    private const val TTL_MILLIS = 30L * 60 * 1000
    private const val MAX_HOSTS = 64

    private val refusedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    internal fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host?.lowercase() ?: url }.getOrDefault(url)

    fun isRefused(url: String): Boolean {
        val host = hostOf(url)
        val until = refusedUntil[host] ?: return false
        if (until <= System.currentTimeMillis()) {
            refusedUntil.remove(host)
            return false
        }
        return true
    }

    fun markRefused(url: String) {
        if (refusedUntil.size >= MAX_HOSTS) refusedUntil.clear()
        refusedUntil[hostOf(url)] = System.currentTimeMillis() + TTL_MILLIS
        UpstreamStats.openRangeRefusals.incrementAndGet()
    }

    /** Test seam. */
    fun clear() = refusedUntil.clear()
}

private val chunkLogger = org.slf4j.LoggerFactory.getLogger("RangedUpstream")

/**
 * STREAMING CLIENT TIMEOUTS (audio bodies):
 * Ktor's per-request `timeout { }` requires the HttpTimeout plugin to be
 * installed on the client, so instead the streaming client carries them as
 * CLIENT-level config (see Application.streamClient):
 *   requestTimeout = INFINITE — a song streamed through one open-ended
 *     request routinely runs 30s+; the old 20s limit killed the upstream
 *     mid-song, the watch's buffer drained, and playback stopped exactly
 *     at "halfway". Streaming is governed by the INACTIVITY watchdog
 *     (socketTimeout) instead: bytes may trickle for minutes, a dead
 *     connection is noticed within 60s.
 *   connectTimeout 10s / socketTimeout 60s.
 */

internal sealed interface ChunkedUpstream {
    data object Done : ChunkedUpstream

    /** Upstream refused the FIRST chunk — caller maps to self-heal/error. */
    data class Refused(val status: Int) : ChunkedUpstream
}

/**
 * Mid-stream upstream death that a resume/fresh-URL could not recover
 * within the retry budget. Thrown (not returned) precisely so the proxy's
 * already-committed response is ABORTED instead of being closed as a clean
 * end-of-body: OkHttp/data-source layers treat abrupt connection death as
 * an error and ExoPlayer retries the remaining range with a fresh request,
 * whereas a clean EOF reads as "song finished" at byte N — the exact
 * "stalls halfway, silently" bug.
 */
internal class UpstreamTruncatedException(
    val atByte: Long,
    cause: Throwable? = null,
) : java.io.IOException("upstream truncated un-recoverably at byte $atByte", cause)
private val RANGE_HEADER_RE = Regex("bytes=(\\d+)-(\\d*)")
private val SUFFIX_RANGE_RE = Regex("bytes=-(\\d+)")
private val CONTENT_RANGE_TOTAL_RE = Regex("/(\\d+)\\s*$")

internal fun parseRangeHeader(header: String?, availableTotal: Long? = null): Pair<Long, Long?> {
    if (header.isNullOrBlank()) return 0L to null
    val trimmed = header.trim()
    val m = RANGE_HEADER_RE.find(trimmed)
    if (m == null) {
        // RFC 7233 suffix form: "bytes=-N" = the LAST N bytes. Resolvable
        // only with a known total; callers without one keep the historical
        // (0, null) whole-file behavior until they re-parse with a total
        // (AudioProxy does exactly that after the length probe).
        SUFFIX_RANGE_RE.find(trimmed)?.let { suffix ->
            val n = suffix.groupValues[1].toLongOrNull() ?: return 0L to null
            val total = availableTotal
            if (total == null || total <= 0L || n <= 0L) return 0L to null
            val start = (total - n).coerceIn(0L, total - 1L)
            return start to (total - 1L).coerceAtLeast(start)
        }
        return 0L to null
    }
    val start = m.groupValues[1].toLongOrNull() ?: 0L
    val end = m.groupValues[2].takeIf { it.isNotEmpty() }?.toLongOrNull()
    return start to end
}

/**
 * Runs a response-body producer so that ANY failure TEARS THE CONNECTION
 * DOWN instead of abandoning the body.
 *
 * Why: a producer exception inside `respondBytesWriter` propagates to the
 * caller, but the writer channel itself is left open — the socket then
 * stays up with no further bytes and no end-of-body, so the watch waits out
 * its own read timeout (~30-60s) before retrying, and the UI reads that as
 * exactly the "stalls mid-song" bug. Cancelling the channel WITH the cause
 * makes the engine drop the connection immediately: the data source errors
 * at once and ExoPlayer retries the remaining range with a fresh request.
 * A clean close is NOT an option either — that reads as "song finished".
 */
internal suspend fun ByteWriteChannel.abortOnFailure(block: suspend ByteWriteChannel.() -> Unit) {
    try {
        block()
    } catch (t: Throwable) {
        runCatching { cancel(t) }
        throw t
    }
}

/** `"bytes 0-0/3449447"` → 3449447. Null when absent/unparseable. */
internal fun parseContentRangeTotal(contentRange: String?): Long? {
    if (contentRange.isNullOrBlank()) return null
    return CONTENT_RANGE_TOTAL_RE.find(contentRange)?.groupValues?.get(1)?.toLongOrNull()
}

/**
 * 1-byte closed probe: validates a CDN URL and learns its total length
 * without committing to a full fetch. Returns (status, total?) — total is
 * non-null only on 206 with a parseable Content-Range.
 */
internal suspend fun HttpClient.probeUpstreamLength(url: String, atByte: Long): Pair<Int, Long?> {
    var status = 0
    var total: Long? = null
    try {
        prepareGet(url) {
            header(HttpHeaders.Range, "bytes=$atByte-$atByte")
        }.execute { resp ->
            status = resp.status.value
            if (resp.status == HttpStatusCode.PartialContent) {
                total = parseContentRangeTotal(resp.headers[HttpHeaders.ContentRange])
            }
        }
    } catch (_: Exception) {
        // Best-effort probe: a dying upstream can make closing the response
        // throw (even a cancellation that is not the caller's), and the
        // caller has its own failure path. Never let that escape here.
    }
    return status to total
}

/**
 * Pipelined wrapper around [fetchClosedChunksSequential].
 *
 * WHY: chunks are 1 MB and each one is a separate request, so between "chunk N
 * ends" and "chunk N+1's first byte arrives" the emitter produces NOTHING for
 * one full round trip (50-150ms over a relayed funnel). If the watch's buffer
 * is anywhere near empty at that moment — routine mid-song on a throttled
 * network — the listener hears a stutter at every seam. Reading the CDN AHEAD
 * of the client by up to one chunk removes the gap: while chunk N is being
 * written to the watch, chunk N+1 is already in flight.
 *
 * The retry/rotation semantics are untouched — this only decouples fetching
 * from emitting, so the carefully-tested resume-at-the-exact-byte behaviour of
 * [fetchClosedChunksSequential] still governs.
 */
internal suspend fun HttpClient.fetchClosedChunks(
    url: String,
    startByte: Long,
    endByteInclusive: Long?,
    blockBytes: Int = 64 * 1024,
    refreshUrl: (suspend () -> String?)? = null,
    maxRefreshes: Int = 2,
    /**
     * Guard re-applied to every REFRESHED url (SSRF policy must not be
     * bypassable by rotation). Default allows all for test/local callers;
     * production streaming passes UpstreamUrlGuard.
     */
    urlAllowed: (String) -> Boolean = { true },
    emit: suspend (ByteArray, Int) -> Unit,
): ChunkedUpstream {
    require(blockBytes > 0) { "blockBytes must be positive" }
    // Depth of ONE upstream chunk: enough to hide the seam, bounded so a
    // phone's heap never holds more than ~1 MB of audio here.
    val queueCapacity = (UPSTREAM_CHUNK_BYTES / blockBytes).toInt().coerceIn(2, 32)
    val queue = Channel<Pair<ByteArray, Int>>(capacity = queueCapacity)
    // Reusable slice buffers between producer and consumer. The producer
    // used to allocate a fresh 64 KiB array per read (~50-90 garbage
    // arrays per song); the math copy is unavoidable (the sequential
    // layer reuses its read buffer), but pooling removes the allocation
    // churn and its G1GC pressure on the phone's heap. The pool is
    // bounded by the queue depth, so total held audio stays ~1 chunk.
    val pool = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
    var outcome: ChunkedUpstream = ChunkedUpstream.Done
    coroutineScope {
        val producer = launch(Dispatchers.IO) {
            try {
                outcome = fetchClosedChunksSequential(
                    url, startByte, endByteInclusive, blockBytes, refreshUrl, maxRefreshes, urlAllowed,
                ) { buf, n ->
                    val pooled = pool.poll() ?: ByteArray(blockBytes)
                    buf.copyInto(pooled, 0, 0, n)
                    queue.send(pooled to n)
                }
                queue.close()
            } catch (t: Throwable) {
                // Propagates Refused (nothing was emitted: it is a FIRST-chunk
                // refusal by definition) and truncation alike.
                queue.close(t)
            }
        }
        try {
            for ((bytes, n) in queue) {
                try {
                    emit(bytes, n)
                } finally {
                    if (pool.size < queueCapacity) pool.offer(bytes)
                }
            }
        } catch (t: Throwable) {
            producer.cancel()
            throw t
        }
        producer.join()
    }
    return outcome
}

/**
 * Streams [startByte]..[endByteInclusive] (null = to EOF) through [emit]
 * using only CLOSED upstream ranges. Returns [ChunkedUpstream.Done] after
 * a clean EOF, [ChunkedUpstream.Refused] when the FIRST chunk is refused.
 * A mid-stream refusal re-resolves via [refreshUrl] and RESUMES at the same
 * byte (at most [maxRefreshes] times) instead of truncating the song.
 * Throws when [emit] throws (caller gone) so callers map it to aborted.
 */
private suspend fun HttpClient.fetchClosedChunksSequential(
    url: String,
    startByte: Long,
    endByteInclusive: Long?,
    blockBytes: Int = 64 * 1024,
    refreshUrl: (suspend () -> String?)? = null,
    maxRefreshes: Int = 2,
    /**
     * Guard re-applied to every REFRESHED url (SSRF policy must not be
     * bypassable by rotation). Default allows all for test/local callers;
     * production streaming passes UpstreamUrlGuard.
     */
    urlAllowed: (String) -> Boolean = { true },
    emit: suspend (ByteArray, Int) -> Unit,
): ChunkedUpstream {
    require(blockBytes > 0) { "blockBytes must be positive" }
    var currentUrl = url
    var pos = startByte.coerceAtLeast(0L)
    var refreshes = 0
    var zeroStreak = 0
    var socketRetries = 2
    // One read buffer for the whole transfer: `emit` consumes it
    // synchronously (the pipelined caller copies into its queue pool before
    // suspending), so a per-chunk 64 KiB allocation would only add GC churn.
    val readBuffer = ByteArray(blockBytes)
    // One guarded refresh path for every rotation site below: a refreshed
    // URL is new input to this loop and re-passes the caller's SSRF guard
    // instead of bypassing the check the initial URL went through.
    suspend fun freshUrl(): String? {
        if (refreshUrl == null || refreshes >= maxRefreshes) return null
        refreshes++
        return runCatching { refreshUrl() }.getOrNull()
            ?.takeIf { it.isNotBlank() && urlAllowed(it) }
    }
    while (endByteInclusive == null || pos <= endByteInclusive) {
        val chunkEnd = minOf(pos + UPSTREAM_CHUNK_BYTES - 1, endByteInclusive ?: Long.MAX_VALUE)
        var status = 0
        var got = 0L
        try {
            prepareGet(currentUrl) {
                header(HttpHeaders.Range, "bytes=$pos-$chunkEnd")
            }.execute { resp ->                status = resp.status.value
                if (resp.status != HttpStatusCode.PartialContent) return@execute
                val channel = resp.bodyAsChannel()
                while (true) {
                    val n = channel.readAvailable(readBuffer)
                    if (n < 0) break
                    if (n == 0) {
                        channel.awaitContent()
                        continue
                    }
                    emit(readBuffer, n)
                    got += n
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // Mid-chunk network death (socket timeout / reset). Bytes up to
            // (pos + got) are already with the caller. Reconnect at that
            // exact byte before declaring the stream truncated — a CDN
            // throttle usually resolves on reconnect or a fresh URL.
            if (socketRetries > 0) {
                socketRetries--
                val fresh = freshUrl() ?: currentUrl
                if (fresh != null && fresh != currentUrl) currentUrl = fresh
                pos += got
                chunkLogger.info("Upstream connection died mid-chunk at byte {}, reconnecting ({} retries left)", pos, socketRetries)
                kotlinx.coroutines.delay(200)
                continue
            }
            throw UpstreamTruncatedException(pos + got, e)
        }
        if (status == HttpStatusCode.RequestedRangeNotSatisfiable.value) {
            // 416 usually means past-EOF (clean end) — but a RESUMED range
            // (pos <= known end) answered 416 means the CDN lost the body
            // or is lying about state; treating it as EOF would declare the
            // song complete at the cutoff. Re-resolve + retry, then treat
            // like a mid-stream refusal (aborted connection, never a fake
            // clean end).
            val suspicious416 = endByteInclusive != null && pos <= endByteInclusive
            if (suspicious416) {
                val fresh = freshUrl()
                if (fresh != null && fresh != currentUrl) {
                    chunkLogger.info("416 on live range at byte {} — resuming with a fresh URL", pos)
                    currentUrl = fresh
                    continue
                }
                if (socketRetries > 0) {
                    socketRetries--
                    chunkLogger.info("416 on live range at byte {} — retrying same range", pos)
                    kotlinx.coroutines.delay(200)
                    continue
                }
                throw UpstreamTruncatedException(pos + got)
            }
            break // genuinely past EOF: clean end
        }
        if (status != HttpStatusCode.PartialContent.value) {
            UpstreamStats.rangeRefusals.incrementAndGet()
            // First chunk refused. A refresh may STILL rescue a mid-response
            // fallback — the caller's self-heal only applies pre-commit —
            // so rotate once here before surfacing Refused.
            if (pos == startByte.coerceAtLeast(0L) && got == 0L) {
                val fresh = freshUrl()
                if (fresh != null && fresh != currentUrl) {
                    chunkLogger.info("Upstream refused first chunk ({}), retrying with a rotated URL", status)
                    currentUrl = fresh
                    continue
                }
                return ChunkedUpstream.Refused(status)
            }
            // Mid-stream refusal (throttle 403): refresh the URL and RESUME
            // at the same byte — the client's song continues instead of
            // dying halfway. Bounded: beyond the budget the stream becomes
            // an ABORTED connection, never a fake clean EOF.
            val fresh = freshUrl()
            if (fresh != null && fresh != currentUrl) {
                chunkLogger.info("Upstream refused mid-stream ({}), resuming at byte {} with a fresh URL", status, pos)
                currentUrl = fresh
                continue
            }
            chunkLogger.info("Upstream refused mid-stream ({}) at byte {}, out of resume budget", status, pos)
            throw UpstreamTruncatedException(pos + got)
        }
        pos += got
        // Zero-byte 206s in a row mean either the origin ran dry (streaming
        // to an unknown end) or a wedged connection (a concrete end is still
        // owed). Without this the loop re-requests the same range forever.
        if (got == 0L) {
            zeroStreak++
            if (zeroStreak >= 3) {
                if (endByteInclusive != null && pos <= endByteInclusive) {
                    // Bytes are still OWED: a lying/wedged origin, NOT EOF.
                    // Abort so the data source errors and retries instead of
                    // the song "finishing" at this byte.
                    throw UpstreamTruncatedException(pos)
                }
                break
            }
        } else {
            zeroStreak = 0
        }
    }
    return ChunkedUpstream.Done
}
