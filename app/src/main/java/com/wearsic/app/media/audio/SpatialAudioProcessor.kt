package com.wearsic.app.media.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Spatial effect: rotates the stereo image around the listener's head.
 *
 * The mono centre of every frame is panned on a circle with equal-power
 * gains (cos/sin), while a fraction of the original side signal stays put so
 * the song keeps its width instead of collapsing to a point. One full turn
 * takes [SpatialEffectSettings.rotationMs]; [SpatialEffectSettings.depth] blends dry/wet.
 *
 * Only 16-bit stereo is processed. Mono output (the watch speaker) or any
 * other encoding passes through untouched: the effect needs two ears.
 * Off by default - this is continuous per-sample work on a watch.
 */
@OptIn(UnstableApi::class)
class SpatialAudioProcessor : BaseAudioProcessor() {

    private var sampleRate = 44_100
    private var phase = 0.0

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount != 2) {
            // NOT_SET = this processor is inactive; audio flows around it.
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRate = inputAudioFormat.sampleRate
        phase = 0.0
        return inputAudioFormat
    }

    override fun onFlush() {
        phase = 0.0
    }

    override fun onReset() {
        phase = 0.0
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val settings = SpatialEffectSettings
        if (!settings.enabled) {
            // Disabled (the default): bulk-copy the bytes untouched. The
            // previous path allocated a ShortArray and copied sample-by-
            // sample on the audio thread for EVERY buffer of the whole
            // playback session — pure churn/GC heat for a complete no-op.
            // Byte-identical output: put(ByteBuffer) copies raw bytes.
            val out = replaceOutputBuffer(inputBuffer.remaining())
            out.put(inputBuffer)
            out.flip()
            return
        }

        val shorts = inputBuffer.order(ByteOrder.nativeOrder()).asShortBuffer()
        val samples = ShortArray(shorts.remaining())
        shorts.get(samples)
        inputBuffer.position(inputBuffer.limit())
        val frames = samples.size / 2

        // Read the input FIRST, then write the output: the sink may hand back
        // memory that aliases the input buffer ("The source buffer is this
        // buffer" came from writing it into itself).
        val output = replaceOutputBuffer(frames * 4).order(ByteOrder.nativeOrder())

        val turnMs = settings.rotationMs.coerceIn(2_000L, 30_000L)
        val step = 2.0 * PI / (turnMs.toDouble() / 1000.0 * sampleRate)
        val depth = settings.depth.coerceIn(0f, 1f)
        // Gain recurrence instead of cos/sin per sample (44_100 transcendentals
        // per second of audio): gains rotate by the same phase step, seeded
        // exactly from cos/sin(phase) once per buffer. Frame-1 output is
        // bit-identical to the per-sample form; drift within a buffer is
        // ~1e-12, and phase itself is kept in sync for flush/reset.
        val cosStep = cos(step)
        val sinStep = sin(step)
        var gainL = cos(phase)
        var gainR = sin(phase)

        for (frame in 0 until frames) {
            val left = samples[frame * 2].toFloat()
            val right = samples[frame * 2 + 1].toFloat()
            val mid = (left + right) * 0.5f
            val side = (left - right) * 0.5f
            val wetL = mid * gainL.toFloat() + side * 0.35f
            val wetR = mid * gainR.toFloat() - side * 0.35f
            val outL = left * (1f - depth) + wetL * depth
            val outR = right * (1f - depth) + wetR * depth
            output.putShort(outL.toInt().coerceIn(-32_768, 32_767).toShort())
            output.putShort(outR.toInt().coerceIn(-32_768, 32_767).toShort())
            val rotatedCos = gainL * cosStep - gainR * sinStep
            gainR = gainL * sinStep + gainR * cosStep
            gainL = rotatedCos
            phase += step
            if (phase >= 2.0 * PI) phase -= 2.0 * PI
        }
        output.flip()
    }
}

/**
 * Process-wide spatial-effect settings, read by every [SpatialAudioProcessor] instance
 * (the active player and the crossfade standby each own one). Volatile
 * because the UI thread writes while the audio thread reads.
 */
object SpatialEffectSettings {
    @Volatile var enabled: Boolean = false
    @Volatile var rotationMs: Long = 8_000L
    @Volatile var depth: Float = 0.85f
}
