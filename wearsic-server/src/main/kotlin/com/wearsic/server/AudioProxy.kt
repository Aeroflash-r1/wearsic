package com.wearsic.server

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpResponseRedirectEvent
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory

/**
 * Wall-clock cap for one background CDN warm probe. A cold edge can take
 * seconds to answer; anything longer is left to the real stream's own
 * (client-level) timeouts.
 */
private const val WARM_UPSTREAM_TIMEOUT_MS: Long = 12_000L

/**
 * Upper bound on bytes a warm probe will read. A host honoring
 * `Range: bytes=0-0` answers one byte; a hop that ignores the range and
 * answers 200 must not push a whole song through a probe. 4 KiB is plenty
 * to pool the TLS connection and heat the edge (the first audio frame and
 * the TLS session are what the tap was waiting on, not bulk bytes).
 */
private const val WARM_UPSTREAM_DRAIN_CAP = 4 * 1024

/**
 * CDN statuses that mean "this RESOLVED url is dead" — the target was cached
 * but YouTube revoked/expired it before the TTL ran out. Trigger self-heal.
 */
private val DEAD_URL_STATUSES = setOf(403, 404, 410)

/**
 * Size of one upstream -> watch copy. Bigger than Ktor's 8KB default so a
 * phone-hosted proxy isn't dominated by per-chunk overhead; small enough to
 * stay cheap to allocate per request.
 *
 * Verified by AudioProxyThroughputTest, which streams a real body through the
 * real CIO stack at several chunk sizes.
 */
internal const val STREAM_CHUNK_BYTES = 64 * 1024

/**
 * SSRF guard for upstream CDN URLs.
 *
 * The audio proxy fetches whatever URL the extractor resolved, and follows
 * HTTP redirects. Without a check, a malicious/buggy extraction result (or a
 * redirect) could point the server at `http://127.0.0.1:8080/admin`, a
 * link-local metadata service or any RFC1918 host and proxy the bytes back
 * to the caller.
 *
 * Policy: https only, and every resolved address must be public. Loopback,
 * link-local (169.254/16, fe80::/10), RFC1918 and IPv6 ULA are refused.
 * Host decisions are cached briefly so a per-chunk range request does not
 * pay a DNS lookup each time.
 *
 * Residual risk (documented, not silently ignored): the Ktor CIO engine
 * exposes no DNS hook, so the client resolves the name again when it
 * connects; a hostile resolver could answer public for the check and
 * private for the fetch (DNS rebinding). Every redirect hop is re-checked
 * and all private ranges are denied, which bounds what a rebind could
 * reach to the host it already claimed to be.
 *
 * [allowPrivateForTests] exists solely for the loopback origins the proxy
 * tests stream from; production wiring always uses the default.
 */
class UpstreamUrlGuard internal constructor(
    private val allowPrivateForTests: Boolean = false,
    private val resolve: (String) -> Array<java.net.InetAddress> = {
        java.net.InetAddress.getAllByName(it)
    },
) {
    private data class Decision(val atMillis: Long, val allowed: Boolean)

    private val decisions = java.util.concurrent.ConcurrentHashMap<String, Decision>()

    fun isAllowed(url: String): Boolean {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        if (scheme != "https" && scheme != "http") return false
        if (allowPrivateForTests) return true
        // Plain http is never acceptable for a public CDN: the resolved URL
        // carries session-bound tokens and must not travel in the clear.
        if (scheme != "https") return false
        val now = System.currentTimeMillis()
        decisions[host]?.let { if (now - it.atMillis < DECISION_TTL_MS) return it.allowed }
        val allowed = try {
            resolve(host).all { isPublicAddress(it) }
        } catch (_: Exception) {
            false
        }
        storeDecision(host, Decision(now, allowed))
        return allowed
    }

    /**
     * Bounded insert: googlevideo hostnames rotate, so an unbounded map grows
     * forever on a long-lived Termux server. Expired entries are swept first;
     * a still-full map is cleared (decisions are a 60s optimisation, never
     * correctness state).
     */
    private fun storeDecision(host: String, decision: Decision) {
        if (decisions.size >= MAX_DECISIONS) {
            val cutoff = decision.atMillis - DECISION_TTL_MS
            for (key in decisions.keys) {
                val value = decisions[key] ?: continue
                if (value.atMillis < cutoff) decisions.remove(key, value)
            }
            if (decisions.size >= MAX_DECISIONS) decisions.clear()
        }
        decisions[host] = decision
    }

    /** Test/monitor hook: how many host decisions are currently cached. */
    internal fun cachedHostCount(): Int = decisions.size

    /** Throws when [url] is not a safe upstream target. */
    fun requireAllowed(url: String) {
        if (!isAllowed(url)) {
            throw java.io.IOException("Blocked unsafe upstream URL: ${safeForLog(url)}")
        }
    }

    private fun safeForLog(url: String): String =
        runCatching {
            val uri = java.net.URI(url)
            "${uri.scheme}://${uri.host}${uri.path?.take(80) ?: ""}"
        }.getOrDefault("<unparseable>")

    companion object {
        private const val DECISION_TTL_MS = 600_000L

        /** Hard cap on cached host decisions (see [storeDecision]). */
        internal const val MAX_DECISIONS = 256

        /** Public, routable address (not loopback/link-local/private/ULA). */
        fun isPublicAddress(address: java.net.InetAddress): Boolean {
            if (address.isAnyLocalAddress ||
                address.isLoopbackAddress ||
                address.isLinkLocalAddress ||
                address.isSiteLocalAddress ||
                address.isMulticastAddress
            ) {
                return false
            }
            val bytes = address.address
            // IPv6 unique-local fc00::/7 (isSiteLocalAddress only covers the
            // deprecated fec0::/10 range).
            if (bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc) return false
            // 100.64.0.0/10 shared address space (CGNAT, Tailscale). Not
            // internet-routable, but on a Tailscale-hosted server it reaches
            // other tailnet devices, so it must never be an SSRF target.
            if (bytes.size == 4) {
                val first = bytes[0].toInt() and 0xff
                val second = bytes[1].toInt() and 0xff
                if (first == 100 && second in 64..127) return false
            }
            // IPv4-mapped IPv6: classify the embedded v4 address too.
            if (bytes.size == 16 &&
                bytes.take(10).all { it == 0.toByte() } &&
                bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
            ) {
                return isPublicAddress(
                    java.net.InetAddress.getByAddress(bytes.copyOfRange(12, 16))
                )
            }
            return true
        }
    }
}

class AudioProxy(
    private val extractor: YoutubeMetadataClient,
    private val client: HttpClient,
    val transcoder: Transcoder = Transcoder(client),
    /**
     * Copy block size for every audio byte forwarded to the watch.
     * Injectable so the throughput test can measure the real difference
     * instead of the size being an unverified constant.
     */
    internal val chunkBytes: Int = STREAM_CHUNK_BYTES,
    /** SSRF guard for every upstream URL this proxy opens. */
    internal val upstreamGuard: UpstreamUrlGuard = UpstreamUrlGuard(),
) {

    private val logger = LoggerFactory.getLogger(AudioProxy::class.java)

    init {
        // Redirects are followed by Ktor's HttpRedirect plugin. Its event is
        // raised BEFORE the redirect is followed, so throwing here aborts the
        // hop: a CDN redirect can never silently re-target a private address
        // (the initial URL was already checked, but the Location was not).
        client.monitor.subscribe(HttpResponseRedirectEvent) { response ->
            val location = response.headers[HttpHeaders.Location] ?: return@subscribe
            val base = runCatching { java.net.URI(response.call.request.url.toString()) }.getOrNull()
                ?: return@subscribe
            val target = runCatching { base.resolve(location) }.getOrNull() ?: return@subscribe
            if (!upstreamGuard.isAllowed(target.toString())) {
                throw java.io.IOException("Blocked unsafe upstream redirect")
            }
        }
    }

    /** Hosts the fire-and-forget prefetch warm probes (never joined). */
    private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Cancels background warm probes (server shutdown / tests). */
    fun shutdown() {
        warmScope.cancel()
    }

    /**
     * Foreground playback demand supplier, wired in main from the search
     * orchestrator. Warm probes check it and yield immediately: on a
     * constrained home uplink a background warm draining INTO the same
     * second as the tap's own stream measurably collapses both (baseline:
     * concurrent transfers at 0.08 MB/s vs 0.30 MB/s sequential).
     */
    var foregroundDemand: () -> Int = { 0 }

    /**
     * Fire-and-forget CDN warm for a PREFETCHED target. The tap that follows
     * (usually seconds later) then finds the host's connection pooled and the
     * CDN edge path hot. Live-measured: a cold first byte cost 3.8s while the
     * very same URL answered in 157ms once warm — that gap is the "tap feels
     * slow" complaint. One ranged byte per probe; any failure is ignored (the
     * stream path has its own rotation/self-healing).
     */
    fun warmUpstream(videoId: String, url: String) {
        warmScope.launch {
            // Yield to a foreground tap in flight right now: this probe's
            // bytes compete with the stream the user is waiting on.
            if (foregroundDemand() > 0) return@launch
            // Resolve/validate off the caller's thread: DNS may block.
            // (Doubles as the upstream-guard pre-warm: the tap that follows
            // finds the SSRF decision cached instead of paying a cold DNS
            // resolution inline.)
            if (!upstreamGuard.isAllowed(url)) return@launch
            val startedAt = System.currentTimeMillis()
            val startedNs = System.nanoTime()
            try {
                withTimeoutOrNull(WARM_UPSTREAM_TIMEOUT_MS) {
                    client.prepareGet(url) {
                        header(HttpHeaders.Range, "bytes=0-0")
                    }.execute { response ->
                        if (response.status.value !in 200..299) return@execute
                        val channel = response.bodyAsChannel()
                        var drained = 0L
                        val buf = ByteArray(8 * 1024)
                        while (drained < WARM_UPSTREAM_DRAIN_CAP) {
                            // A tap landed mid-probe: stop warming, the
                            // pooled connection is already established.
                            if (foregroundDemand() > 0) return@execute
                            val n = channel.readAvailable(buf)
                            if (n < 0) break
                            if (n == 0) {
                                channel.awaitContent()
                                continue
                            }
                            drained += n
                        }
                    }
                }
                logger.info(
                    "Upstream warm {}: {}ms", videoId, System.currentTimeMillis() - startedAt,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort: a failed warm changes nothing.
            }
        }
    }

    suspend fun handle(call: ApplicationCall, videoId: String) {
        val resolveStartedAt = System.currentTimeMillis()
        // Explicit foreground intent: this is the ONLY caller allowed into the
        // slow extractor path (see YoutubeMetadataClient.streamTarget).
        val target = try {
            extractor.streamTarget(videoId, allowExtraction = true)
        } catch (e: Exception) {
            // A disconnected client is not an extraction failure: let the
            // cancellation unwind instead of answering a dead call with 503.
            if (e is CancellationException) throw e
            // Extraction blew up (most commonly YouTube's bot-wall LOGIN_REQUIRED
            // when no cookie is set). The v1 server answered 503 with an
            // actionable message here — match that contract instead of leaking
            // a 500 + stack trace to the watch.
            logger.warn("Audio extraction failed for {}: {}", videoId, e.message)
            // The old blanket text blamed authentication for EVERY extraction
            // failure. This call fails for many reasons — bot-wall without a
            // cookie, network outage, InnerTube change, a simply non-playable
            // video — and "add your cookie" advice only helps the first one.
            // Tell the truth; keep the cookie guidance for auth-shaped errors.
            val message = e.message.orEmpty()
            val maybeAuthSignal =
                listOf("login", "sign in", "auth", "bot", "age", "visitor", "consent")
                    .any { message.contains(it, ignoreCase = true) }
            call.respond(
                HttpStatusCode.ServiceUnavailable,
                ErrorResponse(
                    if (maybeAuthSignal) {
                        "YouTube requires authentication for audio extraction. " +
                            "Add your YouTube cookie in the app Settings."
                    } else {
                        "Audio extraction failed for this track. It may be unavailable " +
                            "or the server could not reach YouTube — check server logs " +
                            "and try again."
                    }
                )
            )
            return
        }
        val resolveMs = System.currentTimeMillis() - resolveStartedAt
        LatencyMetrics.record("resolve.total", resolveMs)
        if (target == null) {
            call.respond(HttpStatusCode.NotFound, ErrorResponse("No playable audio stream found for $videoId"))
            return
        }

        // SSRF boundary: the resolved CDN URL (and every redirect/refresh it
        // leads to) must point at a public https host. Loopback, link-local
        // and RFC1918/ULA targets are refused before any request is opened.
        if (!upstreamGuard.isAllowed(target.url)) {
            logger.warn("Blocked unsafe upstream URL for {}", videoId)
            call.respond(
                HttpStatusCode.BadGateway,
                ErrorResponse("Upstream audio URL is not allowed"),
            )
            return
        }

        // Extractor rotation tickets are warmed ONLY when the target's client
        // family is wall-prone (not VISIONOS — live-verified wall-free).
        // Warming on every play put a heavy NewPipe extraction right next to
        // the playback download on a phone, and the watcher's warm-up
        // requests (`Range: bytes=0-0`, fired per tap AND per upcoming track)
        // made sure it happened on every single tap — the "slow to start
        // playing" regression. Wall-prone targets still get their safety net
        // (deduped per video per 45 min, delayed a few seconds).
        if (target.needsExtractorWarm) {
            (extractor as? YoutubeGateway)?.warmExtractorTickets(videoId)
        }

        val rangeHeader = call.request.header(HttpHeaders.Range)

        // Songs without a native AAC stream (WebM/Opus or Vorbis) are converted
        // to AAC-LC on the server so the watch always gets hardware-decodable
        // audio. When YouTube already offers AAC (audio/mp4 — the common case),
        // pass it through untouched with zero CPU cost.
        if (transcoder.needsTranscode(target.mimeType)) {
            val refreshForTranscode: suspend () -> String? = {
                // Mid-pump rotation: same-encoding tickets only (byte offsets
                // encode a timeline). Incompatible → null → clean abort.
                (extractor as? YoutubeGateway)
                    ?.invalidateStreamTarget(videoId, target.itag, target.mimeType, requireCompatible = true)
                    ?.url
                    ?.takeIf { upstreamGuard.isAllowed(it) }
            }
            when (val result = transcoder.handle(call, target.url, rangeHeader, refreshForTranscode, videoId, target.contentLength, urlAllowed = { upstreamGuard.isAllowed(it) })) {
                is Transcoder.TranscodeResult.Streamed,
                is Transcoder.TranscodeResult.Unavailable,
                is Transcoder.TranscodeResult.Aborted,
                -> return // response already committed (audio, 503, or client gone)
                is Transcoder.TranscodeResult.UpstreamError -> {
                    if (result.status !in DEAD_URL_STATUSES) {
                        call.respond(
                            HttpStatusCode.BadGateway,
                            ErrorResponse(upstreamUnavailableText(result.status))
                        )
                        return
                    }
                    // Dead URL on the transcode path: same self-heal as the
                    // passthrough path — one fresh re-resolve, then stream it.
                    val fresh = (extractor as? YoutubeGateway)?.invalidateStreamTarget(videoId, target.itag, target.mimeType)
                        ?.takeIf { upstreamGuard.isAllowed(it.url) }
                    if (fresh != null) {
                        logger.info("Self-healed stale transcode URL for {}", videoId)
                        when (val retry = transcoder.handle(call, fresh.url, rangeHeader, refreshForTranscode, null, fresh.contentLength, urlAllowed = { upstreamGuard.isAllowed(it) })) {
                            is Transcoder.TranscodeResult.UpstreamError -> call.respond(
                                HttpStatusCode.BadGateway,
                                ErrorResponse(upstreamUnavailableText(retry.status))
                            )
                            else -> Unit // Streamed / Unavailable / Aborted already responded
                        }
                        return
                    }
                    // Re-resolve failed — surface the ORIGINAL upstream error,
                    // not a generic message, so logs stay actionable.
                    call.respond(
                        HttpStatusCode.BadGateway,
                        ErrorResponse(upstreamUnavailableText(result.status))
                    )
                    return
                }
            }
        }

        // Passthrough path. proxyTarget no longer commits error responses
        // itself: it returns the outcome so we can retry once on dead URLs
        // BEFORE anything is sent (double-respond would throw).
        when (val outcome = proxyTarget(call, target, rangeHeader, videoId, resolveMs)) {
            is ProxyOutcome.Streamed -> return
            is ProxyOutcome.Aborted -> return
            is ProxyOutcome.UpstreamError -> {
                logger.info("Upstream refused {} with HTTP {} (first attempt)", videoId, outcome.status)
                if (outcome.status !in DEAD_URL_STATUSES) {
                    call.respond(
                        HttpStatusCode.BadGateway,
                        ErrorResponse(upstreamUnavailableText(outcome.status))
                    )
                    return
                }
                // Dead-URL self-heal: 403/404/410 mean the cached CDN URL expired
                // or was revoked upstream (it can die well inside the 1h cache
                // TTL). Drop the stale entry, re-resolve once, and stream the
                // fresh URL — the watch gets audio instead of an error.
                val fresh = (extractor as? YoutubeGateway)?.invalidateStreamTarget(videoId, target.itag, target.mimeType)
                if (fresh != null) {
                    logger.info("Self-healed stale stream URL for {}", videoId)
                    when (val retry = streamFresh(call, fresh, rangeHeader, videoId)) {
                        is ProxyOutcome.UpstreamError -> call.respond(
                            HttpStatusCode.BadGateway,
                            ErrorResponse(upstreamUnavailableText(retry.status))
                        )
                        else -> Unit
                    }
                    return
                }
                logger.warn("Re-resolve after dead URL failed for {}", videoId)
                call.respond(
                    HttpStatusCode.BadGateway,
                    ErrorResponse(upstreamUnavailableText(outcome.status))
                )
            }
        }
    }

    private sealed interface ProxyOutcome {
        data object Streamed : ProxyOutcome
        data object Aborted : ProxyOutcome
        data class UpstreamError(val status: Int) : ProxyOutcome
    }

    /** Maps the probe layer's status-0 sentinel ("connect/IO failed before
     *  any HTTP status arrived") to honest client-facing text instead of the
     *  nonsensical "(HTTP 0)" the watch's error surface used to display. */
    private fun upstreamUnavailableText(status: Int): String =
        if (status == 0) "Upstream audio unavailable (connection failed)"
        else "Upstream audio unavailable (HTTP $status)"

    /** Streams one already-resolved [fresh] target (transcode-aware). */
    private suspend fun streamFresh(
        call: ApplicationCall,
        fresh: StreamTarget,
        rangeHeader: String?,
        videoId: String,
    ): ProxyOutcome {
        if (transcoder.needsTranscode(fresh.mimeType)) {
            val refreshForTranscode: suspend () -> String? = {
                (extractor as? YoutubeGateway)
                    ?.invalidateStreamTarget(videoId, fresh.itag, fresh.mimeType, requireCompatible = true)
                    ?.url
                    ?.takeIf { upstreamGuard.isAllowed(it) }
            }
            return when (val r = transcoder.handle(call, fresh.url, rangeHeader, refreshForTranscode, videoId, fresh.contentLength, urlAllowed = { upstreamGuard.isAllowed(it) })) {
                is Transcoder.TranscodeResult.Streamed -> ProxyOutcome.Streamed
                is Transcoder.TranscodeResult.Aborted -> ProxyOutcome.Aborted
                is Transcoder.TranscodeResult.Unavailable -> ProxyOutcome.Streamed // 503 already sent
                is Transcoder.TranscodeResult.UpstreamError -> ProxyOutcome.UpstreamError(r.status)
            }
        }
        return proxyTarget(call, fresh, rangeHeader, videoId)
    }

    /**
     * Streams one resolved [target] to the watch. Never commits an error
     * response itself — returns [ProxyOutcome.UpstreamError] so the caller
     * can self-heal first. Never throws for client aborts.
     *
     * Every response logs one compact timing line (resolve wait, upstream
     * open, first byte, bytes, total) — the "slow to play" hunt needed
     * exactly these numbers and guessing from request durations alone
     * proved wrong.
     */
    private suspend fun proxyTarget(
        call: ApplicationCall,
        target: StreamTarget,
        rangeHeader: String?,
        videoId: String,
        resolveMs: Long = 0L,
    ): ProxyOutcome {
        // Defensive re-check: every caller (including self-heal paths) must
        // pass the SSRF guard, not only the initial handle().
        if (!upstreamGuard.isAllowed(target.url)) return ProxyOutcome.UpstreamError(0)
        val startedAt = System.currentTimeMillis()
        var openMs = 0L
        var firstByteMs = -1L
        var written = 0L
        return try {
            val hasRangeHeader = !rangeHeader.isNullOrBlank()
            // First parse: `start` anchors the 1-byte length probe below.
            // Suffix ranges ("bytes=-N") probe byte 0 — their true window is
            // resolved in the second parse once the total is known.
            var (start, end) = parseRangeHeader(rangeHeader)
            // The upstream total. Lean targets carry it from the player
            // response (contentLength) — re-using it skips the old 1-byte
            // validating probe: a full CDN round trip before the first byte
            // of EVERY request, including the watch app's per-tap warm-up
            // requests. Unknown length (extractor targets) probes as before.
            // A dead URL is no longer caught by the probe for lean targets:
            // the open request surfaces the refusal and the chunked fallback
            // immediately self-heals through URL rotation.
            val (probeStatus, total) = if (target.contentLength > 0) {
                HttpStatusCode.PartialContent.value to target.contentLength
            } else {
                client.probeUpstreamLength(target.url, start)
            }
            if (probeStatus != HttpStatusCode.PartialContent.value || total == null) {
                return ProxyOutcome.UpstreamError(probeStatus)
            }
            // Second parse with the authoritative total: resolves RFC 7233
            // suffix ranges ("bytes=-N" = the LAST N bytes). Without a total,
            // a suffix request fell through as (0, null) and previously got
            // the WHOLE file from byte 0 wrongly presented as a 206.
            parseRangeHeader(rangeHeader, availableTotal = total).let { (s, e) ->
                start = s
                end = e
            }
            val lastByte = minOf(end ?: Long.MAX_VALUE, total - 1)
            if (start > lastByte) {
                call.respond(
                    HttpStatusCode.RequestedRangeNotSatisfiable,
                    ErrorResponse("Range start is beyond the content length")
                )
                return ProxyOutcome.Aborted // responded; nothing more to do
            }
            // The client's declared window. The open pump is clamped to it
            // (see pumpUpstream): a seek or probe range pulls exactly the
            // requested bytes instead of relaying the whole song, then the
            // response ends normally. The closed-range chunk fallback below
            // is inherently bounded by lastByte.
            val expectedRemaining = lastByte - start + 1
            val countWrite: (Int) -> Unit = { n ->
                written += n
                if (firstByteMs < 0) {
                    firstByteMs = System.currentTimeMillis() - startedAt
                    // The number that matches "how long until it starts
                    // playing" — resolve wait + upstream open + first byte.
                    LatencyMetrics.record("stream.firstByte", firstByteMs)
                }
            }

            // Nothing is sent to the watch until an upstream request has
            // proved the URL alive. The open-ended attempt runs first (one
            // request for the whole remainder); if the host refuses it, a
            // closed-range probe validates the URL BEFORE the response is
            // committed, so a dead lean-target URL still reaches handle()'s
            // self-heal retry instead of ending as an aborted response.
            var committed = false

            suspend fun commitAndStream(initialUpstream: HttpResponse?): ProxyOutcome {
                committed = true
                // RFC 7233: a plain GET (no Range header) must be answered 200
                // with the full representation; only a Range request earns a
                // 206 + Content-Range.
                if (hasRangeHeader) {
                    call.response.header(HttpHeaders.ContentRange, "bytes $start-$lastByte/$total")
                }
                call.response.header(HttpHeaders.AcceptRanges, "bytes")
                call.respondBytesWriter(
                    contentType = io.ktor.http.ContentType.parse(target.mimeType),
                    status = if (hasRangeHeader) HttpStatusCode.PartialContent else HttpStatusCode.OK,
                    // Content-Length is NOT optional here: without it Ktor falls
                    // back to chunked transfer, ExoPlayer sees an unknown-length
                    // progressive stream and marks it UNSEEKABLE — every seek
                    // (lyrics tap-to-seek, ring scrub, progress bar) silently
                    // no-ops on the watch. The window is known exactly.
                    contentLength = expectedRemaining,
                ) {
                    // Every failure in here tears the connection down (see
                    // [abortOnFailure]): an abandoned writer would leave the
                    // socket open and the watch would sit out its read timeout.
                    abortOnFailure {
                        var openWritten = 0L
                        var openDone = false
                        if (initialUpstream != null) {
                            val (done, w) = pumpUpstream(
                                initialUpstream.bodyAsChannel(),
                                budgetBytes = expectedRemaining,
                                onBytes = countWrite,
                            )
                            openDone = done
                            openWritten = w
                        }
                        // `openDone` alone is NOT enough: the CDN can END the open
                        // stream at its per-URL transfer budget (~1 MB, measured)
                        // with a graceful EOF — ending the response there would tell
                        // the watch the song finished at that byte (the reported
                        // "stalls at 1:04"). Anything short of the probed length
                        // continues through rotating closed-range chunks instead.
                        if (!openDone || openWritten < expectedRemaining) {
                            var flushedFirstChunk = false
                            val chunkOutcome = client.fetchClosedChunks(
                                target.url, start + openWritten, lastByte, blockBytes = chunkBytes,
                                maxRefreshes = 8,
                                // Rotation must not bypass the SSRF guard the
                                // initial target passed (defense in depth: the
                                // refresh lambda already filters, this re-checks
                                // inside the stream loop for every future caller).
                                urlAllowed = { upstreamGuard.isAllowed(it) },
                                emit = { buf, n ->
                                    writeFully(buf, 0, n)
                                    countWrite(n)
                                    // Push the first audio frame to the watch
                                    // immediately: without a flush Ktor CIO can
                                    // hold it in its buffer while the pump keeps
                                    // filling (baseline: first byte 491ms,
                                    // "flushed": false, 4088 bytes buffered).
                                    if (!flushedFirstChunk) {
                                        flushedFirstChunk = true
                                        flush()
                                    }
                                },
                                refreshUrl = {
                                    // Mid-stream rotation: same-encoding tickets only
                                    // (byte offsets encode a timeline). When the pool
                                    // is dry the video gets wall-marked and the next
                                    // request resolves via n-fixed extractor URLs.
                                    (extractor as? YoutubeGateway)
                                        ?.invalidateStreamTarget(videoId, target.itag, target.mimeType, requireCompatible = true)
                                        ?.url
                                        ?.takeIf { upstreamGuard.isAllowed(it) }
                                },
                            )
                            if (chunkOutcome is ChunkedUpstream.Refused) {
                                // No rotation left mid-stream: ABORT (never a clean
                                // end) so ExoPlayer retries the remaining range.
                                throw UpstreamTruncatedException(start + openWritten)
                            }
                        }
                    }
                }
                logger.info(
                    "Stream {} done: rng={} resolve={}ms upstream={}ms firstByte={}ms bytes={} total={}ms",
                    videoId, rangeHeader ?: "full", resolveMs, openMs, maxOf(firstByteMs, 0L),
                    written, System.currentTimeMillis() - startedAt,
                )
                return ProxyOutcome.Streamed
            }

            var outcome: ProxyOutcome? = null
            if (!OpenRangeCapability.isRefused(target.url)) {
                // Prefer ONE open-ended stream (the old behavior): a single
                // request means a single throttle decision and zero chunk
                // seams.
                val openStarted = System.currentTimeMillis()
                try {
                    client.prepareGet(target.url) {
                        header(HttpHeaders.Range, "bytes=$start-")
                        // Timeout policy is CLIENT-level on Application.streamClient
                        // (per-request `timeout {}` demands the plugin; test clients
                        // run bare). See AudioProxy doc header.
                    }.execute { upstream ->
                        openMs = System.currentTimeMillis() - openStarted
                        // `start > 0` bytes mean the response body MUST begin at
                        // that byte. A 200 answer starts at byte 0 (range ignored):
                        // accepting it here would inject the song's opening bytes
                        // into the declared window — byte corruption. Closed chunks
                        // (which re-send the exact range) are the safe fallback.
                        val accepted = upstream.status == HttpStatusCode.PartialContent ||
                            (start == 0L && upstream.status == HttpStatusCode.OK)
                        if (accepted) {
                            outcome = commitAndStream(upstream)
                        } else {
                            LatencyMetrics.record("stream.openRefused", openMs)
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    // A failure AFTER the response committed is a mid-stream
                    // abort, not an open refusal: let the outer handler map it.
                    if (committed) throw e
                    // Connect/IO failure before any response: let the
                    // closed-range probe below classify the URL instead of
                    // aborting an uncommitted call.
                    openMs = System.currentTimeMillis() - openStarted
                    logger.info("Upstream open failed for {}: {} (checking closed ranges)", videoId, e.message)
                }
                outcome?.let { return it }
            }

            // Open-ended streaming was refused (or learned refused earlier).
            // A 403 here is AMBIGUOUS: throttled networks answer open ranges
            // with 403 while closed ranges work, and a dead URL answers 403
            // too. Lean targets skipped the up-front probe, so validate with
            // a 1-byte CLOSED probe now — still before anything is committed.
            if (target.contentLength > 0L) {
                val (aliveStatus, _) = client.probeUpstreamLength(target.url, start)
                if (aliveStatus != HttpStatusCode.PartialContent.value) {
                    return ProxyOutcome.UpstreamError(aliveStatus)
                }
            }
            if (!OpenRangeCapability.isRefused(target.url)) {
                // Remember the refusal for this host: the NEXT request can
                // skip this doomed round trip entirely.
                OpenRangeCapability.markRefused(target.url)
            }
            outcome = commitAndStream(null)
            return outcome
        } catch (e: Exception) {
            // Client disconnected/skipped mid-stream, or upstream failed —
            // not worth a scary 500, this happens routinely on track skips.
            // Cancellation, however, must keep propagating: swallowing it
            // leaves the request coroutine looking successful after the
            // socket is gone.
            if (e is CancellationException) throw e
            logger.info(
                "Stream proxy ended early: {} (rng={} bytes={} after={}ms)",
                e.message, rangeHeader ?: "full", written, System.currentTimeMillis() - startedAt,
            )
            ProxyOutcome.Aborted
        }
    }

    /**
     * Pumps an already-open upstream body (`bytes=start-`, the pre-chunking
     * behavior) into the watch response. Returns (cleanEof, bytesWritten):
     *   cleanEof — true when the upstream body ended cleanly (EOF).
     *   bytesWritten — bytes actually flushed to the watch; an upstream
     *     connection can die mid-song, and the caller must resume the
     *     fallback at exactly that byte (a restart from `start` would
     *     replay already-delivered bytes and corrupt the response).
     * The upstream request carries streaming timeouts: an idle stall is
     * noticed in ≤12s, while a slow-but-alive stream is NEVER killed at an
     * arbitrary total elapsed time (that was the old fixed 20s cap).
     * Throws when the caller goes away (mapped to Aborted above).
     *
     * A bounded client window ([budgetBytes]) IS clamped: once the window is
     * satisfied the stream stops and the response ends normally — a seek or
     * probe range never relays the whole song. (An earlier experimental
     * write-clamp aborted mid-pump and left sockets hanging; ending cleanly
     * at the window boundary has no such issue.)
     */
    private suspend fun io.ktor.utils.io.ByteWriteChannel.pumpUpstream(
        channel: io.ktor.utils.io.ByteReadChannel,
        budgetBytes: Long? = null,
        onBytes: (Int) -> Unit = {},
    ): Pair<Boolean, Long> {
        var written = 0L
        val buf = ByteArray(chunkBytes)
        var flushedFirst = false
        try {
            while (true) {
                val n = channel.readAvailable(buf)
                if (n < 0) break
                if (n == 0) {
                    channel.awaitContent()
                    continue
                }
                val remaining = budgetBytes?.minus(written) ?: Long.MAX_VALUE
                if (remaining <= 0L) break
                val take = minOf(n.toLong(), remaining).toInt()
                writeFully(buf, 0, take)
                written += take
                onBytes(take)
                // First frame out NOW (see the chunked path): ExoPlayer
                // starts buffering/decoding while the rest streams.
                if (!flushedFirst) {
                    flushedFirst = true
                    flush()
                }
                if (take < n) break // window satisfied; drop the rest of this chunk
            }
            return true to written
        } catch (e: Exception) {
            // Caller gone (cancellation) must propagate as Aborted, not
            // silently fall back to chunks on a dead call.
            if (e is CancellationException) throw e
            return false to written
        }
    }
}
