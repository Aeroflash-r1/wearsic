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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

private val processStartedAtNanos: Long = System.nanoTime()

/** Boot-time messages (before/around the HTTP server going live). */
private val bootLog = LoggerFactory.getLogger("boot")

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

/**
 * Route-level TTLs for the metadata reads that hit YouTube through narrow
 * per-source endpoints and are asked repeatedly (a watch re-opening Radio,
 * a server shared by a household typing the same query). The values match
 * the read-path Cache-Control policy: content that "changes slowly" is
 * never trusted older than the window the watch's own disk cache uses.
 */
private const val SUGGESTIONS_TTL_MS = 60_000L
private const val RELATED_TTL_MS = 15 * 60 * 1000L
private const val ALBUM_SEARCH_TTL_MS = 30 * 60 * 1000L
private const val MOOD_TTL_MS = CONTENT_CACHE_CONTROL_MAX_AGE_MS
// Artist pages are the most expensive account read (search + browse +
// top-songs expansion). The route serves them stale-while-revalidate, so a
// long TTL is free: re-opens answer instantly from cache while one
// background refresh runs, and the next open sees fresh data.
private const val ARTIST_TTL_MS = 30 * 60_000L

/** Account album/mix/playlist list reuse window (SWR: stale still answers). */
private const val ACCOUNT_PLAYLIST_TTL_MS = 10 * 60_000L

/** Nullable artist page wrapped so a miss can be cached too. */
private data class CachedArtist(val detail: YouTubeAccountService.AccountArtistDetail?)

/** Token inside the dashboard HTML that the live boot JSON replaces. */
private const val DASHBOARD_BOOT_TOKEN = "\"__WEARSIC_BOOT__\""

/** Size of the deterministic front-door Range probe body (64 KiB). */
private const val FRONT_DOOR_PROBE_BYTES = 64 * 1024

/** Bounds for POST /lyrics/translate (see the route). A real song is ~100 lines. */
private const val MAX_TRANSLATE_LINES = 1_000
private const val MAX_TRANSLATE_LINE_CHARS = 5_000

/**
 * Strict single-range parser for the front-door probe (`bytes=N-M`).
 * Returns null for anything unsupported; the caller distinguishes "no Range
 * header" (200 + full body) from "bad Range" (416).
 */
private fun parseProbeRange(header: String?, size: Int): Pair<Int, Int>? {
    if (header.isNullOrBlank()) return null
    val m = Regex("^bytes=(\\d+)-(\\d*)$").find(header.trim()) ?: return null
    val start = m.groupValues[1].toLongOrNull()?.takeIf { it < size }?.toInt() ?: return null
    val rawEnd = m.groupValues[2]
    val end = if (rawEnd.isEmpty()) {
        size - 1
    } else {
        rawEnd.toLongOrNull()?.coerceAtMost(size - 1L)?.toInt() ?: return null
    }
    if (end < start) return null
    return start to end
}

/** First site-local IPv4 address, for the startup banner. null when offline. */
private fun lanAddress(): String? = runCatching {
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
private fun startupBanner(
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

/**
 * The engine status dashboard, served at `/` (also what a browser that
 * lands on the engine's address sees). Read once from the jar and cached
 * for the process lifetime — [DASHBOARD_BOOT_TOKEN] inside it is replaced
 * per request by the current health/diag snapshot, so a browser paints
 * real data on FIRST open (and then self-refreshes over /health + /diag).
 */
private val dashboardHtml: ByteArray by lazy {
    val stream = object {}.javaClass.classLoader?.getResourceAsStream("web/index.html")
        ?: Thread.currentThread().contextClassLoader?.getResourceAsStream("web/index.html")
    if (stream == null) {
        bootLog.error(
            "web/index.html is missing from the engine jar — the status dashboard " +
                "at '/' is unavailable (rebuild wearsic-server)."
        )
        ByteArray(0)
    } else {
        stream.use { it.readBytes() }
    }
}

/** JSON serializer for the dashboard boot payload (stable field set). */
private val dashboardJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }

/**
 * Account setup page, served at `/setup`. The page itself is static HTML
 * (no secret embedded); every API call it makes requires the server's API
 * key, which the user types (or passes as ?key=, printed by `wearsic setup`).
 */
private val setupHtml: ByteArray by lazy {
    val stream = object {}.javaClass.classLoader?.getResourceAsStream("web/setup.html")
        ?: Thread.currentThread().contextClassLoader?.getResourceAsStream("web/setup.html")
    if (stream == null) {
        bootLog.error("web/setup.html is missing from the engine jar")
        ByteArray(0)
    } else {
        stream.use { it.readBytes() }
    }
}

/**
 * Builds the boot payload embedded into the dashboard: the CURRENT
 * health + diag snapshot (so first paint is real data) plus the server
 * wall clock (so the page's own "checked Ns ago" ages are correct even
 * before the first refresh). `<` is escaped in the JSON so no
 * `</script` sequence inside a server-supplied string can break out of
 * the inline script that receives it.
 */
private fun dashboardBootJson(health: HealthResponse, diag: DiagResponse): String {
    fun safe(raw: String): String = raw.replace("<", "\\u003c")
    val healthJson = safe(dashboardJson.encodeToString(HealthResponse.serializer(), health))
    val diagJson = safe(dashboardJson.encodeToString(DiagResponse.serializer(), diag))
    return """{"health":$healthJson,"diag":$diagJson,"nowMillis":${System.currentTimeMillis()}}"""
}

/**
 * Wire format for the watch's big list payloads. JSON stays the default for
 * every endpoint (curl, old watches, and all error paths keep working);
 * a client that lists `application/x-protobuf` in Accept gets the compact
 * binary form instead. The watch decodes by the RESPONSE Content-Type, so
 * a new watch against an old (JSON-only) server still works: it asks, the
 * old server answers JSON, the watch decodes JSON.
 *
 * ACCEPT MUST CARRY A FALLBACK: Ktor's ContentNegotiation answers 406 when
 * Accept names only `application/x-protobuf` (no converter registered for
 * it), which would turn every JSON error response into a 406. Clients send
 * `application/x-protobuf, application/json;q=0.9, wildcard;q=0.1` — the
 * q-values keep JSON eligible everywhere this helper doesn't branch.
 *
 * Deliberately NOT Ktor's ContentNegotiation protobuf converter: explicit
 * branching keeps auth/rate-limit/error responses JSON no matter what a
 * client sends, and keeps this a per-endpoint opt-in. Field numbers live
 * on the DTOs (Models.kt) and must match the watch's mirrors.
 */
private val ProtobufContentType = ContentType("application", "x-protobuf")

@OptIn(ExperimentalSerializationApi::class)
private suspend inline fun <reified T> ApplicationCall.respondNegotiated(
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
private fun ApplicationCall.wantsProtobuf(): Boolean =
    request.header(HttpHeaders.Accept).orEmpty().contains(ProtobufContentType.toString())

@OptIn(ExperimentalSerializationApi::class)
private suspend fun <T> ApplicationCall.respondProtobuf(payload: T, serializer: KSerializer<T>) {
    response.header(HttpHeaders.Vary, HttpHeaders.Accept)
    respondBytes(ProtoBuf.encodeToByteArray(serializer, payload), ProtobufContentType, HttpStatusCode.OK)
}

fun main() {
    // Keep the JDK HttpClient's pooled connections alive between requests.
    // The default is 5s, so the search connection to music.youtube.com was
    // closed between searches and every fresh search paid a cold DNS + TLS
    // handshake (~0.7s on a phone). 60s spans a normal search session, so the
    // second and later searches reuse the warm connection. Must be set before
    // any HttpClient is built (the clients are lazy).
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    val apiKey = System.getenv("WEARSIC_API_KEY")?.trim()?.takeIf { it.isNotEmpty() }
    // Hard opt-in for public exposure: a forgotten key must never silently
    // expose the API (stream proxy, mutable state). Every common truthy
    // spelling counts (1/true/yes, case-insensitive), not only "1".
    if (shouldRefuseOpenStartup(apiKey, envTruthy("WEARSIC_REQUIRE_KEY"))) {
        bootLog.error(
            "WEARSIC_REQUIRE_KEY is set but WEARSIC_API_KEY is missing — " +
                "refusing to start an open server."
        )
        kotlin.system.exitProcess(1)
    }
    // Bind address:
    //  - With a key configured, 0.0.0.0 is the useful default: the watch on
    //    the LAN and a reverse proxy/tunnel must both reach the engine.
    //  - WITHOUT a key the engine is open to anyone who can reach it, so it
    //    binds to loopback unless the operator explicitly opts in to an
    //    unauthenticated LAN exposure (WEARSIC_ALLOW_UNAUTHENTICATED_LAN).
    //  - WEARSIC_HOST always wins when set explicitly.
    val allowUnauthenticatedLan = envTruthy("WEARSIC_ALLOW_UNAUTHENTICATED_LAN")
    val host = resolveBindHost(
        apiKey = apiKey,
        explicitHost = System.getenv("WEARSIC_HOST"),
        allowUnauthenticatedLan = allowUnauthenticatedLan,
    )
    if (apiKey == null) {
        if (host == "127.0.0.1" || host == "::1" || host == "localhost") {
            bootLog.warn(
                "WEARSIC_API_KEY is not set and WEARSIC_ALLOW_UNAUTHENTICATED_LAN is not " +
                    "enabled — binding to $host only (loopback). Set WEARSIC_API_KEY " +
                    "(recommended) or WEARSIC_ALLOW_UNAUTHENTICATED_LAN=1 to expose an " +
                    "open server to the LAN."
            )
        } else {
            bootLog.warn(
                "WEARSIC_API_KEY is not set — the server is OPEN to anyone who can reach " +
                    "it ($host). Fine for private LAN/Tailscale use; REQUIRED for any " +
                    "public/tunnel deployment."
            )
        }
    }
    val dbPath = System.getenv("WEARSIC_DB_PATH") ?: "wearsic.db"
    // Self-healing state (staged engine updates + update.json handoff).
    // WEARSIC_STATE_DIR lets deployments keep it next to the DB by default.
    val stateDir = java.io.File(
        System.getenv("WEARSIC_STATE_DIR")
            ?: File(dbPath).absoluteFile.parentFile?.let { File(it, "wearsic-state").path }
            ?: "wearsic-state"
    )
    val autoUpdate = System.getenv("WEARSIC_AUTO_UPDATE") != "0"

    val database = Database(dbPath)
    YoutubeSession.init(database, stateDir)
    YoutubeSession.initAuthUser(database)
    // Crash capture FIRST so even startup failures are recorded. Files land
    // in <state>/crashes (cap 20); /health reports the count + newest time.
    val crashReporter = CrashReporter(java.io.File(stateDir, "crashes"))
    crashReporter.install()
    // v1.4.4: wipe matches persisted by older, version-blind matcher builds
    // so every song re-matches with the fixed logic once.
    database.clearStaleMatchesOnce("matcher_version_wipe", "1.4.4")
    // Boot housekeeping for the durable stream cache: drop targets whose CDN
    // URLs expired while the process was down, so the first resolve after a
    // restart never streams a known-dead URL.
    runCatching { database.pruneStreamState() }
    // One tuned client for EVERYTHING that talks to the internet
    // (CDN audio proxy, ffmpeg source, engine updater, and the
    // NewPipe downloader): identical tuning (12s/20s timeouts, 20
    // connections), so sharing one pool halves the engine's thread
    // and connection footprint and gives the whole process a single
    // bounded concurrency budget. The default CIO client has NO
    // timeouts — one stalled googlevideo.com connection used to park
    // a server worker forever while the watch spun buffering.
    // keepAliveTime is 60s (was 30s): a watch that skips back and forth
    // inside one song re-requests byte ranges of the SAME CDN URL, so
    // reusing the live connection saves a fresh TLS handshake and a radio
    // wake-up on every seek.
    val proxyClient = HttpClient(CIO) {
        engine {
            maxConnectionsCount = 20
            endpoint.apply {
                maxConnectionsPerRoute = 10
                keepAliveTime = 60_000
                connectAttempts = 2
            }
        }
        install(io.ktor.client.plugins.HttpTimeout) {
            connectTimeoutMillis = 12_000
            requestTimeoutMillis = 20_000
            socketTimeoutMillis = 20_000
        }
        expectSuccess = false
        // Explicit (not just the default): CDN targets answer 302s, and
        // AudioProxy's SSRF guard subscribes to the redirect event — the
        // plugin must be the one following hops for the guard to see them.
        followRedirects = true
    }
    /**
     * DEDICATED CDN STREAMING client (audio proxy + transcoder source
     * feeds) — separate from [proxyClient] because the timeout semantics
     * of streaming are OPPOSITE to everything else:
     *   - requestTimeout INFINITE: a song streamed through one request
     *     runs 30s+; a whole-call cap (the old 20s one) killed the upstream
     *     mid-body, the watch's buffer drained, and playback stopped
     *     silently at the halfway mark of the song.
     *   - The only bound is the socket INACTIVITY watchdog (60s): a
     *     connection that stops delivering bytes entirely is noticed
     *     within a minute; slow-but-alive links never time out.
     *   - connectTimeout 10s: dead hosts fail fast, before buffering.
     * The engine pool mirrors proxyClient so the two clients share the
     * same physical-connection budget rather than doubling it.
     */
    val streamClient = HttpClient(CIO) {
        engine {
            maxConnectionsCount = 20
            endpoint.apply {
                maxConnectionsPerRoute = 10
                keepAliveTime = 60_000
                connectAttempts = 2
            }
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
            // Stall detection, not a total budget: a wedged CDN socket now
            // fails in 12s (was 60s — at 1.5 KB/s that measured as a
            // 2-3 minute "stalls at 192 KiB" hang before reconnect/rotate).
            socketTimeoutMillis = 12_000
        }
        expectSuccess = false
        followRedirects = true
    }
    val healthMeter = ExtractionHealthMeter()
    // YouTube Music metadata + account services are built BEFORE the
    // gateway: the gateway's lean playlist path delegates to the account
    // service's browse (one round trip instead of a full scrape).
    val ytmusic = YTMusicService()
    // Account features (liked songs, home feed, identity) on the SAME
    // YouTube cookie session used for search/playback. Read-only.
    val accountService = YouTubeAccountService(
        // Artist names from recent search rows resolve from the rows
        // themselves (their runs link to the channel) — no extra search.
        artistChannelHint = { name -> ytmusic.cachedArtistChannelId(name) },
    )
    val gateway = YoutubeGateway(
        downloader = NewPipeDownloader(NewPipeDownloader.buildClient()),
        healthMeter = healthMeter,
        // Durable target cache: a restart (engine update, reboot, lmkd kill)
        // must not cold-start every song in the library.
        persistence = database,
        leanPlaylist = { url ->
            accountService.leanPlaylistByUrl(url)?.let { lean ->
                PlaylistTracksResponse(
                    id = lean.browseId,
                    name = lean.name ?: "Playlist",
                    tracks = lean.tracks.map { ytmusic.toTrackDto(it) },
                )
            }
        },
    )
    // Fetch the session visitor id in the background NOW. VISIONOS (the
    // wall-safe lean client) needs it, and paying for it on the first tap
    // forced that tap onto IOS URLs that die at 1 MB — the mid-song stall.
    gateway.warmSession()

    // Detect ffmpeg so songs without native AAC can be converted server-side.
    // Without it those rare songs answer 503 with install guidance instead.
    // Completed transcodes are cached under the state dir (bounded LRU) so
    // repeat plays and ExoPlayer's range requests share one ffmpeg run.
    // Both the proxy and the transcoder pump use streamClient: whole-life
    // song streaming, inactivity-watchdog only.
    val transcoder = Transcoder(streamClient, cacheDir = java.io.File(stateDir, "transcode-cache"))
    if (!transcoder.available) {
        bootLog.warn("ffmpeg not found on PATH — songs YouTube only offers in Opus/WebM " +
            "will return 503. Install it in Termux with: pkg install ffmpeg")
    }

    val audioProxy = AudioProxy(gateway, streamClient, transcoder)

    // Lyrics: LRCLIB through the tuned proxy client (its 20s whole-call
    // timeout is plenty for a single small GET, and it pools connections).
    val lyricsService = LyricsService(LrclibProvider(proxyClient))

    // Self-healing: canary watchdog + engine auto-update pipeline.
    val canary = ExtractionCanary(probe = { gateway.canaryProbe() })
    // The updater gets streamClient, NOT proxyClient: update packages are
    // ~30 MB zip downloads over the slow phone/hotspot/funnel links the
    // self-heal exists for, and proxyClient's whole-call 20s request timeout
    // aborted every real download mid-transfer (the same trap that
    // previously killed song streams). streamClient has NO whole-request
    // budget — its 12s socket-inactivity watchdog still fails fast on truly
    // dead links while slow-but-alive transfers complete.
    val engineUpdater = EngineUpdater(streamClient, stateDir)
    // App self-update source: serves the newest Wear OS APK (a locally placed
    // build, or the newest GitHub release) so the watch can install without
    // adb. Best-effort and independent of the engine updater: a failure only
    // makes /api/app/version report "unavailable".
    val appUpdates = AppUpdateService(streamClient, stateDir)
    // Phone self-update source: the phone APK dropped into <state>/phone/.
    val phoneUpdates = PhoneAppUpdateService(stateDir)
    val appUpdateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    if (System.getenv("WEARSIC_APP_AUTO_FETCH") != "0") {
        appUpdateScope.launch {
            while (isActive) {
                // Download once per release, before a watch asks, so the
                // wrist only pays the LAN/Tailscale transfer.
                runCatching { appUpdates.prefetch() }
                // After a failed discovery/download, retry in 10 min rather
                // than waiting out the full 6 h cadence: interactive checks
                // never re-ask GitHub while a (stale) local APK exists, so
                // one timed-out startup check would otherwise strand the
                // new app release for hours. Success restores the 6 h cadence.
                delay(if (appUpdates.lastError != null) 10 * 60 * 1000L else 6 * 60 * 60 * 1000L)
            }
        }
    }
    val selfHeal = SelfHealOrchestrator(
        healthMeter = healthMeter,
        canary = canary,
        updater = engineUpdater,
        stateDir = stateDir,
        autoUpdate = autoUpdate,
    )
    selfHeal.start()

    // Opt-in listening-history reporting (WEARSIC_SEND_HISTORY=1|dry).
    // Off by default; every send happens on its own worker, never on the
    // audio path. The queue survives restarts in the state dir.
    val historyConfig = HistoryConfig.fromEnv(System.getenv("WEARSIC_SEND_HISTORY"))
    val historyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val historyService = HistoryTrackingService(
        config = historyConfig,
        queue = FileHistoryQueue(
            File(stateDir, "history-queue.jsonl"),
            cap = historyConfig.queueCap,
            ttlMs = historyConfig.queueTtlMs,
        ),
        scope = historyScope,
        resolveTracking = gateway::playbackTracking,
        send = { sendHistoryRequest(it, historyConfig) },
    )
    historyService.start()
    // Persist legacy surrogate -> videoId matches so favorites saved by
    // pre-1.5 builds (old iTunes `it:<id>` ids) still replay after upgrade.
    // Warm-ups have their OWN bucket: they are cheap for the watch
    // (a tiny JSON body) but still trigger an extraction, and they
    // must never consume the playback request's stream permits — a
    // shared bucket was exactly what throttled real playback when the
    // old `bytes=0-0` probe existed. One instance shared by the
    // /api/prewarm endpoint and the background warm loop.
    val prewarmLimiter = RateLimiter(
        permitsPerMinute = 240.0,
        burstCapacity = 60,
    )
    val searchOrchestrator = MetadataSearchOrchestrator(
        ytmusic, gateway,
        prewarmLimiter = prewarmLimiter,
        persistentMatches = object : MetadataSearchOrchestrator.MatchPersistence {
            override fun getMatchedVideoId(surrogateId: String): String? =
                database.getMatchedVideoId(surrogateId)
        },
        warmUpstream = audioProxy::warmUpstream,
        // Only songs that actually need conversion are warmed: an AAC song is
        // passed through untouched and must cost no CPU at all.
        warmTranscode = { videoId, url, mimeType, contentLength ->
            if (transcoder.needsTranscode(mimeType)) transcoder.prefetch(videoId, url, contentLength)
        },
    )

    // Background warms yield to a foreground tap (see AudioProxy/Transcoder
    // foregroundDemand): one supplier, the orchestrator's demand counter.
    audioProxy.foregroundDemand = { searchOrchestrator.foregroundDemand() }
    transcoder.foregroundDemand = { searchOrchestrator.foregroundDemand() }

    // Boot warm-up: favorites are the most-tapped songs on the watch. Their
    // streams resolve here, 30s after boot (never competing with startup),
    // so the first tap on a favorite hits a hot cache. Lean path, no mutex,
    // and foreground playback preempts this work automatically.
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
        delay(30_000)
        runCatching {
            searchOrchestrator.prefetchVideoIds(
                database.listFavorites().take(10).map { it.videoId }
            )
        }
    }

    // Boot warm for the extractor's JS challenge: the first real fetchPage()
    // after a restart pays the player-script download + Rhino compile on the
    // tap path (the 6-28s cold tail in the perf traces). One canary probe
    // ~20s in compiles it in the background instead; the self-heal
    // watchdog's own first check (60s) then reuses the warmed engine.
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
        delay(20_000)
        runCatching { canary.maybeProbe(minIntervalMs = 0) }
    }

    // Ktor's CIO defaults are FRACTIONS OF THE CORE COUNT, which on a phone
    // leaves ~4-5 threads to do the socket I/O for every connection while the
    // engine is proxying a stream, warming CDN targets and feeding ffmpeg. The
    // result is first-byte jitter exactly when the watch is waiting. These are
    // explicit, generous, and cost only stack memory.
    val cores = Runtime.getRuntime().availableProcessors()
    // Assigned right after the engine is built. The AOT training hook below
    // runs INSIDE the engine's start lambda, where neither the engine nor this
    // local is in scope yet — a local val cannot reference itself in its own
    // initializer, hence the indirection.
    var stopEngine: () -> Unit = {}
    val engine = embeddedServer(
        ServerCIO,
        port = port,
        host = host,
    ) {
        module(
            gateway, database, audioProxy, apiKey, searchOrchestrator,
            healthMeter = healthMeter,
            canary = canary,
            engineUpdater = engineUpdater,
            appUpdates = appUpdates,
            phoneUpdates = phoneUpdates,
            crashReporter = crashReporter,
            lyricsService = lyricsService,
            ytmusic = ytmusic,
            accountService = accountService,
            historyService = historyService,
            prewarmLimiter = prewarmLimiter,
            dashboardEnabled = System.getenv("WEARSIC_DASHBOARD") == "1",
            tunnelStateDir = stateDir,
        )
        // Startup banner once the app is actually live (connectors bound),
        // so the log opens with one readable box instead of scattered lines.
        environment.monitor.subscribe(ApplicationStarted) {
            bootLog.info(startupBanner(port, host, dbPath, apiKey != null, transcoder.available))
            // AOT TRAINING RUN (JDK 25+): boot exactly like production, run
            // nothing, then exit normally so `-XX:AOTMode=record` can flush
            // its configuration at VM exit. Recording only captures code that
            // was LOADED, so the value here is the whole cold-start path:
            // config, SQLite, Ktor/CIO, Jackson-style serialization and the
            // extractor classes. Exiting on a separate thread matters: this
            // handler runs inside Ktor's start, and calling stop() from it
            // would deadlock the server it is trying to shut down.
            if (System.getenv("WEARSIC_AOT_TRAIN") == "1") {
                Thread({
                    runCatching { Thread.sleep(1_500) }
                    bootLog.info("AOT training run: startup complete — exiting for the recorder")
                    stopEngine()
                }, "wearsic-aot-train").apply { isDaemon = true }.start()
            }
        }
    }.apply {
        // Ktor 3 removed embeddedServer's `configure` block: the engine
        // configuration is applied here, before start() creates the engine
        // from this same config object. Sizing is explicit, generous, and
        // costs only stack memory.
        engineConfig.connectionGroupSize = cores.coerceIn(2, 8)
        engineConfig.workerGroupSize = (cores * 2).coerceIn(4, 24)
        engineConfig.callGroupSize = (cores * 2).coerceIn(4, 24)
        // The watch makes a burst of requests per song (ranges, prewarms),
        // then nothing until the next one; 45s (the default) tore the
        // keep-alive down between songs and paid a handshake again.
        engineConfig.connectionIdleTimeoutSeconds = 90
        // Graceful shutdown: drain in-flight streams, then release every
        // owned resource. Previously SIGTERM cut streams mid-byte and leaked
        // the SQLite connection, HTTP pools, and watchdog scopes.
        Runtime.getRuntime().addShutdownHook(Thread({
            runCatching { stop(5_000, 10_000) }
            runCatching { selfHeal.stop() }
            runCatching { appUpdateScope.cancel() }
            runCatching { searchOrchestrator.shutdown() }
            runCatching { historyScope.cancel() }
            runCatching { audioProxy.shutdown() }
            runCatching { transcoder.shutdown() }
            runCatching { gateway.shutdown() }
            runCatching { ytmusic.close() }
            runCatching { proxyClient.close() }
            runCatching { streamClient.close() }
            runCatching { database.close() }
        }, "wearsic-shutdown"))
    }

    stopEngine = { runCatching { engine.stop(2_000, 5_000) } }
    engine.start(wait = true)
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

    routing {
        /**
         * One shared snapshot builder for everything that needs the engine
         * self-report: /health (the watch + CLI), and the `/` dashboard
         * (browsers). Before this, only /health assembled it; adding the
         * dashboard would have duplicated every field wiring — and for sure
         * they would have drifted apart.
         */
        fun buildHealthResponse(): HealthResponse {            val extraction = healthMeter?.let {
                ExtractionHealthDto(
                    successCount = it.successCount,
                    failureCount = it.failureCount,
                    failureRatePercent = it.failureRatePercent(),
                    consecutiveFailures = it.consecutiveFailures(),
                    lastError = it.lastError,
                    lastSuccessAtMillis = it.lastSuccessAtMillis,
                    lastFailureAtMillis = it.lastFailureAtMillis,
                )
            }
            val update = engineUpdater?.let {
                val snap = it.updateSnapshot()
                UpdateStatusDto(
                    status = if (snap.staged) "staged" else "idle",
                    latestKnownVersion = it.latestKnownVersion,
                    lastCheckAtMillis = it.lastCheckAtMillis,
                    lastError = it.lastCheckError,
                    stagedVersion = snap.stagedVersion,
                    updateAttempt = snap.attemptCount,
                    rollbackReason = snap.rollbackReason,
                    latestNotes = snap.latestNotes,
                )
            }
            return HealthResponse(
                transcoderAvailable = transcoder.available,
                extraction = extraction,
                canaryHealthy = canary?.lastProbeHealthy,
                update = update,
                crashCount = crashReporter?.crashCount() ?: 0,
                lastCrashAtMillis = crashReporter?.lastCrash()?.atMillis ?: 0,
                upstreamRefusals = UpstreamStats.rangeRefusals.get(),
                latency = LatencyMetrics.snapshot(),
                uptimeMs = (System.nanoTime() - processStartedAtNanos) / 1_000_000L,
            )
        }

        /** /diag snapshot — the percentile + throttle-counters payload. */
        fun diagSnapshot(): DiagResponse = DiagResponse(
            latency = LatencyMetrics.snapshot(),
            upstreamRangeRefusals = UpstreamStats.rangeRefusals.get(),
            upstreamOpenRangeRefusals = UpstreamStats.openRangeRefusals.get(),
            lanAddress = lanAddress(),
        )

        // /health = LIVENESS ("is the process alive?"). Public, cheap,
        // secret-free. /ready answers "can it serve music right now?".
        // When a key IS configured, an unauthenticated caller only gets the
        // minimal liveness answer: extraction errors, update state, crash
        // counts and the transcoder/canary details are diagnostics, not
        // liveness, and belong behind the key like /diag.
        get("/health") {
            if (apiKey != null && !call.hasValidApiKey(apiKey)) {
                call.respond(LivenessResponse())
                return@get
            }
            call.respond(buildHealthResponse())
        }

        // The flagship status page: open the engine's address in any
        // browser and see readiness, extraction health, the update state
        // and live latency percentiles rendered from the CURRENT snapshot
        // (embedded once at first paint) that then self-refreshes over
        // /health + /diag. The page embeds operational diagnostics, so when
        // an API key is configured it is gated exactly like /diag; with no
        // key (private/open deployment) it stays public. Never cached.
        get("/") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            // The web dashboard is opt-in (WEARSIC_DASHBOARD=1): a personal
            // server should not host a web UI by default. /setup (cookie
            // paste) and all APIs are unaffected.
            if (!dashboardEnabled) {
                call.respond(
                    HttpStatusCode.NotFound,
                    ErrorResponse("Dashboard is disabled — set WEARSIC_DASHBOARD=1 and restart to enable"),
                )
                return@get
            }
            if (apiKey != null && !call.hasValidApiKey(apiKey)) {
                call.respond(HttpStatusCode.Unauthorized, ErrorResponse("Missing or invalid API key"))
                return@get
            }
            val html = dashboardHtml
            if (html.isEmpty()) {
                call.respond(
                    HttpStatusCode.OK,
                    ErrorResponse("Dashboard unavailable: web/index.html missing from this build"),
                )
                return@get
            }
            call.respondBytes(
                html
                    .toString(Charsets.UTF_8)
                    .replace(DASHBOARD_BOOT_TOKEN, dashboardBootJson(buildHealthResponse(), diagSnapshot()))
                    .toByteArray(Charsets.UTF_8),
                ContentType.Text.Html,
            )
        }

        // /setup — paste a YouTube Music cookie (bare value or full header
        // block) to unlock liked songs and the account home feed. The page is
        // static HTML; every action it performs is API-key gated.
        get("/setup") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val html = setupHtml
            if (html.isEmpty()) {
                call.respond(
                    HttpStatusCode.OK,
                    ErrorResponse("Setup page unavailable: web/setup.html missing from this build"),
                )
                return@get
            }
            call.respondBytes(html, ContentType.Text.Html)
        }

        // /setup/status — which wizard steps are done (booleans only, no
        // secrets), so the setup page can light up its checklist without
        // needing the API key entered first.
        get("/setup/status") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(
                SetupStatusResponse(
                    apiKeyConfigured = apiKey != null,
                    cookieConfigured = YoutubeSession.hasCookie(),
                    transcoderAvailable = transcoder.available,
                )
            )
        }

        // /diag — the same percentiles as /health plus the counters that
        // explain them. Verbose diagnostics are gated behind the API key
        // whenever one is configured (the dashboard at "/" follows the same
        // rule); with no key the server is a trusted private deployment.
        get("/diag") {
            if (apiKey != null && !call.hasValidApiKey(apiKey)) {
                call.respond(HttpStatusCode.Unauthorized, ErrorResponse("Missing or invalid API key"))
                return@get
            }
            call.respond(diagSnapshot())
        }

        // /ready = READINESS ("can Wearsic serve music right now?"). The
        // deeper counterpart to /health, used by `wearsic doctor` and
        // monitoring. Deliberately cheap (one indexed DB probe, in-memory
        // counters — no network, no extraction) and exposes NO secrets.
        // With an API key configured, an unauthenticated caller gets only the
        // ready boolean: the database/extractor/transcoder breakdown is
        // diagnostics and is reserved for authenticated requests.
        get("/ready") {
            val databaseOk = dbCall { database.ping() }
            // Same threshold as the self-heal watchdog: a sustained
            // consecutive-failure streak means the extraction engine is
            // broken and an update is (or should be) in flight.
            val extractorOk = healthMeter == null ||
                healthMeter.consecutiveFailures() < SelfHealOrchestrator.FAILURE_TRIGGER
            val transcoderOk = transcoder.available
            if (apiKey != null && !call.hasValidApiKey(apiKey)) {
                call.respond(ReadyLivenessResponse(ready = databaseOk && extractorOk))
                return@get
            }
            call.respond(
                ReadyResponse(
                    ready = databaseOk && extractorOk,
                    database = databaseOk,
                    extractor = extractorOk,
                    transcoder = transcoderOk,
                )
            )
        }

        // Listening-history events from the watch. These live outside
        // /api/* only to keep the documented /history/* paths, so the same
        // shared-secret auth is applied here explicitly.
        if (historyService != null) {
            route("/history") {
                val historyAuthLimiter = RateLimiter(permitsPerMinute = 30.0, burstCapacity = 10)
                intercept(ApplicationCallPipeline.Plugins) {
                    // Ktor 3 executes route-scoped Plugins-phase interceptors
                    // for ALL routes (verified against 3.6.2: /ready and
                    // /health were 401-ing through this guard), so scope by
                    // path explicitly — this block must only ever run for
                    // /history/*.
                    if (!call.request.path().startsWith("/history")) return@intercept
                    if (apiKey != null) {
                        val provided = providedApiKey(
                            call.request.headers["X-Wearsic-Key"],
                            call.request.headers["Authorization"],
                        )
                        val ok = provided != null && MessageDigest.isEqual(
                            provided.toByteArray(Charsets.UTF_8),
                            apiKey.toByteArray(Charsets.UTF_8),
                        )
                        if (!ok) {
                            val peer = call.authPeerKey()
                            if (!historyAuthLimiter.tryAcquire(peer)) {
                                call.response.header(
                                    "Retry-After",
                                    historyAuthLimiter.retryAfterSeconds(peer).toString(),
                                )
                                call.respond(
                                    HttpStatusCode.TooManyRequests,
                                    ErrorResponse("Too many failed auth attempts — slow down and retry shortly"),
                                )
                            } else {
                                call.respond(HttpStatusCode.Unauthorized, ErrorResponse("Missing or invalid API key"))
                            }
                            finish()
                        }
                    }
                }
                // Event bursts are small (a handful per song); this only
                // stops a runaway client.
                val historyLimiter = RateLimiter(permitsPerMinute = 120.0, burstCapacity = 60)
                post("/start") {
                    if (!call.checkRateLimited(historyLimiter, apiKey, "Too many history events")) return@post
                    val req = call.receive<HistoryStartRequest>()
                    call.respond(historyService.onStart(req.videoId, req.lengthSec))
                }
                post("/progress") {
                    if (!call.checkRateLimited(historyLimiter, apiKey, "Too many history events")) return@post
                    val req = call.receive<HistoryProgressRequest>()
                    call.respond(historyService.onProgress(req.videoId, req.positionSec, req.state))
                }
                post("/end") {
                    if (!call.checkRateLimited(historyLimiter, apiKey, "Too many history events")) return@post
                    val req = call.receive<HistoryEndRequest>()
                    call.respond(historyService.onEnd(req.videoId, req.positionSec, req.reason))
                }
                get("/status") {
                    call.respond(historyService.status())
                }
            }
        }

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
                if (!call.request.path().startsWith("/api")) return@intercept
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

            // Front-door self-test. `wearsic cloudflare verify` fetches this
            // THROUGH the permanent workers.dev address, so one request
            // proves the pieces that decide whether playback survives the
            // proxy: the API key reaches the engine, Range is forwarded,
            // the engine answers 206 + Content-Range, and the body arrives
            // intact. It is deterministic and needs no YouTube extraction.
            // 64 KiB is enough to be a real stream and small enough to be
            // instant. No user data, no secrets.
            get("/frontdoor/probe") {
                val size = FRONT_DOOR_PROBE_BYTES
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val payload = ByteArray(size) { ((it * 31 + 7) and 0xFF).toByte() }
                val range = call.request.header(HttpHeaders.Range)
                val parsed = parseProbeRange(range, size)
                if (range != null && parsed == null) {
                    call.response.header(HttpHeaders.ContentRange, "bytes */$size")
                    call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
                    return@get
                }
                call.response.header(HttpHeaders.AcceptRanges, "bytes")
                if (parsed == null) {
                    call.respondBytes(payload, ContentType.Application.OctetStream)
                } else {
                    val (start, end) = parsed
                    call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$size")
                    call.respondBytes(
                        payload.copyOfRange(start, end + 1),
                        ContentType.Application.OctetStream,
                        HttpStatusCode.PartialContent,
                    )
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

            // --- Wear OS app self-update -----------------------------------
            // The watch asks what build this server can offer, then downloads
            // `/api/app/download` and hands the file to the system package
            // installer. Both routes sit behind the normal /api key check and
            // serve only files chosen by AppUpdateService — never a path from
            // the request.
            get("/app/version") {
                val service = appUpdates
                if (service == null) {
                    call.respond(
                        AppUpdateResponse(
                            available = false,
                            error = "This server build has no app-update endpoint",
                        )
                    )
                    return@get
                }
                val release = service.latest()
                if (release == null) {
                    call.respond(
                        AppUpdateResponse(
                            available = false,
                            error = service.lastError ?: "No app update is available yet",
                        )
                    )
                    return@get
                }
                // Warm the phone's copy while the user reads the size and
                // decides: the watch's own download then comes straight off
                // this machine instead of waiting on GitHub. Serialized by
                // AppUpdateService.downloadLock, so repeated checks coalesce.
                if (release.remoteUrl != null && !release.file.isFile) {
                    call.application.launch { runCatching { service.resolve() } }
                }
                call.respond(
                    AppUpdateResponse(
                        available = true,
                        versionName = release.versionName,
                        versionCode = release.versionCode,
                        sizeBytes = release.sizeBytes,
                        sha256 = release.sha256,
                        notes = release.notes,
                    )
                )
            }

            get("/app/download") {
                val service = appUpdates
                if (service == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("App updates are not available in this build"))
                    return@get
                }
                val release = service.resolve()
                if (release == null) {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(service.lastError ?: "No app update is available yet"),
                    )
                    return@get
                }
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    "attachment; filename=\"Wearsic-v${release.versionName}.apk\"",
                )
                call.response.header("X-Wearsic-Sha256", release.sha256)
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(
                    io.ktor.server.http.content.LocalFileContent(
                        release.file,
                        ContentType("application", "vnd.android.package-archive"),
                    )
                )
            }

            // Unified update view for the phone's Update Center: server,
            // watch and phone in one key-gated round trip. Every artifact is
            // still verified individually (SHA-256, then Android's APK
            // signature check at install time).
            get("/updates/manifest") {
                val watch = appUpdates?.latest()
                val phone = phoneUpdates?.latest()
                call.respond(
                    UpdateManifestResponse(
                        serverVersion = ServerVersion.VERSION,
                        generatedAtMillis = System.currentTimeMillis(),
                        watch = UpdateArtifactDto(
                            available = watch != null,
                            versionName = watch?.versionName,
                            versionCode = watch?.versionCode ?: 0,
                            sizeBytes = watch?.sizeBytes ?: 0,
                            sha256 = watch?.sha256,
                            notes = watch?.notes,
                            downloadPath = if (watch != null) "/api/app/download" else null,
                            error = if (watch == null) {
                                appUpdates?.lastError ?: "No watch build is available yet"
                            } else null,
                        ),
                        phone = UpdateArtifactDto(
                            available = phone != null,
                            versionName = phone?.versionName,
                            versionCode = phone?.versionCode ?: 0,
                            sizeBytes = phone?.sizeBytes ?: 0,
                            sha256 = phone?.sha256,
                            notes = phone?.notes,
                            downloadPath = if (phone != null) "/api/updates/phone/download" else null,
                            error = if (phone == null) {
                                phoneUpdates?.lastError ?: "No phone build is available yet"
                            } else null,
                        ),
                    )
                )
            }

            get("/updates/phone/download") {
                val release = phoneUpdates?.latest()
                if (release == null) {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse(phoneUpdates?.lastError ?: "No phone update is available yet"),
                    )
                    return@get
                }
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    "attachment; filename=\"Wearsic-phone-v${release.versionName}.apk\"",
                )
                call.response.header("X-Wearsic-Sha256", release.sha256)
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(
                    io.ktor.server.http.content.LocalFileContent(
                        release.file,
                        ContentType("application", "vnd.android.package-archive"),
                    )
                )
            }

            // Tunnel address advertised by the `wearsic cloudflare` CLI. The
            // phone's remote-access card reads it after connecting, so the
            // watch gets the public profile without retyping a URL. `url` is
            // the permanent Worker address when one is deployed; `origin` is
            // the current Quick Tunnel hostname (random per restart).
            get("/tunnel") {
                val stateFile = tunnelStateDir?.let { java.io.File(it, "cloudflare.json") }
                val obj = runCatching {
                    stateFile?.takeIf { it.isFile }?.readText()?.let { raw ->
                        kotlinx.serialization.json.Json.parseToJsonElement(raw)
                            as? kotlinx.serialization.json.JsonObject
                    }
                }.getOrNull()
                fun field(name: String): String? =
                    (obj?.get(name) as? kotlinx.serialization.json.JsonPrimitive)
                        ?.takeIf { it.isString }
                        ?.content
                        ?.takeIf { it.isNotBlank() }
                // `updated_at` is written as a JSON number (epoch seconds),
                // unlike the quoted string fields above.
                val updatedSeconds = (obj?.get("updated_at") as? kotlinx.serialization.json.JsonPrimitive)
                    ?.content
                    ?.toLongOrNull()
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(
                    TunnelStatusResponse(
                        url = field("url"),
                        origin = field("origin"),
                        worker = field("worker"),
                        status = field("status"),
                        updatedAtMillis = updatedSeconds?.times(1000L) ?: 0L,
                    )
                )
            }

            get("/stream/{videoId}") {
                val requestedId = call.parameters["videoId"]!!
                if (!call.checkRateLimited(streamLimiter, apiKey, "Too many stream requests; slow down and retry shortly")) {
                    return@get
                }
                // YTM search ids are already real YouTube videoIds -
                // usually stream-prefetched at search time. Legacy `it:<id>`
                // ids from pre-1.5 builds resolve via the persisted match
                // store. Real YouTube ids (related/playlist) pass through.
                val realVideoId = searchOrchestrator.resolveStreamVideoId(requestedId)
                if (realVideoId == null) {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse("Could not match '$requestedId' to a playable source")
                    )
                    return@get
                }
                searchOrchestrator.withForegroundPlayback {
                    audioProxy.handle(call, realVideoId)
                }
            }

            // Resolve a track ahead of playback WITHOUT streaming audio. The
            // watch calls this on tap and for the next queue item (replacing
            // the old `Range: bytes=0-0` stream probe, which relayed a whole
            // song over Tailscale Funnel before noticing the client left).
            get("/prewarm/{videoId}") {
                val requestedId = call.parameters["videoId"]!!
                if (!call.checkRateLimited(prewarmLimiter, apiKey, "Too many warm-up requests; slow down and retry shortly")) {
                    return@get
                }
                if (searchOrchestrator.prewarm(requestedId)) {
                    call.respond(PrewarmResponse(ready = true))
                } else {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse("Could not match '$requestedId' to a playable source")
                    )
                }
            }

            get("/search") {
                if (!call.checkRateLimited(metaLimiter, apiKey, "Too many search requests; slow down and retry shortly")) {
                    return@get
                }
                val q = call.request.queryParameters["q"].orEmpty()
                // "Show more" paging: first page 15, each later page fetches
                // the next window via offset. Clamped server-side — a huge
                // limit would serialize dozens of slow metadata fetches
                // behind one request.
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 25) ?: 15
                val offset = call.request.queryParameters["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val tracks = searchOrchestrator.search(q, limit, offset)
                // Rapid-retap insurance: a user who taps result 1 then
                // immediately jumps to result 2/3/4/5 should hit a HOT stream
                // cache, not a cold extraction. Warms top-5 in the background
                // (lean-only, sequential, yields to a foreground tap).
                searchOrchestrator.prefetchVideoIds(tracks.take(5).map { it.videoId }, max = 5)
                // Speculative artist warm: if one artist clearly owns this
                // page and these very rows linked its channel, fetch that
                // artist page in the background (yielding to foreground
                // playback) so a follow-up "open artist" tap is a cache hit
                // instead of a ~2s cold load. Keyed by channel id — the
                // artist route canonicalizes name keys to the same id, so
                // both open styles share this one load (single-flight).
                dominantArtistName(tracks)?.let { artistName ->
                    val channelId = ytmusic.cachedArtistChannelId(artistName)
                    if (channelId != null) {
                        backgroundScope.launch {
                            kotlinx.coroutines.delay(600)
                            if (searchOrchestrator.foregroundDemand() == 0) {
                                bootLog.info("speculative artist warm: {}", artistName)
                                runCatching {
                                    artistCache.getOrLoadStale("$channelId|100", ARTIST_TTL_MS, backgroundScope) {
                                        CachedArtist(accountService.artistPage(channelId, 100))
                                    }
                                }
                            }
                        }
                    }
                }
                call.respondNegotiated(SearchResponse(tracks), SearchResponse.serializer())
            }

            get("/suggestions") {
                if (!call.checkRateLimited(metaLimiter, apiKey, "Too many suggestion requests; slow down and retry shortly")) {
                    return@get
                }
                val q = call.request.queryParameters["q"].orEmpty()
                call.respond(
                    SuggestionsResponse(
                        LatencyMetrics.time("suggestions.total") {
                            suggestionsCache.getOrLoad(q.trim(), SUGGESTIONS_TTL_MS) {
                                gateway.suggestions(q)
                            }
                        }
                    )
                )
            }

            get("/related/{videoId}") {
                if (!call.checkRateLimited(metaLimiter, apiKey, "Too many related requests; slow down and retry shortly")) {
                    return@get
                }
                val requestedId = call.parameters["videoId"]!!
                // RADIO: search ids are already real videoIds; legacy `it:`
                // ids resolve via the match store first.
                val realVideoId = searchOrchestrator.resolveStreamVideoId(requestedId)
                if (realVideoId == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Could not match '$requestedId' to a playable source"))
                    return@get
                }
                // Artist/title hints let the server rank same-artist tracks
                // first and drop off-artist junk once enough strong matches
                // exist (the queue/radio accuracy fix).
                val hintArtist = call.request.queryParameters["artist"]?.trim()?.takeIf { it.isNotEmpty() }
                val hintTitle = call.request.queryParameters["title"]?.trim()?.takeIf { it.isNotEmpty() }
                val relatedKey = buildString {
                    append(realVideoId)
                    if (hintArtist != null) append('|').append(hintArtist.lowercase())
                    if (hintTitle != null) append('|').append(hintTitle.lowercase())
                }
                val related = LatencyMetrics.time("related.total") {
                    relatedCache.getOrLoad(relatedKey, RELATED_TTL_MS) {
                        gateway.relatedWithHints(realVideoId, hintArtist, hintTitle)
                    }
                }
                // Radio plays its top results back-to-back: warm the first few
                // streams so the hand-off between songs is instant.
                searchOrchestrator.prefetchVideoIds(related.take(3).map { it.videoId })
                call.respondNegotiated(RelatedResponse(related), RelatedResponse.serializer())
            }

            get("/search/albums") {
                if (!call.checkRateLimited(metaLimiter, apiKey, "Too many album-search requests; slow down and retry shortly")) {
                    return@get
                }
                val q = call.request.queryParameters["q"].orEmpty()
                val albums = LatencyMetrics.time("albums.search.total") {
                    albumSearchCache.getOrLoad(q.trim(), ALBUM_SEARCH_TTL_MS) {
                        gateway.searchAlbums(q)
                    }
                }
                // JSON contract is a bare AlbumDto array; the Protobuf form
                // needs a message root, so it wraps (see AlbumSearchResponse).
                if (call.wantsProtobuf()) {
                    call.respondProtobuf(AlbumSearchResponse(albums), AlbumSearchResponse.serializer())
                } else {
                    call.respond(albums)
                }
            }

            // The watch's player disc: "open the album for this song". The
            // client sends what it already knows (videoId + title + artist) —
            // no extraction here, just a pinned song search + album resolve.
            get("/albums/resolve") {
                if (!call.checkRateLimited(metaLimiter, apiKey, "Too many album-resolve requests; slow down and retry shortly")) {
                    return@get
                }
                val videoId = call.request.queryParameters["v"].orEmpty()
                if (!YoutubeGateway.VIDEO_ID_RE.matches(videoId)) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid video id"))
                    return@get
                }
                val title = call.request.queryParameters["t"].orEmpty().trim()
                val artist = call.request.queryParameters["a"].orEmpty().trim()
                val durationMs = call.request.queryParameters["d"]?.toLongOrNull() ?: 0L
                call.respond(AlbumResolveResponse(searchOrchestrator.resolveAlbum(videoId, title, artist, durationMs)))
            }

            // Cache administration: sizes only, never keys/values. Clearing
            // is the operator's escape hatch after a deploys that changes
            // ranking/metadata shapes, or when upstream data looks stuck.
            // In-memory metadata caches only — transcoded-audio files on
            // disk are untouched. Behind the /api key check like every
            // other route in this block; the clear is rate-limited because
            // each flush forces fresh upstream extraction work.
            get("/cache/status") {
                call.respond(
                    CacheStatusResponse(
                        caches = cacheHandles.mapValues { (_, handle) ->
                            CacheStatDto(size = handle.size, maxSize = handle.maxSize)
                        }
                    )
                )
            }
            post("/cache/clear") {
                if (!call.checkRateLimited(cacheAdminLimiter, apiKey, "Too many cache flushes; slow down and retry shortly")) {
                    return@post
                }
                val name = call.request.queryParameters["name"]?.trim()?.takeIf { it.isNotEmpty() }
                if (name == null) {
                    val cleared = cacheHandles.mapValues { (_, handle) -> handle.clear() }
                    call.respond(CacheClearResponse(cleared = cleared, total = cleared.values.sum()))
                } else {
                    val handle = cacheHandles[name]
                    if (handle == null) {
                        call.respond(
                            HttpStatusCode.BadRequest,
                            ErrorResponse(
                                "Unknown cache '$name' — valid caches: " +
                                    cacheHandles.keys.sorted().joinToString(", ")
                            ),
                        )
                        return@post
                    }
                    val removed = handle.clear()
                    call.respond(CacheClearResponse(cleared = mapOf(name to removed), total = removed))
                }
            }

            // ---- Phone-app control: "Fix server" ----
            // Triggers the same signed check+stage the self-heal orchestrator
            // would run, on demand, so the phone can repair an external
            // server without shell access. The supervisor applies a staged
            // update on its next restart; nothing here bypasses signature
            // verification (EngineUpdater rejects unsigned packages).
            post("/admin/engine/update") {
                if (!call.checkRateLimited(cacheAdminLimiter, apiKey, "Too many update checks; slow down and retry shortly")) {
                    return@post
                }
                val updater = engineUpdater
                if (updater == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Engine updates are not available in this build"))
                    return@post
                }
                val update = updater.checkForUpdate()
                if (update == null) {
                    call.respond(
                        EngineUpdateResponse(
                            available = false,
                            error = updater.lastCheckError ?: "Already up to date",
                            latestKnownVersion = updater.latestKnownVersion,
                        )
                    )
                    return@post
                }
                val staged = updater.downloadAndStage(update)
                call.respond(
                    EngineUpdateResponse(
                        available = true,
                        version = update.version,
                        staged = staged != null,
                        notes = update.notes,
                        latestKnownVersion = updater.latestKnownVersion,
                        error = if (staged == null) updater.lastCheckError ?: "Staging failed (see server log)" else null,
                    )
                )
            }

            // Synced/plain lyrics for the player's scroll-up lyrics view. The
            // watch sends what it already has (no server-side metadata fetch);
            // the service handles provider lookup + LRC shaping + caching.
            get("/lyrics") {
                if (!call.checkRateLimited(metaLimiter, apiKey, "Too many lyrics requests; slow down and retry shortly")) {
                    return@get
                }
                val videoId = call.request.queryParameters["v"].orEmpty()
                val title = call.request.queryParameters["t"].orEmpty().trim()
                val artist = call.request.queryParameters["a"].orEmpty().trim()
                val durationMs = call.request.queryParameters["d"]?.toLongOrNull() ?: 0L
                if (!YoutubeGateway.VIDEO_ID_RE.matches(videoId) || (title.isEmpty() && artist.isEmpty())) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Missing or invalid track info"))
                    return@get
                }
                call.respond(lyricsService.lyrics(LyricsQuery(videoId, title, artist, durationMs)))
            }

            // Line-preserving lyrics translation for the watch's translate
            // toggle. Timestamps never cross the wire — only display text —
            // so synced highlighting stays aligned on the watch.
            post("/lyrics/translate") {
                if (!call.checkRateLimited(metaLimiter, apiKey, "Too many translation requests; slow down and retry shortly")) {
                    return@post
                }
                val req = call.receive<LyricsTranslateRequest>()
                if (req.lines.isEmpty() || req.targetLang.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Missing lines or target language"))
                    return@post
                }
                // Bound the translator's work: a keyed client could otherwise
                // force unbounded provider spend/memory with one giant body.
                // Generous vs. any real song (~100 lines), tight vs. abuse.
                if (req.lines.size > MAX_TRANSLATE_LINES ||
                    req.lines.any { it.length > MAX_TRANSLATE_LINE_CHARS }
                ) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Lyrics payload too large"))
                    return@post
                }
                val translated = try {
                    lyricsTranslator.translate(req.lines, req.sourceLang, req.targetLang)
                } catch (e: IllegalArgumentException) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse(e.message ?: "Invalid translation request"))
                    return@post
                } catch (e: java.io.IOException) {
                    // Log the failure shape (never the lyric text itself) so
                    // provider breakage is diagnosable from the server log.
                    call.application.log.warn(
                        "Lyrics translation failed ({} -> {}, {} lines): {}",
                        req.sourceLang, req.targetLang, req.lines.size, e.message,
                    )
                    call.respond(HttpStatusCode.BadGateway, ErrorResponse("Translation unavailable"))
                    return@post
                }
                call.respond(LyricsTranslateResponse(lines = translated, targetLang = req.targetLang))
            }

            // EBU R128 loudness: stored measurement → gain for the watch's
            // LoudnessEnhancer. Unknown tracks 404 while a background
            // measurement runs (lean resolve + capped ffmpeg analysis,
            // yielding to foreground playback); the next ask succeeds and
            // the row is cached in SQLite forever.
            get("/loudness/{videoId}") {
                if (!call.checkRateLimited(metaLimiter, apiKey, "Too many loudness requests; slow down and retry shortly")) {
                    return@get
                }
                val videoId = call.parameters["videoId"]!!
                if (!YoutubeGateway.VIDEO_ID_RE.matches(videoId)) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid video id"))
                    return@get
                }
                val stored = dbCall { database.getLoudness(videoId) }
                if (stored != null) {
                    call.respond(
                        LoudnessResponse(
                            videoId = videoId,
                            integratedLufs = stored.integratedLufs,
                            truePeakDb = stored.truePeakDb,
                            gainDb = stored.gainDb,
                        )
                    )
                    return@get
                }
                backgroundScope.launch {
                    runCatching {
                        if (searchOrchestrator.foregroundDemand() > 0) return@runCatching
                        val target = gateway.streamTarget(videoId, allowExtraction = false) ?: return@runCatching
                        val measurement = loudnessAnalyzer.measure(target.url) ?: return@runCatching
                        val gain = measurement.gainDb()
                        dbCall {
                            database.putLoudness(
                                videoId,
                                LoudnessEntry(
                                    integratedLufs = measurement.integratedLufs,
                                    truePeakDb = measurement.truePeakDb,
                                    gainDb = gain,
                                    measuredAtMillis = System.currentTimeMillis(),
                                ),
                            )
                        }
                        bootLog.info(
                            "loudness {}: {} LUFS, TP {} dB, gain {} dB",
                            videoId, measurement.integratedLufs, measurement.truePeakDb, gain,
                        )
                    }
                }
                call.respond(HttpStatusCode.NotFound, ErrorResponse("Loudness not measured yet"))
            }

            post("/recommendations") {
                if (!call.checkRateLimited(metaLimiter, apiKey, "Too many recommendation requests; slow down and retry shortly")) {
                    return@post
                }
                val req = call.receive<RecommendationsRequest>()
                val seeds = req.seedTrackIds.filter { it.isNotBlank() }.distinct().take(RecommendationEngine.MAX_SEEDS)
                if (seeds.isEmpty()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("No seed tracks provided"))
                    return@post
                }
                val artists = req.topArtists.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
                val genres = req.genres.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().take(5)
                // Never recommend something the user already has (server-side
                // favorites + the watch's own local favorites).
                val excluded = req.excludeTrackIds.filter { it.isNotBlank() }.toSet() +
                    dbCall { database.listFavorites().map { it.videoId } }

                // "Show more" asks for a larger candidate set (limit) — the
                // cache key includes it so a bigger request rebuilds instead
                // of returning the same 25 tracks forever.
                val requestedLimit = if (req.limit > 0) req.limit.coerceAtMost(100) else RecommendationEngine.DEFAULT_LIMIT

                // Freshness: a user hitting refresh (or "Show more") expects
                // DIFFERENT songs, but the engine's cache is keyed only by
                // seeds+artists+limit, so every call returned the same list.
                // We rotate the seed ORDER per request: a different seed order
                // pulls the related pools in a different order, and the scored
                // candidate list differs, giving genuinely different picks on
                // each refresh. The rotation is deterministic per (seeds,
                // artists, limit, refreshCount) so any one client is stable
                // between refreshes — no builder drift.
                val refreshNonce = req.refreshNonce.takeIf { it >= 0 } ?: 0
                val rotatedSeeds = if (refreshNonce > 0 && seeds.size > 1) {
                    val shift = refreshNonce % seeds.size
                    seeds.drop(shift) + seeds.take(shift)
                } else seeds

                // The exclude set is part of the key: "Show more" excludes
                // the ids it already displayed, and a key without them would
                // serve the cached pre-exclusion list (same songs forever).
                val excludeSig = excluded.sorted().joinToString(",").hashCode()
                val key = recommendationCache.signature(rotatedSeeds, artists) +
                    ":${requestedLimit}:r${refreshNonce}:g${genres.sorted().joinToString(",")}:x$excludeSig"
                val tracks = recommendationCache.get(key) ?: run {
                    val built = recommendationEngine.build(
                        RecommendationEngine.Seeds(rotatedSeeds, artists, excluded, genres),
                        limit = requestedLimit
                    )
                    recommendationCache.put(key, built)
                    built
                }

                // Optional AI re-rank: only on an explicit user refresh (the
                // watch increments refreshNonce) — automatic loads never spend
                // provider rate. Reorders (never injects) the candidate pool.
                val finalTracks = aiReRanker.rerank(
                    tracks, rotatedSeeds, artists, genres,
                    force = refreshNonce > 0,
                )

                // Warm the top picks so tapping one is instant.
                searchOrchestrator.prefetchVideoIds(finalTracks.take(3).map { it.videoId })
                call.respondNegotiated(RecommendationsResponse(finalTracks), RecommendationsResponse.serializer())
            }

            post("/mood") {
                if (!call.checkRateLimited(metaLimiter, apiKey, "Too many mood requests; slow down and retry shortly")) {
                    return@post
                }
                val req = call.receive<MoodRequest>()
                val mood = moodEngine.knownMood(req.mood)
                if (mood == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse("Unknown mood '${req.mood}' — try one of: chill, pop, workout, jazz, focus, throwbacks, party")
                    )
                    return@post
                }
                val seeds = req.seedTrackIds.filter { it.isNotBlank() }.distinct().take(MoodEngine.MAX_SEEDS)
                val excluded = req.excludeTrackIds.filter { it.isNotBlank() }.toSet() +
                    dbCall { database.listFavorites().map { it.videoId } }
                val key = "$mood|${seeds.sorted().joinToString("|")}|${excluded.sorted().take(40).joinToString("|")}"
                val tracks = moodCache.getOrLoad(key, MOOD_TTL_MS) {
                    moodEngine.build(MoodEngine.MoodSeeds(mood, seeds, excluded))
                }
                searchOrchestrator.prefetchVideoIds(tracks.take(3).map { it.videoId })
                call.respondNegotiated(MoodResponse(mood = mood, results = tracks), MoodResponse.serializer())
            }

            get("/playlist") {
                if (!call.checkRateLimited(metaLimiter, apiKey, "Too many playlist requests; slow down and retry shortly")) {
                    return@get
                }
                val url = call.request.queryParameters["url"]
                if (url.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Missing 'url' query parameter"))
                    return@get
                }
                // SSRF guard: attacker input becomes a fetch target, so only
                // YouTube origins are ever resolved. Everything else is 400.
                if (!isYouTubeUrl(url)) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Only YouTube playlist URLs are accepted"))
                    return@get
                }
                val result = LatencyMetrics.time("playlist.total") { gateway.playlistByUrl(url) }
                if (result == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Could not resolve playlist"))
                } else {
                    // Albums/playlists are played top-down: warm the first
                    // tracks' streams while the watch renders the list, so
                    // the tap on track 1 hits a hot cache instead of queueing
                    // a cold extraction (the single biggest play-latency win).
                    searchOrchestrator.prefetchVideoIds(result.tracks.map { it.videoId }, max = 25)
                    call.respondNegotiated(result, PlaylistTracksResponse.serializer())
                }
            }

            // ---- Favorites ----
            get("/favorites") {
                call.respond(dbCall { database.listFavorites() })
            }
            post("/favorites") {
                // Open-mode (no API key configured) mutations share the metadata
                // limiter: a keyed deployment is authenticated, an open one
                // otherwise has no throttle on writes at all. Keyed traffic is
                // untouched so bulk favorite-sync is never throttled.
                if (apiKey == null && !call.checkRateLimited(metaLimiter, apiKey, "Too many write requests; slow down and retry shortly")) {
                    return@post
                }
                val track = call.receive<TrackDto>()
                dbCall { database.addFavorite(track) }
                call.respond(HttpStatusCode.Created, track)
            }
            delete("/favorites/{videoId}") {
                // Open-mode (no API key configured) mutations share the metadata
                // limiter: a keyed deployment is authenticated, an open one
                // otherwise has no throttle on writes at all. Keyed traffic is
                // untouched so bulk favorite-sync is never throttled.
                if (apiKey == null && !call.checkRateLimited(metaLimiter, apiKey, "Too many write requests; slow down and retry shortly")) {
                    return@delete
                }
                dbCall { database.removeFavorite(call.parameters["videoId"]!!) }
                call.respond(HttpStatusCode.NoContent)
            }

            // ---- Playlists ----
            get("/playlists") {
                call.respond(dbCall { database.listPlaylists() })
            }
            post("/playlists") {
                // Open-mode (no API key configured) mutations share the metadata
                // limiter: a keyed deployment is authenticated, an open one
                // otherwise has no throttle on writes at all. Keyed traffic is
                // untouched so bulk favorite-sync is never throttled.
                if (apiKey == null && !call.checkRateLimited(metaLimiter, apiKey, "Too many write requests; slow down and retry shortly")) {
                    return@post
                }
                val req = call.receive<CreatePlaylistRequest>()
                call.respond(HttpStatusCode.Created, dbCall { database.createPlaylist(req.name) })
            }
            patch("/playlists/{id}") {
                // Open-mode mutations share the metadata limiter (same rule
                // as create/delete-track above).
                if (apiKey == null && !call.checkRateLimited(metaLimiter, apiKey, "Too many write requests; slow down and retry shortly")) {
                    return@patch
                }
                val id = call.parameters["id"]!!
                val name = runCatching { call.receive<RenamePlaylistRequest>().name }
                    .getOrNull()?.trim()?.take(80)
                if (name.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Playlist name required"))
                    return@patch
                }
                if (dbCall { database.renamePlaylist(id, name) }) {
                    call.respond(HttpStatusCode.NoContent)
                } else {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Playlist not found"))
                }
            }
            delete("/playlists/{id}") {
                if (apiKey == null && !call.checkRateLimited(metaLimiter, apiKey, "Too many write requests; slow down and retry shortly")) {
                    return@delete
                }
                val id = call.parameters["id"]!!
                if (dbCall { database.deletePlaylist(id) }) {
                    call.respond(HttpStatusCode.NoContent)
                } else {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Playlist not found"))
                }
            }

            // AI-curated playlist: builds a candidate pool from the user's
            // taste, asks the model (if configured) to pick+order it, then
            // saves it as a real playlist. Without an AI key, falls back to
            // the classic engine's picks — the endpoint still works.
            post("/ai/playlist") {
                if (!call.checkRateLimited(metaLimiter, apiKey, "Too many playlist requests; slow down and retry shortly")) {
                    return@post
                }
                val req = call.receive<AiPlaylistRequest>()
                val name = req.name.trim().take(80)
                if (name.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Playlist name required"))
                    return@post
                }
                val seeds = req.seedTrackIds.filter { it.isNotBlank() }.distinct().take(RecommendationEngine.MAX_SEEDS)
                val artists = req.topArtists.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
                val genres = req.genres.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().take(5)
                val excluded = dbCall { database.listFavorites().map { it.videoId } }.toSet()
                val limit = req.limit.coerceIn(5, 40)

                var pool = if (seeds.isEmpty()) {
                    emptyList()
                } else {
                    recommendationEngine.build(
                        RecommendationEngine.Seeds(seeds, artists, excluded, genres),
                        limit = limit.coerceAtLeast(20),
                    )
                }
                if (pool.isEmpty()) {
                    // First run (or an exhausted related rail): a vibe/artist
                    // query still creates a useful playlist. With no hints at
                    // all, use a broad catalog query instead of failing.
                    val query = (genres + artists).joinToString(" ").trim()
                        .ifEmpty { "popular songs" }
                    pool = searchOrchestrator.search(query, limit = limit.coerceAtLeast(20))
                        .filter { it.videoId !in excluded }
                }
                if (pool.isEmpty()) {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponse("No songs found for this playlist — try another vibe or play a few songs first"),
                    )
                    return@post
                }

                // Playlist creation is an explicit AI action, so it must pass
                // force=true. aiApplied is false on provider failure/throttle;
                // configured-but-not-called must never be reported as AI.
                val ranked = aiReRanker.rerankDetailed(pool, seeds, artists, genres, force = true)
                val finalTracks = ranked.tracks.take(limit)
                val playlist = dbCall { database.createPlaylist(name) }
                for (track in finalTracks) {
                    dbCall { database.addTrackToPlaylist(playlist.id, track) }
                }
                searchOrchestrator.prefetchVideoIds(finalTracks.take(3).map { it.videoId })
                call.respondNegotiated(
                    AiPlaylistResponse(name, finalTracks, ranked.aiApplied),
                    AiPlaylistResponse.serializer(),
                    HttpStatusCode.Created,
                )
            }
            get("/playlists/{id}") {
                val id = call.parameters["id"]!!
                // The account's liked songs ride the existing playlist screen,
                // so the watch needs no separate UI for them.
                if (id == ACCOUNT_LIKED_PLAYLIST_ID) {
                    if (!call.requireAccountKey(apiKey)) return@get
                    val likedTracks = accountService.likedSongs(50).map { ytmusic.toTrackDto(it) }
                    searchOrchestrator.prefetchVideoIds(likedTracks.map { it.videoId }, max = 25)
                    call.respondNegotiated(
                        PlaylistTracksResponse(
                            id = id,
                            name = "Liked songs",
                            tracks = likedTracks,
                        ),
                        PlaylistTracksResponse.serializer(),
                    )
                    return@get
                }
                if (id.startsWith(ACCOUNT_MIX_PREFIX)) {
                    if (!call.requireAccountKey(apiKey)) return@get
                    val mixId = id.removePrefix(ACCOUNT_MIX_PREFIX)
                    val tracks = LatencyMetrics.time("mix.total") {
                        accountPlaylistCache.getOrLoadStale(id, ACCOUNT_PLAYLIST_TTL_MS, backgroundScope) {
                            accountService.mixTracks(mixId, 50)
                        }
                    }
                    searchOrchestrator.prefetchVideoIds(tracks.map { it.videoId }, max = 25)
                    call.respondNegotiated(
                        PlaylistTracksResponse(
                            id = id,
                            name = "Mix",
                            tracks = tracks.map { ytmusic.toTrackDto(it) },
                        ),
                        PlaylistTracksResponse.serializer(),
                    )
                    return@get
                }
                // The account's own playlists also ride the playlist screen.
                if (id.startsWith(ACCOUNT_PLAYLIST_PREFIX)) {
                    if (!call.requireAccountKey(apiKey)) return@get
                    val browseId = id.removePrefix(ACCOUNT_PLAYLIST_PREFIX)
                    val tracks = accountPlaylistCache.getOrLoadStale(id, ACCOUNT_PLAYLIST_TTL_MS, backgroundScope) {
                        accountService.mixTracks(browseId, 50)
                    }
                    searchOrchestrator.prefetchVideoIds(tracks.map { it.videoId }, max = 25)
                    call.respondNegotiated(
                        PlaylistTracksResponse(
                            id = id,
                            name = "Playlist",
                            tracks = tracks.map { ytmusic.toTrackDto(it) },
                        ),
                        PlaylistTracksResponse.serializer(),
                    )
                    return@get
                }
                // Albums opened from an artist page are YouTube browse ids,
                // not local playlists: read them through the account browse.
                if (id.startsWith(ACCOUNT_ALBUM_PREFIX)) {
                    if (!call.requireAccountKey(apiKey)) return@get
                    val browseId = id.removePrefix(ACCOUNT_ALBUM_PREFIX)
                    val tracks = LatencyMetrics.time("album.total") {
                        accountPlaylistCache.getOrLoadStale(id, ACCOUNT_PLAYLIST_TTL_MS, backgroundScope) {
                            accountService.mixTracks(browseId, 50)
                        }
                    }
                    searchOrchestrator.prefetchVideoIds(tracks.map { it.videoId }, max = 25)
                    call.respondNegotiated(
                        PlaylistTracksResponse(
                            id = id,
                            name = "Album",
                            tracks = tracks.map { ytmusic.toTrackDto(it) },
                        ),
                        PlaylistTracksResponse.serializer(),
                    )
                    return@get
                }
                val result = dbCall { database.getPlaylistTracks(id) }
                if (result == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Playlist not found"))
                } else {
                    searchOrchestrator.prefetchVideoIds(result.tracks.map { it.videoId }, max = 25)
                    call.respondNegotiated(result, PlaylistTracksResponse.serializer())
                }
            }
            post("/playlists/{id}/tracks") {
                // Open-mode (no API key configured) mutations share the metadata
                // limiter: a keyed deployment is authenticated, an open one
                // otherwise has no throttle on writes at all. Keyed traffic is
                // untouched so bulk favorite-sync is never throttled.
                if (apiKey == null && !call.checkRateLimited(metaLimiter, apiKey, "Too many write requests; slow down and retry shortly")) {
                    return@post
                }
                val track = call.receive<TrackDto>()
                dbCall { database.addTrackToPlaylist(call.parameters["id"]!!, track) }
                call.respond(HttpStatusCode.Created, track)
            }
            delete("/playlists/{id}/tracks/{videoId}") {
                // Open-mode (no API key configured) mutations share the metadata
                // limiter: a keyed deployment is authenticated, an open one
                // otherwise has no throttle on writes at all. Keyed traffic is
                // untouched so bulk favorite-sync is never throttled.
                if (apiKey == null && !call.checkRateLimited(metaLimiter, apiKey, "Too many write requests; slow down and retry shortly")) {
                    return@delete
                }
                val videoId = call.parameters["videoId"]!!
                // "*" is the internal "delete the whole playlist" sentinel in
                // Database.deletePlaylistTrack. It must never be reachable
                // from the API: a client deleting one track must not be able
                // to erase the playlist by sending a magic id.
                if (videoId == "*") {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse("Invalid track id: '*' is not a track"),
                    )
                    return@delete
                }
                dbCall { database.deletePlaylistTrack(call.parameters["id"]!!, videoId) }
                call.respond(HttpStatusCode.NoContent)
            }

            // ---- YouTube cookie runtime config (bot-challenge workaround) ----
            // SECURITY: the YouTube cookie is an account credential. It must
            // never be writable (or discoverable) on an OPEN server — with no
            // WEARSIC_API_KEY the auth interceptor below does nothing, so
            // without this gate any device on the LAN (or the internet, via a
            // Cloudflare-front-door proxy) could point the engine at an
            // arbitrary YouTube session. Favorites/playlists stay open in
            // open mode BY DESIGN (user choice, personal data only); this
            // endpoint is always key-gated.
            get("/config/youtube-cookie") {
                if (apiKey == null) {
                    call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            "YouTube-cookie configuration requires WEARSIC_API_KEY to be set — " +
                                "refusing open-mode access"
                        )
                    )
                    return@get
                }
                call.respond(YoutubeCookieStatus(hasCookie = YoutubeSession.hasCookie()))
            }
            post("/config/youtube-cookie") {
                if (apiKey == null) {
                    call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorResponse(
                            "YouTube-cookie configuration requires WEARSIC_API_KEY to be set — " +
                                "refusing open-mode access"
                        )
                    )
                    return@post
                }
                val req = call.receive<YoutubeCookieRequest>()
                YoutubeSession.cookie = req.cookie
                // Account-scoped caches must never outlive the session they
                // were filled from.
                artistCache.clear()
                accountPlaylistCache.clear()
                call.respond(YoutubeCookieStatus(hasCookie = YoutubeSession.hasCookie()))
            }

            // ---- YouTube Music account (liked songs, home feed) ----
            // The account cookie is the same credential as above, so these
            // routes are ALWAYS key-gated, even on an open server.
            get("/account/status") {
                if (!call.requireAccountKey(apiKey)) return@get
                call.respond(accountService.validate())
            }
            post("/account/cookie") {
                if (!call.requireAccountKey(apiKey)) return@post
                val req = call.receive<AccountCookieRequest>()
                val cookie = YouTubeAccountService.normalizeCookie(req.cookie)
                if (cookie == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            "Paste a signed-in YouTube Music Cookie header " +
                                "(no SID/SAPISID found in the pasted value)"
                        ),
                    )
                    return@post
                }
                // Validate the CANDIDATE first: a bad paste must never
                // overwrite a working login.
                val status = accountService.validateCookie(cookie)
                if (!status.connected) {
                    call.respond(HttpStatusCode.BadRequest, status)
                    return@post
                }
                YoutubeSession.cookie = cookie
                artistCache.clear()
                accountPlaylistCache.clear()
                // Remember which browser account the cookie belongs to so
                // liked songs / home / mixes use the same authuser.
                YoutubeSession.persistAuthUser(status.authUser)
                accountService.validate(force = true)
                call.respond(status)
            }
            delete("/account/cookie") {
                if (!call.requireAccountKey(apiKey)) return@delete
                YoutubeSession.cookie = null
                artistCache.clear()
                accountPlaylistCache.clear()
                call.respond(accountService.validate(force = true))
            }
            get("/account/liked") {
                if (!call.requireAccountKey(apiKey)) return@get
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 50
                call.respond(accountService.likedSongs(limit).map { ytmusic.toTrackDto(it) })
            }
            get("/account/home-feed") {
                if (!call.requireAccountKey(apiKey)) return@get
                val shelves = call.request.queryParameters["shelves"]?.toIntOrNull()?.coerceIn(1, 12) ?: 6
                val perShelf = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 30) ?: 20
                call.respond(
                    accountService.homeShelves(shelves, perShelf).map { shelf ->
                        AccountShelfDto(shelf.title, shelf.tracks.map { ytmusic.toTrackDto(it) })
                    }
                )
            }
            post("/account/rate") {
                if (!call.requireAccountKey(apiKey)) return@post
                val req = call.receive<AccountRateRequest>()
                val ok = accountService.rate(req.videoId, req.rating)
                call.respond(AccountRateResponse(req.videoId, req.rating.uppercase(), ok))
            }
            get("/account/home") {
                if (!call.requireAccountKey(apiKey)) return@get
                // A user refresh bypasses the shared 60s Home page copy.
                if (call.request.queryParameters["refresh"] == "1") accountService.invalidateHomePage()
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 25
                call.respond(accountService.homeFeed(limit).map { ytmusic.toTrackDto(it) })
            }
            get("/account/mixes") {
                if (!call.requireAccountKey(apiKey)) return@get
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 10
                call.respond(accountService.mixes(limit))
            }
            get("/account/mix") {
                if (!call.requireAccountKey(apiKey)) return@get
                val id = call.request.queryParameters["id"]
                if (id.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Missing mix id"))
                    return@get
                }
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 50
                call.respond(accountService.mixTracks(id, limit).map { ytmusic.toTrackDto(it) })
            }
            get("/account/playlists") {
                if (!call.requireAccountKey(apiKey)) return@get
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 25
                call.respond(
                    accountService.playlists(limit).map {
                        AccountPlaylistDto(it.id, it.title, it.subtitle, it.thumbnailUrl)
                    }
                )
            }
            get("/account/artists") {
                if (!call.requireAccountKey(apiKey)) return@get
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 25
                call.respond(
                    accountService.artists(limit).map {
                        AccountArtistDto(it.id, it.name, it.subtitle, it.thumbnailUrl)
                    }
                )
            }
            get("/account/artist") {
                if (!call.requireAccountKey(apiKey)) return@get
                val id = call.request.queryParameters["id"]
                if (id.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Missing artist id"))
                    return@get
                }
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 100
                // `id` accepts a UC… channel id or an artist name: local artists
                // resolve to the same real YouTube Music catalog. Cached for a
                // few minutes: this is a multi-request upstream read.
                val detail = LatencyMetrics.time("artist.total") {
                    // Canonical cache key: a name with a known channel hint
                    // keys by channel id, so it shares one entry (and the
                    // speculative search warm) with direct UC opens.
                    val cacheKeyId = if (accountService.looksLikeChannelId(id)) {
                        id
                    } else {
                        ytmusic.cachedArtistChannelId(id) ?: id
                    }
                    // Stale-while-revalidate: a re-open after the TTL answers
                    // instantly from the last page while it refreshes here.
                    artistCache.getOrLoadStale("$cacheKeyId|$limit", ARTIST_TTL_MS, backgroundScope) {
                        CachedArtist(accountService.artistPageByRef(id, limit))
                    }.detail
                }
                if (detail == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Artist not found"))
                } else {
                    // Same warm as album/playlist opens: tapping any of the
                    // first tracks while reading the page is a cache hit.
                    searchOrchestrator.prefetchVideoIds(detail.tracks.map { it.videoId }, max = 25)
                    call.respond(
                        AccountArtistDetailDto(
                            id = detail.id,
                            name = detail.name,
                            subtitle = detail.subtitle,
                            thumbnailUrl = detail.thumbnailUrl,
                            tracks = detail.tracks.map { ytmusic.toTrackDto(it) },
                            albums = detail.albums,
                        )
                    )
                }
            }
            get("/account/recommended-playlists") {
                if (!call.requireAccountKey(apiKey)) return@get
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 30) ?: 10
                call.respond(
                    accountService.recommendedPlaylists(limit).map {
                        AccountPlaylistDto(it.id, it.title, it.subtitle, it.thumbnailUrl)
                    }
                )
            }
            post("/account/playlist/edit") {
                if (!call.requireAccountKey(apiKey)) return@post
                val req = call.receive<AccountPlaylistEditRequest>()
                val action = req.action.trim().lowercase()
                val ok = when (action) {
                    "add" -> accountService.editPlaylist(req.playlistId, req.videoIds, emptyList())
                    "remove" -> accountService.editPlaylist(req.playlistId, emptyList(), req.videoIds)
                    else -> false
                }
                // A successful edit makes every cached account list suspect:
                // drop them so the next open reads the edited playlist.
                if (ok) accountPlaylistCache.clear()
                call.respond(AccountPlaylistEditResponse(req.playlistId, action, req.videoIds, ok))
            }
            post("/account/library") {
                if (!call.requireAccountKey(apiKey)) return@post
                val req = call.receive<AccountLibraryRequest>()
                val action = req.action.trim().lowercase()
                val ok = accountService.library(action, req.type, req.id)
                if (ok) {
                    // Likes change the liked playlist; subscribing changes the
                    // artist page's button. Never serve either stale.
                    accountPlaylistCache.clear()
                    if (req.type.trim().equals("artist", ignoreCase = true)) artistCache.clear()
                }
                call.respond(AccountLibraryResponse(action, req.type, req.id, ok))
            }
        }
    }
}
