package com.wearsic.server

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `GET /api/tunnel` advertises the address the `wearsic cloudflare` CLI
 * recorded in `<state>/cloudflare.json`, so the phone's remote-access card
 * can pick it up without anyone retyping a Quick Tunnel / Worker URL.
 * It must stay key-gated and must answer nulls (not an error) when no tunnel
 * has ever run.
 */
class TunnelStatusTest {

    private companion object {
        const val KEY = "testkey"
    }

    private class FakeGateway : YoutubeMetadataClient {
        override suspend fun search(query: String): List<TrackDto> = emptyList()
        override suspend fun streamTarget(videoId: String): StreamTarget? = null
        override suspend fun suggestions(prefix: String): List<String> = emptyList()
        override suspend fun related(videoId: String): List<TrackDto> = emptyList()
        override suspend fun searchAlbums(query: String): List<AlbumDto> = emptyList()
        override suspend fun playlistByUrl(url: String): PlaylistTracksResponse? = null
    }

    private fun withServer(
        stateDir: File,
        block: suspend ApplicationTestBuilder.() -> Unit,
    ) = testApplication {
        val dbFile = Files.createTempFile("wearsic-tunnel-test", ".db").toFile().apply { deleteOnExit() }
        val database = Database(dbFile.absolutePath)
        val gateway = FakeGateway()
        val orchestrator = MetadataSearchOrchestrator(
            metadata = object : MetadataSource {
                override suspend fun searchSongs(query: String, limit: Int) = emptyList<YtmTrack>()
                override fun toTrackDto(track: YtmTrack) = TrackDto(track.videoId, "t", "u")
            },
            youtube = gateway,
        )
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO)
        val transcoder = Transcoder(client = http, availability = false)
        val audioProxy = AudioProxy(gateway, http, transcoder)
        application {
            module(
                gateway, database, audioProxy, KEY, orchestrator, transcoder,
                tunnelStateDir = stateDir,
            )
        }
        block()
    }

    private fun tempStateDir(): File =
        Files.createTempDirectory("wearsic-tunnel-state").toFile().apply { deleteOnExit() }

    @Test
    fun `tunnel status is key-gated`() {
        withServer(tempStateDir()) {
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/tunnel").status)
        }
    }

    @Test
    fun `no recorded tunnel answers nulls not an error`() = withServer(tempStateDir()) {
        val res = client.get("/api/tunnel") { header("X-Wearsic-Key", KEY) }
        assertEquals(HttpStatusCode.OK, res.status)
        val body = res.bodyAsText()
        assertTrue(body.contains("\"url\":null"), body)
        assertTrue(body.contains("\"origin\":null"), body)
    }

    @Test
    fun `reads the worker url and quick tunnel origin from the CLI state file`() {
        val dir = tempStateDir()
        File(dir, "cloudflare.json").writeText(
            """{"status":"live","worker":"wearsic","subdomain":"wearsic-music","url":"https://wearsic-music.example.workers.dev","origin":"https://blue-lamp.trycloudflare.com","updated_at":1797650000}"""
        )
        withServer(dir) {
            val res = client.get("/api/tunnel") { header("X-Wearsic-Key", KEY) }
            assertEquals(HttpStatusCode.OK, res.status)
            val body = res.bodyAsText()
            assertTrue(body.contains("\"url\":\"https://wearsic-music.example.workers.dev\""), body)
            assertTrue(body.contains("\"origin\":\"https://blue-lamp.trycloudflare.com\""), body)
            assertTrue(body.contains("\"status\":\"live\""), body)
            assertTrue(body.contains("\"updatedAtMillis\":1797650000000"), body)
        }
    }

    @Test
    fun `a corrupt state file answers nulls`() {
        val dir = tempStateDir()
        File(dir, "cloudflare.json").writeText("{not json")
        withServer(dir) {
            val res = client.get("/api/tunnel") { header("X-Wearsic-Key", KEY) }
            assertEquals(HttpStatusCode.OK, res.status)
            assertTrue(res.bodyAsText().contains("\"url\":null"))
        }
    }
}
