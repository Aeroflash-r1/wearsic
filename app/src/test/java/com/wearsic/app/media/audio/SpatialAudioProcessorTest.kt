package com.wearsic.app.media.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpatialAudioProcessorTest {

    private val format = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT)

    @After
    fun resetSettings() {
        SpatialEffectSettings.enabled = false
        SpatialEffectSettings.rotationMs = 8_000L
        SpatialEffectSettings.depth = 0.85f
    }

    private fun process(samples: ShortArray): ShortArray {
        val processor = SpatialAudioProcessor()
        processor.configure(format)
        processor.flush()
        val input = ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.nativeOrder())
        samples.forEach { input.putShort(it) }
        input.flip()
        processor.queueInput(input)
        val output = processor.getOutput()
        val result = ShortArray(output.remaining() / 2)
        val shorts = output.order(ByteOrder.nativeOrder()).asShortBuffer()
        shorts.get(result)
        return result
    }

    @Test
    fun `disabled is a pure passthrough`() {
        SpatialEffectSettings.enabled = false
        val input = shortArrayOf(1000, -1000, 2000, -2000)
        assertTrue(input.contentEquals(process(input)))
    }

    @Test
    fun `disabled accepts its recycled output as the next input`() {
        SpatialEffectSettings.enabled = false
        val processor = SpatialAudioProcessor()
        processor.configure(format)
        processor.flush()
        val samples = shortArrayOf(1000, -1000, 2000, -2000)
        val input = ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.nativeOrder())
        samples.forEach { input.putShort(it) }
        input.flip()

        processor.queueInput(input)
        val recycled = processor.getOutput()
        // Regression: AudioProcessingPipeline can feed the processor's own
        // output buffer back in. The old bulk-copy path called
        // out.put(inputBuffer) on the same object and threw
        // "The source buffer is this buffer", ending playback with an error.
        processor.queueInput(recycled)
        val output = processor.getOutput()
        val result = ShortArray(output.remaining() / 2)
        output.order(ByteOrder.nativeOrder()).asShortBuffer().get(result)
        assertTrue(samples.contentEquals(result))
    }

    @Test
    fun `disabled handles a recycled buffer with a non-zero position`() {
        SpatialEffectSettings.enabled = false
        val processor = SpatialAudioProcessor()
        processor.configure(format)
        processor.flush()
        val samples = shortArrayOf(1000, -1000, 2000, -2000)
        val input = ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.nativeOrder())
        samples.forEach { input.putShort(it) }
        input.flip()

        processor.queueInput(input)
        val recycled = processor.getOutput()
        recycled.position(2)
        val expected = ByteArray(samples.size * 2 - 2)
        recycled.duplicate().get(expected)
        processor.queueInput(recycled)
        val output = processor.getOutput()
        val result = ByteArray(output.remaining())
        output.get(result)
        assertTrue(expected.contentEquals(result))
    }

    @Test
    fun `enabled rotates the stereo image`() {
        SpatialEffectSettings.enabled = true
        SpatialEffectSettings.depth = 1f
        // Two identical frames of a hard-left signal: the wet mix must move
        // energy toward the right as the phase advances.
        val output = process(shortArrayOf(10_000, 0, 10_000, 0))
        assertEquals(4, output.size)
        // First frame at phase 0: mid pans fully left, the kept side term
        // puts a small opposite signal on the right.
        assertEquals(6_750, output[0].toInt())
        assertEquals(-1_750, output[1].toInt())
        // The second frame has advanced phase, so the right channel moved.
        assertTrue(output[3] != output[1])
    }

    @Test
    fun `enabled with zero depth is a passthrough`() {
        SpatialEffectSettings.enabled = true
        SpatialEffectSettings.depth = 0f
        val input = shortArrayOf(1000, -1000, 2000, -2000)
        assertTrue(input.contentEquals(process(input)))
    }

    @Test
    fun `enabled accepts its recycled output as the next input`() {
        SpatialEffectSettings.enabled = true
        SpatialEffectSettings.depth = 0.5f
        val processor = SpatialAudioProcessor()
        processor.configure(format)
        processor.flush()
        val samples = shortArrayOf(10_000, 0, -3_000, 2_000)
        val input = ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.nativeOrder())
        samples.forEach { input.putShort(it) }
        input.flip()

        processor.queueInput(input)
        val recycled = processor.getOutput()
        // Same aliasing contract as the disabled path: the pipeline may hand
        // the processor's own output buffer back as input.
        processor.queueInput(recycled)
        val output = processor.getOutput()
        assertEquals(samples.size * 2, output.remaining())
    }

    @Test
    fun `mono output is rejected so the processor stays inactive`() {
        val processor = SpatialAudioProcessor()
        val mono = AudioProcessor.AudioFormat(44_100, 1, C.ENCODING_PCM_16BIT)
        processor.configure(mono)
        assertFalse(processor.isActive)
    }

    @Test
    fun `non 16 bit input is rejected`() {
        val processor = SpatialAudioProcessor()
        val floatFormat = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT)
        processor.configure(floatFormat)
        assertFalse(processor.isActive)
    }
}
