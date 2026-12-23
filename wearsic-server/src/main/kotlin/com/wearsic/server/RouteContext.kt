package com.wearsic.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Semaphore

// Shared across the route files: TTLs and wrappers used by more than one
// route group (search, library and account all touch artist/account caches).
internal const val ARTIST_TTL_MS = 30 * 60_000L

/** Account album/mix/playlist list reuse window (SWR: stale still answers). */
internal const val ACCOUNT_PLAYLIST_TTL_MS = 10 * 60_000L

/** Nullable artist page wrapped so a miss can be cached too. */
internal data class CachedArtist(val detail: YouTubeAccountService.AccountArtistDetail?)

/**
 * Everything the route files need. Built once in [Application.module] after
 * the shared services, limiters and caches exist; route functions read their
 * locals from here so each route group stays a plain Route extension with no
 * hidden globals.
 */
internal class RouteContext(
    val gateway: YoutubeMetadataClient,
    val database: Database,
    val audioProxy: AudioProxy,
    val apiKey: String?,
    val searchOrchestrator: MetadataSearchOrchestrator,
    val transcoder: Transcoder,
    val healthMeter: ExtractionHealthMeter?,
    val canary: ExtractionCanary?,
    val engineUpdater: EngineUpdater?,
    val appUpdates: AppUpdateService?,
    val phoneUpdates: PhoneAppUpdateService?,
    val crashReporter: CrashReporter?,
    val lyricsService: LyricsService,
    val lyricsTranslator: LyricsTranslator,
    val loudnessAnalyzer: LoudnessAnalyzer,
    val aiReRanker: AiReRanker,
    val ytmusic: YTMusicService,
    val accountService: YouTubeAccountService,
    val historyService: HistoryTrackingService?,
    val prewarmLimiter: RateLimiter,
    val dashboardEnabled: Boolean,
    val tunnelStateDir: java.io.File?,
    val streamLimiter: RateLimiter,
    val metaLimiter: RateLimiter,
    val cacheAdminLimiter: RateLimiter,
    val recommendationEngine: RecommendationEngine,
    val recommendationCache: RecommendationCache,
    val moodEngine: MoodEngine,
    val moodCache: TtlLoaderCache<String, List<TrackDto>>,
    val suggestionsCache: TtlLoaderCache<String, List<String>>,
    val relatedCache: TtlLoaderCache<String, List<TrackDto>>,
    val albumSearchCache: TtlLoaderCache<String, List<AlbumDto>>,
    val artistCache: TtlLoaderCache<String, CachedArtist>,
    val accountPlaylistCache: TtlLoaderCache<String, List<YtmTrack>>,
    val backgroundScope: CoroutineScope,
    val loudnessSlots: Semaphore,
    val loudnessInFlight: MutableSet<String>,
    val cacheHandles: Map<String, CacheHandle>,
)
