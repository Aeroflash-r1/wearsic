package com.wearsic.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Pins the speculative-warm trigger: only a clearly dominant artist warms. */
class DominantArtistNameTest {

    private fun track(uploader: String) = TrackDto(
        videoId = "vid-${uploader.hashCode()}",
        title = "Song",
        uploader = uploader,
    )

    @Test
    fun `dominant artist wins with at least a third of the page`() {
        val tracks = listOf(track("Queen"), track("Queen"), track("Queen"), track("nimphia"), track("Other"))
        assertEquals("Queen", dominantArtistName(tracks))
    }

    @Test
    fun `two of five from one artist still counts`() {
        val tracks = listOf(track("Queen"), track("Queen"), track("A"), track("B"), track("C"))
        assertEquals("Queen", dominantArtistName(tracks))
    }

    @Test
    fun `mixed pages warm nothing`() {
        val tracks = listOf(track("A"), track("A"), track("B"), track("B"), track("C"), track("D"))
        assertNull(dominantArtistName(tracks), "tie at the top must not warm")
        val scattered = (1..9).map { track("Artist$it") } + track("Dominant") + track("Dominant")
        assertNull(dominantArtistName(scattered), "below a third must not warm")
    }

    @Test
    fun `single result and Unknown uploaders never warm`() {
        assertNull(dominantArtistName(listOf(track("Queen"))))
        assertNull(dominantArtistName(listOf(track("Unknown"), track("Unknown"), track("Unknown"))))
        assertNull(dominantArtistName(emptyList()))
    }

    @Test
    fun `matching ignores case and surrounding whitespace`() {
        val tracks = listOf(track("queen"), track(" Queen "), track("x"), track("y"), track("z"))
        assertEquals("queen", dominantArtistName(tracks))
    }
}
