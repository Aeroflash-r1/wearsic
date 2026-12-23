package com.wearsic.app.network

import com.wearsic.app.model.HostUnreachableError
import com.wearsic.app.model.HttpError
import com.wearsic.app.model.InvalidUrlError
import com.wearsic.app.model.ServerUrlNotConfiguredError
import com.wearsic.app.model.TimeoutError
import com.wearsic.app.model.UnknownError
import com.wearsic.app.model.toWearsicError
import com.wearsic.app.model.WearsicError
import com.wearsic.app.network.model.TunnelStatusDto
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
import kotlinx.coroutines.CancellationException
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

@OptIn(ExperimentalSerializationApi::class)
class WearsicHttpApiClient(
    // Derived from the shared pool; only the faster connect timeout differs.
    // Auth (X-Wearsic-Key) is injected centrally by WearsicHttp.
    private val client: OkHttpClient = WearsicHttp.client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()
) : WearsicApiClient {

    /**
     * Slow client for heavy extraction endpoints (playlist/album by URL):
     * a full album fetch can legitimately take well over the default 30 s
     * read timeout while YouTube resolves every track. Timeouts there made
     * opening an album fail with a phantom "could not load playlist".
     */
    private val slowClient: OkHttpClient = client.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    /**
     * Patient client for search endpoints. A search produces its page in one
     * pass: NO bytes flow until the whole page is ready (worst case ~22s of
     * multi-query searching, plus relay latency on remote links), so the
     * shared 30s read timeout killed "slightly slower" searches with a
     * phantom timeout while the server was still working. These budgets sit
     * comfortably above the server's own search budgets without letting a
     * hard stall hang the screen forever.
     */
    private val searchClient: OkHttpClient = client.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(50, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    override suspend fun checkHealth(baseUrl: String): Result<ServerHealthDto> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()
        val healthUrl = "$sanitizedUrl/health"

        try {
            val request = Request.Builder()
                .url(healthUrl)
                .get()
                .build()

            runInterruptible { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError(healthUrl, response.code, "Server returned HTTP ${response.code}")
                    )
                }

                val bodyString = response.body?.string() ?: ""
                if (bodyString.isBlank()) {
                    // An empty 200 is NOT a healthy answer: silently decoding
                    // it used to report status="ok" with default telemetry on
                    // the connection test.
                    return@withContext Result.failure(
                        HttpError(healthUrl, response.code, "Server returned an empty /health body")
                    )
                }
                val dto = try {
                    json.decodeFromString<ServerHealthDto>(bodyString)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logDecodeFailure(e)
                    return@withContext Result.failure(
                        UnknownError("Server returned an unreadable /health response", e)
                    )
                }

                Result.success(dto)
            }
        } catch (e: UnknownHostException) {
            Result.failure(HostUnreachableError(e.message ?: "unknown"))
        } catch (e: SocketTimeoutException) {
            Result.failure(TimeoutError())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not connect to server", e))
        }
    }

    /**
     * Tunnel address advertised by `GET /api/tunnel` (written by the
     * `wearsic cloudflare` CLI). Not part of the mockable interface: only the
     * phone's repository reads it, and "no tunnel recorded" is a normal
     * successful answer with both fields null.
     */
    suspend fun tunnelStatus(baseUrl: String): Result<TunnelStatusDto> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()
        val tunnelUrl = "$sanitizedUrl/api/tunnel"
        try {
            val request = Request.Builder().url(tunnelUrl).get().build()
            runInterruptible { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError(tunnelUrl, response.code, "Server returned HTTP ${response.code}")
                    )
                }
                val bodyString = response.body?.string() ?: ""
                val dto = try {
                    json.decodeFromString<TunnelStatusDto>(bodyString)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withContext Result.failure(
                        UnknownError("Server returned an unreadable tunnel status", e)
                    )
                }
                Result.success(dto)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not read tunnel status", e))
        }
    }

    override suspend fun checkReady(baseUrl: String): Result<ReadyResponseDto> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()
        val readyUrl = "$sanitizedUrl/ready"

        try {
            val request = Request.Builder()
                .url(readyUrl)
                .get()
                .build()

            runInterruptible { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError(readyUrl, response.code, "Server returned HTTP ${response.code}")
                    )
                }

                val bodyString = response.body?.string() ?: ""
                // /ready is cheap and stable, but a proxy or an intermediate
                // server version may answer with a different shape; fall back
                // to "not ready" rather than failing the whole probe.
                val dto = try {
                    json.decodeFromString<ReadyResponseDto>(bodyString)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logDecodeFailure(e)
                    return@withContext Result.failure(
                        UnknownError("Server returned an unreadable /ready response", e)
                    )
                }

                Result.success(dto)
            }
        } catch (e: UnknownHostException) {
            Result.failure(HostUnreachableError(e.message ?: "unknown"))
        } catch (e: SocketTimeoutException) {
            Result.failure(TimeoutError())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not connect to server", e))
        }
    }

    override suspend fun searchTracks(baseUrl: String, query: String): Result<SearchResponseDto> {
        return searchTracks(baseUrl, query, SEARCH_PAGE_SIZE, 0)
    }

    override suspend fun searchTracks(baseUrl: String, query: String, limit: Int): Result<SearchResponseDto> {
        return searchTracks(baseUrl, query, limit, 0)
    }

    override suspend fun searchTracks(
        baseUrl: String,
        query: String,
        limit: Int,
        offset: Int
    ): Result<SearchResponseDto> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()
        val queryValidation = Validation.validateQuery(query)
        if (queryValidation.isFailure) {
            val error = queryValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: com.wearsic.app.model.EmptyInputError("query"))
        }
        val encodedQuery = URLEncoder.encode(queryValidation.getOrThrow(), "UTF-8")
        val page = limit.coerceIn(1, SEARCH_MAX_LIMIT)
        val offsetClamped = offset.coerceAtLeast(0)
        val searchUrl = "$sanitizedUrl/api/search?q=$encodedQuery&limit=$page&offset=$offsetClamped"

        try {
            val request = Request.Builder()
                .url(searchUrl)
                .header("Accept", PROTOBUF_ACCEPT)
                .get()
                .build()

            runInterruptible { searchClient.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError(searchUrl, response.code, "Server error: HTTP ${response.code}")
                    )
                }

                val bodyBytes = response.body?.bytes() ?: ByteArray(0)
                val dto = try {
                    if (response.isProtobufBody()) {
                        ProtoBuf.decodeFromByteArray(SearchResultsResponseDto.serializer(), bodyBytes)
                    } else {
                        json.decodeFromString<SearchResultsResponseDto>(bodyBytes.decodeToString())
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logDecodeFailure(e)
                    return@withContext Result.failure(
                        UnknownError("Server returned an unreadable search response", e)
                    )
                }

                Result.success(
                    SearchResponseDto(
                        query = query,
                        tracks = dto.results.withStreamUrls(sanitizedUrl)
                    )
                )
            }
        } catch (e: UnknownHostException) {
            Result.failure(HostUnreachableError(e.message ?: "unknown"))
        } catch (e: SocketTimeoutException) {
            Result.failure(TimeoutError())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Search failed", e))
        }
    }

    /**
     * Resolve a track ahead of playback without pulling any audio.
     *
     * The previous warm-up requested `/api/stream/{id}` with
     * `Range: bytes=0-0`. The server does not clamp tiny windows, so that
     * request transferred the entire song through the response until the
     * client hang-up was noticed — free on a LAN, but over Tailscale Funnel
     * it relayed a whole track that raced the real playback request and threw
     * away the connection (nothing was drained, so it could not be reused).
     * This endpoint returns a few bytes of JSON and is fully drained, so the
     * TCP+TLS connection it used stays in the pool for the stream request.
     */
    override suspend fun prewarmTrack(baseUrl: String, videoId: String): Result<Boolean> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()
        val trackIdValidation = Validation.validateTrackId(videoId)
        if (trackIdValidation.isFailure) {
            val error = trackIdValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: com.wearsic.app.model.InvalidTrackIdError(videoId))
        }
        val prewarmUrl =
            "$sanitizedUrl/api/prewarm/${URLEncoder.encode(trackIdValidation.getOrThrow(), "UTF-8")}"

        try {
            val request = Request.Builder()
                .url(prewarmUrl)
                .get()
                .build()

            runInterruptible { client.newCall(request).execute() }.use { response ->
                // Drain the tiny body even on 404: a fully-read response keeps
                // the connection alive for the stream request that follows.
                val body = response.body?.string().orEmpty()
                if (response.code == 404) return@withContext Result.success(false)
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError(prewarmUrl, response.code, "Server returned HTTP ${response.code}")
                    )
                }
                Result.success(body.contains("\"ready\":true"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not warm track", e))
        }
    }

    override suspend fun getFavorites(baseUrl: String): Result<List<TrackDto>> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()

        try {
            val request = Request.Builder()
                .url("$sanitizedUrl/api/favorites")
                .get()
                .build()

            runInterruptible { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError("$sanitizedUrl/api/favorites", response.code, "Server error: HTTP ${response.code}")
                    )
                }
                val bodyString = response.body?.string() ?: "[]"
                val dto = try {
                    json.decodeFromString<List<TrackDto>>(bodyString)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logDecodeFailure(e)
                    try {
                        json.decodeFromString<FavoritesResponseDto>(bodyString).favorites
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e2: Exception) {
                        logDecodeFailure(e2)
                        return@withContext Result.failure(
                            UnknownError("Server returned an unreadable favorites response", e2)
                        )
                    }
                }
                Result.success(dto.withStreamUrls(sanitizedUrl))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not load favorites", e))
        }
    }

    override suspend fun getRecommendations(
        baseUrl: String,
        seedTrackIds: List<String>,
        topArtists: List<String>,
        excludeTrackIds: List<String>,
        limit: Int,
        refreshNonce: Int,
        genres: List<String>,
    ): Result<List<TrackDto>> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()

        try {
            val body = RecommendationsRequestDto(
                seedTrackIds = seedTrackIds,
                topArtists = topArtists,
                excludeTrackIds = excludeTrackIds,
                limit = limit.coerceAtLeast(0),
                refreshNonce = refreshNonce.coerceAtLeast(0),
                genres = genres.distinct().take(5),
            )
            val request = Request.Builder()
                .url("$sanitizedUrl/api/recommendations")
                .header("Accept", PROTOBUF_ACCEPT)
                .post(json.encodeToString(RecommendationsRequestDto.serializer(), body).toRequestBody(JSON_MEDIA_TYPE))
                .build()

            runInterruptible { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError("$sanitizedUrl/api/recommendations", response.code, "Server error: HTTP ${response.code}")
                    )
                }
                val bodyBytes = response.body?.bytes() ?: ByteArray(0)
                val dto = try {
                    if (response.isProtobufBody()) {
                        ProtoBuf.decodeFromByteArray(RecommendationsResponseDto.serializer(), bodyBytes)
                    } else {
                        json.decodeFromString<RecommendationsResponseDto>(bodyBytes.decodeToString())
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logDecodeFailure(e)
                    return@withContext Result.failure(
                        UnknownError("Server returned an unreadable recommendations response", e)
                    )
                }
                Result.success(dto.results.withStreamUrls(sanitizedUrl))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not load recommendations", e))
        }
    }
    override suspend fun getMood(
        baseUrl: String,
        mood: String,
        seedTrackIds: List<String>,
        excludeTrackIds: List<String>,
    ): Result<List<TrackDto>> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()
        try {
            val body = MoodRequestDto(
                mood = mood,
                seedTrackIds = seedTrackIds,
                excludeTrackIds = excludeTrackIds,
            )
            val request = Request.Builder()
                .url("$sanitizedUrl/api/mood")
                .header("Accept", PROTOBUF_ACCEPT)
                .post(json.encodeToString(MoodRequestDto.serializer(), body).toRequestBody(JSON_MEDIA_TYPE))
                .build()
            runInterruptible { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError("$sanitizedUrl/api/mood", response.code, "Server error: HTTP ${response.code}")
                    )
                }
                val bodyBytes = response.body?.bytes() ?: ByteArray(0)
                val dto = try {
                    if (response.isProtobufBody()) {
                        ProtoBuf.decodeFromByteArray(MoodResponseDto.serializer(), bodyBytes)
                    } else {
                        json.decodeFromString<MoodResponseDto>(bodyBytes.decodeToString())
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logDecodeFailure(e)
                    return@withContext Result.failure(
                        UnknownError("Server returned an unreadable mood response", e)
                    )
                }
                Result.success(dto.results.withStreamUrls(sanitizedUrl))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not load mood mix", e))
        }
    }


    override suspend fun addFavorite(baseUrl: String, track: TrackDto): Result<Unit> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()

        try {
            val request = Request.Builder()
                .url("$sanitizedUrl/api/favorites")
                .post(track.toRequestBodyJson().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            runInterruptible { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError("$sanitizedUrl/api/favorites", response.code, "Server error: HTTP ${response.code}")
                    )
                }
                // Cached list reads must not re-serve the old favorites.
                WearsicHttp.noteMutation()
                Result.success(Unit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not add favorite", e))
        }
    }

    override suspend fun removeFavorite(baseUrl: String, videoId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()
        val trackIdValidation = Validation.validateTrackId(videoId)
        if (trackIdValidation.isFailure) {
            val error = trackIdValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: com.wearsic.app.model.InvalidTrackIdError(videoId))
        }

        try {
            val request = Request.Builder()
                .url("$sanitizedUrl/api/favorites/${URLEncoder.encode(trackIdValidation.getOrThrow(), "UTF-8")}")
                .delete()
                .build()

            runInterruptible { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError("$sanitizedUrl/api/favorites", response.code, "Server error: HTTP ${response.code}")
                    )
                }
                // Cached list reads must not re-serve the removed favorite.
                WearsicHttp.noteMutation()
                Result.success(Unit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not remove favorite", e))
        }
    }

    override suspend fun getPlaylists(baseUrl: String): Result<List<PlaylistDto>> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()

        try {
            val request = Request.Builder()
                .url("$sanitizedUrl/api/playlists")
                .get()
                .build()

            runInterruptible { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError("$sanitizedUrl/api/playlists", response.code, "Server error: HTTP ${response.code}")
                    )
                }
                val bodyString = response.body?.string() ?: "[]"
                val playlists = try {
                    json.decodeFromString<List<PlaylistDto>>(bodyString)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logDecodeFailure(e)
                    return@withContext Result.failure(
                        UnknownError("Server returned an unreadable playlists response", e)
                    )
                }
                Result.success(playlists)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not load playlists", e))
        }
    }

    override suspend fun getPlaylistTracks(baseUrl: String, playlistId: String): Result<PlaylistWithTracksDto> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()

        try {
            val request = Request.Builder()
                .url("$sanitizedUrl/api/playlists/${URLEncoder.encode(playlistId, "UTF-8")}")
                .header("Accept", PROTOBUF_ACCEPT)
                .get()
                .build()

            runInterruptible { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError("$sanitizedUrl/api/playlists", response.code, "Server error: HTTP ${response.code}")
                    )
                }
                val bodyBytes = response.body?.bytes() ?: ByteArray(0)
                val dto = try {
                    if (response.isProtobufBody()) {
                        ProtoBuf.decodeFromByteArray(PlaylistWithTracksDto.serializer(), bodyBytes)
                    } else {
                        json.decodeFromString<PlaylistWithTracksDto>(bodyBytes.decodeToString())
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logDecodeFailure(e)
                    return@withContext Result.failure(
                        UnknownError("Server returned an unreadable playlist response", e)
                    )
                }
                Result.success(dto.copy(tracks = dto.tracks.withStreamUrls(sanitizedUrl)))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not load playlist", e))
        }
    }

    override suspend fun renamePlaylist(baseUrl: String, playlistId: String, name: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            if (playlistId.isBlank()) {
                return@withContext Result.failure(com.wearsic.app.model.EmptyInputError("playlist id"))
            }
            val nameValidation = Validation.validatePlaylistName(name)
            if (nameValidation.isFailure) {
                val error = nameValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: com.wearsic.app.model.EmptyInputError("playlist name"))
            }
            val target = "$sanitizedUrl/api/playlists/${URLEncoder.encode(playlistId, "UTF-8")}"
            try {
                val payload = "{\"name\":${kotlinx.serialization.json.JsonPrimitive(nameValidation.getOrThrow())}}"
                val request = Request.Builder()
                    .url(target)
                    .patch(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                runInterruptible { client.newCall(request).execute() }.use { response ->
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            HttpError(target, response.code, "Server error: HTTP ${response.code}")
                        )
                    }
                    WearsicHttp.noteMutation()
                    Result.success(Unit)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(UnknownError(e.message ?: "Could not rename playlist", e))
            }
        }

    override suspend fun deletePlaylist(baseUrl: String, playlistId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            if (playlistId.isBlank()) {
                return@withContext Result.failure(com.wearsic.app.model.EmptyInputError("playlist id"))
            }
            val target = "$sanitizedUrl/api/playlists/${URLEncoder.encode(playlistId, "UTF-8")}"
            try {
                val request = Request.Builder().url(target).delete().build()
                runInterruptible { client.newCall(request).execute() }.use { response ->
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            HttpError(target, response.code, "Server error: HTTP ${response.code}")
                        )
                    }
                    WearsicHttp.noteMutation()
                    Result.success(Unit)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(UnknownError(e.message ?: "Could not delete playlist", e))
            }
        }

    override suspend fun removeTrackFromPlaylist(baseUrl: String, playlistId: String, videoId: String): Result<Unit> = withContext(Dispatchers.IO) {        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()
        if (playlistId.isBlank()) {
            return@withContext Result.failure(com.wearsic.app.model.EmptyInputError("playlist id"))
        }
        val trackIdValidation = Validation.validateTrackId(videoId)
        if (trackIdValidation.isFailure) {
            val error = trackIdValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: com.wearsic.app.model.InvalidTrackIdError(videoId))
        }

        try {
            val request = Request.Builder()
                .url("$sanitizedUrl/api/playlists/${URLEncoder.encode(playlistId, "UTF-8")}/tracks/${URLEncoder.encode(trackIdValidation.getOrThrow(), "UTF-8")}")
                .delete()
                .build()

            runInterruptible { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError("$sanitizedUrl/api/playlists", response.code, "Server error: HTTP ${response.code}")
                    )
                }
                // Cached playlist reads must not re-serve the removed track.
                WearsicHttp.noteMutation()
                Result.success(Unit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not remove track", e))
        }
    }


    override suspend fun getSuggestions(baseUrl: String, query: String): Result<List<String>> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            val queryValidation = Validation.validateQuery(query)
            if (queryValidation.isFailure) {
                val error = queryValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: com.wearsic.app.model.EmptyInputError("query"))
            }
            try {
                val request = Request.Builder()
                    .url("$sanitizedUrl/api/suggestions?q=${URLEncoder.encode(queryValidation.getOrThrow(), "UTF-8")}")
                    .get()
                    .build()

                runInterruptible { client.newCall(request).execute() }.use { response ->
                    if (!response.isSuccessful) {
                        return@use Result.failure(
                            HttpError("$sanitizedUrl/api/suggestions", response.code, "Server error: HTTP ${response.code}")
                        )
                    }
                    val bodyString = response.body?.string() ?: "{}"
                    val dto = try {
                        json.decodeFromString<SuggestionsResponseDto>(bodyString)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                    logDecodeFailure(e)
                    return@withContext Result.failure(
                        UnknownError("Server returned an unreadable suggestions response", e)
                    )
                    }
                    Result.success(dto.suggestions)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(UnknownError(e.message ?: "Could not load suggestions", e))
            }
        }

    override suspend fun getRelated(
        baseUrl: String,
        videoId: String,
        artist: String?,
        title: String?,
    ): Result<List<TrackDto>> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            val trackIdValidation = Validation.validateTrackId(videoId)
            if (trackIdValidation.isFailure) {
                val error = trackIdValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: com.wearsic.app.model.InvalidTrackIdError(videoId))
            }
            try {
                val urlBuilder = StringBuilder("$sanitizedUrl/api/related/${URLEncoder.encode(trackIdValidation.getOrThrow(), "UTF-8")}")
                val params = mutableListOf<String>()
                if (!artist.isNullOrBlank()) params += "artist=" + URLEncoder.encode(artist, "UTF-8")
                if (!title.isNullOrBlank()) params += "title=" + URLEncoder.encode(title, "UTF-8")
                if (params.isNotEmpty()) urlBuilder.append('?').append(params.joinToString("&"))
                val request = Request.Builder()
                    .url(urlBuilder.toString())
                    .header("Accept", PROTOBUF_ACCEPT)
                    .get()
                    .build()

                runInterruptible { client.newCall(request).execute() }.use { response ->
                    if (!response.isSuccessful) {
                        return@use Result.failure(
                            HttpError("$sanitizedUrl/api/related", response.code, "Server error: HTTP ${response.code}")
                        )
                    }
                    val bodyBytes = response.body?.bytes() ?: ByteArray(0)
                    val dto = try {
                        if (response.isProtobufBody()) {
                            ProtoBuf.decodeFromByteArray(RelatedResponseDto.serializer(), bodyBytes)
                        } else {
                            json.decodeFromString<RelatedResponseDto>(bodyBytes.decodeToString())
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                    logDecodeFailure(e)
                    return@withContext Result.failure(
                        UnknownError("Server returned an unreadable related-songs response", e)
                    )
                    }
                    Result.success(dto.results.withStreamUrls(sanitizedUrl))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(UnknownError(e.message ?: "Could not load related songs", e))
            }
        }

    // ---- YouTube Music account (cookie-backed, read-only) --------------

    override suspend fun getAccountStatus(baseUrl: String): Result<AccountStatusDto> =
        accountCall(baseUrl, "/api/account/status") { body ->
            json.decodeFromString<AccountStatusDto>(body)
        }

    override suspend fun getAccountLiked(baseUrl: String, limit: Int): Result<List<TrackDto>> =
        accountTracks(baseUrl, "/api/account/liked?limit=${limit.coerceIn(1, 100)}")

    override suspend fun getAccountHome(baseUrl: String, limit: Int, refresh: Boolean): Result<List<TrackDto>> =
        accountTracks(
            baseUrl,
            "/api/account/home?limit=${limit.coerceIn(1, 100)}" + if (refresh) "&refresh=1" else "",
        )

    override suspend fun getAccountMixes(baseUrl: String, limit: Int): Result<List<AccountMixDto>> =
        accountCall(baseUrl, "/api/account/mixes?limit=${limit.coerceIn(1, 100)}") { body ->
            json.decodeFromString<List<AccountMixDto>>(body)
        }

    override suspend fun getAccountHomeFeed(baseUrl: String): Result<List<AccountShelfDto>> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            val url = "$sanitizedUrl/api/account/home-feed"
            try {
                val request = Request.Builder().url(url).get().build()
                runInterruptible { client.newCall(request).execute() }.use { response ->
                    val bodyString = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            HttpError(url, response.code, accountErrorMessage(bodyString, response.code))
                        )
                    }
                    val shelves = try {
                        json.decodeFromString<List<AccountShelfDto>>(bodyString)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logDecodeFailure(e)
                        return@withContext Result.failure(
                            UnknownError("Server returned an unreadable account home response", e)
                        )
                    }
                    // Stream URLs are synthesized from the base URL, shelf by shelf.
                    Result.success(
                        shelves.map { shelf ->
                            shelf.copy(tracks = shelf.tracks.withStreamUrls(sanitizedUrl))
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(UnknownError(e.message ?: "Could not load your account home", e))
            }
        }

    override suspend fun rateTrack(
        baseUrl: String,
        videoId: String,
        rating: String,
    ): Result<AccountRateResponseDto> =
        accountCall(
            baseUrl,
            "/api/account/rate",
            request = { url ->
                Request.Builder()
                    .url(url)
                    .post(
                        json.encodeToString(
                            AccountRateRequestDto(videoId, rating)
                        ).toRequestBody(JSON_MEDIA_TYPE)
                    )
                    .build()
            },
        ) { body -> json.decodeFromString<AccountRateResponseDto>(body) }

    override suspend fun sendHistoryStart(
        baseUrl: String,
        videoId: String,
        lengthSec: Int,
    ): Result<HistoryAckDto> =
        accountCall(
            baseUrl,
            "/history/start",
            request = { url ->
                Request.Builder().url(url)
                    .post(json.encodeToString(HistoryStartDto(videoId, lengthSec)).toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            },
        ) { body -> json.decodeFromString<HistoryAckDto>(body) }

    override suspend fun sendHistoryProgress(
        baseUrl: String,
        videoId: String,
        positionSec: Double,
        state: String,
    ): Result<HistoryAckDto> =
        accountCall(
            baseUrl,
            "/history/progress",
            request = { url ->
                Request.Builder().url(url)
                    .post(json.encodeToString(HistoryProgressDto(videoId, positionSec, state)).toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            },
        ) { body -> json.decodeFromString<HistoryAckDto>(body) }

    override suspend fun sendHistoryEnd(
        baseUrl: String,
        videoId: String,
        positionSec: Double,
        reason: String,
    ): Result<HistoryAckDto> =
        accountCall(
            baseUrl,
            "/history/end",
            request = { url ->
                Request.Builder().url(url)
                    .post(json.encodeToString(HistoryEndDto(videoId, positionSec, reason)).toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            },
        ) { body -> json.decodeFromString<HistoryAckDto>(body) }

    override suspend fun getAccountMixTracks(
        baseUrl: String,
        mixId: String,
        limit: Int,
    ): Result<List<TrackDto>> =
        accountTracks(
            baseUrl,
            "/api/account/mix?id=${java.net.URLEncoder.encode(mixId, "UTF-8")}&limit=${limit.coerceIn(1, 100)}",
        )

    override suspend fun getAccountPlaylists(baseUrl: String, limit: Int): Result<List<AccountPlaylistDto>> =
        accountCall(baseUrl, "/api/account/playlists?limit=${limit.coerceIn(1, 100)}") { body ->
            json.decodeFromString<List<AccountPlaylistDto>>(body)
        }

    override suspend fun getAccountRecommendedPlaylists(
        baseUrl: String,
        limit: Int,
    ): Result<List<AccountPlaylistDto>> =
        accountCall(baseUrl, "/api/account/recommended-playlists?limit=${limit.coerceIn(1, 30)}") { body ->
            json.decodeFromString<List<AccountPlaylistDto>>(body)
        }

    override suspend fun getAccountArtists(
        baseUrl: String,
        limit: Int,
    ): Result<List<AccountArtistDto>> =
        accountCall(baseUrl, "/api/account/artists?limit=${limit.coerceIn(1, 100)}") { body ->
            json.decodeFromString<List<AccountArtistDto>>(body)
        }

    override suspend fun getAccountArtist(
        baseUrl: String,
        artistId: String,
        limit: Int,
    ): Result<AccountArtistDetailDto> {
        // Tracks MUST carry stream URLs like every other track endpoint:
        // without this the DTO streamUrl stays blank, domain tracks get an
        // empty mediaUri, and playback dies with an empty-path
        // FileNotFoundException ("Vainko" from an artist page).
        val sanitizedUrl = validateBaseUrl(baseUrl).getOrNull() ?: baseUrl.trim().trimEnd('/')
        return accountCall(
            baseUrl,
            "/api/account/artist?id=${java.net.URLEncoder.encode(artistId, "UTF-8")}&limit=${limit.coerceIn(1, 200)}",
        ) { body -> json.decodeFromString<AccountArtistDetailDto>(body) }
            .map { it.copy(tracks = it.tracks.withStreamUrls(sanitizedUrl)) }
    }

    override suspend fun editAccountPlaylist(
        baseUrl: String,
        playlistId: String,
        action: String,
        videoIds: List<String>,
    ): Result<Boolean> =
        accountCall(
            baseUrl,
            "/api/account/playlist/edit",
            request = { url ->
                Request.Builder()
                    .url(url)
                    .post(
                        json.encodeToString(
                            AccountPlaylistEditRequestDto(playlistId, action, videoIds)
                        ).toRequestBody(JSON_MEDIA_TYPE)
                    )
                    .build()
            },
        ) { body -> json.decodeFromString<AccountPlaylistEditResponseDto>(body).ok }

    override suspend fun setAccountLibrary(
        baseUrl: String,
        action: String,
        type: String,
        id: String,
    ): Result<Boolean> =
        accountCall(
            baseUrl,
            "/api/account/library",
            request = { url ->
                Request.Builder()
                    .url(url)
                    .post(
                        json.encodeToString(
                            AccountLibraryRequestDto(action, type, id)
                        ).toRequestBody(JSON_MEDIA_TYPE)
                    )
                    .build()
            },
        ) { body -> json.decodeFromString<AccountLibraryResponseDto>(body).ok }

    override suspend fun saveAccountCookie(baseUrl: String, cookie: String): Result<AccountStatusDto> =
        accountCall(
            baseUrl,
            "/api/account/cookie",
            request = { url ->
                Request.Builder()
                    .url(url)
                    .post(
                        json.encodeToString(AccountCookieRequestDto(cookie))
                            .toRequestBody(JSON_MEDIA_TYPE)
                    )
                    .build()
            },
        ) { body -> json.decodeFromString<AccountStatusDto>(body) }

    override suspend fun clearAccountCookie(baseUrl: String): Result<AccountStatusDto> =
        accountCall(
            baseUrl,
            "/api/account/cookie",
            request = { url -> Request.Builder().url(url).delete().build() },
        ) { body -> json.decodeFromString<AccountStatusDto>(body) }

    /**
     * Shared GET/POST/DELETE plumbing for the account endpoints. The server
     * answers failures with either {error} or a full AccountStatus carrying
     * the error, so both shapes are unwrapped into the message.
     */
    private suspend fun <T> accountCall(
        baseUrl: String,
        path: String,
        request: (url: String) -> Request =
            { url -> Request.Builder().url(url).get().build() },
        parse: (String) -> T,
    ): Result<T> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()
        val url = "$sanitizedUrl$path"
        try {
            runInterruptible { client.newCall(request(url)).execute() }.use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        HttpError(url, response.code, accountErrorMessage(bodyString, response.code))
                    )
                }
                Result.success(parse(bodyString))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not reach the account service", e))
        }
    }

    private suspend fun accountTracks(baseUrl: String, path: String): Result<List<TrackDto>> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            val url = "$sanitizedUrl$path"
            try {
                val request = Request.Builder().url(url).get().build()
                runInterruptible { client.newCall(request).execute() }.use { response ->
                    val bodyString = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            HttpError(url, response.code, accountErrorMessage(bodyString, response.code))
                        )
                    }
                    val dto = try {
                        json.decodeFromString<List<TrackDto>>(bodyString)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logDecodeFailure(e)
                        return@withContext Result.failure(
                            UnknownError("Server returned an unreadable account music response", e)
                        )
                    }
                    Result.success(dto.withStreamUrls(sanitizedUrl))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(UnknownError(e.message ?: "Could not load account music", e))
            }
        }

    private fun accountErrorMessage(body: String, code: Int): String =
        runCatching {
            json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.content
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: runCatching {
                json.decodeFromString<AccountStatusDto>(body).error
            }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: "Server error: HTTP $code"

    override suspend fun searchAlbums(baseUrl: String, query: String): Result<List<AlbumDto>> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            val queryValidation = Validation.validateQuery(query)
            if (queryValidation.isFailure) {
                val error = queryValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: com.wearsic.app.model.EmptyInputError("query"))
            }
            try {
                val request = Request.Builder()
                    .url("$sanitizedUrl/api/search/albums?q=${URLEncoder.encode(queryValidation.getOrThrow(), "UTF-8")}")
                    .header("Accept", PROTOBUF_ACCEPT)
                    .get()
                    .build()

                runInterruptible { searchClient.newCall(request).execute() }.use { response ->
                    if (!response.isSuccessful) {
                        return@use Result.failure(
                            HttpError("$sanitizedUrl/api/search/albums", response.code, "Server error: HTTP ${response.code}")
                        )
                    }
                    val bodyBytes = response.body?.bytes() ?: ByteArray(0)
                    val albums = try {
                        if (response.isProtobufBody()) {
                            ProtoBuf.decodeFromByteArray(AlbumSearchResponseDto.serializer(), bodyBytes).results
                        } else {
                            json.decodeFromString<List<AlbumDto>>(bodyBytes.decodeToString())
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                    logDecodeFailure(e)
                        return@withContext Result.failure(
                            UnknownError("Server returned an unreadable album search response", e)
                        )
                    }
                    Result.success(albums)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(UnknownError(e.message ?: "Could not load albums", e))
            }
        }

    override suspend fun resolveTrackAlbum(
        baseUrl: String,
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long?,
    ): Result<AlbumDto?> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            if (videoId.isBlank()) {
                return@withContext Result.failure(com.wearsic.app.model.InvalidTrackIdError(videoId))
            }
            try {
                val params = buildList {
                    add("v=" + URLEncoder.encode(videoId, "UTF-8"))
                    if (title.isNotBlank()) add("t=" + URLEncoder.encode(title, "UTF-8"))
                    if (artist.isNotBlank()) add("a=" + URLEncoder.encode(artist, "UTF-8"))
                    if (durationMs != null && durationMs > 0L) add("d=$durationMs")
                }.joinToString("&")
                val request = Request.Builder()
                    .url("$sanitizedUrl/api/albums/resolve?$params")
                    .get()
                    .build()

                runInterruptible { client.newCall(request).execute() }.use { response ->
                    if (!response.isSuccessful) {
                        return@use Result.failure(
                            HttpError("$sanitizedUrl/api/albums/resolve", response.code, "Server error: HTTP ${response.code}")
                        )
                    }
                    val bodyString = response.body?.string() ?: "{}"
                    val dto = try {
                        json.decodeFromString<AlbumResolveDto>(bodyString)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logDecodeFailure(e)
                    return@withContext Result.failure(
                        UnknownError("Server returned an unreadable album resolve response", e)
                    )
                    }
                    Result.success(dto.album)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(UnknownError(e.message ?: "Could not resolve album", e))
            }
        }

    override suspend fun getLyrics(
        baseUrl: String,
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
    ): Result<LyricsResponseDto> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            if (videoId.isBlank()) {
                return@withContext Result.failure(com.wearsic.app.model.InvalidTrackIdError(videoId))
            }
            try {
                val params = buildList {
                    add("v=" + URLEncoder.encode(videoId, "UTF-8"))
                    if (title.isNotBlank()) add("t=" + URLEncoder.encode(title, "UTF-8"))
                    if (artist.isNotBlank()) add("a=" + URLEncoder.encode(artist, "UTF-8"))
                    if (durationMs > 0L) add("d=$durationMs")
                }.joinToString("&")
                val request = Request.Builder()
                    .url("$sanitizedUrl/api/lyrics?$params")
                    .get()
                    .build()

                runInterruptible { client.newCall(request).execute() }.use { response ->
                    if (!response.isSuccessful) {
                        return@use Result.failure(
                            HttpError("$sanitizedUrl/api/lyrics", response.code, "Server error: HTTP ${response.code}")
                        )
                    }
                    val bodyString = response.body?.string() ?: "{}"
                    val dto = try {
                        json.decodeFromString<LyricsResponseDto>(bodyString)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logDecodeFailure(e)
                    return@withContext Result.failure(
                        UnknownError("Server returned an unreadable lyrics response", e)
                    )
                    }
                    Result.success(dto)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Connectivity failures classify as NetworkError (displayed
                // as a calm "Offline") instead of leaking OkHttp's raw
                // URL-bearing message into the lyrics screen.
                Result.failure(e.toWearsicError())
            }
        }

    override suspend fun translateLyrics(
        baseUrl: String,
        request: LyricsTranslateRequestDto,
    ): Result<LyricsTranslateResponseDto> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            try {
                val body = Json.encodeToString(
                    kotlinx.serialization.serializer<LyricsTranslateRequestDto>(),
                    request,
                ).toRequestBody(JSON_MEDIA_TYPE)
                val httpRequest = Request.Builder()
                    .url("$sanitizedUrl/api/lyrics/translate")
                    .post(body)
                    .build()
                // Patient client: worst-case translation (provider throttling
                // → grouped/per-line fallback server-side) legitimately runs
                // past the shared 30s read timeout; a phantom timeout here
                // would fail a translation the server was about to finish.
                runInterruptible { searchClient.newCall(httpRequest).execute() }.use { response ->
                    if (!response.isSuccessful) {
                        return@use Result.failure(
                            HttpError("$sanitizedUrl/api/lyrics/translate", response.code, "Server error: HTTP ${response.code}")
                        )
                    }
                    val bodyString = response.body?.string() ?: "{}"
                    try {
                        Result.success(json.decodeFromString<LyricsTranslateResponseDto>(bodyString))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logDecodeFailure(e)
                        Result.failure(UnknownError("Translation failed", e))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e.toWearsicError())
            }
        }

    override suspend fun getLoudnessGain(baseUrl: String, videoId: String): Result<Double?> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            val trackIdValidation = Validation.validateTrackId(videoId)
            if (trackIdValidation.isFailure) {
                val error = trackIdValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: com.wearsic.app.model.InvalidTrackIdError(videoId))
            }
            val encodedId = URLEncoder.encode(trackIdValidation.getOrThrow(), "UTF-8")
            try {
                val httpRequest = Request.Builder()
                    .url("$sanitizedUrl/api/loudness/$encodedId")
                    .get()
                    .build()
                runInterruptible { client.newCall(httpRequest).execute() }.use { response ->
                    when (response.code) {
                        // 404 = not measured yet (server is measuring in the
                        // background): a normal, gain-less answer.
                        404 -> Result.success(null)
                        else -> {
                            if (!response.isSuccessful) {
                                return@use Result.failure(
                                    HttpError("$sanitizedUrl/api/loudness/$encodedId", response.code, "Server error: HTTP ${response.code}")
                                )
                            }
                            val bodyString = response.body?.string() ?: "{}"
                            try {
                                Result.success(json.decodeFromString<LoudnessGainDto>(bodyString).gainDb)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                logDecodeFailure(e)
                                Result.failure(UnknownError("Loudness failed", e))
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e.toWearsicError())
            }
        }

    override suspend fun getPlaylistByUrl(baseUrl: String, url: String): Result<PlaylistWithTracksDto> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            try {
                val request = Request.Builder()
                    .url("$sanitizedUrl/api/playlist?url=${URLEncoder.encode(url, "UTF-8")}")
                    .header("Accept", PROTOBUF_ACCEPT)
                    .get()
                    .build()

                runInterruptible { slowClient.newCall(request).execute() }.use { response ->
                    if (!response.isSuccessful) {
                        return@use Result.failure(
                            HttpError("$sanitizedUrl/api/playlist", response.code, "Server error: HTTP ${response.code}")
                        )
                    }
                    val bodyBytes = response.body?.bytes() ?: ByteArray(0)
                    val dto = try {
                        if (response.isProtobufBody()) {
                            ProtoBuf.decodeFromByteArray(PlaylistWithTracksDto.serializer(), bodyBytes)
                        } else {
                            json.decodeFromString<PlaylistWithTracksDto>(bodyBytes.decodeToString())
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                    logDecodeFailure(e)
                    return@withContext Result.failure(
                        UnknownError("Server returned an unreadable album response", e)
                    )
                    }
                    Result.success(dto.copy(tracks = dto.tracks.withStreamUrls(sanitizedUrl)))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(UnknownError(e.message ?: "Could not load album", e))
            }
        }

    override suspend fun createAiPlaylist(
        baseUrl: String,
        request: AiPlaylistRequestDto,
    ): Result<AiPlaylistResponseDto> = withContext(Dispatchers.IO) {
        val urlValidation = validateBaseUrl(baseUrl)
        if (urlValidation.isFailure) {
            val error = urlValidation.exceptionOrNull() as? WearsicError
            return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
        }
        val sanitizedUrl = urlValidation.getOrThrow()
        if (request.name.trim().isEmpty()) {
            return@withContext Result.failure(
                com.wearsic.app.model.EmptyInputError("playlist name")
            )
        }
        try {
            val body = json.encodeToString(AiPlaylistRequestDto.serializer(), request)
                .toRequestBody(JSON_MEDIA_TYPE)
            val httpRequest = Request.Builder()
                .url("$sanitizedUrl/api/ai/playlist")
                .header("Accept", PROTOBUF_ACCEPT)
                .post(body)
                .build()
            // Playlist creation may need several related-track lookups and an
            // optional model call; the normal 30s API budget is too short.
            runInterruptible { slowClient.newCall(httpRequest).execute() }.use { response ->
                val bodyBytes = runInterruptible { response.body?.bytes() } ?: ByteArray(0)
                if (!response.isSuccessful) {
                    val text = bodyBytes.decodeToString()
                    val serverMessage = runCatching {
                        json.parseToJsonElement(text).jsonObject["error"]
                            ?.jsonPrimitive?.content
                    }.getOrNull()?.takeIf { it.isNotBlank() }
                    return@withContext Result.failure(
                        HttpError(
                            "$sanitizedUrl/api/ai/playlist",
                            response.code,
                            "Server error: HTTP ${response.code}",
                            serverMessage = serverMessage,
                        )
                    )
                }
                WearsicHttp.noteMutation()
                try {
                    val dto = if (response.isProtobufBody()) {
                        ProtoBuf.decodeFromByteArray(AiPlaylistResponseDto.serializer(), bodyBytes)
                    } else {
                        json.decodeFromString<AiPlaylistResponseDto>(bodyBytes.decodeToString())
                    }
                    Result.success(dto.copy(tracks = dto.tracks.withStreamUrls(sanitizedUrl)))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logDecodeFailure(e)
                    Result.failure(UnknownError("Could not parse AI playlist response", e))
                }
            }
        } catch (e: UnknownHostException) {
            Result.failure(HostUnreachableError(e.message ?: "unknown"))
        } catch (e: SocketTimeoutException) {
            Result.failure(TimeoutError())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UnknownError(e.message ?: "Could not connect to server", e))
        }
    }

    override suspend fun createPlaylist(baseUrl: String, name: String): Result<PlaylistDto> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            val nameValidation = Validation.validatePlaylistName(name)
            if (nameValidation.isFailure) {
                val error = nameValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: com.wearsic.app.model.EmptyInputError("playlist name"))
            }
            try {
                val body = kotlinx.serialization.json.Json.encodeToString(
                    kotlinx.serialization.serializer<PlaylistDto>(),
                    PlaylistDto(id = "", name = nameValidation.getOrThrow())
                ).toRequestBody(JSON_MEDIA_TYPE)
                val request = Request.Builder()
                    .url("$sanitizedUrl/api/playlists")
                    .post(body)
                    .build()

                runInterruptible { client.newCall(request).execute() }.use { response ->
                    if (!response.isSuccessful) {
                        return@use Result.failure(
                            HttpError("$sanitizedUrl/api/playlists", response.code, "Server error: HTTP ${response.code}")
                        )
                    }
                    // Cached list reads must not miss the new playlist.
                    WearsicHttp.noteMutation()
                    val bodyString = response.body?.string() ?: "{}"
                    val dto = try {
                        json.decodeFromString<PlaylistDto>(bodyString)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                    logDecodeFailure(e)
                        // Loud failure: falling back to PlaylistDto(id = "")
                        // previously let a bad/unexpected response "create" a
                        // playlist whose id was empty, and the follow-up
                        // add-track call then hit /api/playlists//tracks (404)
                        // and silently did nothing while the UI reported
                        // success.
                        return@use Result.failure(
                            UnknownError("Server sent an unrecognisable playlist response", e)
                        )
                    }
                    Result.success(dto)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(UnknownError(e.message ?: "Could not create playlist", e))
            }
        }

    override suspend fun addTrackToPlaylist(baseUrl: String, playlistId: String, track: TrackDto): Result<Unit> =
        withContext(Dispatchers.IO) {
            val urlValidation = validateBaseUrl(baseUrl)
            if (urlValidation.isFailure) {
                val error = urlValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: InvalidUrlError(baseUrl))
            }
            val sanitizedUrl = urlValidation.getOrThrow()
            if (playlistId.isBlank()) {
                return@withContext Result.failure(com.wearsic.app.model.EmptyInputError("playlist id"))
            }
            val trackIdValidation = Validation.validateTrackId(track.id)
            if (trackIdValidation.isFailure) {
                val error = trackIdValidation.exceptionOrNull() as? WearsicError
                return@withContext Result.failure(error ?: com.wearsic.app.model.InvalidTrackIdError(track.id))
            }
            try {
                val request = Request.Builder()
                    .url("$sanitizedUrl/api/playlists/${URLEncoder.encode(playlistId, "UTF-8")}/tracks")
                    .post(track.toRequestBodyJson().toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                runInterruptible { client.newCall(request).execute() }.use { response ->
                    if (!response.isSuccessful) {
                        return@use Result.failure(
                            HttpError("$sanitizedUrl/api/playlists", response.code, "Server error: HTTP ${response.code}")
                        )
                    }
                    // Cached playlist reads must not miss the added track.
                    WearsicHttp.noteMutation()
                    Result.success(Unit)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(UnknownError(e.message ?: "Could not add to playlist", e))
            }
        }


    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        // Ask for the compact Protobuf form of the big list payloads
        // (search / related / albums / playlists / recommendations / mood /
        // ai playlist). The JSON + wildcard fallbacks are LOAD-BEARING:
        // they keep older JSON-only servers answering JSON (we decode by
        // the response Content-Type, so mixed-version pairs just work),
        // and they stop Ktor's ContentNegotiation from answering 406 to
        // error responses on a protobuf-only Accept.
        const val PROTOBUF_ACCEPT =
            "application/x-protobuf, application/json;q=0.9, */*;q=0.1"

        /** First search page: fast, enough to choose from. */
        const val SEARCH_PAGE_SIZE = 10

        /** Expanded page ("Show more"): server clamps to the same ceiling. */
        const val SEARCH_MAX_LIMIT = 25
    }
}
