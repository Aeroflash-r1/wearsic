package com.wearsic.app.media

import com.wearsic.app.model.Track
import com.wearsic.app.network.WearsicHttp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the blank-mediaUri synthesis: tracks that reach playback with an
 * empty mediaUri (artist-page rows saved before the endpoint applied
 * stream URLs) previously died in ExoPlayer with an empty-path
 * FileNotFoundException instead of streaming from the configured server.
 */
class ResolveStreamUriTest {

    @After
    fun resetBase() {
        WearsicHttp.setServerBaseUrl("")
    }

    private fun track(mediaUri: String, id: String = "abc123abc12") = Track(
        id = id,
        title = "Vainko",
        artist = "Brodha V",
        album = "Vainko",
        durationMs = 200_000L,
        mediaUri = mediaUri,
    )

    @Test
    fun `blank uri synthesizes from the configured server`() {
        WearsicHttp.setServerBaseUrl("http://192.168.1.40:8080")
        assertEquals(
            "http://192.168.1.40:8080/api/stream/abc123abc12",
            WearsicMediaItemFactory.resolveStreamUri(track("")),
        )
    }

    @Test
    fun `blank uri without a configured server stays blank`() {
        WearsicHttp.setServerBaseUrl("")
        assertEquals("", WearsicMediaItemFactory.resolveStreamUri(track("")))
    }

    @Test
    fun `non-blank uris pass through untouched`() {
        WearsicHttp.setServerBaseUrl("http://192.168.1.40:8080")
        assertEquals(
            "/data/user/0/com.wearsic.app/files/downloads/x.m4a",
            WearsicMediaItemFactory.resolveStreamUri(track("/data/user/0/com.wearsic.app/files/downloads/x.m4a")),
        )
        assertEquals(
            "https://cdn.example.com/x.m4a",
            WearsicMediaItemFactory.resolveStreamUri(track("https://cdn.example.com/x.m4a")),
        )
    }
}
