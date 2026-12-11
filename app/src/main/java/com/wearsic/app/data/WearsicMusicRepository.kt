package com.wearsic.app.data

import android.content.Context
import com.wearsic.app.model.Album
import com.wearsic.app.model.AccountStatus
import com.wearsic.app.model.AccountArtist
import com.wearsic.app.model.AccountArtistDetail
import com.wearsic.app.model.AccountMix
import com.wearsic.app.model.AccountPlaylist
import com.wearsic.app.model.AccountShelf
import com.wearsic.app.model.DnsError
import com.wearsic.app.model.Lyrics
import com.wearsic.app.model.EmptyInputError
import com.wearsic.app.model.HostUnreachableError
import com.wearsic.app.model.HttpError
import com.wearsic.app.model.Playlist
import com.wearsic.app.model.TimeoutError
import com.wearsic.app.model.Track
import com.wearsic.app.model.UnknownError
import com.wearsic.app.model.WearsicError
import com.wearsic.app.network.WearsicApiClient
import com.wearsic.app.network.WearsicHttpApiClient
import com.wearsic.app.network.model.AiPlaylistRequestDto
import com.wearsic.app.network.model.AiPlaylistResponseDto
import com.wearsic.app.network.model.ConnectionTestState
import com.wearsic.app.network.model.ReadyResponseDto
import com.wearsic.app.network.model.ServerHealthDto
import com.wearsic.app.network.model.TrackDto
import com.wearsic.app.util.Validation
import com.wearsic.app.util.sanitizeDisplay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class WearsicMusicRepository(
    private val context: Context,
    private val preferencesRepository: WearsicPreferencesRepository = WearsicPreferencesRepository(context),
    private val httpApiClient: WearsicApiClient = WearsicHttpApiClient()
) {

    val serverUrlFlow = preferencesRepository.serverUrlFlow

    /** Pushes the stored API key into the shared HTTP client so every
     *  request (API, media streams, downloads) carries it. */
    suspend fun refreshApiKeyWith(key: String) {
        com.wearsic.app.network.WearsicHttp.setApiKey(key.trim())
    }

    suspend fun saveApiKey(key: String) {
        // Mirror exactly what the repository accepted: a rejected (invalid)
        // key must NOT be pushed into the shared HTTP client, or every
        // outgoing request would carry credentials the server will 401.
        val applied = preferencesRepository.saveApiKey(key) ?: return
        refreshApiKeyWith(applied)
    }

    suspend fun getServerUrl(): String {
        return preferencesRepository.serverUrlFlow.first()
    }

    suspend fun saveServerUrl(url: String) {
        preferencesRepository.saveServerUrl(url)
    }

    suspend fun testServerConnection(targetUrl: String): ConnectionTestState {
        val urlValidation = Validation.validateServerUrl(targetUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return ConnectionTestState.Error(error?.getDisplayMessage() ?: "Invalid URL")
        }
        val url = urlValidation.getOrThrow()

        val httpResult = httpApiClient.checkHealth(url)
        if (httpResult.isSuccess) {
            val health = httpResult.getOrThrow()
            return ConnectionTestState.Success(version = health.version, serverName = health.serverName)
        }

        val error = httpResult.exceptionOrNull()
        val errorMsg = when (error) {
            is WearsicError -> error.getDisplayMessage()
            else -> error?.message ?: "Connection failed"
        }
        return ConnectionTestState.Error(withConnectionHint(url, error, errorMsg))
    }

    /**
     * Turns cryptic connectivity failures into fixes. The two cases that
     * bite every Funnel user: (1) a .ts.net address only resolves when the
     * WATCH itself runs Tailscale on the same tailnet — otherwise DNS fails;
     * (2) enabling Funnel forces an API key on the server, so a watch with
     * a stale/empty key gets 401 on an address that otherwise works.
     */
    private fun withConnectionHint(url: String, error: Throwable?, base: String): String {
        val host = try {
            java.net.URI(url).host?.lowercase().orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (host.endsWith(".ts.net") &&
            (error is HostUnreachableError || error is DnsError ||
                error is TimeoutError || error is UnknownError)
        ) {
            return "$base — Tailscale address: the watch must run Tailscale, logged into the SAME tailnet"
        }
        if (error is HttpError && error.statusCode == 401) {
            return "$base — wrong API key: run `wearsic api-key` on the server and paste it here"
        }
        return base
    }

    /**
     * Raw probes for the Engine Dashboard screen. Unlike
     * [testServerConnection] these do not wrap failures in user hints — the
     * dashboard renders the transport error and its context itself.
     */
    suspend fun probeServerHealth(url: String): Result<ServerHealthDto> =
        httpApiClient.checkHealth(url)

    suspend fun probeServerReadiness(url: String): Result<ReadyResponseDto> =
        httpApiClient.checkReady(url)

    suspend fun searchMusic(query: String, limit: Int = 10, offset: Int = 0): Result<List<Track>> {
        val queryValidation = Validation.validateQuery(query)
        if (queryValidation.isFailure) {
            val error = queryValidation.exceptionOrNull() as? WearsicError
            return Result.failure(error ?: EmptyInputError("query"))
        }
        val currentUrl = getServerUrl()

        val httpResult = httpApiClient.searchTracks(
            currentUrl,
            queryValidation.getOrThrow(),
            limit,
            offset
        )
        if (httpResult.isSuccess) {
            // An empty page is a VALID answer ("no matches for this query"),
            // not a failure. Treating it as an error made the search screen
            // show a red banner instead of its "No tracks found for …" empty
            // state, and blocked the paging code from deciding on its own.
            return Result.success(httpResult.getOrThrow().tracks.map { it.toDomainTrack() })
        }

        val exception = httpResult.exceptionOrNull() ?: UnknownError("Search failed")
        return Result.failure(exception)
    }

    /**
     * Resolve a track ahead of playback without transferring audio. Used on
     * tap and for the next queue item so the server's stream cache and CDN
     * connection are hot when playback actually starts.
     */
    suspend fun prewarmTrack(trackId: String): Result<Boolean> {
        if (trackId.isBlank()) return Result.success(false)
        val currentUrl = getServerUrl()
        if (currentUrl.isBlank()) return Result.success(false)
        return httpApiClient.prewarmTrack(currentUrl, trackId)
    }

    /** Best-effort warm-up of the first [limit] ids of a freshly loaded list. */
    suspend fun prewarmTracks(trackIds: List<String>, limit: Int = 3) {
        val currentUrl = getServerUrl()
        if (currentUrl.isBlank()) return
        trackIds.asSequence()
            .filter { it.isNotBlank() }
            .distinct()
            .take(limit)
            .forEach { httpApiClient.prewarmTrack(currentUrl, it) }
    }

    suspend fun getFavorites(): Result<List<Track>> {
        val currentUrl = getServerUrl()
        val httpResult = httpApiClient.getFavorites(currentUrl)
        return httpResult.map { dtoList -> dtoList.map { it.toDomainTrack() } }
    }

    // ---- YouTube Music account (cookie lives on the server) ----

    suspend fun getAccountStatus(): Result<AccountStatus> {
        val currentUrl = getServerUrl()
        return httpApiClient.getAccountStatus(currentUrl).map { it.toDomainAccount() }
    }

    suspend fun getAccountLiked(limit: Int = 50): Result<List<Track>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getAccountLiked(currentUrl, limit)
            .map { dtoList -> dtoList.map { it.toDomainTrack() } }
    }

    suspend fun getAccountHome(limit: Int = 25, refresh: Boolean = false): Result<List<Track>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getAccountHome(currentUrl, limit, refresh)
            .map { dtoList -> dtoList.map { it.toDomainTrack() } }
    }

    suspend fun getAccountMixes(limit: Int = 10): Result<List<AccountMix>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getAccountMixes(currentUrl, limit)
            .map { dtoList -> dtoList.map { it.toDomainMix() } }
    }

    suspend fun getAccountHomeFeed(): Result<List<AccountShelf>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getAccountHomeFeed(currentUrl)
            .map { dtoList -> dtoList.map { it.toDomainShelf() } }
    }

    /** Writes a rating to the YouTube account; true when YouTube accepted it. */
    suspend fun rateTrack(videoId: String, rating: String): Result<Boolean> {
        val currentUrl = getServerUrl()
        return httpApiClient.rateTrack(currentUrl, videoId, rating).map { it.ok }
    }

    // Listening history: the server owns the YouTube pings; the watch only
    // reports real positions. accepted=false (feature disabled server-side)
    // is a success from the client's point of view - nothing to retry.
    suspend fun historyStart(videoId: String, lengthSec: Int): Result<Boolean> =
        httpApiClient.sendHistoryStart(getServerUrl(), videoId, lengthSec).map { it.accepted }

    suspend fun historyProgress(videoId: String, positionSec: Double, state: String): Result<Boolean> =
        httpApiClient.sendHistoryProgress(getServerUrl(), videoId, positionSec, state).map { it.accepted }

    suspend fun historyEnd(videoId: String, positionSec: Double, reason: String): Result<Boolean> =
        httpApiClient.sendHistoryEnd(getServerUrl(), videoId, positionSec, reason).map { it.accepted }

    suspend fun getAccountMixTracks(mixId: String, limit: Int = 50): Result<List<Track>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getAccountMixTracks(currentUrl, mixId, limit)
            .map { dtoList -> dtoList.map { it.toDomainTrack() } }
    }

    suspend fun getAccountPlaylists(limit: Int = 25): Result<List<AccountPlaylist>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getAccountPlaylists(currentUrl, limit)
            .map { dtoList -> dtoList.map { it.toDomainPlaylist() } }
    }

    suspend fun getAccountRecommendedPlaylists(limit: Int = 10): Result<List<AccountPlaylist>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getAccountRecommendedPlaylists(currentUrl, limit)
            .map { dtoList -> dtoList.map { it.toDomainPlaylist() } }
    }

    suspend fun getAccountArtists(limit: Int = 25): Result<List<AccountArtist>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getAccountArtists(currentUrl, limit)
            .map { dtoList -> dtoList.map { it.toDomainArtist() } }
    }

    suspend fun getAccountArtist(artistId: String, limit: Int = 100): Result<AccountArtistDetail> {
        val currentUrl = getServerUrl()
        return httpApiClient.getAccountArtist(currentUrl, artistId, limit)
            .map { it.toDomainDetail() }
    }

    /** Adds/removes songs on an account playlist; true when YouTube accepted it. */
    suspend fun editAccountPlaylist(playlistId: String, action: String, videoIds: List<String>): Result<Boolean> {
        val currentUrl = getServerUrl()
        return httpApiClient.editAccountPlaylist(currentUrl, playlistId, action, videoIds)
    }

    /** Saves/removes an item in the account library; true when YouTube accepted it. */
    suspend fun setAccountLibrary(action: String, type: String, id: String): Result<Boolean> {
        val currentUrl = getServerUrl()
        return httpApiClient.setAccountLibrary(currentUrl, action, type, id)
    }

    suspend fun saveAccountCookie(cookie: String): Result<AccountStatus> {
        val currentUrl = getServerUrl()
        return httpApiClient.saveAccountCookie(currentUrl, cookie).map { it.toDomainAccount() }
    }

    suspend fun clearAccountCookie(): Result<AccountStatus> {
        val currentUrl = getServerUrl()
        return httpApiClient.clearAccountCookie(currentUrl).map { it.toDomainAccount() }
    }

    suspend fun addFavorite(track: Track): Result<Unit> {
        val trackIdValidation = Validation.validateTrackId(track.id)
        if (trackIdValidation.isFailure) {
            val error = trackIdValidation.exceptionOrNull() as? WearsicError
            return Result.failure(error ?: com.wearsic.app.model.InvalidTrackIdError(track.id))
        }
        val currentUrl = getServerUrl()
        val dto = TrackDto(
            id = trackIdValidation.getOrThrow(),
            title = track.title.sanitizeDisplay(),
            artist = track.artist.sanitizeDisplay(),
            album = null,
            artworkUrl = track.artworkUrl,
            durationMs = track.durationMs,
            streamUrl = track.mediaUri
        )
        return httpApiClient.addFavorite(currentUrl, dto)
    }

    suspend fun removeFavorite(trackId: String): Result<Unit> {
        val trackIdValidation = Validation.validateTrackId(trackId)
        if (trackIdValidation.isFailure) {
            val error = trackIdValidation.exceptionOrNull() as? WearsicError
            return Result.failure(error ?: com.wearsic.app.model.InvalidTrackIdError(trackId))
        }
        val currentUrl = getServerUrl()
        return httpApiClient.removeFavorite(currentUrl, trackIdValidation.getOrThrow())
    }

    suspend fun getPlaylists(): Result<List<Playlist>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getPlaylists(currentUrl).map { dtoList -> dtoList.map { it.toDomainPlaylist() } }
    }

    /** Real mood mix: mood id + recent seeds + exclusion (server v1.9.50+). */
    suspend fun getMood(
        mood: String,
        seedTrackIds: List<String>,
        excludeTrackIds: List<String>,
    ): Result<List<Track>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getMood(currentUrl, mood, seedTrackIds, excludeTrackIds)
            .map { dtoList -> dtoList.map { it.toDomainTrack() } }
    }

    /** "Made for you": multi-seed taste-ranked recommendations (server v1.9.39+). */
    suspend fun getRecommendations(
        seedTrackIds: List<String>,
        topArtists: List<String>,
        excludeTrackIds: List<String>,
        limit: Int = 0,
        refreshNonce: Int = 0,
        genres: List<String> = emptyList(),
    ): Result<List<Track>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getRecommendations(currentUrl, seedTrackIds, topArtists, excludeTrackIds, limit, refreshNonce, genres)
            .map { dtoList -> dtoList.map { it.toDomainTrack() } }
    }

    /**
     * AI-curated playlist creation (POST /api/ai/playlist). The server
     * builds the pool from taste hints, optionally re-ranks it with the
     * configured AI provider (default 15 tracks) and saves the playlist.
     */
    suspend fun createAiPlaylist(
        name: String,
        genres: List<String> = emptyList(),
        seedTrackIds: List<String> = emptyList(),
        topArtists: List<String> = emptyList(),
        limit: Int = 15,
    ): Result<AiPlaylistResponseDto> {
        val currentUrl = getServerUrl()
        val request = AiPlaylistRequestDto(
            name = name,
            genres = genres,
            seedTrackIds = seedTrackIds,
            topArtists = topArtists,
            limit = limit,
        )
        return httpApiClient.createAiPlaylist(currentUrl, request)
    }

    suspend fun getPlaylistTracks(playlistId: String): Result<List<Track>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getPlaylistTracks(currentUrl, playlistId)
            .map { dto -> dto.tracks.map { it.toDomainTrack() } }
    }

    suspend fun removeTrackFromPlaylist(playlistId: String, trackId: String): Result<Unit> {
        val currentUrl = getServerUrl()
        return httpApiClient.removeTrackFromPlaylist(currentUrl, playlistId, trackId)
    }

    suspend fun getSuggestions(query: String): Result<List<String>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getSuggestions(currentUrl, query)
    }

    suspend fun getRelated(videoId: String, artist: String? = null, title: String? = null): Result<List<Track>> {
        val currentUrl = getServerUrl()
        return httpApiClient.getRelated(currentUrl, videoId, artist, title)
            .map { dtoList -> dtoList.map { it.toDomainTrack() } }
    }

    suspend fun searchAlbums(query: String): Result<List<Album>> {
        val currentUrl = getServerUrl()
        return httpApiClient.searchAlbums(currentUrl, query).map { dtoList -> dtoList.map { it.toDomainAlbum() } }
    }

    /**
     * The album for a track, resolved server-side (precise two-step lookup:
     * pin the song row, then its album). Null when the server cannot pin one
     * — the caller may fall back to [searchAlbums].
     */
    suspend fun resolveTrackAlbum(track: Track): Result<Album?> {
        val currentUrl = getServerUrl()
        return httpApiClient.resolveTrackAlbum(
            currentUrl, track.id, track.title, track.artist, track.durationMs,
        ).map { it?.toDomainAlbum() }
    }

    /** Line-preserving translation of lyric display lines (same count back). */
    suspend fun translateLyrics(lines: List<String>, targetLang: String): Result<List<String>> {
        val currentUrl = getServerUrl()
        return httpApiClient.translateLyrics(
            currentUrl,
            com.wearsic.app.network.model.LyricsTranslateRequestDto(
                lines = lines,
                sourceLang = "auto",
                targetLang = targetLang,
            ),
        ).map { it.lines }
    }

    /** Stored EBU R128 gain (dB) for a track; null while unmeasured. */
    suspend fun getLoudnessGain(videoId: String): Result<Double?> =
        httpApiClient.getLoudnessGain(getServerUrl(), videoId)

    /** Lyrics for a track (synced or plain); unavailable is not an error. */
    suspend fun fetchLyrics(track: Track): Result<Lyrics> {
        val currentUrl = getServerUrl()
        return httpApiClient.getLyrics(currentUrl, track.id, track.title, track.artist, track.durationMs)
            .map { it.toDomainLyrics() }
    }

    /**
     * Resolves a playlist by server id OR by full URL (albums use URLs).
     */
    suspend fun getPlaylistTracksFlexible(playlistRef: String): Result<List<Track>> {
        val currentUrl = getServerUrl()
        return if (playlistRef.startsWith("http")) {
            httpApiClient.getPlaylistByUrl(currentUrl, playlistRef).map { it.tracks.map { t -> t.toDomainTrack() } }
        } else {
            httpApiClient.getPlaylistTracks(currentUrl, playlistRef).map { it.tracks.map { t -> t.toDomainTrack() } }
        }
    }

    suspend fun createPlaylist(name: String): Result<Playlist> {
        val nameValidation = Validation.validatePlaylistName(name)
        if (nameValidation.isFailure) {
            val error = nameValidation.exceptionOrNull() as? WearsicError
            return Result.failure(error ?: EmptyInputError("playlist name"))
        }
        val currentUrl = getServerUrl()
        return httpApiClient.createPlaylist(currentUrl, nameValidation.getOrThrow()).map { it.toDomainPlaylist() }
    }

    suspend fun addTrackToPlaylist(playlistId: String, track: Track): Result<Unit> {
        val trackIdValidation = Validation.validateTrackId(track.id)
        if (trackIdValidation.isFailure) {
            val error = trackIdValidation.exceptionOrNull() as? WearsicError
            return Result.failure(error ?: com.wearsic.app.model.InvalidTrackIdError(track.id))
        }
        val currentUrl = getServerUrl()
        val dto = TrackDto(
            id = trackIdValidation.getOrThrow(),
            title = track.title.sanitizeDisplay(),
            artist = track.artist.sanitizeDisplay(),
            album = null,
            artworkUrl = track.artworkUrl,
            durationMs = track.durationMs,
            streamUrl = track.mediaUri
        )
        return httpApiClient.addTrackToPlaylist(currentUrl, playlistId, dto)
    }
}
