package com.wearsic.app.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The controller re-emits [PlaybackUiState] every 2 s while playing, purely to
 * advance the progress ring. ViewModel collectors that do not need position
 * filter those emissions with `sameExceptPosition`, so they stay asleep with
 * the watch dark instead of waking twice a second.
 *
 * Pure JVM (no android.* imports) so it runs on ARM dev machines and CI alike.
 */
class PlaybackUiStatePositionTickTest {

    private val track = Track(
        id = "abc123",
        title = "Blinding Lights",
        artist = "The Weeknd",
        durationMs = 203_000L,
        mediaUri = "http://192.168.1.42:8080/api/stream/abc123",
    )

    private fun playing(atMs: Long) = PlaybackUiState(
        currentTrack = track,
        isPlaying = true,
        currentPositionMs = atMs,
        durationMs = track.durationMs,
        playlist = listOf(track),
        currentTrackIndex = 0,
        hasNext = true,
    )

    @Test
    fun `a position-only change is an equivalent state`() {
        assertTrue(playing(atMs = 0L).sameExceptPosition(playing(atMs = 2_000L)))
        assertTrue(playing(atMs = 2_000L).sameExceptPosition(playing(atMs = 203_000L)))
    }

    @Test
    fun `identical states are equivalent`() {
        assertTrue(playing(atMs = 500L).sameExceptPosition(playing(atMs = 500L)))
    }

    @Test
    fun `play-pause is a real change`() {
        val paused = playing(atMs = 2_000L).copy(isPlaying = false)
        assertFalse(playing(atMs = 2_000L).sameExceptPosition(paused))
    }

    @Test
    fun `buffering is a real change`() {
        val buffering = playing(atMs = 2_000L).copy(isBuffering = true)
        assertFalse(playing(atMs = 2_000L).sameExceptPosition(buffering))
    }

    @Test
    fun `a new track is a real change`() {
        val next = playing(atMs = 0L).copy(
            currentTrack = track.copy(id = "zzz999", title = "Starboy"),
            currentTrackIndex = 1,
        )
        assertFalse(playing(atMs = 0L).sameExceptPosition(next))
    }

    @Test
    fun `a queue edit is a real change`() {
        val withMore = playing(atMs = 0L).copy(playlist = listOf(track, track.copy(id = "q2")))
        assertFalse(playing(atMs = 0L).sameExceptPosition(withMore))
        assertFalse(playing(atMs = 0L).copy(hasNext = false).sameExceptPosition(playing(atMs = 0L)))
    }

    @Test
    fun `a duration or error change is a real change`() {
        assertFalse(
            playing(atMs = 0L).sameExceptPosition(playing(atMs = 0L).copy(durationMs = 99L))
        )
        assertFalse(
            playing(atMs = 0L).sameExceptPosition(playing(atMs = 0L).copy(playbackError = "boom"))
        )
    }

    @Test
    fun `shuffle and repeat are real changes`() {
        assertFalse(playing(atMs = 0L).sameExceptPosition(playing(atMs = 0L).copy(shuffleEnabled = true)))
        assertFalse(playing(atMs = 0L).sameExceptPosition(playing(atMs = 0L).copy(repeatMode = 2)))
    }
}