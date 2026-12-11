package com.wearsic.server

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Guards the hybrid wire format: the big list endpoints answer compact
 * Protobuf (`application/x-protobuf`) when the client asks via Accept, and
 * stay byte-identical JSON otherwise — including every error response.
 * The DTO field numbers are the contract with the watch's mirror DTOs;
 * these round-trips fail loudly if either side renumbers.
 */
@OptIn(ExperimentalSerializationApi::class)
class ProtoPayloadTest {

    // Mirrors the watch's Accept header exactly. The JSON / wildcard
    // fallbacks are load-bearing: with protobuf alone Ktor's
    // ContentNegotiation 406s every JSON error response.
    private val protoAccept = "application/x-protobuf, application/json;q=0.9, */*;q=0.1"

    private val tracks = listOf(
        TrackDto(
            videoId = "dQw4w9WgXcQ",
            title = "Never Gonna Give You Up",
            uploader = "Rick Astley",
            durationMs = 213_000L,
            thumbnailUrl = null,
            albumName = "Whenever You Need Somebody",
            uploadAgeText = null,
            artistChannelId = "UC12345678901234567890",
        ),
        TrackDto(
            videoId = "abc12345678",
            title = "Second Song",
            uploader = "Some Artist",
            durationMs = 0L,
            thumbnailUrl = "https://example.invalid/thumb.jpg",
            albumName = null,
            uploadAgeText = "3 days ago",
        ),
    )

    private val albums = listOf(
        AlbumDto(
            id = "https://music.youtube.com/playlist?list=OLAK123",
            name = "Blue Lines",
            uploader = "Massive Attack",
            thumbnailUrl = null,
            trackCount = 9L,
            uploaderVerified = true,
        ),
    )

    private class FakeGateway(
        private val tracks: List<TrackDto>,
        private val albums: List<AlbumDto>,
    ) : YoutubeMetadataClient {
        override suspend fun search(query: String): List<TrackDto> = tracks
        override suspend fun streamTarget(videoId: String): StreamTarget? = null
        override suspend fun suggestions(prefix: String): List<String> = emptyList()
        override suspend fun related(videoId: String): List<TrackDto> = tracks
        override suspend fun searchAlbums(query: String): List<AlbumDto> = albums
        override suspend fun playlistByUrl(url: String): PlaylistTracksResponse? = null
    }

    private fun withServer(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val dbFile = Files.createTempFile("wearsic-proto-test", ".db").toFile().apply { deleteOnExit() }
        val database = Database(dbFile.absolutePath)
        val gateway = FakeGateway(tracks, albums)
        val orchestrator = MetadataSearchOrchestrator(
            metadata = object : MetadataSource {
                override suspend fun searchSongs(query: String, limit: Int): List<YtmTrack> = tracks.map { t ->
                    YtmTrack(
                        videoId = t.videoId,
                        title = t.title,
                        artist = t.uploader,
                        durationMs = t.durationMs,
                        thumbnailUrl = t.thumbnailUrl,
                        album = t.albumName,
                        artistId = t.artistChannelId,
                    )
                }

                override fun toTrackDto(track: YtmTrack) = TrackDto(
                    videoId = track.videoId,
                    title = track.title ?: "Unknown",
                    uploader = track.artist ?: "Unknown",
                    durationMs = track.durationMs ?: 0L,
                    thumbnailUrl = track.thumbnailUrl,
                    albumName = track.album,
                    artistChannelId = track.artistId,
                )
            },
            youtube = gateway,
        )
        val transcoder = Transcoder(
            client = io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO),
            availability = false,
        )
        val audioProxy = AudioProxy(gateway, io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO), transcoder)

        application {
            module(gateway, database, audioProxy, null, orchestrator, transcoder)
        }
        block()
    }

    @Test
    fun `search answers protobuf when asked and JSON by default`() = withServer {
        val json = client.get("/api/search?q=test")
        assertEquals(HttpStatusCode.OK, json.status)
        assertEquals(ContentType.Application.Json, json.contentType())
        assertTrue(json.bodyAsText().contains("dQw4w9WgXcQ"), "default search answer must stay JSON")

        val proto = client.get("/api/search?q=test") {
            header(HttpHeaders.Accept, protoAccept)
        }
        assertEquals(HttpStatusCode.OK, proto.status)
        assertEquals(ContentType("application", "x-protobuf"), proto.contentType())
        val decoded = ProtoBuf.decodeFromByteArray(SearchResponse.serializer(), proto.readRawBytes())
        assertEquals(tracks.map { it.videoId }.toSet(), decoded.results.map { it.videoId }.toSet())
        assertEquals(
            "Whenever You Need Somebody",
            decoded.results.first { it.videoId == "dQw4w9WgXcQ" }.albumName,
        )
        assertEquals(
            "UC12345678901234567890",
            decoded.results.first { it.videoId == "dQw4w9WgXcQ" }.artistChannelId,
        )
        assertNull(decoded.results.first { it.videoId == "abc12345678" }.artistChannelId)
    }

    @Test
    fun `related round trips nullable fields over protobuf`() = withServer {
        val proto = client.get("/api/related/dQw4w9WgXcQ") {
            header(HttpHeaders.Accept, protoAccept)
        }
        assertEquals(HttpStatusCode.OK, proto.status)
        val decoded = ProtoBuf.decodeFromByteArray(RelatedResponse.serializer(), proto.readRawBytes())
        val byId = decoded.results.associateBy { it.videoId }
        assertEquals(tracks.size, decoded.results.size)
        // Null stays null (not ""), present values survive — the watch maps
        // these straight onto its TrackDto.
        kotlin.test.assertNull(byId.getValue("dQw4w9WgXcQ").thumbnailUrl)
        assertEquals("3 days ago", byId.getValue("abc12345678").uploadAgeText)
        assertEquals("https://example.invalid/thumb.jpg", byId.getValue("abc12345678").thumbnailUrl)
    }

    @Test
    fun `album search wraps protobuf but keeps the bare JSON array`() = withServer {
        val json = client.get("/api/search/albums?q=massive")
        assertEquals(HttpStatusCode.OK, json.status)
        assertTrue(json.bodyAsText().trim().startsWith("["), "JSON album search stays a bare array")

        val proto = client.get("/api/search/albums?q=massive") {
            header(HttpHeaders.Accept, protoAccept)
        }
        assertEquals(HttpStatusCode.OK, proto.status)
        val decoded = ProtoBuf.decodeFromByteArray(AlbumSearchResponse.serializer(), proto.readRawBytes())
        assertEquals(albums, decoded.results)
    }

    @Test
    fun `errors stay JSON even when protobuf is accepted`() = withServer {
        val resp = client.get("/api/playlists/does-not-exist") {
            header(HttpHeaders.Accept, protoAccept)
        }
        assertEquals(HttpStatusCode.NotFound, resp.status)
        assertEquals(ContentType.Application.Json, resp.contentType())
        assertTrue(resp.bodyAsText().contains("Playlist not found"))
    }

    @Test
    fun `production DTOs round trip through ProtoBuf`() {
        val search = SearchResponse(tracks)
        val bytes = ProtoBuf.encodeToByteArray(SearchResponse.serializer(), search)
        assertEquals(search, ProtoBuf.decodeFromByteArray(SearchResponse.serializer(), bytes))
        // The binary form must actually be smaller than the JSON form for a
        // realistic page — that is the entire point of the exercise.
        val jsonBytes = kotlinx.serialization.json.Json.encodeToString(
            SearchResponse.serializer(), search,
        ).encodeToByteArray()
        assertTrue(bytes.size < jsonBytes.size, "protobuf (${bytes.size}) must beat JSON (${jsonBytes.size})")
    }
}
