package com.wearsic.server

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Logger tag "ytmusic": per-search detail (pages, fallbacks) without the old raw stderr prints. */
private val log = LoggerFactory.getLogger("ytmusic")

/**
 * A music track from YouTube Music (InnerTube `music.youtube.com` API).
 *
 * Unlike the legacy iTunes layer, every track already carries its REAL YouTube
 * [videoId] - search results play immediately with no surrogate id and no
 * second YouTube-matching step.
 */
data class YtmTrack(
    val videoId: String,
    val title: String? = null,
    val artist: String? = null,
    val durationMs: Long? = null,
    val thumbnailUrl: String? = null,
    val album: String? = null,
    /**
     * The artist row's `UC…` channel id, when the source row links to the
     * artist page. Internal only (never on the wire DTO yet): it lets the
     * server resolve an artist NAME to its channel with no extra search
     * round trip when the name came from a just-parsed search row.
     */
    val artistId: String? = null,
)

@Serializable
private data class YtmSearchRequest(
    val context: YtmContext,
    val query: String,
    val params: String = YTMusicService.SONGS_PARAMS,
)

@Serializable
private data class YtmContinuationRequest(
    val context: YtmContext,
    val continuation: String,
)

@Serializable
private data class YtmContext(val client: YtmClientInfo)

@Serializable
private data class YtmClientInfo(
    val clientName: String = "WEB_REMIX",
    val clientVersion: String,
    val hl: String = "en",
    val gl: String = "US",
)

/**
 * YouTube Music metadata source over the public InnerTube search endpoint.
 * No API key, OAuth or cookie needed - same public key + WEB_REMIX client
 * the YouTube Music web app uses (mirrors ytmusicapi unauthenticated
 * requests), restricted to the Songs filter so results are playable tracks.
 * Failures degrade to empty list so orchestrator falls back to NewPipe.
 */
class YTMusicService(
    /**
     * HTTP transport seam. Production sends through the JDK client: Ktor
     * CIO's TLS fingerprint gets 400-walled ("Precondition check failed")
     * by InnerTube while the JDK stack passes with byte-identical requests
     * (verified live). Tests inject canned pages here and never touch the
     * network.
     */
    private val postJson: (suspend (url: String, body: String) -> String)? = null,
) : MetadataSource, AutoCloseable {

    companion object {
        const val BASE_URL = "https://music.youtube.com/youtubei/v1/search"
        // This is the PUBLIC InnerTube "web" client key baked into every
        // browser's JS bundle — not a personal credential. It is overridable
        // via WEARSIC_YTM_API_KEY so deployments can rotate it if YouTube
        // ever changes the public key.
        val API_KEY: String =
            System.getenv("WEARSIC_YTM_API_KEY") ?: "AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX30"
        const val SONGS_PARAMS = "EgWKAQIIAWoMEA4QChADEAQQCRAF"

        /**
         * InnerTube content filter for the VIDEO shelf. It searches the same
         * index as Songs but keeps user uploads (unreleased audio, leaks,
         * lyric videos) that the catalog-only Songs shelf omits. The
         * orchestrator uses it as a ~0.5s rescue before the slow NewPipe
         * scrape.
         */
        const val VIDEOS_PARAMS = "EgWKAQIQAWoMEA4QChADEAQQCRAF"

        /**
         * InnerTube filter for the ARTISTS shelf (same protobuf shape as the
         * Songs/Videos filters, category 4). The page is ~4x smaller than a
         * general search (~180 KB vs ~800 KB measured) and its first rows ARE
         * the artist candidates, so resolving an artist name costs one small
         * parse instead of a whole general-search tree walk.
         */
        const val ARTISTS_PARAMS = "EgWKAQIgAWoMEA4QChADEAQQCRAF"

        /** Repeat searches within this window skip the InnerTube round trip. */
        const val SEARCH_CACHE_TTL_MS: Long = 5 * 60 * 1000L // 5 minutes
        private const val SEARCH_CACHE_MAX_SIZE = 64

        private const val REQUEST_TIMEOUT_MS = 5_000L

        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:88.0) Gecko/20100101 Firefox/88.0"
        private val DURATION_REGEX = Regex("""^(\d+:)?\d{1,3}:\d{2}$""")
        // Row metadata checks run for every search row; compile them once.
        private val VIEWS_REGEX =
            Regex("""^[\d.,]+\s*[KMB]?\s+views?$""", RegexOption.IGNORE_CASE)
        private val DATE_DMY_REGEX = Regex("""^\d{1,2}\s+[A-Za-z]{3}\s+\d{4}$""")
        private val DATE_MDY_REGEX = Regex("""^[A-Za-z]{3}\s+\d{1,2},\s+\d{4}$""")
        private val KEY_PARAM_REGEX = Regex("key=[^&\\s]*")

        internal fun clientVersion(): String = runCatching {
            "1." + LocalDate.now(ZoneOffset.UTC)
                .format(DateTimeFormatter.BASIC_ISO_DATE) + ".01.00"
        }.getOrDefault("1.20240101.01.00")

        internal fun parseDurationToMs(text: String): Long {
            val parts = text.split(":").map { it.toLongOrNull() ?: return 0L }
            if (parts.size !in 2..3 || parts.any { it < 0 }) return 0L
            val seconds = if (parts.size == 2) parts[0] * 60 + parts[1]
            else parts[0] * 3600 + parts[1] * 60 + parts[2]
            return seconds * 1000
        }
    }

    /**
     * `encodeDefaults` is NOT cosmetic here — without it kotlinx drops every
     * property that equals its default, so the request lost `clientName`
     * ("WEB_REMIX"), `hl`, `gl` and the Songs `params`. YouTube answers that
     * exact body with **HTTP 400 "Precondition check failed"**, which the
     * search path swallows as "no results" — every single search then fell
     * through to the general NewPipe scrape (live-measured ~4.7s), which is
     * why the watch sat behind the shimmer before the catalogue appeared.
     */
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // TTL cache for repeat queries: the watch debounces live suggestions and
    // users re-tap queries, so a 5-minute bounded cache avoids hammering
    // InnerTube with identical searches (each round trip is ~300-800ms).
    private val searchCache = BoundedCache<String, Pair<Long, List<YtmTrack>>>(SEARCH_CACHE_MAX_SIZE)

    /**
     * Artist display name (lowercased) → `UC…` channel id, harvested from
     * parsed search rows. Opening an artist by the name shown on a just-
     * searched row then needs NO resolution search: the row already knew
     * the channel. Bounded like the search cache; stale entries only ever
     * mis-resolve to a same-named channel a recent search itself returned.
     */
    private val artistChannelCache = BoundedCache<String, String>(128)

    /** Channel id for an artist name seen on a recent search row, if any. */
    internal fun cachedArtistChannelId(artistName: String): String? =
        artistChannelCache.get(artistName.trim().lowercase())

    /** Cache-admin handle (see ServerCaches.kt). */
    internal fun cacheHandles(): Map<String, CacheHandle> =
        mapOf(
            "ytmusic-search" to searchCache.handle(),
            "ytmusic-artist-channels" to artistChannelCache.handle(),
        )

    override suspend fun searchSongs(query: String, limit: Int): List<YtmTrack> =
        search(query, limit, SONGS_PARAMS, "songs")

    override suspend fun searchVideos(query: String, limit: Int): List<YtmTrack> =
        search(query, limit, VIDEOS_PARAMS, "videos")

    private suspend fun search(
        query: String,
        limit: Int,
        params: String,
        bucket: String,
    ): List<YtmTrack> {
        if (query.isBlank()) return emptyList()
        val key = query.trim()
        val now = System.currentTimeMillis()
        // Cache keys are namespaced per shelf: the same query returns a
        // different page for Songs vs Videos, and sharing one entry made the
        // rescue serve the very rows it was supposed to replace.
        val cacheKey = "$bucket:$key"
        // The cache holds the BIGGEST page fetched for this query: serve from
        // it whenever it covers the request, refetch only when the caller
        // wants more rows than we have (Show more after a 10-row page).
        searchCache.get(cacheKey)?.let { (cachedAt, cached) ->
            if (now - cachedAt < SEARCH_CACHE_TTL_MS && cached.size >= limit) {
                return cached.take(limit)
            }
        }
        var fetchedPages = 0
        val tracks = runCatching {
            val out = mutableListOf<YtmTrack>()
            var body = json.encodeToString(
                YtmSearchRequest(
                    context = YtmContext(YtmClientInfo(clientVersion = clientVersion())),
                    query = key,
                    params = params,
                )
            )
            var url = "$BASE_URL?alt=json&key=$API_KEY"
            var pages = 0
            while (out.size < limit && pages < 3) {
                pages++
                fetchedPages = pages
                val raw = postInnerTube(url, body)
                // ONE parse per page: results and the continuation token are
                // two walks of the same tree, not two parses of the same body.
                val root = runCatching { json.parseToJsonElement(raw) }.getOrNull()
                val page = if (root != null) {
                    parseSearchResponse(root, limit - out.size)
                        .filter { it.title != null && it.artist != null }
                } else {
                    emptyList()
                }
                if (out.isEmpty() && page.isEmpty()) {
                    log.debug("empty page ({} chars): {}", raw.length, raw.take(200))
                }
                log.debug("page: {} chars -> {} songs", raw.length, page.size)
                for (t in page) {
                    if (out.none { it.videoId == t.videoId }) out.add(t)
                    if (out.size >= limit) break
                }
                // Don't chase empty continuation shelves: a miss that spans
                // several pages is serial round trips with nothing gained.
                if (page.isEmpty() && out.isNotEmpty()) break
                // Next page? YTM appends a continuation token when the shelf
                // holds more rows than the first response carried.
                val token = root?.let { findContinuationTokenIn(it) }
                if (out.size >= limit || token == null) break
                body = json.encodeToString(
                    YtmContinuationRequest(
                        context = YtmContext(YtmClientInfo(clientVersion = clientVersion())),
                        continuation = token,
                    )
                )
            }
            out
        }.onFailure { e ->
            if (e is kotlinx.coroutines.CancellationException) throw e
            val safeMsg = (e.message ?: e.javaClass.simpleName).replace(KEY_PARAM_REGEX, "key=…")
            log.debug("search failed: {}: {}", e.javaClass.simpleName, safeMsg)
        }.getOrDefault(emptyList())
        // One line per search: page counts make "Show more returned nothing"
        // debuggable without guessing (cache hit vs short shelf vs no token).
        log.info("search[{}] '{}' limit={} -> {} tracks ({} pages)", bucket, key, limit, tracks.size, fetchedPages)
        // Only cache usable results: a transient YTM failure must not serve
        // an empty page for the next 5 minutes (the NewPipe fallback would
        // never get its chance).
        if (tracks.isNotEmpty()) {
            searchCache.put(cacheKey, now to tracks)
            for (track in tracks) {
                val name = track.artist?.trim()?.lowercase()
                val channelId = track.artistId
                if (!name.isNullOrEmpty() && channelId != null) {
                    artistChannelCache.put(name, channelId)
                }
            }
        }
        return tracks
    }

    override fun toTrackDto(track: YtmTrack): TrackDto = TrackDto(
        videoId = track.videoId,
        title = track.title ?: "Unknown",
        uploader = track.artist ?: "Unknown",
        durationMs = track.durationMs ?: 0L,
        thumbnailUrl = track.thumbnailUrl,
        albumName = track.album?.takeIf { it.isNotBlank() },
        artistChannelId = track.artistId?.takeIf { it.startsWith("UC") },
    )

    /**
     * Shared with [YouTubeAccountService] (see [InnerTubeHttp]): one pool for
     * every music.youtube.com call, so search warms the artist page's
     * connection instead of paying DNS + TLS again.
     */
    private val ytmHttp: okhttp3.OkHttpClient get() = InnerTubeHttp.client

    private class YtmHttpStatusException(val status: Int) :
        java.io.IOException("YTM HTTP $status")

    private suspend fun postInnerTube(url: String, body: String): String {
        postJson?.let { return it(url, body) }
        // Only transient statuses are retried. Replaying a terminal 400/401/
        // 403 three times tripled bot-wall traffic and delayed every fallback.
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                return postInnerTubeOnce(url, body)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                lastError = e
                val status = (e as? YtmHttpStatusException)?.status
                val retryable = status == null || status == 408 || status == 429 || status >= 500
                if (!retryable) throw e
                if (attempt < 2) {
                    kotlinx.coroutines.delay(120L * (1L shl attempt) + kotlin.random.Random.nextLong(0, 120))
                }
            }
        }
        throw lastError ?: java.io.IOException("YTM request failed")
    }

    private suspend fun postInnerTubeOnce(url: String, body: String): String {
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "*/*")
            .header("Origin", "https://music.youtube.com")
            .header("User-Agent", USER_AGENT)
        // Logged-in requests pass bot-walls that reject anonymous ones.
        YoutubeSession.cookie?.let { builder.header("Cookie", it) }
        val req = builder
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        // Cancellable OkHttp call makes the orchestrator's page budget real:
        // an abandoned search cancels its call instead of occupying a worker.
        val resp = ytmHttp.awaitText(req, REQUEST_TIMEOUT_MS)
        if (resp.code != 200) throw YtmHttpStatusException(resp.code)
        val responseBody = resp.body
        FixtureDumper.dump(FixtureDumper.kindFromUrl(url), responseBody)
        return responseBody
    }

    override fun close() {
    }

    /**
     * Next-page token for "Show more": YTM appends it when the shelf holds
     * more rows than the first response carried (nextContinuationData /
     * continuationCommand continuations). Matches ONLY the key
     * `continuation` — siblings like clickTrackingParams are long base64
     * too but must never be mistaken for a page token.
     */
    internal fun findContinuationToken(body: String): String? {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return null
        return findContinuationTokenIn(root)
    }

    private fun findContinuationTokenIn(element: kotlinx.serialization.json.JsonElement): String? {
        val obj = (element as? JsonObject)
        if (obj != null) {
            // Direct hit first (depth-first would otherwise return a nested
            // token before the shelf-level one — both page the same shelf,
            // so either is fine, but prefer the shallowest).
            obj["continuation"]?.let {
                runCatching { it.jsonPrimitive.content }.getOrNull()
                    ?.takeIf { token -> token.length > 10 }
                    ?.let { return it }
            }
            for ((key, child) in obj.entries) {
                if (key == "continuation") continue
                findContinuationTokenIn(child)?.let { return it }
            }
            return null
        }
        runCatching { element.jsonArray } .getOrNull()?.let { arr ->
            for (item in arr) {
                findContinuationTokenIn(item)?.let { return it }
            }
        }
        return null
    }

    internal fun parseSearchResponse(body: String, limit: Int): List<YtmTrack> {
        if (limit <= 0) return emptyList()
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        return parseSearchResponse(root, limit)
    }

    /**
     * Element overload: the search loop already walks the page for its
     * continuation token, so it parses the body ONCE and shares the tree.
     */
    internal fun parseSearchResponse(
        root: kotlinx.serialization.json.JsonElement,
        limit: Int,
    ): List<YtmTrack> {
        if (limit <= 0) return emptyList()
        // Collect every song row in the response, regardless of which shelf
        // type hosts it (musicShelfRenderer, musicCardShelfRenderer top
        // result, future layout renames). The old code only descended into
        // musicShelfRenderer, so a layout change silently yielded zero
        // results and forced every search onto the slower NewPipe fallback.
        // Recursive walk is layout-agnostic: any musicResponsiveListItemRenderer
        // anywhere in the tree is a candidate song row.
        val out = mutableListOf<YtmTrack>()
        // Dedupe WHILE collecting: repeated shelf rows used to consume the
        // requested limit, producing a short/weak page and triggering the
        // expensive general-YouTube rescue for no benefit.
        collectSongRenderers(root, out, limit, mutableSetOf())
        return out
    }

    private fun collectSongRenderers(
        element: kotlinx.serialization.json.JsonElement,
        out: MutableList<YtmTrack>,
        limit: Int,
        seenIds: MutableSet<String>,
    ) {
        if (out.size >= limit) return
        val obj = (element as? JsonObject) ?: return
        // Direct hit: this object IS a shelf entry wrapper.
        obj.getObject("musicResponsiveListItemRenderer")?.let { renderer ->
            parseItem(renderer)?.let {
                if (seenIds.add(it.videoId) && out.size < limit) out.add(it)
            }
            // Still descend: siblings may hide in adjacent keys, but don't
            // double-count this renderer itself.
            if (out.size >= limit) return
        }
        for ((key, child) in obj.entries) {
            if (out.size >= limit) break
            if (key == "musicResponsiveListItemRenderer") continue // already handled above
            runCatching {
                val arr = child.jsonArray
                for (item in arr) {
                    if (out.size >= limit) break
                    collectSongRenderers(item, out, limit, seenIds)
                }
            }.getOrNull() ?: runCatching {
                collectSongRenderers(child, out, limit, seenIds)
            }
        }
    }

    internal fun parseItem(renderer: JsonObject): YtmTrack? {
        val flexColumns = renderer.getArray("flexColumns")?.mapNotNull {
            it.asObject()?.getObject("musicResponsiveListItemFlexColumnRenderer")
        } ?: return null
        if (flexColumns.isEmpty()) return null
        val titleRuns = flexColumns.getOrNull(0)?.getObject("text")?.getArray("runs")
            ?.mapNotNull { it.asObject() } ?: emptyList()
        val title = titleRuns.firstOrNull()?.getString("text")
            ?.takeIf { it.isNotBlank() } ?: return null
        val titleNav = titleRuns.firstOrNull()?.getObject("navigationEndpoint")
        val titleVideoId = titleNav?.getObject("watchEndpoint")?.getString("videoId")
        // Album / artist / playlist CARD rows link their title to a BROWSE
        // page, not a watch page. Their thumbnail overlay play button points
        // at SOME OTHER video (an album's first track, a radio seed, …), and
        // trusting that fallback id used to leak into search results as a
        // "song" whose tap played the WRONG track. A row whose title is not a
        // playable song is never a song result.
        if (titleVideoId.isNullOrBlank() && titleNav?.getObject("browseEndpoint") != null) {
            return null
        }
        var videoId = titleVideoId
        if (videoId.isNullOrBlank()) {
            videoId = renderer.getObject("overlay")
                ?.getObject("musicItemThumbnailOverlayRenderer")
                ?.getObject("content")
                ?.getObject("musicPlayButtonRenderer")
                ?.getObject("playNavigationEndpoint")
                ?.getObject("watchEndpoint")?.getString("videoId")
        }
        if (videoId.isNullOrBlank()) {
            videoId = renderer.getObject("playlistItemData")?.getString("videoId")
        }
        if (videoId.isNullOrBlank()) return null
        val subRuns = flexColumns.getOrNull(1)?.getObject("text")?.getArray("runs")
            ?.mapNotNull { it.asObject() } ?: emptyList()
        val texts = subRuns.mapNotNull { it.getString("text") }
            .filter { it.trim() != "•" && it.isNotBlank() }
        // VIDEO-shelf rows put the channel first, but some layouts lead with
        // an upload date or view count. Prefer a run that actually links to an
        // artist/channel page, then fall back to the first non-metadata run —
        // otherwise the watch shows "Jul 16, 2022" as the artist.
        fun isRowMetadata(text: String): Boolean =
            DURATION_REGEX.matches(text) ||
                VIEWS_REGEX.matches(text) ||
                DATE_DMY_REGEX.matches(text) ||
                DATE_MDY_REGEX.matches(text)
        val linkedArtistRun = subRuns.firstOrNull { run ->
            val pageType = run.getObject("navigationEndpoint")?.getObject("browseEndpoint")
                ?.getObject("browseEndpointContextSupportedConfigs")
                ?.getObject("browseEndpointContextMusicConfig")
                ?.getString("pageType")
            pageType == "MUSIC_PAGE_TYPE_ARTIST" || pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL"
        }
        val linkedArtist = linkedArtistRun?.getString("text")
            ?.takeIf { it.isNotBlank() && !isRowMetadata(it) }
        val artist = linkedArtist
            ?: texts.firstOrNull { !isRowMetadata(it) }
            ?: return null
        // The linked run's channel id: opening THIS artist later needs no
        // name-resolution search (see cachedArtistChannelId).
        val artistId = linkedArtistRun?.getObject("navigationEndpoint")
            ?.getObject("browseEndpoint")?.getString("browseId")
            ?.takeIf { it.startsWith("UC") }
        val durationMs = texts.lastOrNull { DURATION_REGEX.matches(it) }
            ?.let { parseDurationToMs(it) }
        val album = subRuns.firstOrNull { run ->
            run.getObject("navigationEndpoint")?.getObject("browseEndpoint")
                ?.getObject("browseEndpointContextSupportedConfigs")
                ?.getObject("browseEndpointContextMusicConfig")
                ?.getString("pageType") == "MUSIC_PAGE_TYPE_ALBUM"
        }?.getString("text")
        // YouTube Music marks standalone singles with "album" text that just
        // repeats the SONG TITLE (auto-generated single pages). Treating
        // that as an album makes the watch's "open the album" flow search
        // for the song title and land on same-named junk from other artists.
        // A real album name is never literally the song title, so strip the
        // echo and let the client fall back to "title artist" resolution.
        val realAlbum = album
            ?.takeIf { it.trim().lowercase() != title.trim().lowercase() }
        val thumbnailUrl = renderer.getObject("thumbnail")
            ?.getObject("musicThumbnailRenderer")?.getObject("thumbnail")
            ?.getArray("thumbnails")?.mapNotNull { el ->
                val o = el.asObject() ?: return@mapNotNull null
                val url = o.getString("url") ?: return@mapNotNull null
                val width = o.get("width")?.let {
                    runCatching { it.jsonPrimitive.content.toInt() }.getOrNull()
                } ?: 0
                width to url
            }?.maxByOrNull { it.first }?.second
        return YtmTrack(
            videoId = videoId,
            title = title,
            artist = artist,
            durationMs = durationMs,
            thumbnailUrl = thumbnailUrl,
            album = realAlbum,
            artistId = artistId,
        )
    }

    private fun JsonObject.getObject(key: String): JsonObject? =
        get(key)?.let { (it as? JsonObject) }

    private fun JsonObject.getArray(key: String) =
        get(key)?.let { (it as? JsonArray) }

    private fun JsonObject.getString(key: String): String? =
        get(key)?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }

    private fun kotlinx.serialization.json.JsonElement.asObject(): JsonObject? =
        runCatching { jsonObject }.getOrNull()
}

