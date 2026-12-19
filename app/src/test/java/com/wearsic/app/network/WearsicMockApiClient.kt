package com.wearsic.app.network

import android.content.ContentResolver
import android.content.Context
import com.wearsic.app.R
import com.wearsic.app.network.model.AiPlaylistRequestDto
import com.wearsic.app.network.model.AiPlaylistResponseDto
import com.wearsic.app.network.model.AlbumDto
import com.wearsic.app.network.model.AccountArtistDetailDto
import com.wearsic.app.network.model.AccountArtistDto
import com.wearsic.app.network.model.AccountMixDto
import com.wearsic.app.network.model.AccountPlaylistDto
import com.wearsic.app.network.model.HistoryAckDto
import com.wearsic.app.network.model.AccountRateResponseDto
import com.wearsic.app.network.model.AccountShelfDto
import com.wearsic.app.network.model.AccountStatusDto
import com.wearsic.app.network.model.LyricsResponseDto
import com.wearsic.app.network.model.LyricsTranslateRequestDto
import com.wearsic.app.network.model.LyricsTranslateResponseDto
import com.wearsic.app.network.model.PlaylistDto
import com.wearsic.app.network.model.PlaylistWithTracksDto
import com.wearsic.app.network.model.ReadyResponseDto
import com.wearsic.app.network.model.SearchResponseDto
import com.wearsic.app.network.model.ServerHealthDto
import com.wearsic.app.network.model.TrackDto
import kotlinx.coroutines.delay

class WearsicMockApiClient(private val context: Context) : WearsicApiClient {

    private val favorites = mutableListOf<TrackDto>()

    override suspend fun checkHealth(baseUrl: String): Result<ServerHealthDto> {
        delay(400) // Simulate fast network roundtrip
        return if (baseUrl.contains("invalid") || baseUrl.contains("fail")) {
            Result.failure(Exception("Could not connect to $baseUrl (Connection refused)"))
        } else {
            Result.success(
                ServerHealthDto(
                    status = "ok",
                    version = "1.0.0-dev",
                    serverName = "Wearsic Ktor Server (Dev)"
                )
            )
        }
    }

    override suspend fun checkReady(baseUrl: String): Result<ReadyResponseDto> {
        delay(150)
        return if (baseUrl.contains("invalid") || baseUrl.contains("fail")) {
            Result.failure(Exception("Could not connect to $baseUrl (Connection refused)"))
        } else {
            Result.success(
                ReadyResponseDto(
                    ready = true,
                    database = true,
                    extractor = true,
                    transcoder = true,
                    engineVersion = "1.0.0-dev"
                )
            )
        }
    }

    override suspend fun searchTracks(baseUrl: String, query: String): Result<SearchResponseDto> {
        return searchTracks(baseUrl, query, 10, 0)
    }

    override suspend fun prewarmTrack(baseUrl: String, videoId: String): Result<Boolean> {
        return Result.success(false)
    }

    override suspend fun searchTracks(baseUrl: String, query: String, limit: Int): Result<SearchResponseDto> {
        return searchTracks(baseUrl, query, limit, 0)
    }

    override suspend fun searchTracks(
        baseUrl: String,
        query: String,
        limit: Int,
        offset: Int
    ): Result<SearchResponseDto> {
        delay(500) // Realistic search response delay
        val packageName = context.packageName
        val track1Uri = "${ContentResolver.SCHEME_ANDROID_RESOURCE}://$packageName/${R.raw.test_track_1}"
        val track2Uri = "${ContentResolver.SCHEME_ANDROID_RESOURCE}://$packageName/${R.raw.test_track_2}"

        val allMockTracks = listOf(
            TrackDto(
                id = "mock_track_1",
                title = "Weather with You",
                artist = "Crowded House",
                album = "Woodface",
                artworkUrl = "https://images.unsplash.com/photo-1511671782779-c97d3d27a1d4?w=150&auto=format&fit=crop&q=60",
                durationMs = 6000L,
                streamUrl = track1Uri
            ),
            TrackDto(
                id = "mock_track_2",
                title = "Don't Dream It's Over",
                artist = "Crowded House",
                album = "Crowded House",
                artworkUrl = "https://images.unsplash.com/photo-1470225620780-dba8ba36b745?w=150&auto=format&fit=crop&q=60",
                durationMs = 6000L,
                streamUrl = track2Uri
            ),
            TrackDto(
                id = "mock_track_3",
                title = "Four Seasons in One Day",
                artist = "Crowded House",
                album = "Woodface",
                artworkUrl = "https://images.unsplash.com/photo-1493225457124-a3eb161ffa5f?w=150&auto=format&fit=crop&q=60",
                durationMs = 6000L,
                streamUrl = track1Uri
            ),
            TrackDto(
                id = "mock_track_4",
                title = "Fall at Your Feet",
                artist = "Crowded House",
                album = "Woodface",
                artworkUrl = "https://images.unsplash.com/photo-1487180144351-b8472da7d491?w=150&auto=format&fit=crop&q=60",
                durationMs = 6000L,
                streamUrl = track2Uri
            ),
            TrackDto(
                id = "mock_track_5",
                title = "Distant Sun",
                artist = "Crowded House",
                album = "Together Alone",
                artworkUrl = "https://images.unsplash.com/photo-1514525253161-7a46d19cd819?w=150&auto=format&fit=crop&q=60",
                durationMs = 6000L,
                streamUrl = track1Uri
            )
        )

        val filtered = if (query.isBlank()) {
            allMockTracks
        } else {
            allMockTracks.filter {
                it.title.contains(query, ignoreCase = true) ||
                it.artist.contains(query, ignoreCase = true) ||
                (it.album?.contains(query, ignoreCase = true) == true)
            }.ifEmpty {
                // If query is custom like "Rock" or "Pop", return general list
                allMockTracks.take(3)
            }
        }

        val paged = filtered.drop(offset.coerceAtLeast(0)).take(limit.coerceIn(1, 25))
        return Result.success(SearchResponseDto(query = query, tracks = paged))
    }

    // Account endpoints: the mock is a guest (never connected).
    override suspend fun getAccountStatus(baseUrl: String): Result<AccountStatusDto> =
        Result.success(AccountStatusDto(hasCookie = false, connected = false))

    override suspend fun getAccountLiked(baseUrl: String, limit: Int): Result<List<TrackDto>> =
        Result.success(emptyList())

    override suspend fun getAccountHome(baseUrl: String, limit: Int, refresh: Boolean): Result<List<TrackDto>> =
        Result.success(emptyList())

    override suspend fun getAccountMixes(baseUrl: String, limit: Int): Result<List<AccountMixDto>> =
        Result.success(emptyList())

    override suspend fun getAccountHomeFeed(baseUrl: String): Result<List<AccountShelfDto>> =
        Result.success(emptyList())

    override suspend fun rateTrack(
        baseUrl: String,
        videoId: String,
        rating: String,
    ): Result<AccountRateResponseDto> =
        Result.success(AccountRateResponseDto(videoId, rating, ok = true))

    override suspend fun sendHistoryStart(
        baseUrl: String,
        videoId: String,
        lengthSec: Int,
    ): Result<HistoryAckDto> = Result.success(HistoryAckDto(accepted = true))

    override suspend fun sendHistoryProgress(
        baseUrl: String,
        videoId: String,
        positionSec: Double,
        state: String,
    ): Result<HistoryAckDto> = Result.success(HistoryAckDto(accepted = true))

    override suspend fun sendHistoryEnd(
        baseUrl: String,
        videoId: String,
        positionSec: Double,
        reason: String,
    ): Result<HistoryAckDto> = Result.success(HistoryAckDto(accepted = true))

    override suspend fun getAccountMixTracks(
        baseUrl: String,
        mixId: String,
        limit: Int,
    ): Result<List<TrackDto>> = Result.success(emptyList())

    override suspend fun getAccountPlaylists(baseUrl: String, limit: Int): Result<List<AccountPlaylistDto>> =
        Result.success(emptyList())

    override suspend fun getAccountRecommendedPlaylists(
        baseUrl: String,
        limit: Int,
    ): Result<List<AccountPlaylistDto>> = Result.success(emptyList())

    override suspend fun getAccountArtists(
        baseUrl: String,
        limit: Int,
    ): Result<List<AccountArtistDto>> = Result.success(emptyList())

    override suspend fun getAccountArtist(
        baseUrl: String,
        artistId: String,
        limit: Int,
    ): Result<AccountArtistDetailDto> = Result.success(AccountArtistDetailDto(id = artistId))

    override suspend fun editAccountPlaylist(
        baseUrl: String,
        playlistId: String,
        action: String,
        videoIds: List<String>,
    ): Result<Boolean> = Result.success(true)

    override suspend fun setAccountLibrary(
        baseUrl: String,
        action: String,
        type: String,
        id: String,
    ): Result<Boolean> = Result.success(true)

    override suspend fun saveAccountCookie(baseUrl: String, cookie: String): Result<AccountStatusDto> =
        Result.success(AccountStatusDto(hasCookie = true, connected = false, error = "mock"))

    override suspend fun clearAccountCookie(baseUrl: String): Result<AccountStatusDto> =
        Result.success(AccountStatusDto())

    override suspend fun getFavorites(baseUrl: String): Result<List<TrackDto>> {
        delay(300)
        return Result.success(favorites.toList())
    }

    override suspend fun addFavorite(baseUrl: String, track: TrackDto): Result<Unit> {
        delay(300)
        if (favorites.none { it.id == track.id }) {
            favorites.add(track)
        }
        return Result.success(Unit)
    }

    override suspend fun removeFavorite(baseUrl: String, videoId: String): Result<Unit> {
        delay(300)
        favorites.removeAll { it.id == videoId }
        return Result.success(Unit)
    }

    override suspend fun getPlaylists(baseUrl: String): Result<List<PlaylistDto>> {
        delay(300)
        return Result.success(emptyList())
    }

    override suspend fun getPlaylistTracks(baseUrl: String, playlistId: String): Result<PlaylistWithTracksDto> {
        delay(300)
        return Result.success(PlaylistWithTracksDto(id = playlistId, name = "Mock", tracks = emptyList()))
    }

    override suspend fun removeTrackFromPlaylist(baseUrl: String, playlistId: String, videoId: String): Result<Unit> {
        delay(300)
        return Result.success(Unit)
    }

    override suspend fun getSuggestions(baseUrl: String, query: String): Result<List<String>> {
        delay(200)
        return Result.success(if (query.isBlank()) emptyList() else listOf("$query hits", "${query} mix"))
    }

    override suspend fun getRelated(
        baseUrl: String,
        videoId: String,
        artist: String?,
        title: String?,
    ): Result<List<TrackDto>> {
        delay(300)
        return Result.success(emptyList())
    }

    override suspend fun getMood(
        baseUrl: String,
        mood: String,
        seedTrackIds: List<String>,
        excludeTrackIds: List<String>,
    ): Result<List<TrackDto>> {
        delay(300)
        return Result.success(emptyList())
    }

    override suspend fun getRecommendations(
        baseUrl: String,
        seedTrackIds: List<String>,
        topArtists: List<String>,
        excludeTrackIds: List<String>,
        limit: Int,
        refreshNonce: Int,
        genres: List<String>,
    ): Result<List<TrackDto>> {
        delay(300)
        // Reuse the same deterministic mock catalog as search, excluding seeds.
        val all = searchTracks(baseUrl, "").getOrNull()?.tracks ?: emptyList()
        return Result.success(all.filterNot { it.id in seedTrackIds }.take(5))
    }

    override suspend fun searchAlbums(baseUrl: String, query: String): Result<List<AlbumDto>> {
        delay(300)
        return Result.success(emptyList())
    }

    override suspend fun resolveTrackAlbum(
        baseUrl: String,
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long?,
    ): Result<AlbumDto?> {
        delay(300)
        return Result.success(null)
    }

    override suspend fun getLyrics(
        baseUrl: String,
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
    ): Result<LyricsResponseDto> {
        delay(300)
        return Result.success(LyricsResponseDto())
    }

    override suspend fun translateLyrics(
        baseUrl: String,
        request: LyricsTranslateRequestDto,
    ): Result<LyricsTranslateResponseDto> {
        // Mock: echo lines back untranslated (UI toggle scaffolding only).
        delay(300)
        return Result.success(LyricsTranslateResponseDto(lines = request.lines, targetLang = request.targetLang))
    }

    override suspend fun getLoudnessGain(baseUrl: String, videoId: String): Result<Double?> =
        Result.success(null)

    override suspend fun createAiPlaylist(
        baseUrl: String,
        request: AiPlaylistRequestDto,
    ): Result<AiPlaylistResponseDto> {
        return Result.success(
            AiPlaylistResponseDto(
                name = request.name,
                tracks = emptyList(),
                aiUsed = false,
            )
        )
    }

    override suspend fun getPlaylistByUrl(baseUrl: String, url: String): Result<PlaylistWithTracksDto> {
        delay(300)
        return searchTracks(baseUrl, url).map { r -> PlaylistWithTracksDto(id = url, name = url, tracks = r.tracks) }
    }

    override suspend fun createPlaylist(baseUrl: String, name: String): Result<PlaylistDto> {
        delay(300)
        return Result.success(PlaylistDto(id = "mock_$name", name = name))
    }

    override suspend fun addTrackToPlaylist(baseUrl: String, playlistId: String, track: TrackDto): Result<Unit> {
        delay(300)
        return Result.success(Unit)
    }

    override suspend fun renamePlaylist(baseUrl: String, playlistId: String, name: String): Result<Unit> {
        delay(300)
        return Result.success(Unit)
    }

    override suspend fun deletePlaylist(baseUrl: String, playlistId: String): Result<Unit> {
        delay(300)
        return Result.success(Unit)
    }
}
