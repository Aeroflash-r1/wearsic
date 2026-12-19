package com.wearsic.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.endpoint
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

private val embeddedLog = LoggerFactory.getLogger("embedded")

/**
 * Hosting configuration for running the engine inside another process
 * (today: the Wearsic phone app's foreground service).
 *
 * Deliberately a plain data class: the phone maps its Material 3 settings to
 * exactly these fields, and main()'s environment variables remain a separate,
 * unchanged entry point for Termux/Docker/Linux installs.
 */
data class EmbeddedEngineConfig(
    val port: Int = 8080,
    val host: String = "0.0.0.0",
    val apiKey: String? = null,
    val stateDir: File,
)

/**
 * The Wearsic engine as a startable/stoppable object instead of a process.
 *
 * Wires the same core graph as `main()` (gateway, proxy, transcoder,
 * orchestrator, lyrics, YTM/account services) but:
 *  - persistence is INJECTED ([database]) so Android supplies its own store;
 *  - update/self-heal/canary/history/AI/crash services are absent in v1:
 *    on a phone the app itself (Play/GitHub update) is the update path, and
 *    the phone UI surfaces extraction health through /health;
 *  - [start]/[stop] replace `start(wait = true)`, so a service can own it.
 *
 * Keep this in sync with main() when the wiring changes: both build the same
 * module() with the same object graph.
 */
class EmbeddedEngine(
    private val config: EmbeddedEngineConfig,
    private val database: Database,
) {
    private val proxyClient = HttpClient(CIO) {
        engine {
            maxConnectionsCount = 20
            endpoint.apply {
                maxConnectionsPerRoute = 10
                keepAliveTime = 60_000
                connectAttempts = 2
            }
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 12_000
            requestTimeoutMillis = 20_000
            socketTimeoutMillis = 20_000
        }
        expectSuccess = false
        followRedirects = true
    }

    private val streamClient = HttpClient(CIO) {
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
            socketTimeoutMillis = 12_000
        }
        expectSuccess = false
        followRedirects = true
    }

    private val healthMeter = ExtractionHealthMeter()
    private val ytmusic = YTMusicService()
    private val accountService = YouTubeAccountService(
        artistChannelHint = { name -> ytmusic.cachedArtistChannelId(name) },
    )
    private val gateway = YoutubeGateway(
        downloader = NewPipeDownloader(NewPipeDownloader.buildClient()),
        healthMeter = healthMeter,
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
    private val transcoder = Transcoder(streamClient, cacheDir = File(config.stateDir, "transcode-cache"))
    private val audioProxy = AudioProxy(gateway, streamClient, transcoder)
    private val lyricsService = LyricsService(LrclibProvider(proxyClient))
    private val prewarmLimiter = RateLimiter(permitsPerMinute = 240.0, burstCapacity = 60)
    private val searchOrchestrator = MetadataSearchOrchestrator(
        ytmusic, gateway,
        prewarmLimiter = prewarmLimiter,
        persistentMatches = object : MetadataSearchOrchestrator.MatchPersistence {
            override fun getMatchedVideoId(surrogateId: String): String? =
                database.getMatchedVideoId(surrogateId)
        },
        warmUpstream = audioProxy::warmUpstream,
        warmTranscode = { videoId, url, mimeType, contentLength ->
            if (transcoder.needsTranscode(mimeType)) transcoder.prefetch(videoId, url, contentLength)
        },
    )

    @Volatile
    private var engine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    val isRunning: Boolean get() = engine != null

    /** Starts serving (bind errors throw to the caller, e.g. port in use). */
    fun start() {
        check(engine == null) { "EmbeddedEngine already started" }
        YoutubeSession.init(database, config.stateDir)
        YoutubeSession.initAuthUser(database)
        runCatching { database.pruneStreamState() }
        audioProxy.foregroundDemand = { searchOrchestrator.foregroundDemand() }
        transcoder.foregroundDemand = { searchOrchestrator.foregroundDemand() }

        val cores = Runtime.getRuntime().availableProcessors()
        val server = embeddedServer(ServerCIO, port = config.port, host = config.host) {
            module(
                gateway, database, audioProxy, config.apiKey, searchOrchestrator,
                healthMeter = healthMeter,
                lyricsService = lyricsService,
                ytmusic = ytmusic,
                accountService = accountService,
                prewarmLimiter = prewarmLimiter,
                dashboardEnabled = false,
            )
            environment.monitor.subscribe(io.ktor.server.application.ApplicationStarted) {
                embeddedLog.info(
                    "Wearsic embedded engine listening on {}:{} (db={})",
                    config.host, config.port, database.dbPath,
                )
            }
        }.apply {
            engineConfig.connectionGroupSize = cores.coerceIn(2, 8)
            engineConfig.workerGroupSize = (cores * 2).coerceIn(4, 24)
            engineConfig.callGroupSize = (cores * 2).coerceIn(4, 24)
            engineConfig.connectionIdleTimeoutSeconds = 90
        }
        server.start(wait = false)
        engine = server

        // Warm the YouTube session AFTER the socket is bound so the health
        // check answers immediately while the network work happens behind it.
        // Same boot warms as main(), minus the canary (no self-heal here):
        // favorites resolve 30s after boot so the first tap is hot.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { gateway.warmSession() }
            delay(30_000)
            runCatching {
                searchOrchestrator.prefetchVideoIds(database.listFavorites().take(10).map { it.videoId })
            }
        }
    }

    /** Stops serving and releases every owned resource (idempotent). */
    fun stop(gracePeriodMs: Long = 3_000, timeoutMs: Long = 5_000) {
        val server = engine ?: return
        engine = null
        runCatching { server.stop(gracePeriodMs, timeoutMs) }
        runCatching { searchOrchestrator.shutdown() }
        runCatching { ytmusic.close() }
        runCatching { proxyClient.close() }
        runCatching { streamClient.close() }
    }
}
