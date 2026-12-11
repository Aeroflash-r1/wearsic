package com.wearsic.server

import kotlinx.coroutines.runBlocking
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Pins the lean-first playlist path: when the injected lean fetch answers,
 * `playlistByUrl` returns it WITHOUT touching the NewPipe extractor (the
 * multi-second scrape on the album-open path). A lean miss still falls
 * through to the extractor.
 */
class LeanPlaylistGatewayTest {

    private class CountingDownloader : Downloader() {
        val calls = AtomicInteger()
        override fun execute(request: Request): Response {
            calls.incrementAndGet()
            return Response(200, "OK", emptyMap(), "{}", request.url())
        }
    }

    private val leanResult = PlaylistTracksResponse(
        id = "VLOLAK123",
        name = "Lean Album",
        tracks = listOf(TrackDto(videoId = "abc12345678", title = "Song", uploader = "Artist")),
    )

    @Test
    fun `lean playlist answer skips the extractor entirely`() = kotlinx.coroutines.runBlocking {
        val downloader = CountingDownloader()
        val gateway = YoutubeGateway(
            downloader = downloader,
            leanPlaylist = { leanResult },
        )
        val result = gateway.playlistByUrl("https://music.youtube.com/playlist?list=OLAK123")
        assertEquals(leanResult, result)
        assertEquals(0, downloader.calls.get(), "extractor downloader must not be touched on a lean hit")
    }

    @Test
    fun `lean miss falls through to the extractor`() {
        runBlocking {
            val downloader = CountingDownloader()
            val gateway = YoutubeGateway(
                downloader = downloader,
                leanPlaylist = { null },
            )
            // The fake downloader answers "{}" to everything: the extractor
            // finds nothing playable, so playlistByUrl returns null — but only
            // AFTER actually consulting the extractor (downloader used).
            val result = gateway.playlistByUrl("https://www.youtube.com/playlist?list=OLAK5wxnvODkL2GM5Xx2K0bQ")
            assertEquals(null, result)
            assertNotNull(downloader.calls.get().takeIf { it > 0 }, "extractor must be consulted on a lean miss")
        }
    }
}
