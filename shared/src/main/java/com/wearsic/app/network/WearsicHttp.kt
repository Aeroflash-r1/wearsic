package com.wearsic.app.network

import android.content.Context
import com.wearsic.app.util.ServerUrlPolicy
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.util.concurrent.TimeUnit
import okhttp3.Cache
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Process-wide shared OkHttpClient. Every consumer derives from this base via
 * [OkHttpClient.newBuilder], so connection pools, dispatchers, sockets — and,
 * since 1.0.0, the response disk cache — are reused across the API client,
 * downloader, media-stream playback and warm-up requests instead of each
 * holding a private pool (wasteful on a watch).
 *
 * The optional [apiKey] is injected here — centrally — so EVERY request that
 * leaves the app carries `X-Wearsic-Key` when one is configured. This must
 * include ExoPlayer's media-stream requests and background downloads: servers
 * with WEARSIC_API_KEY set reject unauthenticated /api/stream calls with 401,
 * which previously killed playback while search still worked.
 *
 * ## Response cache (remote-link speed)
 * Over Tailscale Funnel every request pays a relayed round trip (~50-150 ms)
 * that LAN use never sees. The server marks read endpoints with a short
 * `Cache-Control` max-age; the disk cache installed below lets repeated
 * screens (search → album → back → search) paint without any network call.
 * [noteMutation] closes the one correctness gap: after the app changes
 * server state (favorites/playlists), reads must not re-serve the
 * pre-mutation list.
 */
object WearsicHttp {

    @Volatile
    var apiKey: String = ""
        private set

    /**
     * Applies a new API key process-wide. Changing the key invalidates the
     * response disk cache: OkHttp keys cached responses by URL only (the key
     * rides in a header), so without eviction a rotated key could be served
     * another profile's cached favorites/playlists for up to a max-age.
     */
    fun setApiKey(key: String) {
        if (key == apiKey) return
        apiKey = key
        runCatching { client.cache?.evictAll() }
    }

    /**
     * The currently configured server base URL (scheme://host:port), driven
     * process-wide from the preferences flow in WearsicApp. Used to repair
     * STALE stream URLs: saved-queue tracks persist the full stream URL
     * baked in at fetch time, so a queue saved while a remote/public-IP
     * profile was active still points at that old host after the user is
     * back on the LAN profile — playback then dies on the cleartext guard
     * (http:// to a public IP) even though the correct server is configured.
     * [rewriteStaleStreamUrl] re-points those requests at the live server.
     */
    @Volatile
    var serverBaseUrl: String = ""
        private set

    fun setServerBaseUrl(url: String) {
        serverBaseUrl = url.trim().trimEnd('/')
    }

    /**
     * Re-points a wearsic stream request at the currently configured
     * server when its baked-in host/scheme/port no longer match it. Only
     * `/api/stream/` paths are touched — artwork/CDN/other hosts, local
     * files (never reach this client), and already-correct URLs are
     * returned unchanged.
     */
    private fun rewriteStaleStreamUrl(request: Request): Request {
        val base = serverBaseUrl
        if (base.isBlank()) return request
        val url = request.url
        // Prefix match on the path SEGMENT: a substring check also matched
        // paths like /foo/api/stream/bar on other hosts.
        if (!url.encodedPath.startsWith("/api/stream/")) return request
        val baseUrl = base.toHttpUrlOrNull() ?: return request
        if (url.scheme == baseUrl.scheme && url.host == baseUrl.host && url.port == baseUrl.port) {
            return request
        }
        val rewritten = url.newBuilder()
            .scheme(baseUrl.scheme)
            .host(baseUrl.host)
            .port(baseUrl.port)
            .build()
        return request.newBuilder().url(rewritten).build()
    }

    /**
     * Disk budget for cached API responses. Deliberately small for a watch:
     * list payloads are a few KB each, and the cache must stay well under
     * the OS's background storage pressure. Artwork has its own (larger,
     * image-only) Coil cache.
     */
    private const val CACHE_SIZE_BYTES = 16L * 1024L * 1024L

    /**
     * Slightly longer than the server's shortest `max-age` (5s, used for the
     * user-mutable favorites/playlists lists), so a pre-mutation cache entry
     * can never still count as fresh once the burst ends — see [noteMutation].
     */
    private const val MUTATION_FRESHNESS_WINDOW_MS = 6_000L

    @Volatile
    private var mutationFreshUntilNanos: Long = 0L

    /**
     * Called by the API client after any successful server-side mutation
     * (favorite/playlist edits). For the next few seconds every request
     * carries `Cache-Control: no-cache`, forcing OkHttp past the disk cache —
     * the screen refresh that follows a mutation must never be answered with
     * the list the user just changed.
     */
    fun noteMutation() {
        // Monotonic clock: wall-clock jumps (NTP/manual time change) cannot
        // stretch or cancel the freshness window.
        mutationFreshUntilNanos = System.nanoTime() + MUTATION_FRESHNESS_WINDOW_MS * 1_000_000L
    }

    private val authInterceptor = Interceptor { chain ->
        val request = if (apiKey.isBlank()) {
            chain.request()
        } else {
            chain.request().newBuilder()
                .header("X-Wearsic-Key", apiKey)
                .build()
        }
        chain.proceed(request)
    }

    /**
     * LAN-only cleartext guard.
     *
     * `network_security_config.xml` keeps cleartext enabled because a
     * self-hosted server on the LAN is a supported mode, but Android cannot
     * express RFC1918 CIDR ranges there. This interceptor is the real
     * boundary: plain `http://` is allowed only to localhost/.local/private
     * addresses; every public domain or public IP must use https, so the API
     * key, audio and update traffic can never be sent in the clear over the
     * internet. It runs BEFORE the auth interceptor, so a rejected request
     * never even gets the key attached.
     */
    private val cleartextGuardInterceptor = Interceptor { chain ->
        // Repair stale saved-queue stream URLs BEFORE the guard/auth see
        // them, so the key is attached for the rewritten (current) server.
        val request = rewriteStaleStreamUrl(chain.request())
        val url = request.url
        if (url.scheme == "http" && !ServerUrlPolicy.isCleartextAllowed(url.scheme, url.host)) {
            throw IOException(
                "Refusing cleartext http:// to ${url.host}: use https:// for non-local servers"
            )
        }
        chain.proceed(request)
    }

    /**
     * Per-hop re-check for redirects (network interceptors run again for
     * every followed redirect, application interceptors do not):
     *  - the LAN-only cleartext rule is re-applied to the redirect target;
     *  - `X-Wearsic-Key` is dropped when the redirect leaves the original
     *    host (OkHttp strips `Authorization` itself, but not our custom
     *    header), so the key can never follow a redirect to another server.
     */
    private val redirectGuardInterceptor = Interceptor { chain ->
        val request = chain.request()
        val url = request.url
        if (url.scheme == "http" && !ServerUrlPolicy.isCleartextAllowed(url.scheme, url.host)) {
            throw IOException(
                "Refusing cleartext http:// to ${url.host}: use https:// for non-local servers"
            )
        }
        val original = chain.call().request().url
        // Full ORIGIN match (scheme + host + port), not host alone: the same
        // host on another port/scheme is a different server and must not
        // receive the key.
        fun sameOrigin(o: HttpUrl): Boolean =
            url.scheme == o.scheme && url.host == o.host && url.port == o.port
        // A stale-stream rewrite (above) already re-pointed hop 1 at the
        // current server, whose origin then differs from the call's original
        // (stale) origin — that hop IS the intended server and must keep the
        // key. Only strip when leaving both the original and current server.
        val currentServer = serverBaseUrl.toHttpUrlOrNull()
        val isIntendedServer = sameOrigin(original) || (currentServer != null && sameOrigin(currentServer))
        val guarded = if (!isIntendedServer && request.header("X-Wearsic-Key") != null) {
            request.newBuilder().removeHeader("X-Wearsic-Key").build()
        } else {
            request
        }
        chain.proceed(guarded)
    }

    private val mutationFreshnessInterceptor = Interceptor { chain ->
        val request = chain.request()
        val url = request.url
        // Only the configured Wearsic server's API answers can be stale after
        // a mutation. The old check stamped no-cache on EVERY request during
        // the window (other hosts, artwork, streams).
        val baseUrl = serverBaseUrl.toHttpUrlOrNull()
        val isServer = baseUrl != null &&
            url.scheme == baseUrl.scheme && url.host == baseUrl.host && url.port == baseUrl.port &&
            !url.encodedPath.startsWith("/api/stream/")
        val fresh = System.nanoTime() < mutationFreshUntilNanos
        val outgoing = if (fresh && isServer) {
            request.newBuilder()
                .header("Cache-Control", "no-cache")
                .build()
        } else {
            request
        }
        chain.proceed(outgoing)
    }

    /**
     * Statuses the server itself asks us to retry (see [retryInterceptor]).
     *
     * 429 (rate limited) is the ONLY status that is auto-retried, and it is
     * retried only after honoring the server's `Retry-After` header. The
     * server used to answer throttles with 503, which this client retried at
     * 300/600ms — so a throttled watch fired 3 requests at the server, a
     * positive feedback loop that amplified load instead of shedding it. 503
     * is deliberately NOT here: it surfaces to the UI, which offers a manual
     * retry.
     */
    private val RETRYABLE_STATUS = setOf(429)

    /** Extra attempts after the first one. Two keeps a blip from costing 3x. */
    private const val MAX_RETRIES = 2

    /**
     * A refused/reset connection gets ONE extra try, not two: the common cause
     * is "the server is not running", where every extra attempt is pure delay
     * (300ms) before the same error. A relay hiccup is still covered.
     */
    private const val MAX_CONNECTION_RETRIES = 1

    /** 300ms, then 600ms — short enough to be invisible on a tap. */
    private const val RETRY_BASE_DELAY_MS = 300L

    /**
     * Retries IDEMPOTENT requests only.
     *
     * 429 (rate limited) is retried after the server's `Retry-After` window
     * (falling back to the short exponential backoff when the header is
     * absent), so a retry lands AFTER the throttle releases instead of piling
     * onto it. Connection blips get one extra try. Everything else — 503,
     * 5xx, 4xx — is a terminal answer for this request and surfaces to the
     * UI, which can offer its own manual retry.
     *
     * POST/PUT/DELETE are never replayed: the server may have applied them
     * before the reply was lost, and a duplicate playlist/track is a worse
     * outcome than a readable error.
     */
    private val retryInterceptor = Interceptor { chain ->
        val request = chain.request()
        if (request.method != "GET" && request.method != "HEAD") {
            return@Interceptor chain.proceed(request)
        }
        var attempt = 0
        while (true) {
            try {
                val response = chain.proceed(request)
                if (response.code in RETRYABLE_STATUS && attempt < MAX_RETRIES) {
                    val retryAfterMs = response.header("Retry-After")
                        ?.toLongOrNull()
                        ?.let { it * 1000 }
                    response.close()
                    attempt++
                    retryPause(chain, attempt, retryAfterMs)
                    continue
                }
                return@Interceptor response
            } catch (e: IOException) {
                // A read timeout is not retried: callTimeout (45s) already
                // bounds the whole call, so a second 30s wait could not
                // finish anyway and would only delay the error.
                if (attempt >= MAX_CONNECTION_RETRIES || !isConnectionBlip(e) || chain.call().isCanceled()) throw e
                attempt++
                retryPause(chain, attempt, null)
            }
        }
        // Unreachable: every iteration either returns a response or throws.
        @Suppress("UNREACHABLE_CODE")
        throw IOException("Retry loop exhausted")
    }

    private fun isConnectionBlip(e: IOException): Boolean =
        e is ConnectException || e is SocketException

    private fun retryPause(chain: Interceptor.Chain, attempt: Int, fixedDelayMs: Long?) {
        if (chain.call().isCanceled()) throw IOException("Canceled")
        // A server-specified Retry-After wins; otherwise exponential backoff.
        // Both are capped so a pathological server cannot pin a call open
        // past the 45s callTimeout.
        val ms = (fixedDelayMs ?: RETRY_BASE_DELAY_MS * attempt).coerceIn(0L, 20_000L)
        val deadlineNanos = System.nanoTime() + ms * 1_000_000L
        try {
            // Wait in short slices and re-check cancellation: one Thread.sleep
            // for up to 20s ignored a cancelled call for the whole window.
            while (true) {
                if (chain.call().isCanceled()) throw IOException("Canceled")
                val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0L) break
                Thread.sleep(minOf(remainingMs, 100L))
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Interrupted while retrying", interrupted)
        }
    }

    // The builder is kept mutable so [installCache] can attach the cache from
    // WearsicApp.onCreate; [client] is created lazily on first use, which is
    // always after that call in a real process (the warm-up below runs after).
    private val builder: OkHttpClient.Builder = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        // 30s read (was 60s): a stalled socket held the WiFi radio + CPU
        // awake a full minute per request. Small JSON fails fast; media
        // streams override with their own longer timeout where needed.
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .addInterceptor(cleartextGuardInterceptor)
        .addInterceptor(authInterceptor)
        .addInterceptor(mutationFreshnessInterceptor)
        .addInterceptor(retryInterceptor)
        .addNetworkInterceptor(redirectGuardInterceptor)

    @Volatile
    private var cacheInstalled = false

    /**
     * Installs the API response disk cache. [com.wearsic.app.WearsicApp.onCreate]
     * calls this first, before any request can be issued.
     *
     * Robust to ordering accidents: if some caller already built [client],
     * the built instance is discarded and rebuilt with the cache attached
     * (its dispatcher/pool are shut down; in-flight calls keep their own
     * references and finish uncached). Previously a late installCache
     * silently left the process cache-less forever — the exact failure
     * this used to only warn about in a comment.
     */
    fun installCache(context: Context) {
        synchronized(builder) {
            if (cacheInstalled) return
            builder.cache(Cache(File(context.cacheDir, "http_cache"), CACHE_SIZE_BYTES))
            cacheInstalled = true
            clientInstance?.let { old ->
                clientInstance = null
                runCatching {
                    old.dispatcher.executorService.shutdown()
                    old.connectionPool.evictAll()
                }
            }
        }
    }

    @Volatile
    private var clientInstance: OkHttpClient? = null

    val client: OkHttpClient
        get() = clientInstance ?: synchronized(builder) {
            clientInstance ?: builder.build().also { clientInstance = it }
        }

    /**
     * OkHttp client for artwork (Coil). Artwork hosts are third-party
     * (googleusercontent etc.), so this client deliberately carries ONLY
     * the cleartext + redirect guards — never the auth interceptor (the
     * API key must not be sent to image hosts), never the response cache
     * or mutation freshness (Coil has its own 64 MB image cache), and no
     * retry (a failed thumbnail simply renders a placeholder).
     */
    val imageClient: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .addInterceptor(cleartextGuardInterceptor)
            .addNetworkInterceptor(redirectGuardInterceptor)
            .build()
    }
}
