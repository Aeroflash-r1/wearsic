package com.wearsic.app.media.audio

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import kotlin.math.roundToInt

/**
 * Owns the hardware audio effects (EQ + bass boost + loudness gain) for
 * every player audio session the app creates — the session player and the
 * crossfade standby, so a fade never changes the tonal balance mid-song.
 *
 * A process-wide object (not per-service): the media service attaches
 * sessions and applies the saved EQ mode, while the playback ViewModel
 * feeds per-track loudness gains into the same instance.
 *
 * Effects attach when a player's audio session id appears (Media3 calls
 * the listener from [com.wearsic.app.media.WearsicMediaService]) and the
 * current mode is applied immediately; mode changes re-apply to all live
 * sessions. Every hardware call is guarded: devices without an EQ effect
 * simply stay flat (playback is never blocked on DSP availability).
 */
object EqualizerManager {

    private class Effects(
        val equalizer: Equalizer?,
        val bassBoost: BassBoost?,
    )

    /**
     * The one process-wide loudness enhancer. Unlike the session-scoped
     * EQ/bass effects, LoudnessEnhancer takes no audio session (it hooks
     * the output mix), so creating one per session would stack gains.
     */
    @Volatile
    private var loudnessEnhancer: LoudnessEnhancer? = null

    private val bySession = mutableMapOf<Int, Effects>()

    @Volatile
    private var currentMode: EqualizerMode = EqualizerMode.OFF

    @Volatile
    private var loudnessEnabled: Boolean = true

    @Volatile
    private var loudnessGainMb: Int = 0

    /** Attaches effects to [audioSessionId] (idempotent) and applies the mode. */
    @Synchronized
    fun attach(audioSessionId: Int) {
        if (audioSessionId <= 0 || bySession.containsKey(audioSessionId)) return
        val effects = Effects(
            equalizer = runCatching { Equalizer(0, audioSessionId) }.getOrNull(),
            bassBoost = runCatching { BassBoost(0, audioSessionId) }.getOrNull(),
        )
        bySession[audioSessionId] = effects
        applyTo(effects, currentMode)
        if (loudnessEnhancer == null) {
            loudnessEnhancer = runCatching { LoudnessEnhancer(0) }.getOrNull()
            applyLoudness()
        }
    }

    /**
     * EBU R128 normalization gain for the current track (dB, already
     * ceiling-limited server-side). Null gain or disabled = unity gain.
     * Clamped to a conservative ±24 dB hardware window.
     */
    @Synchronized
    fun setLoudnessNormalization(enabled: Boolean, gainDb: Double?) {
        loudnessEnabled = enabled
        loudnessGainMb = if (enabled && gainDb != null) {
            (gainDb * 100).roundToInt().coerceIn(-2400, 1200)
        } else {
            0
        }
        applyLoudness()
    }

    private fun applyLoudness() {
        val enhancer = loudnessEnhancer ?: return
        runCatching {
            enhancer.setTargetGain(loudnessGainMb)
            enhancer.setEnabled(loudnessEnabled && loudnessGainMb != 0)
        }
    }

    @Synchronized
    fun applyMode(mode: EqualizerMode) {
        currentMode = mode
        bySession.values.forEach { applyTo(it, mode) }
    }

    @Synchronized
    fun releaseAll() {
        bySession.values.forEach { effects ->
            runCatching { effects.equalizer?.release() }
            runCatching { effects.bassBoost?.release() }
        }
        bySession.clear()
        runCatching { loudnessEnhancer?.release() }
        loudnessEnhancer = null
    }

    private fun applyTo(effects: Effects, mode: EqualizerMode) {
        val eq = effects.equalizer
        val bass = effects.bassBoost
        if (eq == null && bass == null) return
        if (mode == EqualizerMode.OFF) {
            runCatching { eq?.setEnabled(false) }
            runCatching { bass?.setEnabled(false) }
            return
        }
        if (eq != null) {
            runCatching {
                val bandCount = eq.getNumberOfBands().toInt()
                val range = eq.getBandLevelRange()
                // Band center = geometric mean of the band's frequency
                // range (milliHz), the standard EQ-band center definition.
                val centers = (0 until bandCount).map { band ->
                    val freqRange = eq.getBandFreqRange(band.toShort())
                    val loHz = freqRange[0] / 1000f
                    val hiHz = freqRange[1] / 1000f
                    kotlin.math.sqrt(loHz * hiHz)
                }
                val gains = mode.gainsForBandCenters(
                    centersHz = centers,
                    minMb = range[0].toInt(),
                    maxMb = range[1].toInt(),
                )
                gains.forEachIndexed { band, gainMb ->
                    eq.setBandLevel(band.toShort(), gainMb.toShort())
                }
                eq.setEnabled(true)
            }
        }
        if (bass != null) {
            runCatching {
                if (mode.bassBoostStrength > 0) {
                    bass.setStrength(mode.bassBoostStrength.toShort())
                    bass.setEnabled(true)
                } else {
                    bass.setEnabled(false)
                }
            }
        }
    }
}
