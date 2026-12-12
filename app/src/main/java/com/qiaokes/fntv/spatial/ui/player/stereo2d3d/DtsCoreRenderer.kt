package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.extractor.DtsUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Some MKV A_DTS tracks alternate DTS core + HD extension with core-only frames.
 * FFmpeg can change PCM format at these boundaries while the Media3 JNI resampler
 * keeps its initial format. Decode the consistent core before any PCM conversion.
 */
@OptIn(UnstableApi::class)
internal class DtsCoreRenderer(renderer: Renderer) : ForwardingRenderer(renderer) {
    override fun enable(
        configuration: RendererConfiguration,
        formats: Array<out Format>,
        stream: SampleStream,
        positionUs: Long,
        joining: Boolean,
        mayRenderStartOfStream: Boolean,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaPeriodId,
    ) = super.enable(
        configuration, formats, wrap(formats, stream), positionUs, joining,
        mayRenderStartOfStream, startPositionUs, offsetUs, mediaPeriodId,
    )

    override fun replaceStream(
        formats: Array<out Format>,
        stream: SampleStream,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaPeriodId,
    ) = super.replaceStream(formats, wrap(formats, stream), startPositionUs, offsetUs, mediaPeriodId)

    // ExoPlayer matches renderers to the original SampleStream by identity.
    override fun getStream(): SampleStream? = when (val stream = super.getStream()) {
        is DtsCoreStream -> stream.upstream
        else -> stream
    }

    private fun wrap(formats: Array<out Format>, stream: SampleStream): SampleStream =
        if (formats.any { it.sampleMimeType == MimeTypes.AUDIO_DTS }) DtsCoreStream(stream) else stream
}

@OptIn(UnstableApi::class)
internal class DtsCoreStream(val upstream: SampleStream) : SampleStream by upstream {
    private val header = ByteArray(10)
    private var isDts = false

    override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, flags: Int): Int {
        val start = buffer.data?.position() ?: 0
        val result = upstream.readData(holder, buffer, flags)
        if (result == C.RESULT_FORMAT_READ) {
            isDts = holder.format?.sampleMimeType == MimeTypes.AUDIO_DTS
        } else if (result == C.RESULT_BUFFER_READ && isDts && !buffer.isEndOfStream &&
            !buffer.isEncrypted && flags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0
        ) {
            buffer.data?.let { trimExtension(it, start) }
        }
        return result
    }

    private fun trimExtension(data: ByteBuffer, start: Int) {
        val size = data.position() - start
        if (size < header.size + 4 || frameType(data, start) != DtsUtil.FRAME_TYPE_CORE) return
        for (i in header.indices) header[i] = data.get(start + i)
        val coreSize = DtsUtil.getDtsFrameSize(header)
        if (coreSize !in header.size..(size - 4)) return
        val end = start + coreSize
        // A DTS-HD extension can be padded to a 32-bit boundary.
        val alignedEnd = start + ((coreSize + 3) and -4)
        if (frameType(data, end) == DtsUtil.FRAME_TYPE_EXTENSION_SUBSTREAM ||
            (alignedEnd != end && alignedEnd <= data.position() - 4 &&
                frameType(data, alignedEnd) == DtsUtil.FRAME_TYPE_EXTENSION_SUBSTREAM)
        ) {
            // Still in write mode. The renderer will flip the buffer before decode.
            data.position(end)
        }
    }

    private fun frameType(data: ByteBuffer, offset: Int): Int {
        val word = data.getInt(offset)
        return DtsUtil.getFrameType(if (data.order() == ByteOrder.BIG_ENDIAN) word else Integer.reverseBytes(word))
    }
}
