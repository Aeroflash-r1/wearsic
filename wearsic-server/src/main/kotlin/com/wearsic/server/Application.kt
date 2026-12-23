package com.wearsic.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.compression.matchContentType
import io.ktor.server.plugins.compression.minimumSize
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.application.log
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.uri
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.util.reflect.typeInfo
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.SerializationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

internal val processStartedAtNanos: Long = System.nanoTime()

/** Boot-time messages (before/around the HTTP server going live). */
internal val bootLog = LoggerFactory.getLogger("boot")

// Cache-Control values for the API read path (see route("/api")). These feed
// the watch app's OkHttp disk cache: over Tailscale Funnel a relayed round
// trip costs 50-150ms, so a cache hit (zero network) is the difference
// between "instant" and "laggy" screen opens.
// - Content: YouTube-derived lists that change slowly; 5 minutes is safe.
// - User state: favorites/playlists the app itself mutates; kept at 5s and
//   paired with the app's post-mutation `Cache-Control: no-cache` burst
//   (6s > 5s), so a user can never be served their own pre-mutation list.
private const val CONTENT_CACHE_CONTROL = "private, max-age=300"
private const val USER_STATE_CACHE_CONTROL = "private, max-age=5"
private const val CONTENT_CACHE_CONTROL_MAX_AGE_MS = 5 * 60 * 1000L

/**
 * Long-lived content: artist pages, album search/resolve and related rails
 * change on YouTube's timescale (hours), not minutes, and they are among
 * the most expensive reads on a cold cache (artist = search + browse +
 * top-songs expansion). Thirty minutes on the watch's disk cache plus the
 * server-side SWR TTLs below make re-opens instant; explicit refresh
 * actions in the app bypass the cache when the user asks for fresh data.
 */
private const val CONTENT_LONG_CACHE_CONTROL = "private, max-age=1800"

/** First site-local IPv4 address, for the startup banner. null when offline. */
internal fun lanAddress(): String? = runCatching {
    NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.asSequence() }
        .filterIsInstance<Inet4Address>()
        .firstOrNull { it.isSiteLocalAddress }
        ?.hostAddress
}.getOrNull()

/**
 * One compact startup box instead of five scattered lines. Plain text (no
 * ANSI): it lands in wearsic-server.log and is read via `wearsic logs`.
 */
internal fun startupBanner(
    port: Int,
    host: String,
    dbPath: String,
    apiKeySet: Boolean,
    transcoderReady: Boolean,
): String {
    val title = "wearsic engine ${ServerVersion.VERSION}"
    // IPv6 literals are bracketed inside a URL; a loopback-only bind has no
    // LAN address worth advertising.
    val displayHost = if (host.contains(':')) "[$host]" else host
    val wildcard = host == "0.0.0.0" || host == "::"
    val rows = buildList {
        add("address    http://$displayHost:$port")
        if (wildcard) lanAddress()?.let { add("LAN        http://$it:$port") }
        add("database   ${File(dbPath).name}")
        add("transcoder ${if (transcoderReady) "ready (ffmpeg)" else "unavailable - pkg install ffmpeg"}")
        add("auth       ${if (apiKeySet) "API key required" else "open - no API key (LAN use)"}")
    }
    val w = maxOf(title.length, rows.maxOf { it.length })
    val sb = StringBuilder()
    sb.append("╭─ ").append(title).append(' ').append("─".repeat(w - title.length)).append('\n')
    for (r in rows) {
        sb.append("│ ").append(r).append(" ".repeat(w - r.length)).append(" │").append('\n')
    }
    sb.append('╰').append("─".repeat(w + 3))
    return sb.toString()
}


private val ProtobufContentType = ContentType("application", "x-protobuf")

@OptIn(ExperimentalSerializationApi::class)
internal suspend inline fun <reified T> ApplicationCall.respondNegotiated(
    payload: T,
    serializer: KSerializer<T>,
    status: HttpStatusCode = HttpStatusCode.OK,
) {
    val accept = request.header(HttpHeaders.Accept).orEmpty()
    if (accept.contains(ProtobufContentType.toString())) {
        response.header(HttpHeaders.Vary, HttpHeaders.Accept)
        respondBytes(ProtoBuf.encodeToByteArray(serializer, payload), ProtobufContentType, status)
    } else {
        respond(status, payload, typeInfo<T>())
    }
}

/**
 * The clearly-dominant uploader of a result page: at least two rows, at
 * least a third of the page, strictly ahead of any other artist. This is
 * the artist a follow-up "open artist" tap will almost certainly name —
 * the speculative-warm trigger after search. Mixed pages (no dominant
 * artist) return null and warm nothing.
 */
internal fun dominantArtistName(tracks: List<TrackDto>): String? {
    if (tracks.size < 2) return null
    val counts = tracks
        .map { it.uploader.trim() }
        .filter { it.isNotEmpty() && !it.equals("Unknown", ignoreCase = true) }
        .groupingBy { it.lowercase() }
        .eachCount()
    val (key, count) = counts.maxByOrNull { it.value } ?: return null
    if (count < 2 || count * 3 < tracks.size) return null
    if (counts.values.count { it == count } > 1) return null
    return tracks.firstOrNull { it.uploader.trim().lowercase() == key }?.uploader?.trim()
}

/** True when the client asked for the Protobuf form of a list payload. */
internal fun ApplicationCall.wantsProtobuf(): Boolean =
    request.header(HttpHeaders.Accept).orEmpty().contains(ProtobufContentType.toString())

@OptIn(ExperimentalSerializationApi::class)
internal suspend fun <T> ApplicationCall.respondProtobuf(payload: T, serializer: KSerializer<T>) {
    response.header(HttpHeaders.Vary, HttpHeaders.Accept)
    respondBytes(ProtoBuf.encodeToByteArray(serializer, payload), ProtobufContentType, HttpStatusCode.OK)
}

fun Application.module(
    gateway: YoutubeMetadataClient,
    database: Database,
    audioProxy: AudioProxy,
    apiKey: String?,
    searchOrchestrator: MetadataSearchOrchestrator,
    transcoder: Transcoder = audioProxy.transcoder,
    healthMeter: ExtractionHealthMeter? = null,
    canary: ExtractionCanary? = null,
    engineUpdater: EngineUpdater? = null,
    appUpdates: AppUpdateService? = null,
    phoneUpdates: PhoneAppUpdateService? = null,
    crashReporter: CrashReporter? = null,
    lyricsService: LyricsService = LyricsService(LrclibProvider(HttpClient(CIO))),
    // AI-first when WEARSIC_AI_* is configured (natural translation,
    // SimpMusic-style); pure MT fallback otherwise — see LyricsTranslator.
    lyricsTranslator: LyricsTranslator = LyricsTranslator(
        aiTranslate = LyricsTranslator.defaultAiLyricsTranslator(),
    ),
    loudnessAnalyzer: LoudnessAnalyzer = LoudnessAnalyzer(),
    aiReRankerOverride: AiReRanker? = null,
    ytmusic: YTMusicService = YTMusicService(),
    accountService: YouTubeAccountService = YouTubeAccountService(),
    historyService: HistoryTrackingService? = null,
    prewarmLimiter: RateLimiter = RateLimiter(permitsPerMinute = 240.0, burstCapacity = 60),
    dashboardEnabled: Boolean = true,
    tunnelStateDir: java.io.File? = null,
) {
    install(ContentNegotiation) {
        // NOTE: encodeDefaults/explicitNulls trimming was tried and REVERTED
        // (2026-12, Ktor 3 migration): several all-default DTOs
        // (LivenessResponse{status="ok"}, HealthResponse) would serialize
        // to {} because every field equals its default. The pre-gzip saving
        // was small next to gzip itself; contract stability wins.
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
    }
    install(CallLogging) { level = Level.INFO }

    // Baseline browser-hardening headers on every response (the /setup
    // cookie-paste page and the dashboard are the clickjacking/sniffing
    // surface). Deliberately no CSP: the dashboard legitimately uses
    // inline script/style, and a wrong CSP would break it silently.
    install(io.ktor.server.plugins.defaultheaders.DefaultHeaders) {
        header("X-Content-Type-Options", "nosniff")
        header("X-Frame-Options", "DENY")
        header("Referrer-Policy", "no-referrer")
    }

    // Range requests for FILE responses: without this plugin, respondFile
    // (used for cached transcodes) 200s the ENTIRE file and ignores the
    // watch's Range header — every seek/re-read would re-transfer the
    // whole song. With it, 206 + Content-Range come out byte-exact.
    install(io.ktor.server.plugins.partialcontent.PartialContent) {
        maxRangeCount = 32
    }

    // JSON is what crosses Tailscale Funnel most (search results, album and
    // playlist listings, favorites), and a relayed link is latency-bound AND
    // bandwidth-capped: gzip shrinks list payloads ~3-5x. The explicit
    // content-type allow-list keeps audio out of the compressor (already
    // compressed, and Range responses must stay byte-exact); the size floor
    // skips tiny bodies where encoding overhead is not worth it.
    install(Compression) {
        gzip { priority = 1.0 }
        // Conditions are AND-ed, so ALL compressible types must go into ONE
        // matchContentType(vararg) call — two calls would require a body to
        // be JSON *and* HTML simultaneously (nothing would ever compress).
        // The HTML entry is the status dashboard (~a few KB); over a metered
        // Funnel link gzip is the difference between a sub-second open and a
        // noticeable one. Audio stays out by construction: /api/stream
        // answers content types these two never match.
        matchContentType(
            ContentType.Application.Json,
            ContentType.Text.Html,
            // Protobuf list payloads: already compact, but the string fields
            // (titles, URLs) still gzip well on metered links.
            ContentType("application", "x-protobuf"),
        )
        minimumSize(512)
    }

    // Consistent JSON error surface for every failure mode — malformed JSON
    // bodies, unknown routes, and unexpected exceptions all respond with the
    // project's ErrorResponse DTO instead of an empty 500.
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            // Let the auth interceptor's responses pass through untouched.
            if (call.response.status() == HttpStatusCode.Unauthorized) {
                return@exception
            }
            val (status, message) = when (cause) {
                // Thrown by call.receive<>() on malformed/missing bodies or
                // undecodable JSON (cause chain carries the details; the
                // client only ever sees the generic message).
                is BadRequestException, is SerializationException,
                is IllegalArgumentException,
                -> mapRequestError(cause)
                else -> {
                    // A short reference ties the opaque 500 the watch shows
                    // to the full stack in the server log, so a report can be
                    // diagnosed without reproducing it blind.
                    val ref = java.lang.Long.toHexString(
                        System.nanoTime() xor System.currentTimeMillis()
                    ).takeLast(8)
                    call.application.log.error("Unhandled exception [$ref] on ${call.request.uri}", cause)
                    HttpStatusCode.InternalServerError to "Internal server error (ref $ref)"
                }
            }
            call.respond(status, ErrorResponse(message))
        }
        // The catch-all exception handler above already turns unhandled
        // NotFound responses into JSON where possible; this status handler
        // covers framework-level 404s. If ContentNegotiation cannot express
        // the response the raw body is an acceptable, non-sensitive fallback.
        status(HttpStatusCode.NotFound) { call, _ ->
            if (call.response.status() == null) {
                // Static text: never reflect the request URI. It is
                // attacker-controlled and echoing it turns every 404 into a
                // reflected-content surface (and can leak query values into
                // logs/response bodies).
                call.respond(HttpStatusCode.NotFound, ErrorResponse("Endpoint not found"))
            }
        }
    }

    // Expensive endpoints (extraction + CDN traffic + possible ffmpeg
    // CPU) get a lightweight per-client rate limit. This mainly
    // protects the OPEN-server configuration (no API key) from
    // becoming a free YouTube proxy; with auth enabled the shared
    // secret is the primary control and this is defense in depth.
    // Limits are documented in README.md ("Rate limiting").
    // Limits are sized for PLAYBACK, not for browsing. The old 30/min
    // with a burst of 12 could be exhausted by one song's ranges plus a
    // seek or two and a retry after an aborted range — i.e. the user
    // throttled their own stream. This still stops an open server from
    // being a free YouTube proxy.
    val streamLimiter = RateLimiter(
        permitsPerMinute = 120.0,
        burstCapacity = 60,
    )
    // prewarmLimiter arrives as a module parameter: created in main,
    // shared with the orchestrator's background warm loop.
    // Extraction-triggering metadata endpoints (search, related, albums,
    // playlist) also hit YouTube and fire CDN prefetches; on an open
    // server they must not be unlimited work. Separate bucket so a
    // search burst never starves playback or warm-ups.
    val metaLimiter = RateLimiter(
        permitsPerMinute = 120.0,
        burstCapacity = 40,
    )
    // Cache administration is rare and operator-driven; a small
    // dedicated bucket keeps a misbehaving client from flushing
    // the caches in a loop (each flush forces fresh upstream work).
    val cacheAdminLimiter = RateLimiter(
        permitsPerMinute = 30.0,
        burstCapacity = 10,
    )
    // "Made for you" (Tier A+B): multi-seed related fetch, taste-profile
    // scoring, 30-minute TTL cache. Cheap for the server because only
    // the cache miss ever touches YouTube.
    val recommendationEngine = RecommendationEngine(gateway)
    val recommendationCache = RecommendationCache()
    val moodEngine = MoodEngine(searchOrchestrator, gateway)
    val moodCache = TtlLoaderCache<String, List<TrackDto>>(32)

    // OPTIONAL AI re-ranker for "Made for this moment". Configured via
    // env: WEARSIC_AI_API_KEY, WEARSIC_AI_BASE_URL, WEARSIC_AI_MODEL.
    // Purely enhancement: any failure silently falls back to the
    // engine's classic ranking.
    val aiReRanker = aiReRankerOverride ?: AiReRanker(
        apiKey = System.getenv("WEARSIC_AI_API_KEY"),
        baseUrl = System.getenv("WEARSIC_AI_BASE_URL") ?: "https://api.openai.com/v1",
        model = System.getenv("WEARSIC_AI_MODEL") ?: "gpt-4o-mini",
        // The explicit playlist action may do related lookups plus
        // search fallback before the optional provider call.
        requestTimeoutMs = 8_000L,
    )

    // Route-level metadata caches (TtlLoaderCache). These endpoints are
    // the cheap-to-repeat, upstream-costly-to-recompute reads: a watch
    // re-opening Radio re-asks the same /related id; typing pauses and
    // re-resumes re-ask the same suggestions; re-opening an album page
    // re-asks the same album query. One cached answer saves a live
    // upstream call AND rides through upstream blips for up to one
    // window ("the server keeps answering while YouTube gasps").
    val suggestionsCache = TtlLoaderCache<String, List<String>>(128)
    val relatedCache = TtlLoaderCache<String, List<TrackDto>>(64)
    val albumSearchCache = TtlLoaderCache<String, List<AlbumDto>>(64)
    val artistCache = TtlLoaderCache<String, CachedArtist>(32)
    // Albums/mixes/playlists opened from the account (the same
    // browse-backed list): cached so a re-open is instant, and
    // invalidated whenever an account edit can change them.
    val accountPlaylistCache = TtlLoaderCache<String, List<YtmTrack>>(48)
    // Background refreshes for the stale-while-revalidate caches: a
    // stale read answers immediately and refreshes here.
    val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Never leak this scope's jobs past the application's lifetime.
    environment.monitor.subscribe(ApplicationStopped) { backgroundScope.cancel() }
    // Loudness measurement limiter: one ffmpeg analysis at a time and
    // at most one in-flight job per track (no unbounded spawning on
    // cache misses).
    val loudnessSlots = Semaphore(1)
    val loudnessInFlight = ConcurrentHashMap.newKeySet<String>()

    // Every in-memory cache the operator can inspect/flush through
    // /api/cache/* (see ServerCaches.kt). Gateway handles exist only
    // for the real YoutubeGateway (test fakes expose none). Disk
    // caches (transcoded audio) are excluded by design.
    val cacheHandles: Map<String, CacheHandle> = buildMap {
        put("recommendations", recommendationCache.handle())
        put("mood", moodCache.handle())
        put("suggestions", suggestionsCache.handle())
        put("related", relatedCache.handle())
        put("album-search", albumSearchCache.handle())
        put("artist", artistCache.handle())
        put("account-playlists", accountPlaylistCache.handle())
        putAll(ytmusic.cacheHandles())
        putAll(accountService.cacheHandles())
        putAll(lyricsService.cacheHandles())
        putAll(lyricsTranslator.cacheHandles())
        putAll(searchOrchestrator.cacheHandles())
        putAll((gateway as? YoutubeGateway)?.cacheHandles().orEmpty())
    }

    val routeContext = RouteContext(
        gateway = gateway,
        database = database,
        audioProxy = audioProxy,
        apiKey = apiKey,
        searchOrchestrator = searchOrchestrator,
        transcoder = transcoder,
        healthMeter = healthMeter,
        canary = canary,
        engineUpdater = engineUpdater,
        appUpdates = appUpdates,
        phoneUpdates = phoneUpdates,
        crashReporter = crashReporter,
        lyricsService = lyricsService,
        lyricsTranslator = lyricsTranslator,
        loudnessAnalyzer = loudnessAnalyzer,
        aiReRanker = aiReRanker,
        ytmusic = ytmusic,
        accountService = accountService,
        historyService = historyService,
        prewarmLimiter = prewarmLimiter,
        dashboardEnabled = dashboardEnabled,
        tunnelStateDir = tunnelStateDir,
        streamLimiter = streamLimiter,
        metaLimiter = metaLimiter,
        cacheAdminLimiter = cacheAdminLimiter,
        recommendationEngine = recommendationEngine,
        recommendationCache = recommendationCache,
        moodEngine = moodEngine,
        moodCache = moodCache,
        suggestionsCache = suggestionsCache,
        relatedCache = relatedCache,
        albumSearchCache = albumSearchCache,
        artistCache = artistCache,
        accountPlaylistCache = accountPlaylistCache,
        backgroundScope = backgroundScope,
        loudnessSlots = loudnessSlots,
        loudnessInFlight = loudnessInFlight,
        cacheHandles = cacheHandles,
    )

    routing {
        publicHealthRoutes(routeContext)
        historyRoutes(routeContext)
        route("/api") {
            // Shared-secret auth for everything under /api/* — /health stays public.
            // MessageDigest.isEqual is a constant-time comparison so response
            // timing cannot leak the key byte-by-byte.
            // Dedicated throttle for FAILED auth attempts, keyed by peer.
            // Key guessing previously consumed no rate-limit permit at all —
            // the auth interceptor runs at the Plugins phase, before any
            // route handler's limiter — so the installer's "per-client rate
            // limit makes brute force impractical" claim was false. This
            // bucket makes it true: a burst of 10 wrong keys per peer, then
            // refill at 30/min (~2s between attempts once throttled), then
            // 429 + Retry-After. Correct keys never touch this bucket.
            val authLimiter = RateLimiter(
                permitsPerMinute = 30.0,
                burstCapacity = 10,
            )
            intercept(ApplicationCallPipeline.Plugins) {
                // Ktor 3 runs route-scoped Plugins interceptors for ALL
                // routes (see the /history guard above): without this path
                // check the /api auth gate 401s /health and /ready too.
                val apiPath = call.request.path()
                if (apiPath != "/api" && !apiPath.startsWith("/api/")) return@intercept
                if (apiKey != null) {
                    // Primary contract is X-Wearsic-Key. Also accept a
                    // standard Bearer token so generic HTTP clients and media
                    // stacks can authenticate without custom-header support.
                    // RFC 7235 makes the auth-scheme case-insensitive
                    // ("bearer" and "Bearer" both valid); strip it
                    // case-insensitively — a strict removePrefix rejected
                    // legal lowercase schemes with 401.
                    // Never log or echo the credential.
                    val provided = providedApiKey(
                        call.request.headers["X-Wearsic-Key"],
                        call.request.headers["Authorization"],
                    )
                    val providedBytes = provided?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
                    val ok = MessageDigest.isEqual(providedBytes, apiKey.toByteArray(Charsets.UTF_8))
                    if (!ok) {
                        val peer = call.authPeerKey()
                        if (!authLimiter.tryAcquire(peer)) {
                            call.response.header(
                                "Retry-After",
                                authLimiter.retryAfterSeconds(peer).toString(),
                            )
                            call.respond(
                                HttpStatusCode.TooManyRequests,
                                ErrorResponse("Too many failed auth attempts — slow down and retry shortly"),
                            )
                            finish()
                        } else {
                            call.respond(HttpStatusCode.Unauthorized, ErrorResponse("Missing or invalid API key"))
                            finish()
                        }
                    }
                }

                // Coarse read-path Cache-Control for the watch app's OkHttp
                // disk cache (app >= 1.0.0). Only GETs are considered, and
                // only the paths below — streams, config, health and errors
                // keep the previous no-header behavior, which OkHttp treats
                // as "do not cache".
                if (call.request.httpMethod == HttpMethod.Get) {
                    val path = call.request.path()
                    val cacheControl = when {
                        // Long-lived YouTube content first: these branches
                        // must win over the user-state playlists rule below
                        // (account album/mix refs travel through
                        // /api/playlists/{id}). Album search and related
                        // rails change on YouTube's timescale, not ours.
                        path == "/api/search/albums" ||
                            path.startsWith("/api/related/") ||
                            path == "/api/account/artist" ||
                            path.contains("account-album") ||
                            path.contains("account-mix") -> CONTENT_LONG_CACHE_CONTROL

                        path == "/api/search" ||
                            path.startsWith("/api/search/") ||
                            path == "/api/suggestions" ||
                            path == "/api/playlist" ||
                            path == "/api/account/mixes" -> CONTENT_CACHE_CONTROL

                        path == "/api/favorites" ||
                            path == "/api/playlists" ||
                            path.startsWith("/api/playlists/") -> USER_STATE_CACHE_CONTROL

                        else -> null
                    }
                    if (cacheControl != null) {
                        // Attach in the send pipeline, gated on a 2xx status:
                        // a transient 404 (e.g. a failed playlist resolve)
                        // must never reach the watch as "cache this failure
                        // for the next N minutes".
                        call.response.pipeline.intercept(ApplicationSendPipeline.Before) {
                            val status = call.response.status()
                            if (status == null || status.value in 200..299) {
                                call.response.header(HttpHeaders.CacheControl, cacheControl)
                            }
                        }
                    }
                }
            }
            apiSystemRoutes(routeContext)
            apiStreamRoutes(routeContext)
            apiSearchRoutes(routeContext)
            apiLibraryRoutes(routeContext)
            apiAccountRoutes(routeContext)
        }
    }
}


