package com.wearsic.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the synced-timings sanity gate: bunched auto-sync entries (all
 * lines crammed into the first quarter of the song) downgrade to plain
 * so the player stops highlighting lines ~20s ahead of the audio.
 */
class LyricsPlausibilityTest {

    private fun lines(startMs: Long, stepMs: Long, count: Int): List<LyricLine> =
        (0 until count).map { i -> LyricLine(timeMs = startMs + i * stepMs, text = "line $i") }

    @Test
    fun `good synced timings stay synced`() {
        val lyrics = Lyrics(
            mode = LyricsMode.Synced,
            source = "lrclib",
            lines = lines(3_000L, 4_000L, 40),
        )
        val result = lyrics.withPlausibleSync(170_000L)
        assertEquals(LyricsMode.Synced, result.mode)
        assertEquals(lyrics.lines, result.lines)
    }

    @Test
    fun `bunched auto-sync timings downgrade to plain`() {
        // Real bad-entry shape: 62 lines in 17-44s of a 170s song.
        val lyrics = Lyrics(
            mode = LyricsMode.Synced,
            source = "lrclib",
            lines = lines(17_780L, 320L, 62),
        )
        val result = lyrics.withPlausibleSync(170_000L)
        assertEquals(LyricsMode.Plain, result.mode)
        assertEquals(62, result.lines.size)
        assertTrue(result.lines.all { it.timeMs == null })
        assertEquals("line 0", result.lines[0].text)
        assertTrue(result.plainText.orEmpty().contains("line 61"))
    }

    @Test
    fun `short line counts are not judged`() {
        val lyrics = Lyrics(
            mode = LyricsMode.Synced,
            lines = listOf(LyricLine(1_000L, "hi"), LyricLine(2_000L, "there")),
        )
        assertEquals(LyricsMode.Synced, lyrics.withPlausibleSync(240_000L).mode)
    }

    @Test
    fun `plain and unavailable pass through untouched`() {
        val plain = Lyrics(mode = LyricsMode.Plain, lines = listOf(LyricLine(null, "x")))
        assertEquals(plain, plain.withPlausibleSync(170_000L))
        val unavailable = Lyrics(mode = LyricsMode.Unavailable)
        assertEquals(unavailable, unavailable.withPlausibleSync(170_000L))
    }
}
