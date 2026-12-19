package com.wearsic.app.network

import com.wearsic.app.model.HostUnreachableError
import com.wearsic.app.model.HttpError
import com.wearsic.app.model.InvalidUrlError
import com.wearsic.app.model.ServerUrlNotConfiguredError
import com.wearsic.app.model.TimeoutError
import com.wearsic.app.model.UnknownError
import com.wearsic.app.model.toWearsicError
import com.wearsic.app.model.WearsicError
import com.wearsic.app.network.model.AiPlaylistRequestDto
import com.wearsic.app.network.model.AiPlaylistResponseDto
import com.wearsic.app.network.model.AlbumSearchResponseDto
import com.wearsic.app.network.model.AlbumDto
import com.wearsic.app.network.model.AlbumResolveDto
import com.wearsic.app.network.model.AccountCookieRequestDto
import com.wearsic.app.network.model.AccountArtistDetailDto
import com.wearsic.app.network.model.AccountArtistDto
import com.wearsic.app.network.model.AccountLibraryRequestDto
import com.wearsic.app.network.model.AccountLibraryResponseDto
import com.wearsic.app.network.model.AccountMixDto
import com.wearsic.app.network.model.AccountPlaylistDto
import com.wearsic.app.network.model.AccountPlaylistEditRequestDto
import com.wearsic.app.network.model.AccountPlaylistEditResponseDto
import com.wearsic.app.network.model.AccountRateRequestDto
import com.wearsic.app.network.model.HistoryAckDto
import com.wearsic.app.network.model.HistoryEndDto
import com.wearsic.app.network.model.HistoryProgressDto
import com.wearsic.app.network.model.HistoryStartDto
import com.wearsic.app.network.model.AccountRateResponseDto
import com.wearsic.app.network.model.AccountShelfDto
import com.wearsic.app.network.model.AccountStatusDto
import com.wearsic.app.network.model.FavoritesResponseDto
import com.wearsic.app.network.model.LyricsResponseDto
import com.wearsic.app.network.model.LoudnessGainDto
import com.wearsic.app.network.model.LyricsTranslateRequestDto
import com.wearsic.app.network.model.LyricsTranslateResponseDto
import com.wearsic.app.network.model.MoodRequestDto
import com.wearsic.app.network.model.MoodResponseDto
import com.wearsic.app.network.model.PlaylistDto
import com.wearsic.app.network.model.PlaylistWithTracksDto
import com.wearsic.app.network.model.ReadyResponseDto
import com.wearsic.app.network.model.RelatedResponseDto
import com.wearsic.app.network.model.RecommendationsRequestDto
import com.wearsic.app.network.model.RecommendationsResponseDto
import com.wearsic.app.network.model.SearchResponseDto
import com.wearsic.app.network.model.SearchResultsResponseDto
import com.wearsic.app.network.model.ServerHealthDto
import com.wearsic.app.network.model.SuggestionsResponseDto
import com.wearsic.app.network.model.TrackDto
import com.wearsic.app.util.Validation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

// Extracted from WearsicHttpApiClient.kt: URL validation, stream-URL
// synthesis, and response-format helpers shared by every API call.
// Visibility widened private -> internal for the move; behavior unchanged.

    /**
     * Validates a base URL and normalizes it (trims trailing slashes).
     *
     * A URL whose scheme is not http/https fails with a clear
     * "Invalid URL scheme" message so callers and the connection-test UI can
     * report the real reason instead of a generic invalid-URL error.
     */
    internal fun validateBaseUrl(baseUrl: String): Result<String> {
        // A blank URL is not a malformed URL: it means this watch has not been
        // paired with a server yet. Reporting "Invalid URL: " on the first tap
        // looked like a bug instead of telling the user what to do.
        if (baseUrl.isBlank()) return Result.failure(ServerUrlNotConfiguredError)
        val result = Validation.validateServerUrl(baseUrl)
        return if (result.exceptionOrNull() is InvalidUrlError) {
            Result.failure(InvalidUrlError("Invalid URL scheme: $baseUrl"))
        } else {
            result
        }
    }

    /**
     * Servers never send a streamUrl — it's derived from the base URL and the
     * track's videoId (this is how the pre-serialization client built it).
     * Without it, played tracks have an empty media URI and can't start.
     */
    internal fun List<TrackDto>.withStreamUrls(baseUrl: String): List<TrackDto> =
        map { it.copy(streamUrl = "$baseUrl/api/stream/${it.id}") }

/**
 * Logs a response-decode failure before a default/empty DTO fallback is
 * returned. Without this, server contract drift (a changed response shape)
 * shows up on the watch as a silently EMPTY library/search/favorites screen
 * instead of an error — the exact failure the network-models KDoc documents
 * for an earlier breakage.
 */
internal fun logDecodeFailure(e: Exception) {
    android.util.Log.e(
        "WearsicHttpApi",
        "Response decode failed — server response shape may have drifted: " +
            "${e.javaClass.simpleName}: ${e.message ?: "no message"}"
    )
}

/**
 * True when this response body is the Protobuf form of a list payload.
 * Decoding always branches on this (never on what we asked for), so a
 * JSON-only server paired with this watch answers JSON and is decoded
 * as JSON — mixed-version pairs keep working.
 */
internal fun Response.isProtobufBody(): Boolean =
    header("Content-Type")?.contains("x-protobuf") == true
