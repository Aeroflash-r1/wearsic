package com.wearsic.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.Route

internal fun Route.apiAccountRoutes(ctx: RouteContext) {
    val apiKey = ctx.apiKey
    val ytmusic = ctx.ytmusic
    val searchOrchestrator = ctx.searchOrchestrator
    val accountService = ctx.accountService
    val artistCache = ctx.artistCache
    val accountPlaylistCache = ctx.accountPlaylistCache
    val backgroundScope = ctx.backgroundScope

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
