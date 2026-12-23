package com.wearsic.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// Precompiled: these run on EVERY search and on every scored row. Compiling
// a Regex per call was pure per-request garbage on the hottest metadata path.
private val SEARCH_WHITESPACE_RE = Regex("\\s+")
private val SEARCH_PARENTHETICAL_RE = Regex("\\([^)]*\\)|\\[[^]]*\\]")
private val SEARCH_MEDIA_SUFFIX_RE =
    Regex("(?i)\\b(official\\s*)?(video|audio|lyrics?|music\\s*video)\\b\\s*$")
private val SEARCH_ARTIST_SEPARATOR_RE = Regex("\\s+[-–—]\\s+")
private val SEARCH_NON_WORD_RE = Regex("\\W+")
private val SEARCH_NON_ALNUM_RE = Regex("[^a-z0-9]+")
private val SEARCH_LEADING_ARTICLES = setOf("the", "a", "an")

/**
 * /api/search returns YouTube Music metadata directly - official titles,
 * artists, durations and artwork with REAL YouTube videoIds. No surrogate
 * ids, no second matching step: results play immediately.
 *
 * Fallback contract (see OrchestratorFallbackTest):
 *   YTM usable results   -> return them; only stream prefetch runs behind
 *                           the response (warms the CDN-URL cache)
 *   YTM empty/unusable/failed -> direct NewPipeExtractor YouTube search so the
 *                           watch still gets results instead of an empty page
 *
 * Legacy `it:<id>` ids saved by pre-1.5 builds (favorites/playlists from the
 * old iTunes layer) still resolve via the persistent match store.
 */
class MetadataSearchOrchestrator(
    private val metadata: MetadataSource,
    private val youtube: YoutubeMetadataClient,
    /**
     * Legacy surrogate -> videoId matches (pre-1.5 `it:<id>` ids). YTM ids
     * need no matching, but saved favorites from the old iTunes layer replay
     * instantly when their match survived. Nullable so tests run in-memory.
     * Read-only: no new matches are ever written since the iTunes layer was
     * removed — this only serves rows persisted by older builds.
     */
    private val persistentMatches: MatchPersistence? = null,
    /**
     * Fire-and-forget "warm this prefetched target's CDN path" hook
     * (`AudioProxy::warmUpstream`). Pools the host connection and heats the
     * edge a few seconds before the likely tap, so the tap's own request
     * opens fast instead of paying a cold first byte (live-seen: 3.8s).
     */
    private val warmUpstream: ((videoId: String, url: String) -> Unit)? = null,
    /**
     * Fire-and-forget transcode warm (`Transcoder::prefetch`). A song YouTube
     * only offers in Opus/WebM needs server-side AAC conversion, and warming it
     * here means the tap (and every seek after it) is served from a file
     * instead of starting ffmpeg at byte 0.
     */
    private val warmTranscode: ((videoId: String, url: String, mimeType: String, contentLength: Long) -> Unit)? = null,
    /**
     * Shared prewarm rate limiter (the same instance the `/api/prewarm`
     * endpoint draws from). The background warm loop acquires one permit
     * per resolution and stops when the bucket is empty, so warming the
     * top-5 search rows can never become unbounded upstream work.
     * Nullable so unit tests run unthrottled.
     */
    private val prewarmLimiter: RateLimiter? = null,
) {
    companion object {
        private val logger = org.slf4j.LoggerFactory.getLogger("search")
        /**
         * How many rows are pre-resolved per list. Five (the visible
         * first screen of search results), and the warm stays LEAN-ONLY
         * and strictly sequential behind the foreground-yield check in
         * [prefetch]: every extra row costs one InnerTube round trip in
         * the background, but it can never enter the ~10s extractor or
         * run while a foreground tap is starting — rows 3–5 resolve
         * before the user scrolls to them instead of on the tap.
         */
        private const val PREFETCH_COUNT = 5


        /** Prefix used by the removed iTunes layer; kept for legacy replay. */
        const val LEGACY_IT_PREFIX = "it:"

        /**
         * TTL for a positively resolved album (album membership is stable —
         * 24h is conservative) vs a miss (1h, so a track whose catalog row
         * gains an album later can still resolve).
         */
        private const val ALBUM_RESOLVE_TTL_MS = 24L * 60 * 60 * 1000
        private const val ALBUM_RESOLVE_MISS_TTL_MS = 60L * 60 * 1000

        /**
         * Wall-clock budget for one metadata search. A hung fetch must never
         * park a SingleFlight key forever — later identical queries would hang
         * with it until restart. Timeouts fall through to the same empty path
         * as failures (and are never cached).
         */
        private const val SEARCH_TIMEOUT_MS = 30_000L

        /**
         * Total budget for one search across the exact query + relaxed
         * variants: enough to rescue a missed song without letting deep
         * multi-query searches turn a normal tap slow.
         */
        private const val SEARCH_TOTAL_BUDGET_MS = 22_000L

        /**
         * General-YouTube consult budget. A weak/missing exact page asks the
         * unfiltered index for the real upload, but that fetch must never
         * make a first search hang: 5s is plenty to either find it or move
         * on.
         */
        private const val SEARCH_GENERAL_TIMEOUT_MS = 5_000L

        /**
         * First-page budget (offset 0) is much tighter than the deep-paging
         * budget: users should see results fast. Relaxed variants only run
         * while this remains.
         */
        private const val SEARCH_FIRST_PAGE_BUDGET_MS = 5_500L

        /**
         * InnerTube VIDEO-shelf rescue budget. One POST typically answers in
         * ~0.5s and returns the same unreleased/rip uploads the NewPipe scrape
         * used to hunt for in 2-4s. Two seconds is generous; a failure falls
         * through to the (bounded) scrape.
         */
        private const val SEARCH_VIDEOS_TIMEOUT_MS = 2_000L

        /**
         * Minimum rows for a page to be answerable without a rescue. Short
         * pages are normal (YTM shelves often hold 10-14 usable rows); the
         * old "must fill the whole requested window" rule sent every short
         * page into seconds of rescue for no benefit.
         */
        private const val MIN_USABLE_ROWS = 5

        /**
         * A row this close to the query is the answer, even when the rest of
         * the page is same-artist filler or karaoke covers. Without this, a
         * query like "arijit singh kesariya" (exact song at #1, then other
         * Arijit songs) failed the half-strong rule and paid for a general
         * scrape it never needed.
         */
        private const val STRONG_TOP_SCORE = 0.75f

        /**
         * How long a built search pool is reused before re-fetching. Paging
         * slides within it; Show more extends it only when needed.
         */
        private const val SEARCH_POOL_TTL_MS = 15 * 60 * 1000L

        /**
         * Deepest a single search request may fetch. Paging slices this
         * window (e.g. page 1 = rows 0..9, page 2 = 10..19, …).
         */
        private const val MAX_FETCH = 50
    }

    /** Read-only view over persisted legacy surrogate matches (SQLite). */
    interface MatchPersistence {
        fun getMatchedVideoId(surrogateId: String): String?
    }

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val matchCache = BoundedCache<String, String>(maxSize = 256)

    /**
     * Counts fallback invocations; exposed for tests to prove that usable
     * YTM results never trigger the synchronous YouTube fallback.
     */
    private val fallbackCount = AtomicInteger()
    val youtubeFallbackCount: Int get() = fallbackCount.get()

    /**
     * Merged, ranked pool per normalized query, so pagination is stable and
     * non-repeating: every offset slices the same underlying ordered pool,
     * and "Show more" only extends it when a deeper window is requested.
     */
    private class SearchPool(val tracks: List<TrackDto>, val expiresAt: Long)

    private val searchPoolCache = BoundedCache<String, SearchPool>(64)
    /** Identical cache misses share one upstream build instead of duplicating it. */
    private val searchPoolFlights = SingleFlight<String, List<TrackDto>>()

    /** Cache-admin handles (see ServerCaches.kt). */
    internal fun cacheHandles(): Map<String, CacheHandle> = mapOf(
        "matches" to matchCache.handle(),
        "search-pool" to searchPoolCache.handle(),
        "album-resolve" to albumResolveCache.handle(),
    )

    /** Keep a slow, shallow build from replacing a deeper page that finished first. */
    private fun cacheSearchPool(query: String, tracks: List<TrackDto>) {
        if (tracks.isEmpty()) return
        synchronized(searchPoolCache) {
            val current = searchPoolCache.get(query)
            val merged = if (current != null && current.expiresAt >= System.currentTimeMillis()) {
                if (current.tracks.size >= tracks.size) current.tracks else tracks
            } else {
                tracks
            }
            searchPoolCache.put(
                query,
                SearchPool(merged, System.currentTimeMillis() + SEARCH_POOL_TTL_MS),
            )
        }
    }

    suspend fun search(query: String, limit: Int = 10, offset: Int = 0): List<TrackDto> =
        LatencyMetrics.time("search.total") { searchInternal(query, limit, offset) }

    private suspend fun searchInternal(query: String, limit: Int, offset: Int): List<TrackDto> {
        val normalized = query.trim().replace(SEARCH_WHITESPACE_RE, " ")
        if (normalized.length < 2) return emptyList()
        require(normalized.length <= 200) { "Search query is too long" }
        val offsetClamped = offset.coerceAtLeast(0)
        val requiredEnd = (offsetClamped + limit).coerceIn(1, MAX_FETCH)
        val now = System.currentTimeMillis()

        val entry = searchPoolCache.get(normalized)
        if (entry == null || now > entry.expiresAt) {
            // First build: keep it fast — only enough rows for the requested
            // window (no speculative 2x fetches on the first page).
            val budget = if (offsetClamped == 0) SEARCH_FIRST_PAGE_BUDGET_MS else SEARCH_TOTAL_BUDGET_MS
            val built = searchPoolFlights.run("$normalized@$requiredEnd") {
                // Another caller may have filled the cache before this flight
                // became the winner; never repeat its upstream work.
                searchPoolCache.get(normalized)
                    ?.takeIf { System.currentTimeMillis() <= it.expiresAt && it.tracks.size >= requiredEnd }
                    ?.tracks
                    ?: buildPool(normalized, requiredEnd, budget, emptyList())
            }
            // Empty usually means an upstream timeout/failure. Caching it for
            // five minutes turned one transient miss into a long empty page.
            cacheSearchPool(normalized, built)
            return built.drop(offsetClamped).take(limit)
        }

        var pool = entry.tracks
        if (pool.size < requiredEnd) {
            // "Show more": extend the pool to cover the deeper window.
            val extended = searchPoolFlights.run("$normalized@$requiredEnd") {
                val current = searchPoolCache.get(normalized)?.tracks ?: pool
                if (current.size >= requiredEnd) current
                else buildPool(normalized, requiredEnd, SEARCH_TOTAL_BUDGET_MS, current)
            }
            cacheSearchPool(normalized, extended)
            pool = extended
        }
        return pool.drop(offsetClamped).take(limit)
    }

    /**
     * Builds (or extends from [seed]) the merged+ranked pool for a query up
     * to [maxTake] rows. YTM exact → strong fast path → general YouTube
     * consult → relaxed variants, all under [budgetMs].
     */
    private suspend fun buildPool(
        normalized: String,
        maxTake: Int,
        budgetMs: Long,
        seed: List<TrackDto>
    ): List<TrackDto> {
        val collectLimit = maxTake.coerceAtMost(MAX_FETCH)
        val startedAt = System.currentTimeMillis()
        // Per-phase timings for the one-line search breakdown log below.
        var ytmMs = 0L
        var videosMs = 0L
        var generalMs = 0L
        val byId = LinkedHashMap<String, TrackDto>()
        if (seed.isNotEmpty()) {
            for (t in seed) {
                if (!byId.containsKey(t.videoId)) byId[t.videoId] = t
            }
        }
        // A hard cap for temporary collection: weak sources may fill the
        // window, so rescue sources need room; the final slice trims back to
        // exactly `maxTake` after ranking.
        val safetyCap = (maxTake * 3).coerceAtMost(MAX_FETCH)

        // ONE deadline for the whole page, enforced at EVERY step.
        //
        // Before this, only the relaxed-variant loop checked the budget: the
        // first YouTube Music fetch alone could burn SEARCH_TIMEOUT_MS (30s)
        // against a documented 7s first-page budget. "Fast first page" was a
        // promise the code did not keep, and the watch spun for the whole
        // overrun.
        fun remainingMs(): Long = (budgetMs - (System.currentTimeMillis() - startedAt)).coerceAtLeast(0L)
        fun stepTimeout(requested: Long, floor: Long = 600L): Long =
            remainingMs().coerceIn(0L, requested).coerceAtLeast(floor)

        fun addAll(tracks: List<TrackDto>) {
            for (t in tracks) {
                if (!byId.containsKey(t.videoId)) byId[t.videoId] = t
                if (byId.size >= safetyCap) break
            }
        }

        // 1. EXACT query on YouTube Music first.
        if (byId.size < safetyCap && remainingMs() > 0) {
            val ytmStarted = System.currentTimeMillis()
            val ytmExact = withTimeoutOrNull(stepTimeout(SEARCH_TIMEOUT_MS)) {
                try {
                    metadata.searchSongs(normalized, collectLimit)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyList()
                }
            }
                .also { LatencyMetrics.record("search.ytm", System.currentTimeMillis() - ytmStarted) }
                ?.filter { it.videoId.isNotBlank() }?.distinctBy { it.videoId }?.take(collectLimit)
                ?: emptyList()
            ytmMs = System.currentTimeMillis() - ytmStarted
            if (ytmExact.isNotEmpty()) {
                prefetch(ytmExact.take(PREFETCH_COUNT))
                addAll(ytmExact.map { metadata.toTrackDto(it) })
            }
        }

        // 2. Fast path: the exact query alone produced a usable page — answer
        //    NOW.
        //
        // The bar used to be "full requested window AND half the rows strong".
        // In practice YTM often returns 10-14 usable rows (short shelf), and a
        // query like "arijit singh kesariya" puts the exact song at #1 with
        // other Arijit tracks behind it. Both were perfectly usable pages, yet
        // both failed that rule and paid for a general-YouTube scrape
        // (live-measured 2.3-4.4s) plus the relaxed loop.
        //
        // New bar: at least a handful of rows AND either one row that is
        // clearly the answer (>= STRONG_TOP_SCORE) or the old full-page
        // half-strong shape. Ranking puts the answer first either way.
        //
        // Checked after EVERY rescue step, not just once: a weak first page
        // used to run the general consult AND all five relaxed variants even
        // after a rescue had already produced a good page — seconds of extra
        // upstream per search, paid while the watch sits behind the shimmer.
        val scoreQuery = scoringQuery(normalized)
        // Tokenising the query once per search instead of once per candidate
        // row (bestScore + strongMatchCount + the final sort used to redo it).
        val scoreTokens = normalizedTokens(scoreQuery)
        fun bestScore(): Float =
            byId.values.maxOfOrNull { overlapScore(it, scoreTokens) } ?: 0f
        fun goodEnough(): Boolean {
            if (byId.size < minOf(maxTake, MIN_USABLE_ROWS)) return false
            if (bestScore() >= STRONG_TOP_SCORE) return true
            return byId.size >= maxTake &&
                strongMatchCount(byId.values, scoreTokens).let { it > 0 && it * 2 >= maxTake }
        }

        // One compact line per search so a slow real-world search is
        // attributable at a glance (server time vs which rescue ran) without
        // guessing from aggregates. Total includes ranking/merge.
        fun logBreakdown(): List<TrackDto> {
            logger.info(
                "search '{}' -> {} rows [ytm={}ms videos={}ms general={}ms total={}ms]",
                normalized, byId.size, ytmMs, videosMs, generalMs,
                System.currentTimeMillis() - startedAt,
            )
            return rankByQueryOverlap(byId.values.toList(), scoreQuery)
        }

        if (goodEnough()) {
            return logBreakdown()
        }

        // 3. Fast rescue: YouTube Music's VIDEO shelf (one InnerTube POST,
        //    ~0.5s). It searches the same index as the NewPipe scrape and DOES
        //    return unreleased uploads/leaks that the Songs shelf omits —
        //    live-verified with "lil tjay mary jane", where the Songs shelf had
        //    no exact row but the video shelf returned it at #1. This is the
        //    rescue for the common "exact song missing from the catalog" case.
        var videosAnswered = false
        if (byId.size < safetyCap && remainingMs() > 0) {
            val videosStarted = System.currentTimeMillis()
            val videos = withTimeoutOrNull(stepTimeout(SEARCH_VIDEOS_TIMEOUT_MS, 300L)) {
                try {
                    metadata.searchVideos(normalized, collectLimit)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyList()
                }
            } ?: emptyList()
            LatencyMetrics.record("search.videos", System.currentTimeMillis() - videosStarted)
            videosMs = System.currentTimeMillis() - videosStarted
            if (videos.isNotEmpty()) {
                videosAnswered = true
                addAll(videos.filter { it.videoId.isNotBlank() }.distinctBy { it.videoId }.map { metadata.toTrackDto(it) })
            }
            if (goodEnough()) return logBreakdown()
        }

        // 4. Slow rescue: NewPipe general YouTube (2-4s). Only when the fast
        //    video shelf could not answer at all (blocked/timed out). Once it
        //    returned rows, scraping the SAME index cannot improve the page —
        //    it only adds seconds to the wait.
        if (!videosAnswered && byId.size < safetyCap && remainingMs() > 0) {
            val generalStarted = System.currentTimeMillis()
            val ytExact = withTimeoutOrNull(stepTimeout(SEARCH_GENERAL_TIMEOUT_MS, 300L)) {
                youtube.searchGeneral(normalized, collectLimit)
            } ?: emptyList()
            LatencyMetrics.record("search.general", System.currentTimeMillis() - generalStarted)
            generalMs = System.currentTimeMillis() - generalStarted
            val beforeYouTube = byId.size
            addAll(ytExact)
            if (byId.size > beforeYouTube) fallbackCount.incrementAndGet()
            if (goodEnough()) return logBreakdown()
        }

        // 5. Relaxed variants top up remaining slots, while budget allows.
        //
        // Each variant is capped by what is LEFT of the page budget, with no
        // floor bump: `stepTimeout`'s 600ms floor used to let every one of
        // the five variants overrun a nearly-spent budget, so a hopeless
        // query could hold the watch ~1.5s past its own deadline (measured
        // 8.3s against a 7s first-page budget).
        for (q in relaxedQueries(normalized)) {
            if (byId.size >= safetyCap) break
            val left = remainingMs()
            if (left <= 200L) break
            addAll(fetchWindowOnce(q, collectLimit, left))
            if (goodEnough()) break
        }

        return logBreakdown()
    }

    /**
     * One query window = metadata source, then the YouTube scrape fallback.
     *
     * [timeoutMs] is the budget for the WHOLE window, not per stage: both
     * stages share one deadline, otherwise a slow metadata call plus a slow
     * scrape could each spend the full budget and double the caller's wait.
     */
    private suspend fun fetchWindowOnce(
        query: String,
        take: Int,
        timeoutMs: Long = SEARCH_TIMEOUT_MS
    ): List<TrackDto> {
        val startedAt = System.currentTimeMillis()
        fun left(): Long = (timeoutMs - (System.currentTimeMillis() - startedAt)).coerceAtLeast(0L)
        val tracks = withTimeoutOrNull(timeoutMs) {
            try {
                metadata.searchSongs(query, take)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        }?.filter { it.videoId.isNotBlank() }?.distinctBy { it.videoId }?.take(take)
            ?: emptyList()
        if (tracks.isNotEmpty()) {
            prefetch(tracks.take(PREFETCH_COUNT))
            return tracks.map { metadata.toTrackDto(it) }
        }
        fallbackCount.incrementAndGet()
        val fallback = withTimeoutOrNull(left()) {
            youtube.search(query, take)
        } ?: emptyList()
        return fallback.filter { it.videoId.isNotBlank() }.distinctBy { it.videoId }.take(take)
    }

    /**
     * Query text used for overlap scoring/ranking: strip bracketed asides and
     * trailing "official video/audio/lyrics" noise so a noisy query still
     * recognises its own song ("the weeknd blinding lights official video" →
     * "the weeknd blinding lights"). Falls back to the original when stripping
     * leaves nothing.
     */
    private fun scoringQuery(query: String): String {
        val noParen = stripParentheticals(query)
        val noSuffix = stripMediaSuffix(noParen)
        return noSuffix.ifEmpty { query }
    }

    private fun stripParentheticals(query: String): String =
        query
            .replace(SEARCH_PARENTHETICAL_RE, " ")
            .replace(SEARCH_WHITESPACE_RE, " ")
            .trim()

    private fun stripMediaSuffix(query: String): String =
        query
            .replace(SEARCH_MEDIA_SUFFIX_RE, "")
            .replace(SEARCH_WHITESPACE_RE, " ")
            .trim()

    /**
     * Progressive relaxations of a query. Used both when the exact query
     * finds nothing and to top up a short/weak result page: strip
     * parentheticals, strip "official video/audio/lyrics" suffixes, drop a
     * leading article, keep only the part after an artist separator
     * ("X - Song"), and try the last two words.
     */
    private fun relaxedQueries(query: String): List<String> {
        val out = mutableListOf<String>()
        val noParen = stripParentheticals(query)
        if (noParen != query && noParen.isNotEmpty()) out += noParen
        val noSuffix = stripMediaSuffix(noParen)
        if (noSuffix.isNotEmpty() && noSuffix != noParen) out += noSuffix
        // "Lil Tjay x Pop Smoke - Mary Jane (Unreleased Audio)" -> try the
        // part after the last separator: "Mary Jane (Unreleased Audio)".
        val parts = noSuffix.split(SEARCH_ARTIST_SEPARATOR_RE)
        if (parts.size > 1) {
            val remainder = parts.last().trim()
            if (remainder.length >= 4 && remainder != noSuffix) out += remainder
        }
        val words = noSuffix.split(" ")
        if (words.size > 2) {
            out += words.takeLast(2).joinToString(" ")
            val noLead = words
                .filterIndexed { i, w -> !(i == 0 && w.lowercase() in SEARCH_LEADING_ARTICLES) }
                .joinToString(" ")
            if (noLead != noSuffix && noLead.isNotEmpty()) out += noLead
        }
        return out.distinct().take(5)
    }

    /** Lowercased, non-trivial word tokens of a string. */
    private fun normalizedTokens(s: String): Set<String> =
        s.lowercase().split(SEARCH_NON_WORD_RE).filter { it.length > 1 }.toSet()

    /**
     * Fraction of query tokens present in the track's title/artist. 1f =
     * every query word appears; 0f = no overlap.
     */
    private fun overlapScore(t: TrackDto, queryTokens: Set<String>): Float {
        if (queryTokens.isEmpty()) return 0f
        val ht = normalizedTokens((t.title ?: "") + " " + (t.uploader ?: ""))
        val hit = ht.count { it in queryTokens }
        return hit.toFloat() / queryTokens.size
    }

    private fun strongMatchCount(items: Collection<TrackDto>, queryTokens: Set<String>): Int =
        items.count { overlapScore(it, queryTokens) >= 0.5f }

    /** Stable relevance sort: best token overlap first, ties keep original order. */
    private fun rankByQueryOverlap(items: List<TrackDto>, q: String): List<TrackDto> {
        val queryTokens = normalizedTokens(q)
        return items.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<TrackDto>> { overlapScore(it.value, queryTokens) }
                    .thenBy { it.index }
            )
            .map { it.value }
    }

    /**
     * Warms the stream cache for already-known videoIds (album/playlist open,
     * radio results): by the time the user reads the list and taps, the first
     * tracks resolve instantly instead of queueing a cold extraction.
     */
    fun prefetchVideoIds(videoIds: List<String>, max: Int = PREFETCH_COUNT) {
        val ids = videoIds.filter { it.isNotBlank() && !it.startsWith(LEGACY_IT_PREFIX) }.distinct().take(max.coerceAtLeast(1))
        if (ids.isEmpty()) return
        prefetch(ids.map { YtmTrack(videoId = it) })
    }

    private var prefetchJob: Job? = null

    // Count of in-flight foreground playback requests, NOT a boolean: with two
    // overlapping playback requests (taps on consecutive queue items), the
    // first request's finally previously cleared the shared flag while the
    // second was still starting, and the background prefetch warm resumed
    // heavy extraction I/O during that request's startup window — the exact
    // contention this mechanism exists to prevent.
    private val foregroundPlaybackDemand =
        java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Top-first, event-driven warmup. There is deliberately no fixed delay:
     * the next candidate starts only after the previous resolution finishes,
     * and background work stops before starting another extraction whenever a
     * foreground playback request is waiting.
     */
    @Synchronized
    private fun prefetch(tracks: List<YtmTrack>) {
        if (tracks.isEmpty()) return
        // Replace any in-flight warm instead of returning early. The old
        // early-return silently dropped the warm for the NEWEST results — a
        // search issued while a previous prefetch was still running (normal
        // while typing) left the visible rows cold. Cancelling here is safe:
        // streamTarget's single-flight is reference-counted, so a foreground
        // playback request that joined the same resolution is not cancelled
        // with this caller.
        prefetchJob?.cancel()
        prefetchJob = backgroundScope.launch {
            for (track in tracks) {
                if (!isActive || foregroundPlaybackDemand.get() > 0) break
                if (prewarmLimiter != null && !prewarmLimiter.tryAcquire("background-prefetch")) break
                try {
                    // LEAN ONLY. Resolving a row the user never taps must never
                    // spend ~10s inside the extractor: that was the queue a
                    // tap landed behind (the "sits there, then 404s" mode).
                    val target = youtube.streamTarget(track.videoId, allowExtraction = false)
                    if (target != null) {
                        warmUpstream?.invoke(track.videoId, target.url)
                        // Whole-song AAC conversion is the heaviest warm there
                        // is (a full download + an ffmpeg run). Row #1 is the
                        // likely tap and gets it; row #2 keeps only its cheap
                        // CDN warm. A tap on row #2 transcodes from byte 0
                        // without waiting behind row #1's background job.
                        if (track === tracks.first()) {
                            warmTranscode?.invoke(track.videoId, target.url, target.mimeType, target.contentLength)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Continue to the next candidate after a warmup miss.
                }
            }
        }
    }

    suspend fun <T> withForegroundPlayback(block: suspend () -> T): T {
        foregroundPlaybackDemand.incrementAndGet()
        return try {
            block()
        } finally {
            foregroundPlaybackDemand.decrementAndGet()
        }
    }

    /** Current foreground playback demand (0 = idle); warm paths poll this to yield. */
    fun foregroundDemand(): Int = foregroundPlaybackDemand.get()

    /**
     * Resolve [requestedId] to a playable target and warm the server-side CDN
     * path WITHOUT streaming audio back to the caller.
     *
     * Why this exists: the watch used to "warm" a track by requesting
     * `/api/stream/{id}` with `Range: bytes=0-0`. The proxy deliberately runs
     * tiny-window requests to the natural EOF (clamping left the socket
     * silent in live testing), so that probe pumped the WHOLE song through the
     * response until the client disconnect was noticed. On a LAN that is
     * harmless; over Tailscale Funnel it relays an entire track through the
     * tailnet, competing with the real playback request and forcing a second
     * TLS connection. This resolves the same target (single-flighted with the
     * playback request) and answers with a tiny JSON body instead.
     *
     * Returns true when a playable target is cached and ready.
     */
    suspend fun prewarm(requestedId: String): Boolean {
        val realId = resolveStreamVideoId(requestedId) ?: return false
        val target = try {
            // A prewarm must never pay for (or occupy a slot in) the blocking
            // NewPipe extractor — that work belongs to a foreground /stream
            // tap. Lean-only resolution is enough to heat the CDN edge.
            youtube.streamTarget(realId, allowExtraction = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        } ?: return false
        // Heat the CDN edge on the SERVER side (one ranged byte, bounded).
        // This is what makes the next track's tap start instantly; it costs
        // the watch nothing.
        warmUpstream?.invoke(realId, target.url)
        warmTranscode?.invoke(realId, target.url, target.mimeType, target.contentLength)
        return true
    }

    /**
     * YTM search ids are real YouTube ids and pass through unchanged.
     * Legacy `it:<id>` ids consult the in-memory + persisted match store.
     */
    suspend fun resolveStreamVideoId(requestedId: String): String? {
        if (!requestedId.startsWith(LEGACY_IT_PREFIX)) return requestedId
        matchCache.get(requestedId)?.let { return it }
        persistentMatches?.let { store ->
            // The stored callback reads SQLite (blocking JDBC). Run it on the
            // IO dispatcher so a match lookup never stalls a Ktor call
            // thread the way a WAL checkpoint can.
            val cached = withContext(Dispatchers.IO) {
                runCatching { store.getMatchedVideoId(requestedId) }.getOrNull()
            }
            cached?.let {
                matchCache.put(requestedId, it)
                return it
            }
        }
        return null
    }

    /** Cancels any in-flight prefetch; call on server shutdown in tests. */
    fun shutdown() {
        prefetchJob?.cancel()
        backgroundScope.coroutineContext[Job]?.cancel()
    }

    // ---------------- Album resolution (player disc tap) ----------------

    private data class CachedAlbum(val album: AlbumDto?, val expiresAt: Long)

    private val albumResolveCache = BoundedCache<String, CachedAlbum>(64)

    /**
     * Resolves the album that [videoId] belongs to, best-effort.
     *
     * Called when the watch taps the player disc ("open the album for this
     * song"). Two steps, each cheap and already-cached:
     *
     *  1. A YouTube Music SONG search for "title artist" pins the exact row
     *     (same title + same uploader) and reads its album name.
     *  2. The album search resolves that name to a playable album playlist
     *     URL, preferring a result whose uploader matches the track's
     *     artist (so same-named albums by other artists are skipped).
     *
     * Anything ambiguous returns null: opening the WRONG album is worse than
     * opening none. Intent is explicit — the caller must not conflate "no
     * album" with "try harder on the client".
     */
    suspend fun resolveAlbum(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long = 0L,
    ): AlbumDto? {
        if (!YoutubeGateway.VIDEO_ID_RE.matches(videoId)) return null
        val now = System.currentTimeMillis()
        albumResolveCache.get(videoId)?.let { if (it.expiresAt > now) return it.album }

        val result = runCatching {
            val row = bestAlbumRow(
                metadata.searchSongs(
                    listOf(title.trim(), artist.trim()).filter { it.isNotEmpty() }.joinToString(" "),
                    8,
                ),
                title,
                artist,
                durationMs,
            ) ?: return@runCatching null
            val albumName = row.album?.takeIf { it.isNotBlank() } ?: return@runCatching null
            bestAlbumMatch(albumName, youtube.searchAlbums(albumName), artist)
        }.getOrNull()

        albumResolveCache.put(
            videoId,
            CachedAlbum(
                result,
                now + if (result != null) ALBUM_RESOLVE_TTL_MS else ALBUM_RESOLVE_MISS_TTL_MS,
            ),
        )
        return result
    }

    /**
     * The row from a song search that is the SAME track as [title]/[artist].
     * Null when nothing matches confidently — a wrong row would ship the
     * wrong album name.
     */
    internal fun bestAlbumRow(
        rows: List<YtmTrack>,
        title: String,
        artist: String,
        durationMs: Long = 0L,
    ): YtmTrack? {
        val qTitle = normalizeTrackText(title)
        val qArtist = normalizeTrackText(artist)
        if (qTitle.isBlank()) return null
        var best: YtmTrack? = null
        var bestScore = 0
        for (row in rows) {
            val rTitle = normalizeTrackText(row.title)
            val rArtist = normalizeTrackText(row.artist)
            var score = 0
            when {
                rTitle == qTitle -> score += 4
                tokenOverlap(rTitle, qTitle) -> score += 2
                else -> continue
            }
            if (qArtist.isNotBlank()) {
                when {
                    rArtist == qArtist -> score += 2
                    tokenOverlap(rArtist, qArtist) -> score += 1
                    // A different artist can never be "the same track" —
                    // even with an exact title and an album name. A cover
                    // or mis-tagged row must not hijack the resolution.
                    else -> continue
                }
            }
            // Duration is the strongest impersonation guard: covers and
            // sped-up/8D remixes keep the same title AND often the same
            // artist spelling, but their LENGTH gives them away. ±(10s or
            // 12%) tolerance absorbs versioning jitter; everything else is
            // not this recording.
            if (durationMs > 0L && row.durationMs != null && row.durationMs > 0L) {
                val tolerance = maxOf(10_000L, durationMs / 8L)
                if (Math.abs(row.durationMs - durationMs) > tolerance) continue
            }
            // A row without an album name cannot resolve anything — do not
            // let it win over a weaker-but-present candidate.
            if (row.album?.isNotBlank() == true) score += 2 else score -= 4
            if (score > bestScore) {
                bestScore = score
                best = row
            }
        }
        return best?.takeIf { bestScore >= 4 }
    }

    /**
     * The album from [albums] that best matches [albumName] and the track's
     * [artist].
     *
     * When the artist is known, an uploader/artist overlap is REQUIRED — a
     * same-named album by a different artist is never returned (opening the
     * wrong album is worse than opening none). Without an artist hint (or
     * when the artist is genuinely unknown), the top-ranked name match wins.
     */
    internal fun bestAlbumMatch(
        albumName: String,
        albums: List<AlbumDto>,
        artist: String,
    ): AlbumDto? {
        if (albums.isEmpty()) return null
        val ranked = rankAlbums(albumName, albums)
        val qArtist = normalizeTrackText(artist)
        if (qArtist.isNotBlank()) {
            return ranked.firstOrNull { candidate ->
                val uploader = normalizedUploader(candidate.uploader)
                (uploader == qArtist || tokenOverlap(uploader, qArtist)) &&
                    // Same artist is not enough: e.g. a "Greatest Hits" would
                    // otherwise win over the song's actual album. The album
                    // NAME must overlap the query (token majority either way).
                    (tokenOverlap(normalizeTrackText(candidate.name), normalizeTrackText(albumName)) ||
                        tokenOverlap(normalizeTrackText(albumName), normalizeTrackText(candidate.name)))
            }
        }
        return ranked.firstOrNull()
    }

    /**
     * Uploader normalization for artist comparison: lowercase/trim like any
     * text, then drop a trailing "topic" token — YouTube's auto-generated
     * artist channels upload as "<artist> - Topic" and that suffix must not
     * read as a different artist.
     */
    private fun normalizedUploader(uploaders: String): String {
        val n = normalizeTrackText(uploaders)
        val toks = n.split(' ').filter { it.isNotEmpty() }
        val trimmed = toks.dropLastWhile { it == "topic" }
        return if (trimmed.isEmpty()) n else trimmed.joinToString(" ")
    }

    private fun normalizeTrackText(s: String?): String =
        (s ?: "").lowercase().replace(SEARCH_NON_ALNUM_RE, " ").trim().replace(SEARCH_WHITESPACE_RE, " ")

    private fun tokenOverlap(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        val aTokens = a.split(' ').filter { it.isNotEmpty() }
        val bTokens = b.split(' ').filter { it.isNotEmpty() }
        val hits = bTokens.count { it in aTokens }
        return hits >= ((bTokens.size + 1) / 2)
    }
}
