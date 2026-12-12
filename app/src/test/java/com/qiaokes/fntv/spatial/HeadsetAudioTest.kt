package com.qiaokes.fntv.spatial

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.HeadsetDownmixAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class HeadsetAudioTest {
    private val processor = HeadsetDownmixAudioProcessor()

    private fun configure(channels: Int) {
        val format = processor.configure(AudioFormat(48000, channels, C.ENCODING_PCM_16BIT))
        assertEquals(48000, format.sampleRate)
        assertEquals(2, format.channelCount)
        processor.flush()
    }

    private fun pcm(samples: ShortArray): ByteBuffer =
        ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.nativeOrder()).apply {
            asShortBuffer().put(samples)
        }

    private fun mix(channels: Int, input: ShortArray, chunkFrames: Int): ShortArray {
        configure(channels)
        val output = ByteBuffer.allocate(input.size / channels * 4).order(ByteOrder.nativeOrder())
        for (offset in input.indices step chunkFrames * channels) {
            val buf = pcm(input.copyOfRange(offset, minOf(input.size, offset + chunkFrames * channels)))
            processor.queueInput(buf)
            assertFalse(buf.hasRemaining())
            output.put(processor.output)
        }
        processor.queueEndOfStream()
        output.put(processor.output)
        assertTrue(processor.isEnded)
        assertEquals(output.capacity(), output.position())
        output.flip()
        return ShortArray(output.remaining() / 2).also { output.asShortBuffer().get(it) }
    }

    @Test fun stereoAndMonoAreBypassed() {
        for (channels in listOf(1, 2, 10)) {
            assertSame(AudioFormat.NOT_SET, processor.configure(AudioFormat(44100, channels, C.ENCODING_PCM_16BIT)))
            assertFalse(processor.isActive)
        }
    }

    @Test fun quietDialogIsCenteredAndSurroundStaysOnItsSide() {
        val samples = shortArrayOf(
            0, 0, 10000, 0, 0, 0,
            0, 0, 0, 0, 10000, 0,
            0, 0, 0, 0, 0, -10000,
            0, 0, 0, 10000, 0, 0,
        )
        assertArrayEquals(shortArrayOf(7071, 7071, 7071, 0, 0, -7071, 2500, 2500), mix(6, samples, 1))
        assertArrayEquals(shortArrayOf(5000, -5000), mix(8, shortArrayOf(0, 0, 0, 0, 0, 0, 10000, -10000), 1))
    }

    @Test fun loudCorrelatedPeaksNeverWrapOrClipAcrossBuffers() {
        for (channels in 3..8) {
            val samples = ShortArray(channels * 1367) { i ->
                when (i / channels) {
                    in 192..384 -> Short.MAX_VALUE
                    in 766..895, 1366 -> Short.MIN_VALUE
                    else -> 0
                }
            }
            val output = mix(channels, samples, 511)
            assertArrayEquals(output, mix(channels, samples, 17))
            assertTrue(output.all { abs(it.toInt()) <= 29200 })
            assertEquals(29200, output[384].toInt())
            assertEquals(-29200, output.last().toInt())
        }
    }

    @Test fun seekDiscardsOldFramesAndResetsGain() {
        configure(6)
        processor.queueInput(pcm(ShortArray(500 * 6) { Short.MAX_VALUE }))
        processor.output
        processor.flush()
        processor.queueInput(pcm(shortArrayOf(1234, -5678, 0, 0, 0, 0)))
        assertFalse(processor.output.hasRemaining())
        processor.queueEndOfStream()
        val out = processor.output
        assertEquals(4, out.remaining())
        assertEquals(1234, out.short.toInt())
        assertEquals(-5678, out.short.toInt())
    }

    @Test fun transientRampsBothChannelsTogetherAndReleases() {
        val samples = ShortArray(48000 * 6) { i ->
            when (i % 6) {
                0 -> 12000
                1 -> 6000
                else -> if (i / 6 == 384) Short.MAX_VALUE else 0
            }
        }
        val output = mix(6, samples, 191)
        assertEquals(12000, output[0].toInt())
        val left = output[383 * 2].toInt()
        assertTrue(left in 1..11000)
        assertTrue(abs(left - 2 * output[383 * 2 + 1]) <= 1)
        assertTrue(output.last() in 5950..6000)
    }
}
