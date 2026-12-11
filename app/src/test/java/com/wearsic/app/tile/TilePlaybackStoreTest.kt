package com.wearsic.app.tile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TilePlaybackStoreTest {

    @Test
    fun `identity and play-state changes report refresh, position ticks do not`() {
        TilePlaybackStore.reset()
        // First real track: refresh.
        assertTrue(TilePlaybackStore.update("Song", "Artist", isPlaying = true, hasTrack = true, progressFraction = 0.1f))
        // Same track, only progress moved: no refresh (battery).
        assertFalse(TilePlaybackStore.update("Song", "Artist", isPlaying = true, hasTrack = true, progressFraction = 0.9f))
        // Pause: refresh.
        assertTrue(TilePlaybackStore.update("Song", "Artist", isPlaying = false, hasTrack = true, progressFraction = 0.9f))
        // Track change: refresh.
        assertTrue(TilePlaybackStore.update("Next", "Artist", isPlaying = true, hasTrack = true))
        // Cleared: refresh once, then steady.
        assertTrue(TilePlaybackStore.update("", "", isPlaying = false, hasTrack = false))
        assertFalse(TilePlaybackStore.update("", "", isPlaying = false, hasTrack = false))
    }

    @Test
    fun `snapshot clamps progress and trims text`() {
        TilePlaybackStore.reset()
        TilePlaybackStore.update("  Song  ", " Artist ", isPlaying = false, hasTrack = true, progressFraction = 1.7f)
        val snap = TilePlaybackStore.snapshot()
        assertEquals("Song", snap.title)
        assertEquals("Artist", snap.artist)
        assertEquals(1f, snap.progressFraction, 0.001f)
    }
}
