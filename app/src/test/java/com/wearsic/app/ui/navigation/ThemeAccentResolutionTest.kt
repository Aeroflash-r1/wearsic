package com.wearsic.app.ui.navigation

import androidx.compose.ui.graphics.Color
import com.wearsic.app.ui.theme.ARTWORK_ACCENT_AUTO
import com.wearsic.app.ui.theme.WearsicDefaultAccent
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins accent precedence after the "colour changes on every open" fix:
 * dynamic artwork wins only when actually wanted, ANY saved user colour
 * (catalog pick or Player-saved artwork accent) sticks, sentinel with
 * no artwork falls back to the default.
 */
class ThemeAccentResolutionTest {

    private val artwork = Color(0xFF5FE7F0)
    private val roseQuartz = 0xFFFF8FA3.toInt()
    private val arbitrarySaved = 0xFF123456.toInt()

    @Test
    fun `dynamic with artwork uses artwork accent`() {
        assertEquals(
            artwork,
            resolveEffectiveAccent(
                dynamicAccentWanted = true,
                artworkAccent = artwork,
                savedAccentArgb = roseQuartz,
                artworkModeSelected = false,
            ),
        )
    }

    @Test
    fun `dynamic without artwork falls back to saved pick`() {
        assertEquals(
            Color(roseQuartz),
            resolveEffectiveAccent(
                dynamicAccentWanted = true,
                artworkAccent = null,
                savedAccentArgb = roseQuartz,
                artworkModeSelected = false,
            ),
        )
    }

    @Test
    fun `saved artwork accent outside the catalog still sticks`() {
        // Regression: the old Aurora-catalog gate dropped Player-saved
        // artwork colours to white on every cold open.
        assertEquals(
            Color(arbitrarySaved),
            resolveEffectiveAccent(
                dynamicAccentWanted = false,
                artworkAccent = null,
                savedAccentArgb = arbitrarySaved,
                artworkModeSelected = false,
            ),
        )
    }

    @Test
    fun `artwork auto sentinel without artwork uses default`() {
        assertEquals(
            WearsicDefaultAccent,
            resolveEffectiveAccent(
                dynamicAccentWanted = true,
                artworkAccent = null,
                savedAccentArgb = ARTWORK_ACCENT_AUTO,
                artworkModeSelected = true,
            ),
        )
    }

    @Test
    fun `nothing saved uses default`() {
        assertEquals(
            WearsicDefaultAccent,
            resolveEffectiveAccent(
                dynamicAccentWanted = false,
                artworkAccent = null,
                savedAccentArgb = null,
                artworkModeSelected = false,
            ),
        )
    }
}
