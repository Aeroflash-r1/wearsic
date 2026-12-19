@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.wearsic.app.network.model

import com.wearsic.app.model.Track
import com.wearsic.app.model.AccountStatus
import com.wearsic.app.model.AccountArtist
import com.wearsic.app.model.AccountArtistDetail
import com.wearsic.app.model.AccountMix
import com.wearsic.app.model.AccountPlaylist
import com.wearsic.app.model.AccountShelf
import com.wearsic.app.model.Playlist
import com.wearsic.app.model.Album
import com.wearsic.app.model.LyricLine
import com.wearsic.app.model.Lyrics
import com.wearsic.app.model.LyricsMode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.protobuf.ProtoNumber

@Serializable
data class ServerHealthDto(
    val status: String = "ok",
    val version: String = "1.0.0",
    @SerialName("serverName") val serverName: String = "Wearsic Engine",
    // Engine capabilities + self-healing observability (server v1.9+). Every
    // field is optional with a default so a watch pointed at an older server
    // still decodes this response and only shows what the server reports.
    val transcoderAvailable: Boolean = false,
    val extraction: ExtractionHealthDto? = null,
    val canaryHealthy: Boolean? = null,
    val update: ServerUpdateStatusDto? = null,
    val crashCount: Int = 0,
    val lastCrashAtMillis: Long = 0,
    val upstreamRefusals: Int = 0,
    // Wall-clock time the server JVM has been up (server v1.9.48+). Shown on
    // the Engine dashboard; optional + defaulted so older servers decode fine.
    val uptimeMs: Long? = 0L
)

/** Extraction-engine success/failure counters from /health. */
@Serializable
data class ExtractionHealthDto(
    val successCount: Int = 0,
    val failureCount: Int = 0,
    val failureRatePercent: Int = 0,
    val consecutiveFailures: Int = 0,
    val lastError: String? = null,
    val lastSuccessAtMillis: Long = 0,
    val lastFailureAtMillis: Long = 0
)

/**
 * Engine-update status from /health. `status == "staged"` means a new engine
 * is downloaded and waiting for the server supervisor to apply on restart.
 */
@Serializable
data class ServerUpdateStatusDto(
    val status: String = "idle",
    val latestKnownVersion: String? = null,
    val lastCheckAtMillis: Long = 0,
    val lastError: String? = null,
    val stagedVersion: String? = null,
    val updateAttempt: Int = 0,
    val rollbackReason: String? = null,
    // Preview of the target release's notes (server v1.9.48+). Shown on the
    // Engine dashboard when an update is staged, so an auto-update is never
    // a black box on the wrist either.
    val latestNotes: String? = null
)

/**
 * /ready — "can the server serve music right now?". Deliberately cheap:
 * database ping + in-memory counters, no network, no secrets.
 */
@Serializable
data class ReadyResponseDto(
    val ready: Boolean = false,
    val database: Boolean = false,
    val extractor: Boolean = false,
    val transcoder: Boolean = false,
    val engineVersion: String = ""
)

@Serializable
data class TrackDto(
    // Server contract (API_CONTRACT.md): tracks ship as videoId/uploader/
    // thumbnailUrl — NOT id/artist/artworkUrl. The kotlinx.serialization
    // rewrite (1.0.3) dropped these mappings, so every server response failed
    // to decode and search/favorites/playlists came back empty. The Kotlin
    // property names stay the same so domain call sites don't change.
    //
    // @ProtoNumber values are the Protobuf wire contract with the server's
    // TrackDto (Models.kt) — property NAMES differ between the mirrors, the
    // numbers must not. 7 = server-only uploadAgeText (unknown fields are
    // skipped on decode); 8 = this DTO's legacy `album` alias, which the
    // server never sends (reserved so it can never collide with a future
    // server field). JSON encoding ignores the annotations.
    @SerialName("videoId") @ProtoNumber(1) val id: String,
    @ProtoNumber(2) val title: String,
    @SerialName("uploader") @ProtoNumber(3) val artist: String,
    @ProtoNumber(8) val album: String? = null,
    @SerialName("albumName") @ProtoNumber(6) val albumName: String? = null,
    @SerialName("thumbnailUrl") @ProtoNumber(5) val artworkUrl: String? = null,
    @ProtoNumber(4) val durationMs: Long = 0L,
    // Proto field 9 (server Models.kt): the UC channel id this row's artist
    // links to — lets "open artist" skip the server name-resolution search.
    @ProtoNumber(9) val artistChannelId: String? = null,
    // Servers never send a streamUrl — the client synthesizes it from the
    // base URL + videoId. @Transient keeps it out of (de)serialization.
    @Transient val streamUrl: String = ""
) {
    fun toDomainTrack(): Track {
        return Track(
            id = id,
            title = title,
            artist = artist,
            album = albumName ?: album ?: "Single",
            artworkUrl = artworkUrl?.toHighResArtwork(),
            durationMs = durationMs,
            mediaUri = streamUrl,
            isFavorite = false,
            artistChannelId = artistChannelId
        )
    }

    /**
     * Server search results ship small thumbnails (e.g. `...=w60-h60-l90-rj`).
     * YouTube resizes on the fly — swap the size segment to w256-h256: sharp
     * enough for the 96dp header artwork and the blurred ambient glow, while
     * cutting image bytes ~4x vs the old w544-h544 (less radio = less heat).
     */
    private fun String.toHighResArtwork(): String {
        return if (contains("ytimg") || contains("googleusercontent")) {
            replace(Regex("w\\d+-h\\d+"), "w256-h256")
        } else {
            this
        }
    }

    fun toRequestBodyJson(): String {
        return kotlinx.serialization.json.Json.encodeToString(serializer(), this)
    }
}

@Serializable
data class SearchResponseDto(
    val query: String = "",
    val tracks: List<TrackDto> = emptyList()
)

@Serializable
data class AlbumDto(
    @ProtoNumber(1) val id: String,
    @ProtoNumber(2) val name: String,
    @ProtoNumber(3) val uploader: String = "",
    @ProtoNumber(4) val thumbnailUrl: String? = null
) {
    fun toDomainAlbum(): Album {
        return Album(
            id = id,
            name = name,
            uploader = uploader,
            thumbnailUrl = thumbnailUrl?.let { url ->
                if (url.contains("ytimg") || url.contains("googleusercontent")) {
                    url.replace(Regex("w\\d+-h\\d+"), "w256-h256")
                } else url
            }
        )
    }
}

/** `{"album": {...}|null}` — the player disc's album-resolve response. */
@Serializable
data class AlbumResolveDto(
    val album: AlbumDto? = null
)

@Serializable
data class LyricsLineDto(
    val timeMs: Long? = null,
    val text: String = "",
)

@Serializable
data class LyricsResponseDto(
    val mode: String = "unavailable",
    val source: String? = null,
    val lines: List<LyricsLineDto> = emptyList(),
    val plainText: String? = null,
) {
    fun toDomainLyrics(): Lyrics = Lyrics(
        mode = when (mode) {
            "synced" -> LyricsMode.Synced
            "plain" -> LyricsMode.Plain
            else -> LyricsMode.Unavailable
        },
        source = source,
        lines = lines.map { LyricLine(timeMs = it.timeMs, text = it.text) },
        plainText = plainText,
    )
}

/** POST /api/lyrics/translate — display lines only; timestamps stay local. */
@Serializable
data class LyricsTranslateRequestDto(
    val lines: List<String> = emptyList(),
    val sourceLang: String = "auto",
    val targetLang: String = "",
)

@Serializable
data class LyricsTranslateResponseDto(
    val lines: List<String> = emptyList(),
    val targetLang: String = "",
)

/** GET /api/loudness/{videoId} — only the gain is needed watch-side. */
@Serializable
data class LoudnessGainDto(
    val gainDb: Double = 0.0,
)

@Serializable
data class PlaylistDto(
    val id: String,
    val name: String,
    val trackCount: Int = 0,
    val thumbnailUrl: String? = null
) {
    fun toDomainPlaylist(): Playlist {
        return Playlist(
            id = id,
            name = name,
            trackCount = trackCount,
            thumbnailUrl = thumbnailUrl
        )
    }
}

@Serializable
data class PlaylistWithTracksDto(
    @ProtoNumber(1) val id: String = "",
    @ProtoNumber(2) val name: String = "",
    @ProtoNumber(3) val tracks: List<TrackDto> = emptyList()
)

@Serializable
data class FavoritesResponseDto(
    val favorites: List<TrackDto> = emptyList()
)

@Serializable
data class SuggestionsResponseDto(
    val suggestions: List<String> = emptyList()
)

@Serializable
data class RelatedResponseDto(
    @ProtoNumber(1) val results: List<TrackDto> = emptyList()
)

@Serializable
data class SearchResultsResponseDto(
    @ProtoNumber(1) val results: List<TrackDto> = emptyList()
)

/**
 * Protobuf-branch shape of GET /api/search/albums. The JSON answer is a
 * bare AlbumDto array; a bare list has no Protobuf message root, so the
 * binary form wraps it (server AlbumSearchResponse). Decode-only here.
 */
@Serializable
data class AlbumSearchResponseDto(
    @ProtoNumber(1) val results: List<AlbumDto> = emptyList()
)

/** "Made for you" recommendations response (server v1.9.39+). */
@Serializable
data class RecommendationsResponseDto(
    @ProtoNumber(1) val results: List<TrackDto> = emptyList()
)

@Serializable
data class RecommendationsRequestDto(
    val seedTrackIds: List<String> = emptyList(),
    val topArtists: List<String> = emptyList(),
    val excludeTrackIds: List<String> = emptyList(),
    val limit: Int = 0,
    val refreshNonce: Int = 0,
    val genres: List<String> = emptyList(),
)

/** POST /api/ai/playlist — AI-curated playlist from taste hints. */
@Serializable
data class AiPlaylistRequestDto(
    val name: String,
    val genres: List<String> = emptyList(),
    val seedTrackIds: List<String> = emptyList(),
    val topArtists: List<String> = emptyList(),
    val limit: Int = 15,
)

@Serializable
data class AiPlaylistResponseDto(
    @ProtoNumber(1) val name: String,
    @ProtoNumber(2) val tracks: List<TrackDto> = emptyList(),
    @ProtoNumber(3) val aiUsed: Boolean = false,
)

/** POST /api/mood request (real mood mix, personalized from seeds). */
@Serializable
data class MoodRequestDto(
    val mood: String,
    val seedTrackIds: List<String> = emptyList(),
    val excludeTrackIds: List<String> = emptyList(),
)

@Serializable
data class MoodResponseDto(
    @ProtoNumber(1) val mood: String = "",
    @ProtoNumber(2) val results: List<TrackDto> = emptyList(),
)

sealed interface ConnectionTestState {
    data object Idle : ConnectionTestState
    data object Testing : ConnectionTestState
    data class Success(val version: String, val serverName: String) : ConnectionTestState
    data class Error(val message: String) : ConnectionTestState
}
/** Cookie paste for POST /api/account/cookie (bare cookie or header block). */
@Serializable
data class AccountCookieRequestDto(val cookie: String)

/** GET /api/account/status, and the answer to saving/clearing the cookie. */
@Serializable
data class AccountStatusDto(
    val hasCookie: Boolean = false,
    val connected: Boolean = false,
    val accountName: String? = null,
    /** Google profile avatar URL from the account menu (server-side field). */
    val accountThumbnail: String? = null,
    val checkedAtMillis: Long = 0,
    val error: String? = null,
) {
    fun toDomainAccount(): AccountStatus = AccountStatus(
        hasCookie = hasCookie,
        connected = connected,
        accountName = accountName,
        accountThumbnail = accountThumbnail,
        checkedAtMillis = checkedAtMillis,
        error = error,
    )
}

/** One titled shelf from GET /api/account/home-feed. */
@Serializable
data class AccountShelfDto(
    val title: String = "",
    val tracks: List<TrackDto> = emptyList(),
) {
    fun toDomainShelf(): AccountShelf = AccountShelf(
        title = title,
        tracks = tracks.map { it.toDomainTrack() },
    )
}

/** POST /api/account/rate request. */
@Serializable
data class AccountRateRequestDto(val videoId: String, val rating: String)

/** POST /api/account/rate answer. */
@Serializable
data class AccountRateResponseDto(
    val videoId: String = "",
    val rating: String = "",
    val ok: Boolean = false,
)

// Listening-history events (opt-in; the server gates them with
// WEARSIC_SEND_HISTORY). Positions are the watch's real media position.

@Serializable
data class HistoryStartDto(val videoId: String, val lengthSec: Int)

@Serializable
data class HistoryProgressDto(val videoId: String, val positionSec: Double, val state: String)

@Serializable
data class HistoryEndDto(val videoId: String, val positionSec: Double, val reason: String)

/** POST /history endpoints answer: accepted=false with a reason (disabled, invalid_video…). */
@Serializable
data class HistoryAckDto(
    val accepted: Boolean = false,
    val reason: String? = null,
    val queued: Int = 0,
)

/** A YouTube Music mix/playlist card from GET /api/account/mixes. */
@Serializable
data class AccountMixDto(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val thumbnailUrl: String? = null,
) {
    fun toDomainMix(): AccountMix = AccountMix(
        id = id,
        title = title,
        subtitle = subtitle,
        thumbnailUrl = thumbnailUrl,
    )
}

/** One playlist from the account's library (GET /api/account/playlists). */
@Serializable
data class AccountPlaylistDto(
    val id: String = "",
    val title: String = "",
    val subtitle: String? = null,
    val thumbnailUrl: String? = null,
) {
    fun toDomainPlaylist(): AccountPlaylist = AccountPlaylist(
        id = id,
        title = title,
        subtitle = subtitle,
        thumbnailUrl = thumbnailUrl,
    )
}

/** One artist from the account's library (GET /api/account/artists). */
@Serializable
data class AccountArtistDto(
    val id: String = "",
    val name: String = "",
    val subtitle: String? = null,
    val thumbnailUrl: String? = null,
) {
    fun toDomainArtist(): AccountArtist = AccountArtist(
        id = id,
        name = name,
        subtitle = subtitle,
        thumbnailUrl = thumbnailUrl,
    )
}

/** GET /api/account/artist: the real catalog with the artist's portrait. */
@Serializable
data class AccountArtistDetailDto(
    val id: String = "",
    val name: String = "",
    val subtitle: String? = null,
    val thumbnailUrl: String? = null,
    val tracks: List<TrackDto> = emptyList(),
    val albums: List<AccountMixDto> = emptyList(),
) {
    fun toDomainDetail(): AccountArtistDetail = AccountArtistDetail(
        id = id,
        name = name,
        subtitle = subtitle,
        thumbnailUrl = thumbnailUrl,
        tracks = tracks.map { it.toDomainTrack() },
        albums = albums.map { it.toDomainMix() },
    )
}

/** POST /api/account/playlist/edit request. */
@Serializable
data class AccountPlaylistEditRequestDto(
    val playlistId: String,
    val action: String,
    val videoIds: List<String>,
)

/** POST /api/account/playlist/edit answer. */
@Serializable
data class AccountPlaylistEditResponseDto(
    val playlistId: String = "",
    val action: String = "",
    val videoIds: List<String> = emptyList(),
    val ok: Boolean = false,
)

/** POST /api/account/library request. */
@Serializable
data class AccountLibraryRequestDto(val action: String, val type: String, val id: String)

/** POST /api/account/library answer. */
@Serializable
data class AccountLibraryResponseDto(
    val action: String = "",
    val type: String = "",
    val id: String = "",
    val ok: Boolean = false,
)

/**
 * GET /api/tunnel — the public tunnel address the server's `wearsic
 * cloudflare` CLI last recorded. `url` is the permanent Worker address when
 * deployed; `origin` is the current Quick Tunnel hostname (random, changes
 * on restart). Both null means no tunnel has been recorded yet.
 */
@Serializable
data class TunnelStatusDto(
    val url: String? = null,
    val origin: String? = null,
    val worker: String? = null,
    val status: String? = null,
    val updatedAtMillis: Long = 0L,
)
