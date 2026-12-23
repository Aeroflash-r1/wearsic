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
    // Both boot warm-ups share one scope so shutdown can cancel them (they
    // used to be fire-and-forget scopes nothing could cancel).
    val bootWarmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    bootWarmScope.launch {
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
    bootWarmScope.launch {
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
            runCatching { bootWarmScope.cancel() }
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
