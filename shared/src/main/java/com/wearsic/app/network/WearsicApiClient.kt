package com.wearsic.app.network

import com.wearsic.app.network.model.AiPlaylistRequestDto
import com.wearsic.app.network.model.AiPlaylistResponseDto
import com.wearsic.app.network.model.AlbumDto
import com.wearsic.app.network.model.AccountStatusDto
import com.wearsic.app.network.model.AccountArtistDetailDto
import com.wearsic.app.network.model.AccountArtistDto
import com.wearsic.app.network.model.AccountMixDto
import com.wearsic.app.network.model.AccountPlaylistDto
import com.wearsic.app.network.model.AccountRateResponseDto
import com.wearsic.app.network.model.AccountShelfDto
import com.wearsic.app.network.model.HistoryAckDto
import com.wearsic.app.network.model.LyricsResponseDto
import com.wearsic.app.network.model.LyricsTranslateRequestDto
import com.wearsic.app.network.model.LyricsTranslateResponseDto
import com.wearsic.app.network.model.PlaylistDto
import com.wearsic.app.network.model.PlaylistWithTracksDto
import com.wearsic.app.network.model.ReadyResponseDto
import com.wearsic.app.network.model.SearchResponseDto
import com.wearsic.app.network.model.ServerHealthDto
import com.wearsic.app.network.model.TrackDto

interface WearsicApiClient {
    suspend fun checkHealth(baseUrl: String): Result<ServerHealthDto>
    /** /ready — "can this server actually serve music right now?" */
    suspend fun checkReady(baseUrl: String): Result<ReadyResponseDto>
    suspend fun searchTracks(baseUrl: String, query: String): Result<SearchResponseDto>
    /** Same search with an explicit page size (1..25, server-clamped). */
    suspend fun searchTracks(baseUrl: String, query: String, limit: Int): Result<SearchResponseDto>
    /** Same search with a page offset for deeper "Show more" paging. */
    suspend fun searchTracks(baseUrl: String, query: String, limit: Int, offset: Int): Result<SearchResponseDto>
    /**
     * Resolve a track server-side without streaming audio (`/api/prewarm`).
     * True when the server has a cached, playable target ready.
     */
    suspend fun prewarmTrack(baseUrl: String, videoId: String): Result<Boolean>
    suspend fun getFavorites(baseUrl: String): Result<List<TrackDto>>
    suspend fun addFavorite(baseUrl: String, track: TrackDto): Result<Unit>
    suspend fun removeFavorite(baseUrl: String, videoId: String): Result<Unit>
    suspend fun getPlaylists(baseUrl: String): Result<List<PlaylistDto>>
    suspend fun getPlaylistTracks(baseUrl: String, playlistId: String): Result<PlaylistWithTracksDto>
    suspend fun removeTrackFromPlaylist(baseUrl: String, playlistId: String, videoId: String): Result<Unit>

    /** Renames a local playlist (`PATCH /api/playlists/{id}`). */
    suspend fun renamePlaylist(baseUrl: String, playlistId: String, name: String): Result<Unit>

    /** Deletes a local playlist and its tracks (`DELETE /api/playlists/{id}`). */
    suspend fun deletePlaylist(baseUrl: String, playlistId: String): Result<Unit>

    // Discovery & library expansion
    suspend fun getSuggestions(baseUrl: String, query: String): Result<List<String>>
    suspend fun getRelated(
        baseUrl: String,
        videoId: String,
        artist: String? = null,
        title: String? = null,
    ): Result<List<TrackDto>>

    /** Real mood mix (server v1.9.50+): mood id + seeds + exclude. */
    suspend fun getMood(
        baseUrl: String,
        mood: String,
        seedTrackIds: List<String>,
        excludeTrackIds: List<String>,
    ): Result<List<TrackDto>>

    /** "Made for you": multi-seed taste-ranked recommendations. */
    suspend fun getRecommendations(
        baseUrl: String,
        seedTrackIds: List<String>,
        topArtists: List<String>,
        excludeTrackIds: List<String>,
        limit: Int = 0,
        refreshNonce: Int = 0,
        genres: List<String> = emptyList(),
    ): Result<List<TrackDto>>
    // YouTube Music account (cookie-backed, read-only)
    suspend fun getAccountStatus(baseUrl: String): Result<AccountStatusDto>
    suspend fun getAccountLiked(baseUrl: String, limit: Int = 50): Result<List<TrackDto>>
    suspend fun getAccountHome(baseUrl: String, limit: Int = 25, refresh: Boolean = false): Result<List<TrackDto>>
    suspend fun getAccountMixes(baseUrl: String, limit: Int = 10): Result<List<AccountMixDto>>
    suspend fun getAccountHomeFeed(baseUrl: String): Result<List<AccountShelfDto>>
    /** Rates a song on YouTube Music: LIKE / DISLIKE / INDIFFERENT. */
    suspend fun rateTrack(baseUrl: String, videoId: String, rating: String): Result<AccountRateResponseDto>
    suspend fun getAccountMixTracks(baseUrl: String, mixId: String, limit: Int = 50): Result<List<TrackDto>>
    suspend fun getAccountPlaylists(baseUrl: String, limit: Int = 25): Result<List<AccountPlaylistDto>>
    suspend fun getAccountRecommendedPlaylists(
        baseUrl: String,
        limit: Int = 10,
    ): Result<List<AccountPlaylistDto>>
    suspend fun getAccountArtists(baseUrl: String, limit: Int = 25): Result<List<AccountArtistDto>>
    suspend fun getAccountArtist(
        baseUrl: String,
        artistId: String,
        limit: Int = 100,
    ): Result<AccountArtistDetailDto>
    /** Adds or removes songs on an account playlist (`account:liked` = the like feed). */
    suspend fun editAccountPlaylist(
        baseUrl: String,
        playlistId: String,
        action: String,
        videoIds: List<String>,
    ): Result<Boolean>
    /** Saves/removes a song, album, playlist or artist in the account library. */
    suspend fun setAccountLibrary(baseUrl: String, action: String, type: String, id: String): Result<Boolean>
    suspend fun saveAccountCookie(baseUrl: String, cookie: String): Result<AccountStatusDto>
    suspend fun clearAccountCookie(baseUrl: String): Result<AccountStatusDto>

    // Listening history (opt-in; server-gated by WEARSIC_SEND_HISTORY)
    suspend fun sendHistoryStart(baseUrl: String, videoId: String, lengthSec: Int): Result<HistoryAckDto>
    suspend fun sendHistoryProgress(
        baseUrl: String,
        videoId: String,
        positionSec: Double,
        state: String,
    ): Result<HistoryAckDto>
    suspend fun sendHistoryEnd(
        baseUrl: String,
        videoId: String,
        positionSec: Double,
        reason: String,
    ): Result<HistoryAckDto>

    suspend fun searchAlbums(baseUrl: String, query: String): Result<List<AlbumDto>>
    /**
     * `/api/albums/resolve` — the album for a video (null when the server
     * cannot pin one). Used by the player disc's "open the album" tap.
     */
    suspend fun resolveTrackAlbum(
        baseUrl: String,
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long? = null,
    ): Result<AlbumDto?>
    /**
     * `/api/lyrics` — synced (LRC-shaped) or plain lyrics for a track.
     * Unavailable is a normal, non-error result.
     */
    /**
     * POST /api/ai/playlist — AI-curated playlist from taste hints.
     * Creates the playlist server-side and returns its tracks.
     */
    suspend fun createAiPlaylist(
        baseUrl: String,
        request: AiPlaylistRequestDto,
    ): Result<AiPlaylistResponseDto>

    suspend fun getLyrics(
        baseUrl: String,
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
    ): Result<LyricsResponseDto>

    /**
     * POST /api/lyrics/translate — line-preserving translation of display
     * lines (same count/order back). Older servers 404 here; callers treat
     * any failure as "keep the originals".
     */
    suspend fun translateLyrics(
        baseUrl: String,
        request: LyricsTranslateRequestDto,
    ): Result<LyricsTranslateResponseDto>

    /**
     * GET /api/loudness/{videoId} — stored EBU R128 gain for a track.
     * Success(null) while the server measures in the background (404).
     */
    suspend fun getLoudnessGain(baseUrl: String, videoId: String): Result<Double?>

    suspend fun getPlaylistByUrl(baseUrl: String, url: String): Result<PlaylistWithTracksDto>

    // Server-side playlists
    suspend fun createPlaylist(baseUrl: String, name: String): Result<PlaylistDto>
    suspend fun addTrackToPlaylist(baseUrl: String, playlistId: String, track: TrackDto): Result<Unit>
}