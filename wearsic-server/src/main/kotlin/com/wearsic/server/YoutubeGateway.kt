package com.wearsic.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.selects.select
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor
import org.schabi.newpipe.extractor.exceptions.AccountTerminatedException
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PaidContentException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * NewPipeExtractor is initialized with a global [Downloader] and has no
 * per-instance client configuration. The only way to influence which YouTube
 * inner client performs an extraction is the STATIC toggle
 * `YoutubeStreamExtractor.setFetchIosClient(boolean)` — a process-wide setting.
 *
 * That makes concurrent extractions a correctness hazard: request A sets
 * iOS-mode, request B sets default-mode before A's fetchPage() reads it, and A
 * silently extracts with B's configuration.
 *
 * The old answer was a global mutex around `set -> fetch -> reset`. That
 * serialized every extraction behind every other one, and — worse — let
 * BACKGROUND work (search/album/radio prefetch) hold the lock for the ~10s a
 * full fetchPage() takes while a user's tap queued behind it. That queue is
 * the "sometimes it just sits there, then 404s" failure mode: a tap that
 * waits out the 25s budget resolves to nothing and the watch gets a 404.
 *
 * The fix is to stop churning the flag per call. The client identity is now an
 * EPOCH: one process-wide mode, written only when a resolution comes back with
 * nothing playable (rate-limited, never from inside another extraction), and
 * never reset afterwards. Every extraction reads it once and runs; there is no
 * set/reset pair left to interleave, so extractions are safe to run
 * concurrently. [extractionSlots] only bounds how many run at once, and
 * background prefetch never enters the extractor at all
 * (`streamTarget(id, allowExtraction = false)`).
 */
class YoutubeGateway(
    /**
     * Injectable for tests: a fake Downloader can serve canned responses
     * without any network access.
     */
    downloader: Downloader = NewPipeDownloader(NewPipeDownloader.buildClient()),
    /** Self-healing: records extraction success/failure when non-null. */
    private val healthMeter: ExtractionHealthMeter? = null,
    /**
     * Optional durable cache for resolved targets + throttle marks, so a
     * restart does not cold-start every song (see [StreamTargetPersistence]).
     */
    private val persistence: StreamTargetPersistence? = null,
    /**
     * Bitrate the format ranking aims at (kbps). Defaults from
     * WEARSIC_AUDIO_BITRATE (32..192, else 128): on a constrained home
     * uplink / tunnel (~0.3 MB/s measured) aiming at 64 kbps picks itag 139
     * (~48 kbps AAC, ~60% fewer bytes per song) instead of itag 140, which
     * is the difference between steady playback and constant rebuffering.
     */
    private val targetBitrateKbps: Int = defaultTargetBitrateKbps(),
    /**
     * Lean playlist fetch (one InnerTube browse) tried before the full
     * NewPipe scrape in [playlistByUrl]; wired in main from the account
     * service. Null in tests that exercise the extractor path directly.
     */
    private val leanPlaylist: (suspend (String) -> PlaylistTracksResponse?)? = null,
) : YoutubeMetadataClient {

    private val logger = LoggerFactory.getLogger(YoutubeGateway::class.java)

    init {
        // Idempotent: NewPipe.init just replaces the global downloader.
        NewPipe.init(downloader)
    }

    /** Bounds concurrent NewPipe extractions (was a single global mutex). */
    private val extractionSlots = Semaphore(MAX_CONCURRENT_EXTRACTIONS)

    /**
     * Client identity in force for EVERY extraction (see class docs). Written
     * only by [flipModeForRetry], under [modeLock], at most once per
     * [MODE_FLIP_COOLDOWN_MS] — never per call, and never reset.
     */
    @Volatile
    private var useIosClientMode: Boolean = true

    private val modeLock = Any()

    @Volatile
    private var lastModeFlipAtMs: Long = 0L

    /** Shared JDK HTTP client for the lean player fast path (own pool). */
    private val leanHttp: java.net.http.HttpClient by lazy {
        java.net.http.HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(LEAN_HTTP_TIMEOUT_MS))
            .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
            .build()
    }

    companion object {
        private const val MAX_RESULTS = 10
        // When at least this many related candidates share the seed's artist,
        // off-artist candidates are dropped entirely (search/queue accuracy).
        private const val MIN_SAME_ARTIST_FILTER = 5
        // Album search depth: must exceed single-page count so multi-track
        // albums buried among auto-singles are seen by the ranker. The page
        // is fetched once; ranking trims to a handful of good candidates.
        private const val MAX_ALBUM_RESULTS = 30
        // Albums/playlists: 10 tracks felt like a truncated album on the watch
        // (most deluxe editions run 15-30 songs). One YouTube playlist page
        // typically carries ~100 items, so 50 is cheap and covers full albums.
        private const val MAX_PLAYLIST_TRACKS = 50
        private const val MAX_SUGGESTIONS = 5
        private const val MAX_RELATED_MINUTES = 10

        // Audio profile tuned for the Galaxy Watch client:
        //  - AAC-LC is preferred (hardware-decoded on the watch's SoC, so it
        //    uses far less battery than software-decoded Opus/Vorbis).
        //  - ~128 kbps is YouTube's standard AAC-LC tier (itag 140).
        private const val TARGET_AUDIO_BITRATE_KBPS = 128

        /** WEARSIC_AUDIO_BITRATE (32..192 kbps) or the 128 kbps default. */
        internal fun defaultTargetBitrateKbps(): Int =
            System.getenv("WEARSIC_AUDIO_BITRATE")?.toIntOrNull()
                ?.takeIf { it in 32..192 } ?: TARGET_AUDIO_BITRATE_KBPS

        // Fallback TTL when a resolved URL carries no `expire=` (or it has
        // already passed): long enough that replaying a song within the
        // hour is instant (no re-extraction), short enough that expired
        // CDN URLs never linger. URLs WITH an expire (the common case —
        // googlevideo serves ~6h) use [streamCacheExpiryMillis] instead.
        const val STREAM_CACHE_TTL_MILLIS: Long = 60 * 60 * 1000L // 1 hour

        /** Hard cap for expire-derived stream-cache entries (5 hours). */
        internal const val STREAM_CACHE_MAX_TTL_MILLIS: Long = 5 * 60 * 60 * 1000L

        /** Safety margin shaved off a URL's own expire time (10 minutes). */
        internal const val STREAM_EXPIRY_SAFETY_MILLIS: Long = 10 * 60 * 1000L

        /**
         * Cache expiry for a resolved CDN [url]: its own `expire=<unix-seconds>`
         * minus a safety margin, capped at [STREAM_CACHE_MAX_TTL_MILLIS].
         * YouTube revokes earlier only via outright refusal, which the proxy
         * self-heals on (403/404/410 → fresh resolve), so riding near the
         * URL's real lifetime cuts re-extractions for replays/playlists by
         * ~5x vs the flat 1-hour TTL. An already-expired URL caches for
         * zero time (the next request re-resolves).
         */
        internal fun streamCacheExpiryMillis(url: String, now: Long): Long {
            val expireSec = url.substringAfter("expire=", "")
                .takeWhile { it.isDigit() }.toLongOrNull()
                ?: return now + STREAM_CACHE_TTL_MILLIS
            val until = minOf(
                expireSec * 1000L - STREAM_EXPIRY_SAFETY_MILLIS,
                now + STREAM_CACHE_MAX_TTL_MILLIS,
            )
            return if (until > now) until else now
        }

        /** NOT_PLAYABLE markers live much shorter than real targets. */
        // A transient cooldown/mode-flip miss must not poison a video for
        // minutes: retry after a minute so a recovered client is reused.
        internal const val NOT_PLAYABLE_TTL_MILLIS: Long = 60 * 1000L // 1 minute

        /**
         * How many NewPipe extractions may run at once. Was effectively 1
         * (a global mutex); 2 keeps a single slow video from blocking the
         * next one while still bounding YouTube concurrency on a phone.
         */
        internal const val MAX_CONCURRENT_EXTRACTIONS = 2

        /** Minimum gap between automatic process-wide client-mode flips. */
        private const val MODE_FLIP_COOLDOWN_MS = 30_000L

        /** Wall-clock budget for one full stream resolution. */
        internal const val EXTRACTION_TIMEOUT_MS: Long = 25_000L

        /**
         * Wall-clock budget for one search flight. A hung fetchPage() must
         * never park a SingleFlight key forever — every later identical query
         * would hang with it until restart. Timeouts are NOT cached.
         */
        internal const val SEARCH_TIMEOUT_MS: Long = 30_000L

        // ---- Lean Innertube player fast path ----
        // NewPipe's full fetchPage() costs ~10s: visitor tracking, Shorts
        // reel, related/next — none of it needed for audio. ONE player POST
        // with the iOS client answers in ~0.3-0.5s. Null on ANY failure
        // (login-gated, ciphered-only, throttled) → full extraction fallback.
        // A healthy lean player POST answers in ~0.3-0.5s. A 15s tail let a
        // single stalled client hold the whole resolve open (and the watch's
        // own ~30s read timeout did not cover the serial fallback chain).
        private const val LEAN_HTTP_TIMEOUT_MS: Long = 8_000L

        /**
         * How long the remaining lean clients may keep a resolve open AFTER
         * the wall-safe primary (VISIONOS) answered. Their answers add
         * rotation tickets; the first answer alone is enough to start
         * playback.
         */
        private const val LEAN_ANSWER_GRACE_MS: Long = 400L

        /**
         * Head start for the primary lean client (VISIONOS) before the
         * fallback clients are hedged in. The old cascade waited out the
         * primary's full timeout (up to ~8s through retries) before ever
         * trying IOS/ANDROID_VR; hedging at 1.5s bounds a stalled primary
         * to that head start instead.
         */
        private const val LEAN_HEDGE_DELAY_MS: Long = 1_500L

        /**
         * How long a resolve may keep waiting for the primary client when
         * OTHER clients already returned formats. Its URLs are the only
         * ones measured to survive the 1 MB CDN wall, so a slightly slower
         * primary is worth absorbing.
         */
        private const val LEAN_PREFERRED_WAIT_MS: Long = 1400L
        private const val IOS_CLIENT_VERSION = "21.03.2"
        private const val IOS_USER_AGENT =
            "com.google.ios.youtube/21.03.2 (iPhone16,2; U; CPU iOS 18_7_2 like Mac OS X; en_US)"
        private const val IOS_PLAYER_URL =
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
        /** WEB_REMIX player, used only to obtain history tracking URLs. */
        private const val WEB_REMIX_PLAYER_URL =
            "https://music.youtube.com/youtubei/v1/player?prettyPrint=false"
        /** Lean related-rail endpoint — see [leanRelated]. */
        private const val NEXT_URL =
            "https://www.youtube.com/youtubei/v1/next?prettyPrint=false"
        /**
         * One lean `next` attempt. Generous next to the player call (it is
         * small) but hard-capped: this runs up to 6 times in parallel for
         * "Made for you", so a stalled client must not hold the shelf open.
         */
        private const val LEAN_RELATED_TIMEOUT_MS: Long = 6_000L
        internal val VIDEO_ID_RE = Regex("[A-Za-z0-9_-]{11}")

        /** Duration badge text ("3:59", "1:02:03") on a lockup thumbnail. */
        private val LENGTH_TEXT_RE = Regex("""^(\d+:)?\d{1,3}:\d{2}$""")

        /**
         * InnerTube client identities for the lean fast path.
         *
         * VISIONOS FIRST: live-verified, its resolved URLs stream whole songs
         * where `c=IOS` URLs die at EXACTLY 1 MB (403) on throttled networks
         * — same CDN host, same itag, same IP: a VISIONOS URL pulled 2 MB+
         * clean in under a second while the IOS one refused byte 1048576.
         * That 1 MB wall IS the "stalls at 1:04" bug (1 MB ≈ 64 s at
         * 128 kbps). VISIONOS also needs the session visitor id (see
         * [currentVisitorData]) or it answers LOGIN_REQUIRED.
         *
         * The remaining clients are rotation sources: each mints URLs from
         * its own family, and the proxy rotates across pooled tickets
         * byte-exact when one refuses mid-song.
         */
        private data class LeanClientProfile(
            val clientName: String,
            val clientVersion: String,
            val clientIdHeader: String,
            val userAgent: String,
            val contextFields: String,
            /**
             * Client needs the session visitor id in its payload. Only
             * VISIONOS does (IOS works cookie-less without one), and keeping
             * it to that single branch lets the visitor-id fetch overlap the
             * other clients' POSTs instead of serializing in front of them.
             */
            val wantsVisitorData: Boolean = false,
        )

        private val LEAN_CLIENTS: List<LeanClientProfile> = listOf(
            LeanClientProfile(
                clientName = "VISIONOS", clientVersion = "1.02", clientIdHeader = "",
                userAgent = VISIONOS_USER_AGENT,
                contextFields = """"deviceModel":"RealityDevice14,1","deviceMake":"Apple","osName":"visionOS","osVersion":"25.6.0.0",""",
                wantsVisitorData = true,
            ),
            LeanClientProfile(
                clientName = "IOS", clientVersion = IOS_CLIENT_VERSION, clientIdHeader = "5",
                userAgent = IOS_USER_AGENT,
                contextFields = """"deviceModel":"iPhone16,2","deviceMake":"Apple","osName":"iOS","osVersion":"18.7.2",""",
            ),
            LeanClientProfile(
                clientName = "ANDROID_VR", clientVersion = "1.60.19", clientIdHeader = "28",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12; GB) gzip",
                contextFields = """"deviceModel":"Quest 3","deviceMake":"Oculus","osName":"Android","osVersion":"12","androidSdkVersion":32,""",
            ),
        )

        // Ex-ANDROID (HTTP 400 / ciphered URLs only) and TVHTML5 (YouTube: "no
        // longer supported in this application or device") were dropped after
        // live probing — they only added latency to every resolve.

        private const val WEB_CLIENT_VERSION = "2.20250101.00.00"
        private const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:88.0) Gecko/20100101 Firefox/88.0"

        /**
         * InnerTube identities for the lean `next` (related rail) read — a
         * DIFFERENT question from [LEAN_CLIENTS], which is ranked by stream
         * URL survival. Measured live: WEB answers the related rail as a
         * tidy `lockupViewModel` list in ~450KB, while IOS/ANDROID/visionOS
         * now answer in the new "element" format — a 7MB blob whose rows
         * carry no `lockupViewModel`, `compactVideoRenderer` or `videoId` at
         * any depth (verified by scanning the whole payload). Asking those
         * clients for `next` therefore cost 15x the bytes and yielded
         * nothing, which is what made "Made for you" fall back to a full
         * ~10s extraction for every one of its six seeds.
         */
        private val NEXT_CLIENTS: List<LeanClientProfile> = listOf(
            LeanClientProfile(
                clientName = "WEB", clientVersion = WEB_CLIENT_VERSION, clientIdHeader = "1",
                userAgent = WEB_USER_AGENT,
                contextFields = "",
            ),
        )

        private const val VISIONOS_USER_AGENT =
            "com.google.visionos.youtube/1.02 (RealityDevice14,1; U; CPU visionOS 25_6_0 like Mac OS X; en_US)"

        /**
         * Session visitor id source. VISIONOS (like several modern clients)
         * answers LOGIN_REQUIRED without one — live-verified: attaching the
         * id flips it to OK with direct stream URLs.
         */
        private const val VISITOR_DATA_URL = "https://www.youtube.com/sw.js_data"
        private const val VISITOR_DATA_TTL_MS: Long = 6 * 60 * 60 * 1000L

        /**
         * Failed visitor-id fetches back off for this long. Without it, a
         * network that cannot reach sw.js_data paid a fresh (failing) fetch
         * attempt on EVERY resolve.
         */
        private const val VISITOR_DATA_RETRY_MS: Long = 5 * 60 * 1000L

        /**
         * How long a video's extractor-ticket warm is considered fresh —
         * at most one background extraction per video per window.
         */
        private const val EXTRACTOR_WARM_TTL_MS: Long = 45 * 60 * 1000L

        /**
         * Delay before a playback-triggered warm starts extracting: keeps the
         * first seconds of a stream (the ones the listener is waiting on)
         * free of competing extraction I/O. A wall refusal would come ~64s of
         * audio in, far beyond this window.
         */
        private const val WARM_EXTRACTOR_DELAY_MS: Long = 4_000L

        /** Cap per-video ticket pool: enough URLs to cover long mixes. */
        private const val MAX_TICKETS_PER_VIDEO = 40

        /** Cap videos retaining pools so memory stays flat over weeks. */
        private const val MAX_TICKET_VIDEOS = 64

        /**
         * How long a video stays marked "wall-throttled" — while marked,
         * streamTarget skips lean URLs entirely and resolves through NewPipe
         * extraction, whose URLs carry the deobfuscated `n` parameter and do
         * not hit the ~1 MB transfer wall.
         */
        private const val WALL_THROTTLE_TTL_MS: Long = 20 * 60 * 1000L

        /** Client order for stream extraction: iOS first, default fallback. */
        internal val CLIENT_ORDER: List<Boolean> = listOf(true, false)

        /** Sentinel marking "extraction ran but nothing playable was found". */
        internal const val NOT_PLAYABLE = "wearsic:not-playable"

        const val SUGGESTIONS_TTL_MS = 10 * 60 * 1000L
        const val RELATED_TTL_MS = 30 * 60 * 1000L
        const val ALBUMS_TTL_MS = 30 * 60 * 1000L
        const val PLAYLIST_TTL_MS = 10 * 60 * 1000L
        /** Search results re-resolve after 5 minutes like every other cache;
         *  they previously never expired (stale rows served for days). */
        const val SEARCH_TTL_MS = 5 * 60 * 1000L

        /** Effectively-permanent video used by the canary probe. */
        internal const val CANARY_URL = "https://www.youtube.com/watch?v=jNQXAC9IVRw"
    }

    // ---------------- Caches ----------------

    private val searchCache = BoundedCache<String, Timed<List<TrackDto>>>(maxSize = 128)
    private val streamCache = BoundedCache<String, CachedStreamTarget>(maxSize = 64)
    // Previously uncached endpoints (0% hit rate): every keystroke / radio tap
    // / album open paid a full YouTube round-trip. Small TTL caches make
    // repeat views instant with negligible staleness for a personal server.
    private data class Timed<T>(val value: T, val expiresAt: Long)
    private val suggestionsCache = BoundedCache<String, Timed<List<String>>>(maxSize = 256)
    private val relatedCache = BoundedCache<String, Timed<List<TrackDto>>>(maxSize = 64)
    private val albumsCache = BoundedCache<String, Timed<List<AlbumDto>>>(maxSize = 32)
    private val playlistCache = BoundedCache<String, Timed<PlaylistTracksResponse>>(maxSize = 32)

    /**
     * Cache-admin handles (see ServerCaches.kt). Bookkeeping caches
     * (wallThrottled, extractorWarmed) are excluded on purpose: clearing
     * them would only defeat throttle protection / re-warm markers.
     */
    internal fun cacheHandles(): Map<String, CacheHandle> = mapOf(
        "gateway-search" to searchCache.handle(),
        "streams" to streamCache.handle(),
        "gateway-suggestions" to suggestionsCache.handle(),
        "gateway-related" to relatedCache.handle(),
        "albums" to albumsCache.handle(),
        "playlists" to playlistCache.handle(),
    )

    // Replaces the old per-key Mutex map (one entry per key EVER seen — an
    // unbounded leak). SingleFlight removes each entry when the operation
    // completes, so memory stays flat over weeks of uptime.
    private val searchSingleFlight = SingleFlight<String, List<TrackDto>>()
    // Nullable V: a timed-out resolution returns null (transient — never cached).
    private val streamSingleFlight = SingleFlight<String, StreamTarget?>()

    /**
     * Videos whose LEAN (raw InnerTube) URLs hit the CDN's per-URL transfer
     * wall mid-song. While marked, resolution skips the lean fast path and
     * uses NewPipe extraction — live-verified to stream past the wall
     * (3 MB+ pulled clean where lean URLs die at exactly 1 MB). Value =
     * expiry millis.
     */
    private val wallThrottled = BoundedCache<String, Long>(maxSize = 256)

    /** Background scope for cache warming; never tied to one request. */
    private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Session visitor id for the player context — VISIONOS answers
     * LOGIN_REQUIRED without it, normal playback with it (live-verified).
     * Fetched from [VISITOR_DATA_URL], cached well below its rotation rate.
     */
    @Volatile
    private var visitorData: String? = null

    @Volatile
    private var visitorDataFetchedAt: Long = 0L

    /** Backoff stamp: failed fetches retry no sooner than this. */
    @Volatile
    private var visitorDataNextAttemptAt: Long = 0L

    /** Set when a LOGIN_REQUIRED response suggests the visitor id is stale. */
    private var visitorForceRefresh: Boolean = false

    /** One fetch at a time: a TTL expiry previously had every concurrent
     *  resolve hit sw.js_data simultaneously (thundering herd). */
    private val visitorFetchMutex = Mutex()

    // ---------------- Search ----------------

    override suspend fun search(query: String): List<TrackDto> {
        val normalized = query.trim()
        if (normalized.length < 2) return emptyList()

        val cacheKey = "search:$normalized"
        val now = System.currentTimeMillis()
        searchCache.get(cacheKey)?.let { if (it.expiresAt > now) return it.value }

        return searchSingleFlight.run(cacheKey) {
            // Double-check the cache after joining: the winner just populated it.
            searchCache.get(cacheKey)?.let { if (it.expiresAt > System.currentTimeMillis()) return@run it.value }
            val results = withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                searchMusic(normalized)
            } ?: run {
                logger.info("Search timed out for '{}'", normalized)
                return@run emptyList()
            }
            searchCache.put(cacheKey, Timed(results, now + SEARCH_TTL_MS))
            results
        }
    }

    /**
     * Limit-aware search for Show more: first page plus the extractor's
     * second page when the caller wants more rows than one page holds.
     * Page 2 is best-effort (a second fetchPage costs seconds) and only
     * fires when page 1 was full but short of the wish.
     */
    override suspend fun search(query: String, limit: Int): List<TrackDto> {
        val want = limit.coerceIn(1, 25)
        val first = search(query)
        if (first.size >= want) return first.take(want)
        return searchSingleFlight.run("search-p2:$query") {
            val second = withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                withContext(Dispatchers.IO) { searchSecondPage(query) }
            } ?: emptyList()
            (first + second).distinctBy { it.videoId }.take(want)
        }
    }

    /**
     * General (unfiltered) YouTube search — the path that finds uploads the
     * music catalog hides (unreleased audio, rips, mixes). Runs the plain
     * extractor with no content filters, cached like the rest.
     */
    override suspend fun searchGeneral(query: String, limit: Int): List<TrackDto> =
        withContext(Dispatchers.IO) {
            val normalized = query.trim()
            if (normalized.length < 2) return@withContext emptyList()
            val want = limit.coerceIn(1, 25)
            val cacheKey = "general-search:$normalized"
            val now = System.currentTimeMillis()
            searchCache.get(cacheKey)?.let { if (it.expiresAt > now) return@withContext it.value.take(want) }

            searchSingleFlight.run(cacheKey) {
                searchCache.get(cacheKey)?.let { if (it.expiresAt > System.currentTimeMillis()) return@run it.value.take(want) }
                val results = withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                    // Music-first, matching the main path. General YouTube is a
                    // rescue for MUSIC uploads (unreleased audio, rips) — but
                    // only when the music page is EMPTY or WEAK: a weak-but-
                    // non-empty music page (e.g. unrelated covers for a very
                    // specific title) must not block the general rescue. The
                    // merged set is then music-gated so non-music videos
                    // (lectures, movies, …) never reach the watch.
                    val music = searchPage(normalized, listOf("music_songs"))
                    val strongCount = music.count { tokenOverlap(it, normalized) >= 0.5f }
                    // A clearly on-query top row already IS the answer; the
                    // unfiltered scrape exists to find uploads the music shelf
                    // omits, and cannot improve on an exact hit. Skipping it
                    // saves the 1.5-3s second scrape.
                    val bestScore = music.maxOfOrNull { tokenOverlap(it, normalized) } ?: 0f
                    val needGeneral = music.isEmpty() ||
                        (strongCount < kotlin.math.max(2, want / 2) && bestScore < 0.75f)
                    val merged = if (needGeneral) {
                        (music + searchPage(normalized, emptyList()))
                            .distinctBy { it.videoId }
                    } else {
                        music
                    }
                    merged.filter { it.isMusicLikely() }
                        .sortedByDescending { tokenOverlap(it, normalized) }
                } ?: emptyList()
                if (results.isNotEmpty()) searchCache.put(cacheKey, Timed(results, now + SEARCH_TTL_MS))
                results.take(want)
            }
        }

    /** Fraction of query tokens present in a track's title/uploader. */
    internal fun tokenOverlap(t: TrackDto, q: String): Float {
        val qt = queryTokens(q)
        if (qt.isEmpty()) return 0f
        val ht = queryTokens((t.title ?: "") + " " + (t.uploader ?: ""))
        val hits = ht.count { it in qt }
        return hits.toFloat() / qt.size
    }

    /**
     * A conservative music gate for rescue results: to keep Wearsic a music
     * server, general-YouTube hits are kept only when they LOOK like music —
     * a music category tag when we can get one, or a strong heuristic (has a
     * non-trivial title AND uploader, no lecture/playlist/course wording).
     * Unreleased audio/rips ("Artist - Song (Unreleased Audio)") pass the
     * heuristic; "maths", "how to", "lecture", "documentary" do not.
     */
    internal fun TrackDto.isMusicLikely(): Boolean {
        val title = (title ?: "").trim()
        val uploader = (uploader ?: "").trim()
        if (title.length < 2 || uploader.length < 2) return false
        val lower = title.lowercase()
        val bad = listOf(
            "lecture", "course", "lesson", "tutorial", "how to", "explained",
            "documentary", "review", "trailer", "gameplay", "walkthrough",
            "math", "physics", "chemistry", "history", "geography", "science",
            "grammar", "coding", "programming", "english ", "spanish lesson",
            "full movie", "episode", "audiobook", "podcast #", "podcast",
            "news", "debate", "interview", "speech", "documentary", "analysis",
        )
        for (w in bad) {
            if (lower.contains(w)) return false
        }
        // A music upload usually has a title that is not a bare number/ID.
        if (title.all { it.isDigit() || it.isWhitespace() }) return false
        return true
    }

    private fun searchSecondPage(query: String): List<TrackDto> {
        val extractor = ServiceList.YouTube.getSearchExtractor(query, listOf("music_songs"), "")
        return try {
            extractor.fetchPage()
            val next = extractor.initialPage.nextPage ?: return emptyList()
            extractor.getPage(next).items
                .filterIsInstance<StreamInfoItem>()
                .mapNotNull { it.toTrackDtoOrNull() }
                .distinctBy { it.videoId }
        } catch (e: Exception) {
            logger.info("Search page 2 failed for '{}': {}", query, e.message)
            emptyList()
        }
    }

    /**
     * Music-filtered search first; unfiltered only if filtered comes back
     * empty. The old code fired BOTH concurrently for every fallback search,
     * paying 2x HTTP/CPU/bot-wall exposure even when filtered already had
     * the answer. Sequential saves ~0.5-2s and halves YouTube QPS.
     */
    private suspend fun searchMusic(query: String): List<TrackDto> = withContext(Dispatchers.IO) {
        val filtered = runCatching { searchPage(query, listOf("music_songs")) }
            .onFailure { e ->
                logger.info("Music-filtered search failed for '{}': {}", query, e.message)
            }
            .getOrDefault(emptyList())
        if (filtered.isNotEmpty()) return@withContext filtered
        runCatching { searchPage(query, emptyList()) }
            .onFailure { e ->
                logger.info("Unfiltered search failed for '{}': {}", query, e.message)
            }
            .getOrDefault(emptyList())
    }

    private fun searchPage(query: String, contentFilters: List<String>): List<TrackDto> {
        val extractor = ServiceList.YouTube.getSearchExtractor(query, contentFilters, "")
        try {
            extractor.fetchPage()
            healthMeter?.recordSuccess()
        } catch (e: Exception) {
            healthMeter?.recordFailure("search: ${e.message}")
            throw e
        }
        return extractor.initialPage.items
            .filterIsInstance<StreamInfoItem>()
            .mapNotNull { it.toTrackDtoOrNull() }
            // YouTube often returns the same video twice in one result page.
            .distinctBy { it.videoId }
            .take(MAX_RESULTS)
    }

    private fun StreamInfoItem.toTrackDtoOrNull(): TrackDto? {
        val videoId = extractVideoId(url) ?: return null
        return TrackDto(
            videoId = videoId,
            title = name ?: return null,
            uploader = uploaderName ?: "Unknown",
            durationMs = duration.coerceAtLeast(0) * 1000,
            thumbnailUrl = bestThumbnailUrl(thumbnails),
        )
    }

    // ---------------- Suggestions ----------------

    override suspend fun suggestions(prefix: String): List<String> = withContext(Dispatchers.IO) {
        val key = prefix.trim()
        if (key.length < 2) return@withContext emptyList()
        val now = System.currentTimeMillis()
        suggestionsCache.get(key)?.let { if (it.expiresAt > now) return@withContext it.value }
        val result = runCatching {
            ServiceList.YouTube.suggestionExtractor
                .suggestionList(key)
                .take(MAX_SUGGESTIONS)
        }
            .onSuccess { healthMeter?.recordSuccess() }
            .onFailure { healthMeter?.recordFailure("suggestions: ${it.message}") }
            .getOrDefault(emptyList())
        if (result.isNotEmpty()) suggestionsCache.put(key, Timed(result, now + SUGGESTIONS_TTL_MS))
        result
    }

    // ---------------- Related / radio ----------------

    /**
     * Lean InnerTube `next` for the related rail: ONE POST (typically
     * 0.3-0.5s) instead of a full NewPipe `fetchPage()` on the watch page —
     * which costs ~10s because it drags in visitor tracking, the Shorts reel
     * and the player response, none of which the rail needs.
     *
     * WHY THIS MATTERS: `related()` is what "Made for you" is built on. It
     * asks for up to [RecommendationEngine.MAX_SEEDS] related lists in
     * parallel, so a 10s fetch per seed made the shelf take 10-20s to appear
     * (and radio's first hop paid the same price).
     *
     * Returns null when NOTHING usable came back — wrong response shape, a
     * non-200, or every client failing — so the caller falls back to full
     * extraction exactly as it did before. A non-null list is final, already
     * filtered the same way the extractor path filters.
     *
     * It deliberately does NOT touch [healthMeter]: this is a metadata read,
     * not an extraction, so a healthy lean rail must not be able to mask a
     * broken extractor.
     */
    private suspend fun leanRelated(videoId: String): List<TrackDto>? {
        if (!VIDEO_ID_RE.matches(videoId)) return null
        // Metadata order is deliberately NOT the stream order: LEAN_CLIENTS is
        // ranked by which client's STREAM URLs survive the CDN's 1MB wall,
        // which is irrelevant here (see [NEXT_CLIENTS]).
        val profiles = NEXT_CLIENTS
        for (profile in profiles) {
            // VISIONOS answers LOGIN_REQUIRED without the session id — same
            // rule as the player path, so fetch it only for the client that
            // asks (and it is cached for hours after the first time).
            val visitor = if (profile.wantsVisitorData) currentVisitorData() else null
            if (profile.wantsVisitorData && visitor == null) continue
            val visitorField = visitor?.let { ""","visitorData":"$it"""" } ?: ""
            val payload =
                """{"videoId":"$videoId","context":{"client":{""" +
                """"clientName":"${profile.clientName}","clientVersion":"${profile.clientVersion}",""" +
                profile.contextFields +
                """"hl":"en","gl":"US"$visitorField},"user":{}}}"""
            val builder = HttpRequest.newBuilder(URI.create(NEXT_URL))
                .timeout(Duration.ofMillis(LEAN_RELATED_TIMEOUT_MS))
                .header("Content-Type", "application/json")
                .header("Accept", "*/*")
                .header("User-Agent", profile.userAgent)
                .POST(HttpRequest.BodyPublishers.ofString(payload))
            if (profile.clientIdHeader.isNotEmpty()) {
                builder.header("X-YouTube-Client-Name", profile.clientIdHeader)
                builder.header("X-YouTube-Client-Version", profile.clientVersion)
            }
            YoutubeSession.cookie?.let { builder.header("Cookie", it) }
            val body = try {
                val resp = leanHttp.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString()).await()
                if (resp.statusCode() != 200) {
                    logger.info("Lean next ({}) for {}: HTTP {}", profile.clientName, videoId, resp.statusCode())
                    continue
                }
                resp.body()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                logger.info("Lean next ({}) failed for {}: {}", profile.clientName, videoId, t.message)
                continue
            }
            // Shape recognised = this IS the answer, even when every row was
            // filtered out (shorts, playlists): returning it stops the loop
            // instead of paying the next client, and the caller skips the
            // 10s extraction it would otherwise run for the same empty rail.
            val parsed = parseRelatedJson(body) ?: continue
            logger.info("Lean related {} -> {} row(s) via {}", videoId, parsed.size, profile.clientName)
            return parsed
        }
        return null
    }

    /**
     * Parses the `next` response's related rail. Null = "shape not
     * recognised" (caller falls back to extraction); an empty list = the
     * shape was right but nothing survived the filters (shorts, playlists,
     * sub-10-minute cuts) — that is a real answer, not a failure, so the
     * caller must not spend 10s re-deriving it.
     */
    internal fun parseRelatedJson(body: String): List<TrackDto>? {
        val root = try {
            Json.parseToJsonElement(body).jsonObject
        } catch (t: Throwable) {
            return null
        }
        val results = relatedRail(root) ?: return null
        val out = ArrayList<TrackDto>(results.size)
        for (element in results) {
            val item = try {
                element.jsonObject
            } catch (t: Throwable) {
                continue
            }
            val track = parseLockup(item["lockupViewModel"]?.jsonObject)
                ?: parseVideoRenderer(item["compactVideoRenderer"]?.jsonObject)
                ?: parseVideoRenderer(item["videoRenderer"]?.jsonObject)
                ?: continue
            if (!VIDEO_ID_RE.matches(track.videoId)) continue
            out += track
        }
        // Same shape as the extractor path: dedupe, cap, then keep the
        // dominant artist near the top so the shelf reads as one taste.
        return orderByDominantArtist(out.distinctBy { it.videoId }.take(MAX_RESULTS))
    }

    /**
     * The related rows, across the response shapes YouTube serves today.
     *
     * WEB (`twoColumnWatchNextResults`) nests the list one level deeper than
     * it used to — `secondaryResults.secondaryResults.results` — and the
     * pre-2025 shape put it at `secondaryResults.results`. Both are accepted
     * so a future flip does not silently return "nothing related".
     */
    private fun relatedRail(root: JsonObject): JsonArray? {
        val contents = root["contents"]?.jsonObject
        val twoColumn = contents?.get("twoColumnWatchNextResults")?.jsonObject
        if (twoColumn != null) {
            twoColumn["secondaryResults"]?.jsonObject?.let { secondary ->
                secondary["secondaryResults"]?.jsonObject
                    ?.get("results")?.jsonArray
                    ?.let { return it }
                secondary["results"]?.jsonArray?.let { return it }
            }
        }
        return null
    }

    /**
     * One row of the modern `lockupViewModel` list (what WEB returns for
     * `next`). Null for anything that is not a single video: album and
     * playlist lockups share this renderer and must not become songs.
     */
    private fun parseLockup(lockup: JsonObject?): TrackDto? {
        if (lockup == null) return null
        val type = lockup["contentType"]?.jsonPrimitive?.contentOrNull
        if (type != null && type != "LOCKUP_CONTENT_TYPE_VIDEO") return null
        val vid = lockup["contentId"]?.jsonPrimitive?.contentOrNull ?: return null
        val meta = lockup["metadata"]?.jsonObject
            ?.get("lockupMetadataViewModel")?.jsonObject ?: return null
        val title = meta["title"]?.jsonObject
            ?.get("content")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: return null
        // Row 0 part 0 is the artist; row 1 carries view count + age.
        val uploader = runCatching {
            meta["metadata"]?.jsonObject
                ?.get("contentMetadataViewModel")?.jsonObject
                ?.get("metadataRows")?.jsonArray
                ?.firstOrNull()?.jsonObject
                ?.get("metadataParts")?.jsonArray
                ?.firstOrNull()?.jsonObject
                ?.get("text")?.jsonObject
                ?.get("content")?.jsonPrimitive?.contentOrNull
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Unknown"
        val thumbs = lockup["contentImage"]?.jsonObject
            ?.get("thumbnailViewModel")?.jsonObject
            ?.get("image")?.jsonObject
            ?.get("sources")?.jsonArray
        val thumbUrl = thumbs?.lastOrNull()?.jsonObject
            ?.get("url")?.jsonPrimitive?.contentOrNull
        // Row 1's parts are [view count, upload age] ("515M", "17y ago").
        // The age is the last part that reads like an age — used by the
        // recommendation engine's recency boost.
        val ageText = runCatching {
            meta["metadata"]?.jsonObject
                ?.get("contentMetadataViewModel")?.jsonObject
                ?.get("metadataRows")?.jsonArray
                ?.getOrNull(1)?.jsonObject
                ?.get("metadataParts")?.jsonArray
                ?.mapNotNull { it.jsonObject["text"]?.jsonObject
                    ?.get("content")?.jsonPrimitive?.contentOrNull }
                ?.lastOrNull { it.endsWith("ago", ignoreCase = true) }
        }.getOrNull()
        // The duration lives on a thumbnail badge ("3:59"); the MUSIC badge
        // next to it has no text and is simply skipped.
        val seconds = runCatching {
            lockup["contentImage"]?.jsonObject
                ?.get("thumbnailViewModel")?.jsonObject
                ?.get("overlays")?.jsonArray
                ?.asSequence()
                ?.mapNotNull { it.jsonObject["thumbnailBottomOverlayViewModel"]?.jsonObject }
                ?.flatMap { overlay ->
                    overlay["badges"]?.jsonArray?.asSequence() ?: emptySequence()
                }
                ?.mapNotNull { it.jsonObject["thumbnailBadgeViewModel"]?.jsonObject }
                ?.mapNotNull { it["text"]?.jsonPrimitive?.contentOrNull }
                ?.filter { LENGTH_TEXT_RE.matches(it) }
                ?.firstOrNull()
        }.getOrNull()?.let { lengthToSeconds(it) } ?: 0L
        if (seconds != 0L && seconds !in 30..(MAX_RELATED_MINUTES * 60)) return null
        return TrackDto(
            videoId = vid,
            title = title,
            uploader = uploader,
            durationMs = seconds * 1000,
            thumbnailUrl = thumbUrl,
            uploadAgeText = ageText,
        )
    }

    /** One row of a legacy `compactVideoRenderer`/`videoRenderer`. */
    private fun parseVideoRenderer(item: JsonObject?): TrackDto? {
        if (item == null) return null
        val vid = item["videoId"]?.jsonPrimitive?.contentOrNull ?: return null
        val title = runsText(item["title"]) ?: return null
        val uploader = runsText(item["longBylineText"])
            ?: runsText(item["shortBylineText"])
            ?: "Unknown"
        // 0 = live / no length, which the extractor path also allows.
        val seconds = durationSeconds(item["lengthText"])
        if (seconds != 0L && seconds !in 30..(MAX_RELATED_MINUTES * 60)) return null
        val thumbs = item["thumbnail"]?.jsonObject?.get("thumbnails")?.jsonArray
        val thumbUrl = thumbs?.lastOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
        return TrackDto(
            videoId = vid,
            title = title,
            uploader = uploader,
            durationMs = seconds * 1000,
            thumbnailUrl = thumbUrl,
        )
    }

    /** `simpleText` or the concatenated `runs[].text`, trimmed; null if blank. */
    private fun runsText(node: JsonElement?): String? {
        val o = node?.jsonObject ?: return null
        o["simpleText"]?.jsonPrimitive?.contentOrNull?.let { simple ->
            if (simple.isNotBlank()) return simple
        }
        val runs = o["runs"]?.jsonArray ?: return null
        val joined = runs.joinToString("") { run ->
            try {
                run.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: ""
            } catch (t: Throwable) {
                ""
            }
        }
        return joined.takeIf { it.isNotBlank() }
    }

    /** "3:45" -> 225, "1:02:03" -> 3723, anything unreadable -> 0 (unknown/live). */
    private fun durationSeconds(node: JsonElement?): Long {
        val text = runsText(node) ?: return 0L
        return lengthToSeconds(text)
    }

    private fun lengthToSeconds(text: String): Long {
        val parts = text.split(':').mapNotNull { it.trim().toIntOrNull() }
        if (parts.isEmpty()) return 0L
        return parts.fold(0L) { acc, p -> acc * 60 + p }
    }

    override suspend fun related(videoId: String): List<TrackDto> =
        relatedWithHints(videoId, artist = null, title = null)

    override suspend fun relatedWithHints(
        videoId: String,
        artist: String?,
        title: String?,
    ): List<TrackDto> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cacheKey = if (artist.isNullOrBlank() && title.isNullOrBlank()) {
            videoId
        } else {
            "$videoId|${artist?.trim()?.lowercase() ?: ""}|${title?.trim()?.lowercase() ?: ""}"
        }
        relatedCache.get(cacheKey)?.let { if (it.expiresAt > now) return@withContext it.value }

        // Fast path first: one lean POST instead of a 10s watch-page fetch.
        val leanStarted = System.currentTimeMillis()
        val lean = try {
            leanRelated(videoId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val rankedLean = if (lean != null) rankRelated(lean, artist, title) else null
        if (rankedLean != null) {
            LatencyMetrics.record("related.lean", System.currentTimeMillis() - leanStarted)
            if (rankedLean.isNotEmpty()) relatedCache.put(cacheKey, Timed(rankedLean, now + RELATED_TTL_MS))
            return@withContext rankedLean
        }

        val extractStarted = System.currentTimeMillis()
        val result = try {
            runInterruptible {
                val extractor = ServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$videoId")
                extractor.fetchPage()
                val related = extractor.relatedItems?.items
                    .orEmpty()
                    .filterIsInstance<StreamInfoItem>()
                    .filter { it.duration == 0L || it.duration in 30..(MAX_RELATED_MINUTES * 60) }
                    .mapNotNull { it.toTrackDtoOrNull() }
                    .distinctBy { it.videoId }
                    .take(MAX_RESULTS)
                rankRelated(related, artist, title)
            }.also { healthMeter?.recordSuccess() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            healthMeter?.recordFailure("related: ${failure.message}")
            emptyList()
        }
        LatencyMetrics.record("related.extract", System.currentTimeMillis() - extractStarted)
        if (result.isNotEmpty()) relatedCache.put(cacheKey, Timed(result, now + RELATED_TTL_MS))
        result
    }

    /**
     * Artist-aware radio ranking. When the seed artist is known, candidates
     * whose uploader matches are promoted to the top (same-artist-first);
     * when at least [MIN_SAME_ARTIST_FILTER] strong same-artist matches are,
     * off-artist candidates are dropped so a search/queue never plays a
     * random other-artist song. Without hints this is the legacy dominant-
     * artist grouping.
     */
fun rankRelated(
    tracks: List<TrackDto>,
    seedArtist: String?,
    seedTitle: String?,
): List<TrackDto> {
    if (tracks.isEmpty()) return tracks
    val artistTokens = seedArtist?.let(::queryTokens).orEmpty()
    if (artistTokens.isEmpty()) return orderByDominantArtist(tracks)

        fun artistMatch(t: TrackDto): Int {
            val u = queryTokens(t.uploader)
            if (u.isEmpty()) return 0
            return if (artistTokens.all { it in u }) 2
            else if (artistTokens.any { it in u }) 1 else 0
        }
        // Stable: sort by match strength, ties keep original order.
        val scored = tracks.mapIndexed { i, t -> Triple(t, artistMatch(t), i) }
            .sortedWith(compareByDescending<Triple<TrackDto, Int, Int>> { it.second }.thenBy { it.third })
        val sameArtist = scored.filter { it.second >= 2 }
        val partial = scored.filter { it.second == 1 }
        val other = scored.filter { it.second == 0 }
        val strongCount = sameArtist.size
        val filtered = if (strongCount >= MIN_SAME_ARTIST_FILTER) {
            // Enough same-artist matches — drop off-artist junk entirely.
            (sameArtist + partial).map { it.first }
        } else {
            // Thin related rail: keep everyone, but same-artist still leads.
            (sameArtist + partial + other).map { it.first }
        }
        return filtered.distinctBy { it.videoId }.take(MAX_RESULTS)
    }

/** Stable reorder: most-common artist first, then the rest as-is. */
fun orderByDominantArtist(tracks: List<TrackDto>): List<TrackDto> {
        if (tracks.size < 4) return tracks
        val counts = HashMap<String, Int>()
        for (t in tracks) {
            val key = (t.uploader ?: "").trim().lowercase()
            if (key.isNotEmpty()) counts[key] = (counts[key] ?: 0) + 1
        }
        val dominant = counts.maxByOrNull { it.value }?.takeIf { it.value > 1 }?.key ?: return tracks
        val (first, rest) = tracks.partition { (it.uploader ?: "").trim().lowercase() == dominant }
        return first + rest
    }

    // ---------------- Albums ----------------

    override suspend fun searchAlbums(query: String): List<AlbumDto> = withContext(Dispatchers.IO) {
        val key = query.trim()
        if (key.length < 2) return@withContext emptyList()
        val now = System.currentTimeMillis()
        albumsCache.get(key)?.let { if (it.expiresAt > now) return@withContext it.value }
        val result = runCatching {
            coroutineScope {
                // If NOTHING in the candidate set matches the query's own
                // tokens on the uploader side (bare song-title queries are
                // exactly this case: every hit is a same-named auto-single
                // by a random publisher), cross-reference the track search
                // for the same query and extract its dominant artist. The
                // official album is usually by that artist, so we ALSO run
                // a targeted album search for "<query> <artist>" — the only
                // form that reliably surfaces it — and merge before ranking.
                //
                // An uploader that merely ECHOES the query ("Starboy" by
                // "Starboy") is NOT treated as a real uploader match: it is
                // usually the same-named auto-single page itself, and
                // letting it suppress the cross-reference would bury the
                // canonical album (The Weeknd's "Starboy") under the namesake.
                //
                // The dominant-artist lookup is independent of the album
                // page, so it runs CONCURRENTLY (launched before the fetch):
                // when it turns out to be needed, its pool-cached track
                // search has already finished and the merge costs no extra
                // round trip. When an uploader already matches, the
                // speculative call is cancelled before it spends anything
                // beyond a cache hit.
                val dominantDeferred = async { dominantArtistFromTrackSearch(key) }
                val candidates = fetchAlbumPage(key)
                val keyTokens = queryTokens(key)
                val anyUploaderMatch = candidates.any { hasMeaningfulUploaderMatch(keyTokens, it) }
                val dominant = if (anyUploaderMatch) {
                    dominantDeferred.cancel()
                    null
                } else {
                    dominantDeferred.await()
                }
                val merged = if (dominant != null) {
                    (candidates + fetchAlbumPage("$key $dominant"))
                        .distinctBy { it.id }
                } else {
                    candidates
                }
                rankAlbums(key, merged, dominant)
            }
        }
            .onSuccess { healthMeter?.recordSuccess() }
            .onFailure { healthMeter?.recordFailure("albums: ${it.message}") }
            .getOrDefault(emptyList())
        if (result.isNotEmpty()) albumsCache.put(key, Timed(result, now + ALBUMS_TTL_MS))
        result
    }

    /**
     * One YouTube Music album-search page, extracted to AlbumDto list. Deep
     * (MAX_ALBUM_RESULTS) because bare song-title queries are dominated by
     * auto-generated single pages; the ranker then separates real albums.
     */
    private suspend fun fetchAlbumPage(query: String): List<AlbumDto> {
        val extractor = ServiceList.YouTube.getSearchExtractor(query, listOf("music_albums"), "")
        extractor.fetchPage()
        return extractor.initialPage.items
            .filterIsInstance<PlaylistInfoItem>()
            .mapNotNull { item ->
                AlbumDto(
                    id = item.url ?: return@mapNotNull null,
                    name = item.name ?: return@mapNotNull null,
                    uploader = item.uploaderName ?: "Unknown",
                    thumbnailUrl = bestThumbnailUrl(item.thumbnails),
                    trackCount = item.streamCount.coerceAtLeast(0),
                    uploaderVerified = item.isUploaderVerified,
                )
            }
            .take(MAX_ALBUM_RESULTS)
    }

    /**
     * The most common uploader among the track-search results for [query] —
     * the likely real artist. Used as the final tiebreak when an album
     * search page is nothing but same-named auto-singles by random
     * publishers. Uses the same cached track search, so when search is warm
     * this adds no network round trip.
     */
    private suspend fun dominantArtistFromTrackSearch(query: String): String? {
        return runCatching {
            // Cached, music-gated search; 6 results is plenty to tally.
            search(query, limit = 6)
                .mapNotNull { it.uploader?.takeIf(String::isNotBlank) }
                .groupingBy { it.lowercase() }
                .eachCount()
                .maxByOrNull { it.value }
                ?.key
        }.getOrNull()
    }

    // ---------------- Playlist by URL (also used for albums) ----------------

    override suspend fun playlistByUrl(url: String): PlaylistTracksResponse? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        playlistCache.get(url)?.let { if (it.expiresAt > now) return@withContext it.value }
        // Lean first: one browse round trip for a public playlist/album
        // instead of a full NewPipe playlist scrape (seconds of parsing on
        // the phone CPU — the slow "open album, wait" experience). Any miss
        // falls through to the extractor below, unchanged.
        val lean = leanPlaylist?.let { runCatching { it(url) }.getOrNull() }
            ?.takeIf { it.tracks.isNotEmpty() }
        if (lean != null) {
            playlistCache.put(url, Timed(lean, now + PLAYLIST_TTL_MS))
            healthMeter?.recordSuccess()
            return@withContext lean
        }
        val result = runCatching {
            val extractor = ServiceList.YouTube.getPlaylistExtractor(url)
            extractor.fetchPage()
            val tracks = extractor.initialPage.items
                .filterIsInstance<StreamInfoItem>()
                .mapNotNull { it.toTrackDtoOrNull() }
                .distinctBy { it.videoId }
                .take(MAX_PLAYLIST_TRACKS)
            PlaylistTracksResponse(id = url, name = extractor.name ?: "Playlist", tracks = tracks)
        }
            .onSuccess { healthMeter?.recordSuccess() }
            .onFailure { healthMeter?.recordFailure("playlist: ${it.message}") }
            .getOrNull()
        if (result != null) playlistCache.put(url, Timed(result, now + PLAYLIST_TTL_MS))
        result
    }

    // ---------------- Stream resolution ----------------

    override suspend fun streamTarget(videoId: String): StreamTarget? =
        streamTarget(videoId, allowExtraction = true)

    override suspend fun streamTarget(videoId: String, allowExtraction: Boolean): StreamTarget? {
        val now = System.currentTimeMillis()
        streamCache.get(videoId)?.let { cached ->
            if (cached.expiresAtMillis > now) return cached.target.takeIf { it.url != NOT_PLAYABLE }
        }
        // Warm start: a target stored by an EARLIER run is served with no
        // upstream round trip at all. This is what makes the first tap after a
        // restart (engine update, reboot, lmkd kill — all routine here) feel
        // like any other tap instead of paying a fresh resolve.
        // Best effort: the store is a cache. A broken/unreadable database
        // must cost one re-resolve, never fail playback.
        runCatching { persistence?.getStreamTarget(videoId) }.getOrNull()?.let { cached ->
            if (cached.expiresAtMillis > now) {
                streamCache.put(videoId, cached)
                return cached.target.takeIf { it.url != NOT_PLAYABLE }
            }
        }

        // Key by (videoId, allowExtraction): a background prefetch running the
        // lean-only path must never dictate the result of a foreground tap
        // that is allowed to extract. Previously both shared one flight and
        // the first caller's flag won, so a lean miss produced a 404 for the
        // real tap.
        return streamSingleFlight.run("$videoId|$allowExtraction") {
            // Re-check the cache after joining: the winner populated it.
            // The clock is re-read here — a flight can take tens of
            // seconds, so the 'now' captured before it would happily
            // serve an entry that expired while waiting in line.
            val joinedAt = System.currentTimeMillis()
            streamCache.get(videoId)?.let { cached ->
                if (cached.expiresAtMillis > joinedAt) {
                    return@run cached.target.takeIf { it.url != NOT_PLAYABLE }
                }
            }
            runCatching { persistence?.getStreamTarget(videoId) }.getOrNull()?.let { cached ->
                if (cached.expiresAtMillis > joinedAt) {
                    streamCache.put(videoId, cached)
                    return@run cached.target.takeIf { it.url != NOT_PLAYABLE }
                }
            }

            // Fast path first: parallel player POSTs across client identities,
            // no mutex (pure HTTP, no global state). Skipped entirely for
            // wall-throttled videos (see [wallThrottled]): their raw URLs die
            // at the CDN's transfer budget while extractor URLs stream whole.
            val ranked = if (isWallThrottled(videoId)) {
                logger.info("{} is wall-throttled — resolving via extractor URLs", videoId)
                null
            } else {
                withContext(Dispatchers.IO) {
                    // ONE client on the hot path when a visitor id exists.
                    // Firing VISIONOS + IOS + ANDROID_VR on every resolve cost
                    // three InnerTube POSTs per song, times every row a search
                    // pre-warms, for rotation tickets that are only ever
                    // needed if this URL is refused mid-song — and by then the
                    // rotation path can mint them from the other families.
                    // Those families are only consulted here if the primary
                    // came back empty — or after [LEAN_HEDGE_DELAY_MS] when
                    // the primary has not answered at all (hedged race, see
                    // [resolveHedged]): a stalled primary used to park the
                    // tap for its full timeout before the others were tried.
                    // WITHOUT a visitor id, though, VISIONOS answers
                    // LOGIN_REQUIRED — paying its round trip first and
                    // only then trying the others is pure latency, so race
                    // every client immediately.
                    if (currentVisitorData() == null) {
                        resolveLeanFormats(videoId)
                    } else {
                        resolveLeanFormatsHedged(videoId)
                    }
                }
            }
            val lean = ranked?.firstOrNull()
            if (lean != null) {
                healthMeter?.recordSuccess()
                LatencyMetrics.record("resolve.lean", System.currentTimeMillis() - now)
                stashFormatFallbacks(videoId, ranked.drop(1))
                // NOTE: extractor-ticket warm deliberately does NOT run from
                // here. streamTarget also serves search PREFETCH (every
                // result row resolves in the background), and warming one
                // heavy NewPipe extraction per row competed with the song
                // download the user was starting (measured live: ~2 MB/s
                // collapses to ~250 KB/s) — the "slow to start playing"
                // regression. The warm is fired from AudioProxy instead, the
                // moment a video is ACTUALLY streamed, so only played songs
                // pay for it.
                val target = StreamTarget(
                    url = lean.url,
                    mimeType = lean.mimeType,
                    itag = lean.itag,
                    contentLength = lean.contentLength,
                    needsExtractorWarm = !isWallSafeClient(lean.client),
                )
                streamCache.put(
                    videoId,
                    CachedStreamTarget(target, streamCacheExpiryMillis(target.url, System.currentTimeMillis()))
                ).also { rememberTarget(videoId) }
                return@run target
            }

            // Track whether the timeout fired vs extraction genuinely finding
            // nothing: a timeout is TRANSIENT (queue jam / slow YouTube) and
            // must NOT be cached as NOT_PLAYABLE, or the next 5 min of taps
            // get instant-404s instead of a retry.
            // BACKGROUND WORK MUST NEVER ENTER THE EXTRACTOR. A prefetch may
            // still serve a cheap lean answer above; the moment it would need
            // a ~10s fetchPage() it stops instead, so the tap that follows
            // finds either a warm cache or an uncontended extractor.
            if (!allowExtraction) return@run null

            var timedOut = false
            val rankedExtractor = withTimeoutOrNull(EXTRACTION_TIMEOUT_MS) {
                extractWithSlot(videoId)
            } ?: run { timedOut = true; emptyList() }

            val audio = rankedExtractor.firstOrNull()
            when {
                audio != null -> {
                    healthMeter?.recordSuccess()
                    // Stash the runner-up formats as rotation tickets too:
                    // even extractor URLs get a budget on some videos, and
                    // tickets let a mid-stream refusal continue seamlessly.
                    val tickets = extractorTickets(rankedExtractor)
                    if (tickets.size > 1) stashFormatFallbacks(videoId, tickets.drop(1))
                    val target = StreamTarget(
                        url = audio.content,
                        mimeType = audio.format?.mimeType ?: "audio/webm",
                        itag = audio.itagItem?.id ?: 0,
                        // ItagItem carries the full stream size from the
                        // player response. Passing it here lets the proxy
                        // skip its 1-byte upstream probe — a whole CDN round
                        // trip — before the first audio byte.
                        contentLength = audio.itagItem?.contentLength?.takeIf { it > 0L } ?: 0L,
                    )
                    streamCache.put(videoId, CachedStreamTarget(target, streamCacheExpiryMillis(target.url, System.currentTimeMillis())))
                        .also { rememberTarget(videoId) }
                    LatencyMetrics.record("resolve.extract", System.currentTimeMillis() - now)
                    target
                }
                timedOut -> {
                    // Transient (queue jam / slow YouTube): leave the cache
                    // empty so the next tap retries — but count it, because a
                    // jammed extraction queue is also an engine-health signal.
                    healthMeter?.recordFailure("stream: extraction timeout")
                    null
                }
                // Genuine empty inside budget (e.g. removed video): cache a
                // NOT_PLAYABLE marker briefly so repeat misses don't hammer it.
                else -> {
                    healthMeter?.recordFailure("stream: no playable audio")
                    streamCache.put(
                        videoId,
                        CachedStreamTarget(
                            StreamTarget(NOT_PLAYABLE, NOT_PLAYABLE),
                            System.currentTimeMillis() + NOT_PLAYABLE_TTL_MILLIS,
                        ),
                    )
                    null
                }
            }
        }.takeIf { it?.url != NOT_PLAYABLE }
    }

    /**
     * URL rotation + dead-URL self-heal. The proxy observed the CDN
     * rejecting this video's resolved URL (403/404/410) — either dead or at
     * its per-URL transfer budget (~1 MB on the measured network).
     *
     * Compatibility rules for mid-stream consumers ([requireCompatible]):
     * byte offsets only mean the same timeline within the SAME encoding, so
     * a mid-stream rotation may never switch itags — without a compatible
     * ticket this returns null and the response aborts (the watch retries;
     * by then the video is wall-marked and resolves via extractor URLs).
     * Entry-point consumers (nothing streamed yet) may take any format.
     */
    suspend fun invalidateStreamTarget(
        videoId: String,
        preferItag: Int = 0,
        preferMime: String? = null,
        requireCompatible: Boolean = false,
    ): StreamTarget? {
        popFormatFallback(videoId, preferItag, preferMime, requireCompatible)?.let { next ->
            return publishTicket(videoId, next, "rotating to pooled ticket")
        }

        // Pool dry for this compatibility class: re-resolve and merge
        // whatever is new. Mid-stream rotations ([requireCompatible]) and
        // wall-marked videos resolve through the extractor: live-verified,
        // those URLs stream past the wall in the same encoding. A fresh lean
        // round on a walled network only mints new signatures of the SAME
        // spent client family (measured: they 403 at the same byte
        // immediately), so it stays only as the fallback — extraction can
        // fail while lean still works.
        val fresh: List<LeanAudio> = if (isWallThrottled(videoId) || requireCompatible) {
            val streams = withTimeoutOrNull(EXTRACTION_TIMEOUT_MS) {
                extractWithSlot(videoId)
            }.orEmpty()
            val tickets = extractorTickets(streams)
            if (tickets.isNotEmpty()) tickets else resolveLeanFormats(videoId).orEmpty()
        } else {
            resolveLeanFormats(videoId).orEmpty()
        }
        if (fresh.isNotEmpty()) {
            stashFormatFallbacks(videoId, fresh)
            popFormatFallback(videoId, preferItag, preferMime, requireCompatible)?.let { next ->
                return publishTicket(videoId, next, "rotating to fresh ticket")
            }
        }

        // No byte-compatible URL left. Mark the video wall-throttled: the
        // NEXT resolution skips lean entirely and uses extractor-resolved
        // URLs (live-verified: they stream whole songs, no wall).
        markWallThrottled(videoId)
        streamCache.remove(videoId)
        if (requireCompatible) {
            // The watch retries this range within ~1s: resolve the extractor
            // target NOW in the background (deduped through the same
            // single-flight as the retry) so the retry finds a warm cache
            // instead of waiting through a multi-second extraction.
            warmExtractorTarget(videoId)
            logger.info("Track {}: lean URL pool exhausted mid-stream — aborts; next request uses extractor URLs", videoId)
            return null
        }
        logger.info("Track {}: lean URL pool exhausted — full re-resolve", videoId)
        return streamTarget(videoId)
    }

    /** Marks [videoId] as wall-throttled for [WALL_THROTTLE_TTL_MS]. */
    internal fun markWallThrottled(videoId: String) {
        val until = System.currentTimeMillis() + WALL_THROTTLE_TTL_MS
        wallThrottled.put(videoId, until)
        // Persisted: the mark is what makes the NEXT resolve skip the lean
        // path entirely. Losing it to a restart would send the retry straight
        // back into the URL family that just refused this network.
        runCatching { persistence?.putWallThrottled(videoId, until) }
    }

    /**
     * Fire-and-forget: resolve [videoId] through the normal (now
     * wall-marked → extractor) path so the watch's imminent retry finds a
     * warm cache instead of waiting through a multi-second extraction.
     * Deduped with any concurrent request via the stream single-flight.
     */
    internal fun warmExtractorTarget(videoId: String) {
        warmScope.launch {
            runCatching { streamTarget(videoId) }
                .onFailure { logger.info("Warm resolve failed for {}: {}", videoId, it.message) }
        }
    }

    /**
     * Fire-and-forget: extract [videoId]'s stream table ONCE per window and
     * PREPEND its URLs to the rotation pool while a lean target plays.
     *
     * Why prepend: on walled networks a mid-song refusal must rotate onto a
     * proven-unwalled URL in ONE pop. Pool order means the next problem-free
     * ticket wins; extractor-built URLs (c=VISIONOS family in NewPipe's
     * flavour) are measured to stream whole songs, so they go to the head.
     * Leans stay queued behind them for networks where extraction is the
     * broken path instead.
     */
    internal fun warmExtractorTickets(videoId: String) {
        // Wall-marked videos already resolve through the extractor — their
        // pool IS extractor-built. Warming again would burn a duplicate
        // extraction for nothing.
        if (isWallThrottled(videoId)) return
        val now = System.currentTimeMillis()
        extractorWarmed.get(videoId)?.let { if (it > now) return }
        extractorWarmed.put(videoId, now + EXTRACTOR_WARM_TTL_MS)
        warmScope.launch {
            try {
                // Let playback's initial buffer fill uncontended first. The
                // wall (when it comes) refuses ~64s of audio in, so a few
                // seconds of delay still lands tickets long before a
                // rotation could need them.
                delay(WARM_EXTRACTOR_DELAY_MS)
                val streams = withTimeoutOrNull(EXTRACTION_TIMEOUT_MS) {
                    extractWithSlot(videoId)
                }.orEmpty()
                val tickets = extractorTickets(streams)
                if (tickets.isNotEmpty()) {
                    stashFormatFallbacks(videoId, tickets, prepend = true)
                    logger.info("Track {}: warmed {} extractor rotation ticket(s)", videoId, tickets.size)
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (e: Exception) {
                logger.info("Extractor warm failed for {}: {}", videoId, e.message)
            }
        }
    }

    private fun isWallThrottled(videoId: String): Boolean {
        val now = System.currentTimeMillis()
        wallThrottled.get(videoId)?.let { return it > now }
        val stored = runCatching { persistence?.getWallThrottledUntil(videoId) ?: 0L }.getOrDefault(0L)
        if (stored > now) {
            wallThrottled.put(videoId, stored)
            return true
        }
        return false
    }

    /** Mirrors the in-memory entry into the durable store (best effort). */
    private fun rememberTarget(videoId: String) {
        val entry = streamCache.get(videoId) ?: return
        if (entry.target.url == NOT_PLAYABLE) return
        runCatching { persistence?.putStreamTarget(videoId, entry) }
    }

    private fun publishTicket(videoId: String, next: LeanAudio, why: String): StreamTarget {
        logger.info("Track {}: {} — {} itag {} via {}", videoId, why, next.mimeType, next.itag, next.client)
        healthMeter?.recordSuccess()
        val target = StreamTarget(
            url = next.url,
            mimeType = next.mimeType,
            itag = next.itag,
            contentLength = next.contentLength,
            needsExtractorWarm = !isWallSafeClient(next.client),
        )
        streamCache.put(
            videoId,
            CachedStreamTarget(target, streamCacheExpiryMillis(target.url, System.currentTimeMillis()))
        )
        return target
    }

    /**
     * Canary probe: extract the "Me at the zoo" video (jNQXAC9IVRw — the
     * first YouTube upload, effectively permanent). Deliberately does NOT
     * touch the health meter (the watchdog decides what failures mean) and
     * does not take the extraction mutex — the static-client race it could
     * lose is irrelevant for a health probe, and the mutex may be jammed by
     * exactly the sickness this probe is diagnosing.
     */
    suspend fun canaryProbe(): Boolean = withContext(Dispatchers.IO) {
        try {
            val extractor = ServiceList.YouTube.getStreamExtractor(CANARY_URL)
            extractor.fetchPage()
            extractor.audioStreams.orEmpty().any { it.isUrl }
        } catch (e: Exception) {
            logger.warn("Canary probe failed: {}", e.message)
            false
        }
    }

    /**
     * Lean stream resolution: ONE Innertube player POST with the iOS client
     * (~0.3-0.5s) instead of NewPipe's full fetchPage (~10s of visitor
     * tracking, Shorts reel, related/next — none needed for audio).
     * Pure HTTP, no global state: needs NO mutex. Null on ANY failure —
     * the caller falls back to full NewPipe extraction.
     */
    /**
     * One directly-playable audio stream from one client identity. Tickets
     * are rotated one per CDN transfer budget; [client] is kept for logs.
     */
    internal data class LeanAudio(
        val url: String,
        val mimeType: String,
        val bitrateKbps: Int,
        val itag: Int,
        val client: String = "",
        /**
         * Byte length of this exact file as stated by the player response
         * (0 = unknown). The proxy uses it to skip its 1-byte length probe —
         * a full CDN round trip — before the first byte of every request.
         */
        val contentLength: Long = 0L,
    )

    /**
     * Rotating URL tickets per video. Every lean resolution (across ALL
     * client identities) merges its non-playing formats here; the proxy pops
     * one per mid-stream refusal. Deduplicated by URL, capped per video, and
     * the map itself is capped by insertion order so memory stays flat.
     * Guarded by its own lock (short in-memory ops only, never I/O).
     */
    private val formatFallbacks = LinkedHashMap<String, ArrayDeque<LeanAudio>>()
    private val formatFallbacksLock = Any()

    /**
     * Videos whose extractor-ticket warm already ran (value = expiry) — at
     * most one background extraction per video per [EXTRACTOR_WARM_TTL_MS].
     */
    private val extractorWarmed = BoundedCache<String, Long>(maxSize = 512)

    private fun stashFormatFallbacks(
        videoId: String,
        fresh: List<LeanAudio>,
        prepend: Boolean = false,
    ) {
        if (fresh.isEmpty()) return
        synchronized(formatFallbacksLock) {
            val q = formatFallbacks.getOrPut(videoId) { ArrayDeque() }
            mergeTickets(q, fresh, MAX_TICKETS_PER_VIDEO, prepend)
            while (formatFallbacks.size > MAX_TICKET_VIDEOS) {
                val oldest = formatFallbacks.keys.first()
                if (oldest == videoId) break
                formatFallbacks.remove(oldest)
            }
        }
    }

    private fun popFormatFallback(
        videoId: String,
        preferItag: Int = 0,
        preferMime: String? = null,
        requireCompatible: Boolean = false,
    ): LeanAudio? = synchronized(formatFallbacksLock) {
        val q = formatFallbacks[videoId] ?: return null
        val next = selectCompatibleTicket(q, preferItag, preferMime, requireCompatible)
        if (q.isEmpty()) formatFallbacks.remove(videoId)
        next
    }

    /**
     * One visitor-id fetch attempt, isolated from the session state machine
     * above so the cancellation contract is unit-testable without a network.
     *
     * [send] performs the request and returns (status, body).
     *
     * CANCELLATION IS RETHROWN, NOT SWALLOWED. The previous implementation
     * used `runCatching`, which catches CancellationException too: a cancelled
     * search prefetch (routine — every new search cancels the previous warm)
     * was then recorded as a FAILED fetch and armed the 5-minute backoff. For
     * those 5 minutes every lean resolve skipped VISIONOS — the only client
     * whose URLs stream past the CDN's 1 MB wall — and fell back to IOS URLs
     * that 403 at exactly byte 1048576, which is the reported "song lags in
     * the middle of playing". Cancellation must cancel only the caller.
     */
    internal suspend fun fetchVisitorData(
        send: suspend () -> Pair<Int, String>,
    ): String? =
        try {
            val (status, body) = send()
            if (status != 200) {
                logger.info("Visitor id fetch: HTTP {}", status)
                null
            } else {
                visitorDataFrom(body).also { parsed ->
                    if (parsed == null) {
                        logger.info("Visitor id not found in sw.js_data ({} bytes)", body.length)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            logger.info("Visitor id fetch failed: {}", e.message)
            null
        }

    /**
     * One-shot background warm of the session visitor id.
     *
     * VISIONOS — the only lean client whose URLs are measured to stream past
     * the CDN's ~1 MB transfer wall — needs this id. Fetching it lazily on the
     * first tap made that tap fall back to IOS (1 MB wall) whenever the fetch
     * lost a race with a cancelled prefetch. Warming at boot (one ~250 ms GET,
     * never blocking startup) means the first play already has it.
     */
    fun warmSession() {
        warmScope.launch {
            runCatching { currentVisitorData() }
        }
    }

    /**
     * Session visitor id ("Cg..."), refetched at most every
     * [VISITOR_DATA_TTL_MS]. A failed refetch serves the stale id — an
     * older visitor id still beats no visitor id at all. Null only when
     * YouTube could not be reached AND nothing was ever cached.
     */
    private suspend fun currentVisitorData(): String? {
        val now = System.currentTimeMillis()
        // A stale-id signal from an actual LOGIN_REQUIRED response overrides
        // both the normal TTL and the failure backoff — one forced refresh.
        if (visitorForceRefresh) {
            visitorForceRefresh = false
            visitorDataNextAttemptAt = 0L
            visitorDataFetchedAt = 0L
        }
        val cached = visitorData
        if (cached != null && now - visitorDataFetchedAt < VISITOR_DATA_TTL_MS) {
            return cached
        }
        // Failed fetches back off (see VISITOR_DATA_RETRY_MS) so one broken
        // sw.js_data route cannot tax every single resolve.
        if (visitorDataNextAttemptAt > now) return cached
        return visitorFetchMutex.withLock {
        withContext(Dispatchers.IO) {
            val fetched = fetchVisitorData {
                val req = HttpRequest.newBuilder(URI.create(VISITOR_DATA_URL))
                    .timeout(Duration.ofMillis(LEAN_HTTP_TIMEOUT_MS))
                    .header("User-Agent", VISIONOS_USER_AGENT)
                    .header("Accept", "*/*")
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .GET()
                    .build()
                val resp = leanHttp.sendAsync(req, HttpResponse.BodyHandlers.ofString()).await()
                resp.statusCode() to resp.body()
            }
            if (fetched != null) {
                visitorData = fetched
                visitorDataFetchedAt = System.currentTimeMillis()
                visitorDataNextAttemptAt = 0L
                logger.info("Visitor id acquired ({} chars)", fetched.length)
                fetched
            } else {
                visitorDataNextAttemptAt = System.currentTimeMillis() + VISITOR_DATA_RETRY_MS
                cached
            }
        }
        }
    }

    /**
     * All directly-playable audio formats from ALL lean client identities,
     * deduplicated by URL, best first (AAC near 128k, then everything else
     * by distance from the target tier). The caller plays [0] and stashes
     * the rest as rotation tickets.
     *
     * VISIONOS is the primary: its URLs are measured to stream past the
     * 1 MB wall that kills `c=IOS` URLs. IOS and ANDROID_VR remain as
     * independent rotation sources (VR needs a configured cookie). All
     * clients are queried in PARALLEL so total latency stays at one
     * round-trip.
     *
     * LATENCY BEFORE COMPLETENESS: once ANY client has answered with
     * formats, the rest get only [LEAN_ANSWER_GRACE_MS] to add rotation
     * tickets — a single stalled client must never park a tap on its own
     * HTTP timeout (live-seen: a 3.1s cold start while two clients had
     * long answered). Before the first good answer all clients are still
     * awaited: there, bailing out would only trigger the much slower
     * extraction fallback.
     */
    private suspend fun resolveLeanFormats(
        videoId: String,
        profiles: List<LeanClientProfile> = LEAN_CLIENTS,
    ): List<LeanAudio>? {
        if (!VIDEO_ID_RE.matches(videoId)) return null
        if (profiles.isEmpty()) return null
        // Late answers are dropped after the first usable result. The HTTP
        // calls use sendAsync + cancellable await, so cancelling this scope
        // also aborts their sockets instead of leaving stalled IO workers.
        val queryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val answers = Channel<Pair<LeanClientProfile, List<LeanAudio>>>(Channel.UNLIMITED)
        profiles.forEach { profile ->
            queryScope.launch {
                val audios = try {
                    // The visitor-id fetch overlaps the OTHER clients' POSTs
                    // instead of serializing in front of the whole resolve:
                    // only the client that carries the id (VISIONOS) waits on
                    // it, so a cold visitor cache costs one branch's latency,
                    // not every resolve's.
                    val visitor = if (profile.wantsVisitorData) currentVisitorData() else null
                    if (profile.wantsVisitorData && visitor == null) {
                        // No session id: VISIONOS answers LOGIN_REQUIRED; IOS
                        // still resolves (with URLs that can hit the 1 MB
                        // wall); a configured cookie unlocks the rest.
                        logger.info("No visitor id available for {} — some clients may need a cookie", videoId)
                    }
                    fetchLeanFormats(videoId, profile, visitor)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.info("Lean player ({}) failed for {}: {}", profile.clientName, videoId, t.message)
                    emptyList()
                }
                answers.trySend(profile to audios)
            }
        }
        // Only a visitor-data client can be "preferred" (its tickets are the
        // wall-safe ones). When the profile set has none (the IOS +
        // ANDROID_VR fallback pair), there is nothing worth waiting 1400ms
        // for: the first good answer counts as answered, and the wait
        // drops straight to the short grace budget.
        val preferred = profiles.firstOrNull { it.wantsVisitorData }
        val collected = mutableListOf<Pair<LeanClientProfile, List<LeanAudio>>>()
        var firstGoodAt = 0L
        var preferredAnswered = preferred == null
        try {
            while (collected.size < profiles.size) {
                var answer = answers.tryReceive().getOrNull()
                if (answer == null) {
                    if (firstGoodAt == 0L) {
                        // Nothing good yet — a null return here would send the
                        // caller into the slow extraction path, so keep waiting.
                        answer = answers.receive()
                    } else {
                        // Formats already exist, so this is a pure quality wait:
                        // brief once the primary has answered (its tickets are
                        // the wall-safe ones); longer while it is still silent.
                        val budget =
                            if (preferredAnswered) LEAN_ANSWER_GRACE_MS else LEAN_PREFERRED_WAIT_MS
                        val left = budget - (System.currentTimeMillis() - firstGoodAt)
                        if (left <= 0) break
                        answer = withTimeoutOrNull(left) { answers.receive() } ?: break
                    }
                }
                collected += answer
                if (answer.first === preferred) preferredAnswered = true
                if (firstGoodAt == 0L && answer.second.isNotEmpty()) {
                    firstGoodAt = System.currentTimeMillis()
                }
            }
        } finally {
            // Includes caller cancellation: detached HTTP requests must not outlive
            // the search/playback operation that owns this format lookup.
            queryScope.cancel()
            answers.cancel()
        }
        // Client order — not arrival order — ranks the tickets: an early IOS
        // answer must not demote VISIONOS's wall-safe URLs.
        val audios = collected
            .sortedBy { profiles.indexOf(it.first) }
            .flatMap { it.second }
            .distinctBy { it.url }
        if (audios.isEmpty()) return null
        logger.info(
            "Lean resolve {}: {} tickets from {} client(s) [{}]",
            videoId, audios.size, collected.count { it.second.isNotEmpty() },
            collected.filter { it.second.isNotEmpty() }
                .sortedBy { profiles.indexOf(it.first) }
                .joinToString("+") { it.first.clientName },
        )
        // Same preference as the extractor path, as a RANKING so the caller
        // can rotate: AAC-LC (hardware-decoded on the watch, low battery)
        // near the 128k target tier first, then everything else by distance.
        return audios.sortedWith(
            compareBy(
                { if (it.mimeType.contains("mp4", ignoreCase = true)) 0 else 1 },
                {
                    if (it.bitrateKbps > 0) kotlin.math.abs(it.bitrateKbps - targetBitrateKbps)
                    else Int.MAX_VALUE
                }
            )
        )
    }

    /**
     * Hedged primary-vs-fallback lean resolve: VISIONOS races alone for
     * [LEAN_HEDGE_DELAY_MS]; if it has not answered by then the remaining
     * clients start in parallel and the FIRST success wins (the loser is
     * cancelled with this scope, which also aborts its sockets via
     * [resolveLeanFormats]'s own cleanup). A primary that answers (even
     * with a miss) inside the window keeps the old cascade outcome and
     * the fallback launches only on a miss, exactly as before.
     */
    private suspend fun resolveLeanFormatsHedged(videoId: String): List<LeanAudio>? =
        resolveHedged(
            primary = { resolveLeanFormats(videoId, LEAN_CLIENTS.take(1)) },
            secondary = { resolveLeanFormats(videoId, LEAN_CLIENTS.drop(1)) },
        )

    /** Testable core of [resolveLeanFormatsHedged]: see its contract above. */
    internal suspend fun resolveHedged(
        hedgeDelayMs: Long = LEAN_HEDGE_DELAY_MS,
        primary: suspend () -> List<LeanAudio>?,
        secondary: suspend () -> List<LeanAudio>?,
    ): List<LeanAudio>? = coroutineScope {
        val primaryJob = async { primary() }
        val (primaryResult, answeredInTime) = try {
            withTimeout(hedgeDelayMs) { primaryJob.await() } to true
        } catch (timeout: TimeoutCancellationException) {
            null to false
        }
        if (answeredInTime) {
            if (!primaryResult.isNullOrEmpty()) primaryResult else secondary()
        } else {
            val secondaryJob = async { secondary() }
            val first = runCatching {
                select<List<LeanAudio>?> {
                    primaryJob.onAwait { it }
                    secondaryJob.onAwait { it }
                }
            }.getOrNull()
            val ranked = if (!first.isNullOrEmpty()) {
                first
            } else {
                // The first finisher missed (or threw): the other gets its chance.
                runCatching {
                    if (primaryJob.isCompleted) secondaryJob.await() else primaryJob.await()
                }.getOrNull()
            }
            // First success wins: cancel the loser explicitly (a finishing
            // coroutineScope would otherwise wait for it to run out).
            primaryJob.cancel()
            secondaryJob.cancel()
            ranked
        }
    }

    /**
     * `playbackTracking` URLs for one play, from an authenticated WEB_REMIX
     * player call - the same client the ytmusicapi control uses.
     *
     * WEB_REMIX needs a CURRENT `signatureTimestamp` (days since the Unix
     * epoch minus one, computed here at call time); a stale value answers
     * UNPLAYABLE "The page needs to be reloaded." It needs no PO token.
     * VISIONOS stays the streaming client; this is only for history pings.
     *
     * Called only by [HistoryTrackingService] from a background coroutine -
     * never on the audio path. Null when the response carries no tracking
     * block. The returned URLs are signed and must never be logged.
     */
    suspend fun playbackTracking(videoId: String): PlaybackTrackingInfo? {
        if (!VIDEO_ID_RE.matches(videoId)) return null
        val visitor = currentVisitorData()
        val clientVersion = YTMusicService.clientVersion()
        // ytmusicapi: get_datestamp() - 1, where get_datestamp() is days since
        // 1970-01-01. Never hardcode it: YouTube rejects a stale value.
        val signatureTimestamp = LocalDate.now(ZoneOffset.UTC).toEpochDay() - 1
        val payload =
            """{"videoId":"$videoId","context":{"client":{""" +
                """"clientName":"WEB_REMIX","clientVersion":"$clientVersion",""" +
                """"hl":"en","gl":"US"}},"playbackContext":{"contentPlaybackContext":{""" +
                """"signatureTimestamp":$signatureTimestamp}}}"""
        val builder = HttpRequest.newBuilder(URI.create(WEB_REMIX_PLAYER_URL))
            .timeout(Duration.ofMillis(LEAN_HTTP_TIMEOUT_MS))
            .header("Content-Type", "application/json")
            .header("Accept", "*/*")
            .header("User-Agent", HISTORY_USER_AGENT)
            .header("Origin", "https://music.youtube.com")
            .header("X-Goog-AuthUser", YoutubeSession.authUser.toString())
            .POST(HttpRequest.BodyPublishers.ofString(payload))
        visitor?.let { builder.header("X-Goog-Visitor-Id", it) }
        YoutubeSession.cookie?.let { cookie ->
            builder.header("Cookie", cookie)
            YouTubeAccountService.sapisidHash(cookie, "https://music.youtube.com", System.currentTimeMillis() / 1000)
                ?.let { builder.header("Authorization", it) }
        }
        val resp = try {
            leanHttp.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString()).await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            logger.info("Tracking resolve (WEB_REMIX) failed for {}: {}", videoId, t.message)
            return null
        }
        if (resp.statusCode() != 200) {
            logger.info("Tracking resolve (WEB_REMIX) for {}: HTTP {}", videoId, resp.statusCode())
            return null
        }
        val root = runCatching { Json.parseToJsonElement(resp.body()).jsonObject }.getOrNull() ?: return null
        val tracking = root["playbackTracking"]?.jsonObject ?: return null
        fun base(name: String): String? =
            tracking[name]?.jsonObject?.get("baseUrl")?.jsonPrimitive?.contentOrNull
        val playback = base("videostatsPlaybackUrl") ?: return null
        val watchtime = base("videostatsWatchtimeUrl") ?: return null
        val length = root["videoDetails"]?.jsonObject?.get("lengthSeconds")
            ?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        return PlaybackTrackingInfo(playback, watchtime, base("atrUrl"), length, visitor)
    }

    /** One client's audio formats; empty on any failure. */
    private suspend fun fetchLeanFormats(
        videoId: String,
        profile: LeanClientProfile,
        visitorData: String?,
    ): List<LeanAudio> {
        // contentCheckOk/racyCheckOk: without them modern clients can answer
        // UNPLAYABLE for perfectly ordinary music videos.
        val visitorField = visitorData?.let { ""","visitorData":"$it"""" } ?: ""
        val payload =
            """{"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true,""" +
                """"context":{"client":{""" +
                """"clientName":"${profile.clientName}","clientVersion":"${profile.clientVersion}",""" +
                profile.contextFields +
                """"hl":"en","gl":"US"$visitorField},"user":{}}}"""
        val builder = HttpRequest.newBuilder(URI.create(IOS_PLAYER_URL))
            .timeout(Duration.ofMillis(LEAN_HTTP_TIMEOUT_MS))
            .header("Content-Type", "application/json")
            .header("Accept", "*/*")
            .header("User-Agent", profile.userAgent)
            .POST(HttpRequest.BodyPublishers.ofString(payload))
        if (profile.clientIdHeader.isNotEmpty()) {
            // VISIONOS is not addressed by the classic client-name headers —
            // live-verified call sends none (UA + context only).
            builder.header("X-YouTube-Client-Name", profile.clientIdHeader)
            builder.header("X-YouTube-Client-Version", profile.clientVersion)
        }
        // Bot-challenge workaround, same as the extractor path: attach
        // the session cookie when one is configured — PLUS the SAPISIDHASH
        // Authorization proof the account browse sends. Cookie alone reads
        // as a guest session to the player endpoint (LOGIN_REQUIRED /
        // ciphered-only answers); the signed proof is what unlocks the
        // same first-party responses the web client gets, which is what
        // keeps most videos on the fast lean path instead of the
        // multi-second extractor fallback.
        YoutubeSession.cookie?.let { cookie ->
            builder.header("Cookie", cookie)
            YouTubeAccountService.sapisidHash(cookie, "https://music.youtube.com", System.currentTimeMillis())
                ?.let { builder.header("Authorization", it) }
        }
        val resp = leanHttp.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString()).await()
        if (resp.statusCode() != 200) return emptyList()
        FixtureDumper.dump("player", resp.body())
        val root = Json.parseToJsonElement(resp.body()).jsonObject
        val playability = root["playabilityStatus"]?.jsonObject
        if (playability?.get("status")?.jsonPrimitive?.contentOrNull != "OK") {
            // A stale visitor id is the usual reason for LOGIN_REQUIRED on an
            // otherwise ordinary video. Force ONE refresh so the next client
            // (or the next tap) uses a fresh id instead of waiting out the
            // normal 6h TTL with a broken client family.
            if (playability?.get("status")?.jsonPrimitive?.contentOrNull == "LOGIN_REQUIRED" &&
                visitorData != null
            ) {
                visitorForceRefresh = true
            }
            // Surface WHY a client was skipped: on real deployments the fix
            // is usually "set a cookie" (bot wall) — see `wearsic cookies`.
            logger.info(
                "Lean player ({}) for {}: {} {}",
                profile.clientName,
                videoId,
                playability?.get("status")?.jsonPrimitive?.contentOrNull ?: "no status",
                playability?.get("reason")?.jsonPrimitive?.contentOrNull ?: "",
            )
            return emptyList()
        }
        val formats = root["streamingData"]?.jsonObject
            ?.get("adaptiveFormats")?.jsonArray ?: return emptyList()
        return formats.mapNotNull { f ->
            val o = f.jsonObject
            // Ciphered entries have signatureCipher instead of url —
            // leave those to full extraction (deciphering lives there).
            val url = o["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val mime = o["mimeType"]?.jsonPrimitive?.contentOrNull ?: ""
            if (!mime.contains("audio", ignoreCase = true)) return@mapNotNull null
            val br = o["bitrate"]?.jsonPrimitive?.intOrNull ?: 0
            // InnerTube states the file size as a STRING ("3449447"); the
            // proxy uses it to skip its pre-stream length probe.
            val len = o["contentLength"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
            LeanAudio(url, mime, br / 1000, o["itag"]?.jsonPrimitive?.intOrNull ?: 0, profile.clientName, len)
        }
    }

    /**
     * iOS-spoofed client FIRST (it actually works against the bot wall), then
     * the default client as fallback. Both attempts happen INSIDE the
     * extraction mutex because the client choice is process-global state.
     */
    /**
     * Ranked playable audio streams from the FIRST client that yields any.
     * Fall through happens when a client yields NOTHING playable, not only
     * when it throws: the two clients parse stream tables differently, so a
     * video the iOS client misreads can still play via the default one.
     *
     * Ordering: AAC-LC (hardware-decoded on the watch for low battery) near
     * the 128k tier first, then everything else by distance — the caller
     * plays [0] and stashes the rest as rotation tickets.
     */    /**
     * Runs one full extraction under a concurrency slot, timing the WAIT for
     * the slot separately from the work: a resolve that took 9s without
     * waiting is YouTube; one that waited 9s is our own queueing, and the two
     * need opposite fixes.
     */
    private suspend fun extractWithSlot(videoId: String): List<AudioStream> {
        val queuedAt = System.currentTimeMillis()
        return extractionSlots.withPermit {
            LatencyMetrics.record("resolve.extract.wait", System.currentTimeMillis() - queuedAt)
            withContext(Dispatchers.IO) {
                // Mark the whole extraction as foreground playback work:
                // NewPipeDownloader draws its HTTP slots from the reserved
                // pool first, so a metadata scrape in flight cannot queue
                // ahead of this tap's requests.
                NewPipeConcurrency.foregroundContext.set(true)
                try {
                    resolveAudioStreamsWithFallback(videoId)
                } finally {
                    NewPipeConcurrency.foregroundContext.remove()
                }
            }
        }
    }

    private suspend fun resolveAudioStreamsWithFallback(videoId: String): List<AudioStream> {
        val mode = useIosClientMode
        val first = attemptExtraction(videoId, mode)
        if (first.streams.isNotEmpty()) return first.streams
        // Nothing playable under the process-wide mode. Flip it ONCE
        // (rate-limited) and retry — but ONLY when the failure looks like a
        // client-mode mismatch. A second full fetchPage() costs 6-28s on a
        // phone CPU; for network timeouts, login-required, or content-state
        // failures (private/unavailable/age/geo) the other client answers
        // identically, so flipping just burns the tap's budget (traces:
        // two fetchPage runs back to back, 15.3s, and a 27.65s 404).
        // An extraction already running keeps the mode it started with, and
        // nothing resets the flag afterwards, so the old set/reset
        // interleaving cannot happen.
        if (!isModeMismatchFailure(first.error)) {
            logger.info(
                "Extraction for {} failed non-retryably ({}); not flipping client mode",
                videoId, first.error?.message ?: "empty result",
            )
            return emptyList()
        }
        if (!flipModeForRetry(mode)) return emptyList()
        return attemptExtraction(videoId, !mode).streams
    }

    /** One extraction attempt: streams, or the failure that produced none. */
    private class ExtractionAttempt(val streams: List<AudioStream>, val error: Throwable?)

    private suspend fun attemptExtraction(videoId: String, useIos: Boolean): ExtractionAttempt =
        try {
            ExtractionAttempt(resolveAudioStreams(videoId, useIosClient = useIos), null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            logger.info(
                "{} client failed for video {}: {}", if (useIos) "iOS" else "Default", videoId, e.message,
            )
            ExtractionAttempt(emptyList(), e)
        }

    /**
     * True when [error] (null = the extractor parsed fine but yielded no
     * playable audio) looks like a client-mode mismatch worth one retry
     * under the other client identity. Network failures anywhere in the
     * cause chain, login/bot-wall answers, and content-state failures are
     * client-independent — the flip would just re-spend the same seconds.
     */
    internal fun isModeMismatchFailure(error: Throwable?): Boolean {
        if (error == null) return true
        val chain = generateSequence(error) { it.cause }
        if (chain.any { it is java.io.IOException }) return false
        val type = error
        if (type is ContentNotAvailableException || type is PrivateContentException ||
            type is AgeRestrictedContentException || type is GeographicRestrictionException ||
            type is PaidContentException || type is AccountTerminatedException
        ) {
            return false
        }
        val message = error.message.orEmpty()
        val clientIndependent = listOf(
            "login required", "sign in to confirm", "not a bot",
            "unplayable", "video unavailable", "video is unavailable", "private video",
            "age-restricted", "age restricted", "not available in your country",
        )
        return clientIndependent.none { message.contains(it, ignoreCase = true) }
    }

    /**
     * Switches the process-wide extraction client, at most once per
     * [MODE_FLIP_COOLDOWN_MS]. Returns false when the mode cannot be changed
     * (someone else just changed it, or it changed too recently) — the caller
     * then gives up rather than thrashing the global flag.
     */
    private fun flipModeForRetry(seenMode: Boolean): Boolean = synchronized(modeLock) {
        if (useIosClientMode != seenMode) return true // already flipped by another resolve
        val now = System.currentTimeMillis()
        if (now - lastModeFlipAtMs < MODE_FLIP_COOLDOWN_MS) return false
        useIosClientMode = !seenMode
        lastModeFlipAtMs = now
        logger.info(
            "Extraction client mode -> {} (the previous mode resolved nothing)",
            if (useIosClientMode) "iOS" else "default",
        )
        true
    }

    private fun resolveAudioStreams(videoId: String, useIosClient: Boolean): List<AudioStream> {
        val extractor = ServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$videoId")
        if (extractor is YoutubeStreamExtractor) {
            // Process-wide mode (see class docs): SET, never reset. The old
            // reset-in-finally was itself the race — it could clear another
            // extraction's mode while that one was still fetching, which is
            // what forced every extraction to be serialized behind a mutex.
            YoutubeStreamExtractor.setFetchIosClient(useIosClient)
        }
        run {
            extractor.fetchPage()

            val candidates = extractor.audioStreams.orEmpty().filter { it.isUrl }
            if (candidates.isEmpty()) return emptyList()

            // Prefer streams with a known bitrate (good quality without
            // wasting the watch's bandwidth); rank across ALL of them so
            // failover/rotation can still reach every format.
            val withKnownBitrate = candidates.filter { it.averageBitrate > 0 }
            val ranked = if (withKnownBitrate.isNotEmpty()) withKnownBitrate else candidates
            return ranked.sortedWith(
                compareBy(
                    { if (it.format?.mimeType?.contains("mp4", ignoreCase = true) == true) 0 else 1 },
                    { kotlin.math.abs(it.averageBitrate - targetBitrateKbps) },
                )
            )
        }
    }

    /**
     * Extractor streams as rotation tickets. These URLs are live-verified to
     * stream past the CDN's ~1 MB per-URL transfer wall, so they also serve
     * as the fresh-ticket source for wall-marked videos.
     */
    private fun extractorTickets(streams: List<AudioStream>): List<LeanAudio> =
        streams.mapNotNull { s ->
            val url = s.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            LeanAudio(
                url = url,
                mimeType = s.format?.mimeType ?: "audio/mp4",
                bitrateKbps = s.averageBitrate,
                itag = s.itagItem?.id ?: 0,
                client = "extractor",
                // Same reason as the direct extractor target: skip the
                // proxy's length probe when the size is already known.
                contentLength = s.itagItem?.contentLength?.takeIf { it > 0L } ?: 0L,
            )
        }
}

/**
 * Extracts the session visitor id from YouTube's `sw.js_data` blob — a
 * `)]}'`-prefixed JSON array in which the id is the first long string
 * starting with "Cg". Real ids contain URL-encoded bytes (e.g. `%2F`), so
 * the only shape checks are the prefix, a sane length, and no whitespace.
 * Null when absent.
 */
internal fun visitorDataFrom(body: String): String? {
    val start = body.indexOf('[')
    if (start < 0) return null
    val root = runCatching { Json.parseToJsonElement(body.substring(start)) }.getOrNull() ?: return null
    fun find(e: JsonElement): String? = when (e) {
        is JsonArray -> e.firstNotNullOfOrNull { find(it) }
        is JsonPrimitive -> e.contentOrNull?.takeIf { s ->
            s.startsWith("Cg") && s.length >= 30 && s.none { it.isWhitespace() }
        }
        else -> null
    }
    return find(root)
}

/**
 * Pops the next rotation ticket from [queue] honouring byte-compatibility.
 *
 * - The same itag ALWAYS wins: byte offsets only encode the same timeline
 *   within the identical encoding, so a resumed stream must never switch
 *   itags (that would jump the audio to a different position).
 * - When [requireCompatible] is set and no same-itag ticket exists, the
 *   queue is left untouched and null is returned: the caller aborts
 *   instead of corrupting a live stream. Itag 0 (extractor-resolved
 *   targets) falls back to container MIME equality — the best available
 *   handle — before giving up.
 * - Without the compatibility requirement (nothing streamed yet), any
 *   ticket is acceptable.
 */
internal fun selectCompatibleTicket(
    queue: ArrayDeque<YoutubeGateway.LeanAudio>,
    preferItag: Int,
    preferMime: String?,
    requireCompatible: Boolean,
): YoutubeGateway.LeanAudio? {
    if (preferItag != 0) {
        val idx = queue.indexOfFirst { it.itag == preferItag }
        if (idx >= 0) return queue.removeAt(idx)
    }
    if (requireCompatible) {
        if (preferItag == 0 && preferMime != null) {
            val prefix = preferMime.substringBefore(';').trim()
            val idx = queue.indexOfFirst { it.mimeType.substringBefore(';').trim() == prefix }
            if (idx >= 0) return queue.removeAt(idx)
        }
        return null
    }
    return queue.removeFirstOrNull()
}

/**
 * Merges tickets from [fresh] into [existing], skipping URLs already known
 * and never exceeding [maxSize]. Appends by default; [prepend] puts the
 * fresh tickets at the HEAD (in their original order) so the next pop
 * prefers them — used for extractor tickets, which are the proven-unwalled
 * rotation source on throttled networks. Returns how many were added.
 */
internal fun mergeTickets(
    existing: ArrayDeque<YoutubeGateway.LeanAudio>,
    fresh: List<YoutubeGateway.LeanAudio>,
    maxSize: Int,
    prepend: Boolean = false,
): Int {
    if (fresh.isEmpty()) return 0
    val known = existing.mapTo(HashSet()) { it.url }
    var added = 0
    for (t in if (prepend) fresh.asReversed() else fresh) {
        if (existing.size >= maxSize) break
        if (!known.add(t.url)) continue
        if (prepend) existing.addFirst(t) else existing.addLast(t)
        added++
    }
    return added
}

/**
 * Client families whose raw URLs are live-verified to stream WHOLE songs
 * (no ~1 MB transfer wall): VISIONOS player URLs and extractor-built URLs
 * (which carry the deobfuscated `n`). Everything else (IOS, ANDROID_VR,
 * unknown) is wall-prone and gets the background extractor-ticket warm when
 * played.
 */
private fun isWallSafeClient(client: String): Boolean =
    client.equals("VISIONOS", ignoreCase = true) || client.equals("extractor", ignoreCase = true)

/**
 * The target the proxy streams from — one audio file, resolved from either a
 * lean player response, the extractor, or a rotation ticket.
 */
data class StreamTarget(
    val url: String,
    val mimeType: String,
    val itag: Int = 0,
    /**
     * Known byte length (0 = unknown). Lean resolutions carry it from the
     * player response so the proxy does not pay a length-probe round trip
     * before the first byte; extractor resolutions probe as before.
     */
    val contentLength: Long = 0L,
    /**
     * True when this URL's client family is known to hit the CDN's ~1 MB
     * transfer wall mid-song (IOS/VR/unknown). VISIONOS URLs are
     * live-verified wall-free and must NOT trigger the extractor warm —
     * that background extraction competes with the playback download and
     * showed up as slow tap-to-play on a real watch.
     */
    val needsExtractorWarm: Boolean = false,
)

/** Cache entry: the resolved CDN URL plus its expiry (URLs expire upstream). */
data class CachedStreamTarget(val target: StreamTarget, val expiresAtMillis: Long)

/** Extracts an 11-char YouTube video id from a full watch/short URL. */
internal fun extractVideoId(url: String?): String? {
    if (url.isNullOrBlank()) return null
    Regex("[?&]v=([a-zA-Z0-9_-]{11})").find(url)?.let { return it.groupValues[1] }
    Regex("youtu\\.be/([a-zA-Z0-9_-]{11})").find(url)?.let { return it.groupValues[1] }
    Regex("/shorts/([a-zA-Z0-9_-]{11})").find(url)?.let { return it.groupValues[1] }
    return null
}

/**
 * Picks the SHARPEST thumbnail from NewPipeExtractor's Image list (the
 * largest one). The old min-height pick grabbed the 60px icon, which the
 * watch then displayed upscaled — the single biggest source of the
 * "blurry, cheap" artwork look.
 */
internal fun bestThumbnailUrl(thumbnails: List<Image>?): String? =
    thumbnails?.maxByOrNull { it.height.takeIf { h -> h > 0 } ?: 0 }?.url
        ?: thumbnails?.firstOrNull()?.url

/** Splits [text] into lowercase alphanumeric tokens ("AC/DC — Live!" -> ac dc live). */
private fun queryTokens(text: String): Set<String> =
    text.lowercase()
        .split(Regex("[^a-z0-9]+"))
        .filter { it.isNotBlank() }
        .toSet()

/**
 * True when [album]'s uploader matches the query meaningfully enough to
 * count as an "uploader-side hit" for the album search.
 *
 * An uploader that merely ECHOES the query (same normalized token set as
 * the query — e.g. "Starboy" by "Starboy") adds no signal: it is usually
 * the same-named auto-single page or a publisher named after the song.
 * It must not be treated as a real artist match, because doing so would
 * suppress the dominant-artist cross-reference and bury the canonical
 * album under the namesake.
 */
internal fun hasMeaningfulUploaderMatch(keyTokens: Set<String>, album: AlbumDto): Boolean {
    val u = queryTokens(album.uploader)
    if (u.isEmpty()) return false
    if (!keyTokens.any { it in u }) return false
    // Degenerate: uploader == query. Not meaningful.
    if (u.size == keyTokens.size && u.containsAll(keyTokens)) return false
    return true
}

/**
 * Album search relevance ranking.
 *
 * YouTube's "music_albums" search is name-fuzzy and happily returns
 * same-named albums by completely different artists/publishers. Ranking:
 *
 *  1. If ANY result contains every query token across name + uploader
 *     (e.g. "Thriller Michael Jackson"), those fully-matching albums are the
 *     answer set — the wrong-artist namesakes are dropped entirely.
 *  2. Otherwise fall back to partial scoring (name matches weigh more than
 *     uploader matches, exact normalized name match leads) and trim results
 *     that share no token at all with the query.
 *  3. If NOTHING matches the query (fuzzy/other-script queries), keep the
 *     original order — never nuke the result page over an imperfect query.
 *  4. Among score ties, an uploader that echoes the query word-for-word is
 *     demoted (same-named auto-single pages carry no artist identity).
 */
internal fun rankAlbums(
    query: String,
    albums: List<AlbumDto>,
    dominantArtist: String? = null,
): List<AlbumDto> {
    val qTokens = queryTokens(query)
    if (albums.isEmpty() || qTokens.isEmpty()) return albums

    fun nameTokensOf(a: AlbumDto) = queryTokens(a.name)
    fun uploaderTokensOf(a: AlbumDto) = queryTokens(a.uploader)
    fun scoreOf(a: AlbumDto): Int {
        val name = nameTokensOf(a)
        val uploader = uploaderTokensOf(a)
        var score = qTokens.count { it in name } * 2 + qTokens.count { it in uploader }
        if (name == qTokens) score += 4 // exact normalized album-name match
        return score
    }

    val fullyMatching = albums.filter { a ->
        val all = nameTokensOf(a) + uploaderTokensOf(a)
        qTokens.all { it in all }
    }
    val pool = if (fullyMatching.isNotEmpty()) fullyMatching else albums
    val best = pool.maxOf { scoreOf(it) }
    if (best <= 0) return albums

    // When the query carries an artist-ish token (people names usually are
    // the LAST tokens), break score ties by how much of the uploader matches
    // — that is what separates the real "Kesariya" album by Arijit Singh
    // from same-named uploads by random publishers.
    fun uploaderShareOf(a: AlbumDto): Float {
        val u = uploaderTokensOf(a)
        if (u.isEmpty()) return 0f
        return qTokens.count { it in u }.toFloat() / u.size
    }

    // YouTube Music album search returns auto-generated SINGLE pages for a
    // bare song-title query: the album name equals the song, there is ONE
    // track, and the publisher is unverified. A real album is a multi-track
    // page (and usually artist-channel verified). So among equal-score
    // candidates: multi-track albums first, then track count, then verified
    // uploader, then uploader-token share.
    fun multiTrackTier(a: AlbumDto): Int = if (a.trackCount > 1) 1 else 0

    // When the track search found a dominant artist, albums whose uploader
    // carries that artist's tokens are tier 1 — that is how the REAL
    // "Kesariya" album by Arijit Singh beats a dozen same-named auto-singles.
    val artistTokens = dominantArtist?.let(::queryTokens).orEmpty()
    fun artistTier(a: AlbumDto): Int {
        if (artistTokens.isEmpty()) return 0
        val u = uploaderTokensOf(a)
        // ALL artist tokens must be present in the uploader: "Arijit Singh"
        // should match the official album but NOT "Suraaj Singh" or
        // "Shashwat Singh" (shared surname token only).
        return if (u.isNotEmpty() && artistTokens.all { it in u }) 1 else 0
    }

    // A same-named auto-single page's uploader literally repeats the query
    // ("Starboy" by "Starboy"). It carries no artist identity — demote it
    // ahead of the uploader-share tiebreak so a distinct uploader wins ties.
    fun echoUploaderPenalty(a: AlbumDto): Int =
        if (uploaderTokensOf(a) == qTokens) 1 else 0

    return pool
        .filter { scoreOf(it) > 0 }
        .sortedWith(
            // When a dominant artist was found (bare song-title query where
            // every candidate is an unverified auto-single), that artist's
            // album must lead regardless of name-length scoring — the exact-
            // name bonus would otherwise keep letting one-track publisher
            // junk beat the real multi-track album.
            compareByDescending<AlbumDto> { artistTier(it) }
                .thenByDescending { scoreOf(it) }
                .thenByDescending { multiTrackTier(it) }
                .thenByDescending { it.trackCount }
                .thenByDescending { it.uploaderVerified }
                .thenByDescending { -echoUploaderPenalty(it) }
                .thenByDescending { uploaderShareOf(it) }
        )
}
