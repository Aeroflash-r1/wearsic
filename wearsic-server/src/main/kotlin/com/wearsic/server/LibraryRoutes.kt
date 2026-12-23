package com.wearsic.server

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.builtins.serializer
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.Route

internal fun Route.apiLibraryRoutes(ctx: RouteContext) {
    val apiKey = ctx.apiKey
    val metaLimiter = ctx.metaLimiter
    val database = ctx.database
    val searchOrchestrator = ctx.searchOrchestrator
    val recommendationEngine = ctx.recommendationEngine
    val aiReRanker = ctx.aiReRanker
    val ytmusic = ctx.ytmusic
    val accountService = ctx.accountService
    val accountPlaylistCache = ctx.accountPlaylistCache
    val backgroundScope = ctx.backgroundScope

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
        val playlistId = call.parameters["id"]!!
        // Adding a track to a missing playlist is a 404, not a 500
        // (the SQL insert used to trip the foreign-key constraint).
        if (dbCall { database.getPlaylistTracks(playlistId) } == null) {
            call.respond(HttpStatusCode.NotFound, ErrorResponse("Playlist not found"))
            return@post
        }
        val track = call.receive<TrackDto>()
        dbCall { database.addTrackToPlaylist(playlistId, track) }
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
}
