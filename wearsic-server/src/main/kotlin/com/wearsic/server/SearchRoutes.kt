package com.wearsic.server

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.builtins.serializer
import io.ktor.server.application.call
import io.ktor.server.application.log
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import io.ktor.server.routing.Route

private const val SUGGESTIONS_TTL_MS = 60_000L
private const val RELATED_TTL_MS = 15 * 60 * 1000L
private const val ALBUM_SEARCH_TTL_MS = 30 * 60 * 1000L
private const val MOOD_TTL_MS = 5 * 60 * 1000L

/** Bounds for POST /lyrics/translate (see the route). A real song is ~100 lines. */
private const val MAX_TRANSLATE_LINES = 1_000
private const val MAX_TRANSLATE_LINE_CHARS = 5_000

internal fun Route.apiSearchRoutes(ctx: RouteContext) {
    val apiKey = ctx.apiKey
    val metaLimiter = ctx.metaLimiter
    val searchOrchestrator = ctx.searchOrchestrator
    val gateway = ctx.gateway
    val ytmusic = ctx.ytmusic
    val accountService = ctx.accountService
    val artistCache = ctx.artistCache
    val backgroundScope = ctx.backgroundScope
    val suggestionsCache = ctx.suggestionsCache
    val relatedCache = ctx.relatedCache
    val albumSearchCache = ctx.albumSearchCache
    val lyricsService = ctx.lyricsService
    val lyricsTranslator = ctx.lyricsTranslator
    val recommendationEngine = ctx.recommendationEngine
    val recommendationCache = ctx.recommendationCache
    val moodEngine = ctx.moodEngine
    val moodCache = ctx.moodCache
    val aiReRanker = ctx.aiReRanker
    val database = ctx.database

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
}
