package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * PICO's spatial AudioTrack renders 5.1/7.1 channels at conservative binaural
 * headroom, which sounds noticeably quieter than the original stereo downmix.
 * Add a modest makeup gain with a soft ceiling so spatial mode keeps dialog and
 * music at a comparable level without hard-clipping peaks.
 *
 * Stereo/mono input bypasses the processor (returns NOT_SET) so normal stereo
 * playback is completely unchanged.
 */
@OptIn(UnstableApi::class)
internal class SpatialAudioGainProcessor(
    private val gain: Float = 1.8f,
) : BaseAudioProcessor() {
    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            inputAudioFormat.channelCount !in 3..8
        ) {
            return AudioFormat.NOT_SET
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val bytes = inputBuffer.remaining()
        if (bytes <= 0) return
        val out = replaceOutputBuffer(bytes)
        while (inputBuffer.remaining() >= 2) {
            val sample = inputBuffer.short.toFloat() * gain
            out.putShort(softLimit(sample).coerceIn(-32768f, 32767f).roundToInt().toShort())
        }
        out.flip()
    }

    private fun softLimit(value: Float): Float {
        val magnitude = abs(value)
        if (magnitude <= KNEE) return value
        val sign = if (value < 0f) -1f else 1f
        val over = magnitude - KNEE
        // Smooth rational knee; asymptote is KNEE + RANGE = 32000 (< 32767).
        return sign * (KNEE + RANGE * over / (over + RANGE))
    }

    private companion object {
        private const val KNEE = 26_000f
        private const val RANGE = 6_000f
    }
}
