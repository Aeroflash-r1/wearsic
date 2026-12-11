package com.wearsic.app.media.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EqualizerModesTest {

    @Test
    fun `off is perfectly flat at every frequency`() {
        val gains = EqualizerMode.OFF.gainsForBandCenters(
            centersHz = listOf(60f, 230f, 910f, 3600f, 14000f),
            minMb = -1500,
            maxMb = 1500,
        )
        assertEquals(listOf(0, 0, 0, 0, 0), gains)
    }

    @Test
    fun `curves hit their control points exactly`() {
        // 1000 Hz is a control point: Bass is 0 dB there, Vocal peaks +4.5.
        assertEquals(0.0, EqualizerMode.BASS.gainDbAt(1000f).toDouble(), 0.001)
        assertEquals(4.5, EqualizerMode.VOCAL.gainDbAt(1000f).toDouble(), 0.001)
        assertEquals(7.0, EqualizerMode.BASS.gainDbAt(31f).toDouble(), 0.001)
        assertEquals(7.0, EqualizerMode.TREBLE.gainDbAt(16000f).toDouble(), 0.001)
    }

    @Test
    fun `interpolation is smooth between control points`() {
        // Midpoint (log) between 500 Hz (+2.0) and 1000 Hz (0) for Bass ≈ +1.0.
        val mid = EqualizerMode.BASS.gainDbAt(707f)
        assertTrue("expected ~+1dB at 707Hz, got $mid", mid in 0.8f..1.2f)
    }

    @Test
    fun `gains clamp to the device band range`() {
        val gains = EqualizerMode.BASS.gainsForBandCenters(
            centersHz = listOf(31f, 60f),
            minMb = -300,
            maxMb = 300,
        )
        assertEquals(listOf(300, 300), gains)
    }

    @Test
    fun `frequencies outside the curve saturate at the end points`() {
        assertEquals(7.0, EqualizerMode.BASS.gainDbAt(10f).toDouble(), 0.001)
        assertEquals(0.0, EqualizerMode.BASS.gainDbAt(20000f).toDouble(), 0.001)
    }

    @Test
    fun `unknown stored modes fall back to off`() {
        assertEquals(EqualizerMode.OFF, EqualizerMode.fromStored("GARBAGE"))
        assertEquals(EqualizerMode.OFF, EqualizerMode.fromStored(null))
        assertEquals(EqualizerMode.BASS, EqualizerMode.fromStored("BASS"))
    }
}
