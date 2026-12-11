package com.wearsic.server

import kotlinx.coroutines.runBlocking
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request as NPRequest
import org.schabi.newpipe.extractor.downloader.Response as NPResponse
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Process-wide cap on concurrent NewPipeExtractor HTTP calls, split by
 * priority. Every extractor path funnels through [NewPipeDownloader.execute]
 * — search, related, albums, playlist, the canary probe and stream
 * resolution. Only stream resolution was ever bounded (by its own slot
 * semaphore); the rest could run unbounded in parallel — and
 * /api/recommendations launches one `related()` per seed, up to six at
 * once. On a phone that means six simultaneous YouTube fetches and six
 * parked threads, which is also the fastest way to get the server IP
 * bot-walled.
 *
 * Two pools: metadata work (search/related/albums scrapes) gets 2 slots;
 * foreground playback extraction gets 2 reserved slots and may borrow a
 * metadata slot when its own are busy — but metadata can never take a
 * foreground slot, so a searching watch can no longer queue ahead of (or
 * crowd out) the tap that is waiting to play. Foreground-ness is marked
 * with [foregroundContext] by the extraction path, which runs its whole
 * fetchPage on one thread.
 */
internal object NewPipeConcurrency {
    internal const val MAX_CONCURRENT = 4
    internal const val FOREGROUND_SLOTS = 2

    /** Which pool an [acquire] drew from, for [release]. */
    enum class Slot { FOREGROUND, METADATA }

    // kotlinx semaphore is cancellation-aware: a timed-out/cancelled caller
    // stops waiting instead of parking a thread and then performing an HTTP
    // request nobody needs (which wasted upstream QPS and helped bot-walls).
    private val foregroundSlots = kotlinx.coroutines.sync.Semaphore(FOREGROUND_SLOTS)
    private val metadataSlots = kotlinx.coroutines.sync.Semaphore(MAX_CONCURRENT - FOREGROUND_SLOTS)

    /** Set by the foreground extraction path for the duration of its work. */
    val foregroundContext = ThreadLocal<Boolean>()

    suspend fun acquire(): Slot {
        if (foregroundContext.get() == true) {
            if (foregroundSlots.tryAcquire()) return Slot.FOREGROUND
            metadataSlots.acquire()
            return Slot.METADATA
        }
        metadataSlots.acquire()
        return Slot.METADATA
    }

    fun release(slot: Slot) {
        (if (slot == Slot.FOREGROUND) foregroundSlots else metadataSlots).release()
    }
}

/**
 * NewPipe downloader backed by ONE shared [HttpClient] on HTTP/2.
 *
 * The previous Ktor CIO client was HTTP/1.1-only: every request to
 * www.youtube.com paid its own connection (or queued behind the per-route
 * pool), and a single `fetchPage()` scrape makes many requests to the same
 * host. HTTP/2 multiplexes them over one TLS connection — no repeated
 * TCP+TLS handshakes inside one extraction, and slow individual requests
 * stop head-of-line blocking their siblings. Raw responses are returned
 * for every status (NewPipe decides what is fatal), exactly as before.
 */
class NewPipeDownloader(private val client: HttpClient) : Downloader() {

    private val logger = LoggerFactory.getLogger(NewPipeDownloader::class.java)

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        /** The one shared client: HTTP/2, pooled by the JDK itself. */
        fun buildClient(): HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(12))
            .version(HttpClient.Version.HTTP_2)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()

        private fun reasonPhrase(code: Int): String = when (code) {
            200 -> "OK"; 201 -> "Created"; 204 -> "No Content"
            301 -> "Moved Permanently"; 302 -> "Found"; 303 -> "See Other"
            307 -> "Temporary Redirect"; 308 -> "Permanent Redirect"
            400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
            404 -> "Not Found"; 429 -> "Too Many Requests"
            500 -> "Internal Server Error"; 502 -> "Bad Gateway"; 503 -> "Service Unavailable"
            else -> code.toString()
        }
    }

    override fun execute(request: NPRequest): NPResponse {
        // Bounded here, at the single choke point every extraction goes
        // through, rather than in each caller (see NewPipeConcurrency).
        // Foreground extractions draw from the reserved pool first.
        val slot = runBlocking { NewPipeConcurrency.acquire() }
        try {
            val builder = HttpRequest.newBuilder(URI.create(request.url()))
                .timeout(Duration.ofSeconds(20))
            val data = request.dataToSend()
            if (data != null) {
                builder.method(request.httpMethod(), HttpRequest.BodyPublishers.ofByteArray(data))
            } else {
                builder.method(request.httpMethod(), HttpRequest.BodyPublishers.noBody())
            }
            var hasCookie = false
            var hasUserAgent = false
            request.headers().forEach { (name, values) ->
                if (name.equals("Cookie", ignoreCase = true)) hasCookie = true
                if (name.equals("User-Agent", ignoreCase = true)) hasUserAgent = true
                values.forEach { value -> builder.header(name, value) }
            }
            // Bot-challenge workaround: attach the authenticated session
            // cookie if one is set (WEARSIC_YOUTUBE_COOKIE or runtime-set
            // via API), unless the caller already supplied their own Cookie.
            if (!hasCookie) {
                YoutubeSession.cookie?.let { builder.header("Cookie", it) }
            }
            if (!hasUserAgent) {
                builder.header("User-Agent", USER_AGENT)
            }
            val resp = try {
                client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            }
            return NPResponse(
                resp.statusCode(),
                reasonPhrase(resp.statusCode()),
                resp.headers().map(),
                resp.body() ?: "",
                resp.uri().toString(),
            )
        } finally {
            NewPipeConcurrency.release(slot)
        }
    }
}
