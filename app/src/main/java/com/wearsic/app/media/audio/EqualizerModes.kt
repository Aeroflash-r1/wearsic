package com.wearsic.app.media.audio

import kotlin.math.log2
import kotlin.math.roundToInt

/**
 * Equalizer sound modes: smooth, musical gain curves defined at standard
 * 1/3-octave-ish control frequencies, interpolated (log-frequency) onto
 * whatever band centers the device's hardware EQ actually exposes.
 *
 * Curves are deliberately conservative (±7 dB peaks): proper tuning, not
 * a gimmick — no boomy bass-on-bass stacking (the hardware BassBoost is
 * only layered in for the modes that call for weight), no harsh treble
 * spikes. Device band range is always clamped to.
 */
enum class EqualizerMode(
    val title: String,
    val subtitle: String,
    /** dB gains at [CONTROL_FREQUENCIES_HZ]. */
    val gainsDb: List<Float>,
    /** Hardware BassBoost strength 0..1000 layered under the EQ curve. */
    val bassBoostStrength: Int = 0,
) {
    OFF("Off", "True original sound", listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
    BASS(
        "Bass Boost", "Deeper low end",
        listOf(7.0f, 6.5f, 5.5f, 4.0f, 2.0f, 0.0f, -0.5f, -1.0f, -0.5f, 0.0f),
        bassBoostStrength = 600,
    ),
    VOCAL(
        "Vocal", "Voices forward",
        listOf(-3.0f, -2.5f, -1.0f, 1.5f, 3.5f, 4.5f, 4.0f, 2.0f, -0.5f, -2.5f),
    ),
    TREBLE(
        "Treble", "Brighter detail",
        listOf(-1.0f, -1.0f, -0.5f, 0.5f, 1.0f, 1.5f, 3.0f, 5.0f, 6.5f, 7.0f),
    ),
    ROCK(
        "Rock", "Punchy and wide",
        listOf(5.0f, 4.5f, 3.5f, 1.0f, -0.5f, 0.5f, 1.5f, 3.5f, 5.0f, 6.0f),
        bassBoostStrength = 250,
    ),
    POP(
        "Pop", "Mid-forward shine",
        listOf(-1.0f, -0.5f, 1.0f, 2.5f, 3.5f, 3.0f, 2.0f, 1.0f, 0.0f, -0.5f),
    ),
    JAZZ(
        "Jazz", "Warm and smooth",
        listOf(3.5f, 3.0f, 2.0f, 0.5f, 0.0f, 0.5f, 1.0f, 2.5f, 3.5f, 4.0f),
        bassBoostStrength = 200,
    ),
    CLASSICAL(
        "Classical", "Gentle and open",
        listOf(2.5f, 2.0f, 1.5f, 0.5f, -0.5f, -0.5f, 0.0f, 1.5f, 2.5f, 3.5f),
    ),
    LATE_NIGHT(
        "Late Night", "Tamed extremes",
        listOf(-4.0f, -4.5f, -4.0f, -2.5f, -1.0f, 0.0f, -0.5f, -1.5f, -2.5f, -3.5f),
    ),
    SPEECH(
        "Speech", "Podcast clarity",
        listOf(-5.0f, -4.0f, -2.5f, 1.0f, 3.0f, 4.0f, 3.5f, 1.5f, -1.0f, -3.0f),
    );

    /** Interpolated gains (millibels) for the given device band centers. */
    fun gainsForBandCenters(
        centersHz: List<Float>,
        minMb: Int,
        maxMb: Int,
    ): List<Int> = centersHz.map { center ->
        gainDbAt(center).let { db ->
            (db * 100f).roundToInt().coerceIn(minMb, maxMb)
        }
    }

    /** Curve value (dB) at any frequency, log-interpolated between points. */
    fun gainDbAt(frequencyHz: Float): Float {
        val freqs = CONTROL_FREQUENCIES_HZ
        val f = frequencyHz.coerceIn(freqs.first(), freqs.last())
        val segment = (0 until freqs.size - 1).firstOrNull { i ->
            f >= freqs[i] && f <= freqs[i + 1]
        } ?: return gainsDb.last()
        val lo = freqs[segment]
        val hi = freqs[segment + 1]
        val t = (log2(f / lo) / log2(hi / lo)).coerceIn(0f, 1f)
        return gainsDb[segment] + (gainsDb[segment + 1] - gainsDb[segment]) * t
    }

    companion object {
        val CONTROL_FREQUENCIES_HZ: List<Float> =
            listOf(31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)

        /** Sanitised read: unknown/corrupt stored values fall back to Off. */
        fun fromStored(name: String?): EqualizerMode =
            entries.firstOrNull { it.name == name } ?: OFF
    }
}
