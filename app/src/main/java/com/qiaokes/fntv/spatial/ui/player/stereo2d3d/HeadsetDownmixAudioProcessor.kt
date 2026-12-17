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
 * Mix decoded surround PCM before Android's stereo output can clip the sum.
 * Leave mono, stereo and layouts with unknown speaker positions untouched.
 */
@OptIn(UnstableApi::class)
internal class HeadsetDownmixAudioProcessor(
    private val downmixSurround: Boolean = true,
) : BaseAudioProcessor() {
    // One complete block waits for the next peak. This lets both ears ramp down
    // together *before* a transient, independent of decoder buffer boundaries.
    private var pending = FloatArray(0)
    private var filling = FloatArray(0)
    private var hasPending = false
    private var filled = 0
    private var peak = 0f
    private var pendingGain = 1f
    private var gain = 1f

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (!downmixSurround ||
            inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            inputAudioFormat.channelCount !in 3..8
        ) {
            return AudioFormat.NOT_SET
        }
        return AudioFormat(inputAudioFormat.sampleRate, 2, C.ENCODING_PCM_16BIT)
    }

    override fun onFlush() {
        val samples = if (isActive) (inputAudioFormat.sampleRate / 250).coerceAtLeast(1) * 2 else 0
        if (samples != filling.size) {
            pending = FloatArray(samples)
            filling = FloatArray(samples)
        }
        hasPending = false
        filled = 0
        peak = 0f
        pendingGain = 1f
        gain = 1f
    }

    override fun onReset() {
        pending = FloatArray(0)
        filling = FloatArray(0)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val channels = inputAudioFormat.channelCount
        val frames = inputBuffer.remaining() / inputAudioFormat.bytesPerFrame
        val out = replaceOutputBuffer((frames * 2 + filled) * 2)
        // Media3 PCM order: L R [C] [LFE] [BL BR] [BC or SL SR]. Quad has no C.
        val surround = if (channels >= 7) 0.5f else 0.7071f
        repeat(frames) {
            val frontL = inputBuffer.short.toFloat()
            val frontR = inputBuffer.short.toFloat()
            var common = if (channels == 4) 0f else inputBuffer.short * 0.7071f
            // Keep some LFE without doubling bass already present in the mains.
            if (channels >= 6) common += inputBuffer.short * 0.25f
            var left = frontL + common
            var right = frontR + common
            if (channels >= 4) {
                left += inputBuffer.short * surround
                right += inputBuffer.short * surround
            }
            if (channels == 7) {
                val backCenter = inputBuffer.short * 0.5f
                left += backCenter
                right += backCenter
            } else if (channels == 8) {
                left += inputBuffer.short * surround
                right += inputBuffer.short * surround
            }
            filling[filled++] = left
            filling[filled++] = right
            peak = maxOf(peak, abs(left), abs(right))
            if (filled == filling.size) {
                val nextGain = safeGain()
                if (hasPending) writeBlock(out, pending, pending.size, pendingGain, nextGain)
                val temp = pending
                pending = filling
                filling = temp
                pendingGain = nextGain
                hasPending = true
                peak = 0f
                filled = 0
            }
        }
        out.flip()
    }

    override fun onQueueEndOfStream() {
        val remaining = filled + if (hasPending) pending.size else 0
        if (remaining == 0) return
        val out = replaceOutputBuffer(remaining * 2)
        val lastGain = safeGain()
        if (hasPending) writeBlock(out, pending, pending.size, pendingGain, lastGain)
        if (filled > 0) writeBlock(out, filling, filled, lastGain, 1f)
        hasPending = false
        filled = 0
        out.flip()
    }

    // About -1 dBFS of headroom for downstream processing.
    private fun safeGain(): Float = if (peak > 29_200f) 29_200f / peak else 1f

    private fun writeBlock(out: ByteBuffer, samples: FloatArray, count: Int, limit: Float, next: Float) {
        // Both endpoints are bounded by this block's peak. Attack over 4 ms,
        // recover slowly (~160 ms time constant) to avoid pumping on bass hits.
        val start = minOf(gain, limit)
        gain = minOf(limit, next, start + (1f - start) * 0.025f)
        val step = (gain - start) * 2f / count
        var i = 0
        while (i < count) {
            val scale = start + step * (i / 2)
            out.putShort((samples[i++] * scale).roundToInt().toShort())
            out.putShort((samples[i++] * scale).roundToInt().toShort())
        }
    }
}
