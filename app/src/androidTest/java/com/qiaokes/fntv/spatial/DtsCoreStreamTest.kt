package com.qiaokes.fntv.spatial

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DtsCoreStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(UnstableApi::class)
class DtsCoreStreamTest {
    // Synthetic big-endian DTS header declaring a 2012-byte core.
    private val core = ByteBuffer.allocate(2012).putInt(0x7ffe8001)
        .putInt(0xfc3c7db0.toInt()).array()
    private val extension = ByteBuffer.allocate(68).putInt(0x64582025).array()
    private val holder = FormatHolder()
    private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    private var sample: ByteArray? = null
    private var mime = MimeTypes.AUDIO_DTS
    private val stream = DtsCoreStream(object : SampleStream {
        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun skipData(positionUs: Long) = 0
        override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, flags: Int): Int {
            val bytes = sample
            if (bytes == null) {
                holder.format = Format.Builder().setSampleMimeType(mime).build()
                return C.RESULT_FORMAT_READ
            }
            buffer.timeUs = 3_092_999L
            buffer.ensureSpaceForWrite(bytes.size)
            buffer.data!!.put(bytes)
            return C.RESULT_BUFFER_READ
        }
    })

    private fun format(type: String) {
        mime = type
        sample = null
        assertEquals(C.RESULT_FORMAT_READ, stream.readData(holder, buffer, 0))
    }

    private fun read(bytes: ByteArray, order: ByteOrder = ByteOrder.nativeOrder()): ByteArray {
        sample = bytes
        buffer.clear()
        buffer.ensureSpaceForWrite(bytes.size)
        buffer.data!!.order(order)
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0))
        assertEquals(3_092_999L, buffer.timeUs)
        buffer.flip()
        return ByteArray(buffer.data!!.remaining()).also { buffer.data!!.get(it) }
    }

    @Test fun alternatingPacketsKeepEveryCoreAndTimestamp() {
        format(MimeTypes.AUDIO_DTS)
        assertArrayEquals(core, read(core + extension, ByteOrder.LITTLE_ENDIAN))
        assertArrayEquals(core, read(core))
        assertArrayEquals(core, read(core + extension, ByteOrder.BIG_ENDIAN))
        val shortCore = core.copyOf(2010).apply { this[7] = 0x90.toByte() }
        assertArrayEquals(shortCore, read(shortCore + ByteArray(2) + extension))
    }

    @Test fun leavesUnrecognizedAndExplicitHdPacketsAlone() {
        format(MimeTypes.AUDIO_DTS)
        for (sample in listOf(extension, core.copyOf(16), core + core, core + ByteArray(128))) {
            assertArrayEquals(sample, read(sample))
        }
        format(MimeTypes.AUDIO_DTS_HD)
        assertArrayEquals(core + extension, read(core + extension))
        format(MimeTypes.AUDIO_AAC)
        assertArrayEquals(core + extension, read(core + extension))
    }
}
