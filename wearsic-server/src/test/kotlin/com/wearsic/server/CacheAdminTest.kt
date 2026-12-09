package com.wearsic.server

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Guards the cache-admin surface: status reports sizes/max-sizes for every
 * registered in-memory cache (never keys or values), clear removes entries
 * and reports exact counts, unknown names are a 400 listing the valid set,
 * and everything sits behind the normal /api key check.
 */
class CacheAdminTest {

    private val tracks = listOf(
        TrackDto(
            videoId = "dQw4w9WgXcQ",
            title = "Never Gonna Give You Up",
            uploader = "Rick Astley",
            durationMs = 213_000L,
        ),
    )

    private val albums = listOf(
        AlbumDto(
            id = "https://music.youtube.com/playlist?list=OLAK123",
            name = "Blue Lines",
            uploader = "Massive Attack",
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

    private fun withServer(
        apiKey: String? = null,
        block: suspend ApplicationTestBuilder.() -> Unit,
    ) = testApplication {
        val dbFile = Files.createTempFile("wearsic-cache-admin-test", ".db").toFile().apply { deleteOnExit() }
        val database = Database(dbFile.absolutePath)
        val gateway = FakeGateway(tracks, albums)
        val orchestrator = MetadataSearchOrchestrator(
            metadata = object : MetadataSource {
                override suspend fun searchSongs(query: String, limit: Int) = emptyList<YtmTrack>()
                override fun toTrackDto(track: YtmTrack) = TrackDto(track.videoId, "t", "u")
            },
            youtube = gateway,
        )
        val transcoder = Transcoder(
            client = io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO),
            availability = false,
        )
        val audioProxy = AudioProxy(gateway, io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO), transcoder)

        application {
            module(gateway, database, audioProxy, apiKey, orchestrator, transcoder)
        }
        block()
    }

    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun ApplicationTestBuilder.cacheStatus(key: String? = null): CacheStatusResponse {
        val resp = client.get("/api/cache/status") {
            if (key != null) header("X-Wearsic-Key", key)
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        return json.decodeFromString(CacheStatusResponse.serializer(), resp.bodyAsText())
    }

    @Test
    fun `status lists module and service caches with bounds`() = withServer {
        val status = cacheStatus()
        // Module-local route caches.
        for (name in listOf("recommendations", "mood", "suggestions", "related", "album-search", "artist", "account-playlists")) {
            assertTrue(name in status.caches, "missing cache '$name' in ${status.caches.keys}")
        }
        // Service-owned caches.
        for (name in listOf("ytmusic-search", "lyrics", "matches", "search-pool", "album-resolve", "account-home", "account-mixes")) {
            assertTrue(name in status.caches, "missing cache '$name' in ${status.caches.keys}")
        }
        // The fake gateway exposes no handles — the real YoutubeGateway's
        // caches join only when the concrete gateway is in use.
        assertTrue("streams" !in status.caches)
        assertTrue(status.caches.values.all { it.maxSize > 0 && it.size == 0 })
        assertEquals(64, status.caches.getValue("album-search").maxSize)
    }

    @Test
    fun `clear one cache reports the removed count and empties it`() = withServer {
        client.get("/api/search/albums?q=massive")
        client.get("/api/search/albums?q=massive") // second read: cache hit
        assertEquals(1, cacheStatus().caches.getValue("album-search").size)

        val cleared = client.post("/api/cache/clear?name=album-search")
        assertEquals(HttpStatusCode.OK, cleared.status)
        val body = json.decodeFromString(CacheClearResponse.serializer(), cleared.bodyAsText())
        assertEquals(mapOf("album-search" to 1), body.cleared)
        assertEquals(1, body.total)
        assertEquals(0, cacheStatus().caches.getValue("album-search").size)
    }

    @Test
    fun `clear without a name flushes every cache`() = withServer {
        client.get("/api/search/albums?q=massive")
        client.get("/api/suggestions?q=ma")
        val before = cacheStatus()
        assertEquals(1, before.caches.getValue("suggestions").size)

        val cleared = client.post("/api/cache/clear")
        assertEquals(HttpStatusCode.OK, cleared.status)
        val body = json.decodeFromString(CacheClearResponse.serializer(), cleared.bodyAsText())
        assertEquals(before.caches.size, body.cleared.size)
        assertEquals(body.cleared.values.sum(), body.total)
        assertTrue(body.total >= 2, "expected at least the two seeded caches flushed, got $body")

        val after = cacheStatus()
        assertTrue(after.caches.values.all { it.size == 0 })
    }

    @Test
    fun `clearing an unknown cache is a 400 listing the valid set`() = withServer {
        val resp = client.post("/api/cache/clear?name=nope")
        assertEquals(HttpStatusCode.BadRequest, resp.status)
        val body = resp.bodyAsText()
        assertTrue(body.contains("Unknown cache 'nope'"), body)
        assertTrue(body.contains("album-search"), "400 must list valid names: $body")
    }

    @Test
    fun `cache admin sits behind the api key`() = withServer(apiKey = "secret") {
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/cache/status").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/cache/clear").status)
        cacheStatus(key = "secret") // must not throw
    }
}
