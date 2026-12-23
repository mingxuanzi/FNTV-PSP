package com.qiaokes.fntv.spatial

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleParser
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.CinemaSubtitleParserFactory
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.FastStartMatroskaExtractor
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.zip.Deflater
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class MatroskaSubtitleCompressionTest {

    @Test
    fun decodeCompressedMatroskaBlockInflatesRealS01E01ZlibPacketsWithEmbeddedNullBytes() {
        // Exact raw zlib payloads from S01E01.mkv (where byte 4 is 0x00 and stock Media3
        // MatroskaExtractor truncates the sample before SubripParser ever sees it).
        val packet1 = hexToBytes("78da011800e7ffe6958ce696b9e5a4aae7a9bae79b97e8b4bce888b0e888b9dae31174")
        val packet2 = hexToBytes("78da7bba7dd3d3f6ddcf36753ed9b1e445e70c0059a40ae0")
        val header = byteArrayOf(0x83.toByte(), 0x1C, 0x45, 0x00) // Track #3, pts=7237, flags=0

        val decoded1 = FastStartMatroskaExtractor.decodeCompressedMatroskaBlock(
            header + packet1,
            listOf(FastStartMatroskaExtractor.MkvFrameDecoder.Zlib),
        )
        val decoded2 = FastStartMatroskaExtractor.decodeCompressedMatroskaBlock(
            header + packet2,
            listOf(FastStartMatroskaExtractor.MkvFrameDecoder.Zlib),
        )

        assertArrayEquals(header, decoded1.copyOfRange(0, 4))
        assertEquals("敌方太空盗贼舰船", String(decoded1, 4, decoded1.size - 4, Charsets.UTF_8))
        assertEquals("已击沉两艘", String(decoded2, 4, decoded2.size - 4, Charsets.UTF_8))
    }

    @Test
    fun decodeCompressedMatroskaBlockAppliesOrderedHeaderStripAndZlib() {
        val header = byteArrayOf(0x83.toByte(), 0x00, 0x10, 0x00)
        val rawText = "太空船启动".toByteArray(Charsets.UTF_8)
        val strippedPrefix = "0,0,Default,,0,0,0,,".toByteArray(Charsets.UTF_8)
        val compressed = zlibCompress(rawText)

        // Decode order: zlib inflate first, then prepend header-stripped prefix.
        val decoded = FastStartMatroskaExtractor.decodeCompressedMatroskaBlock(
            header + compressed,
            listOf(
                FastStartMatroskaExtractor.MkvFrameDecoder.Zlib,
                FastStartMatroskaExtractor.MkvFrameDecoder.HeaderStrip(strippedPrefix),
            ),
        )
        assertEquals(
            "0,0,Default,,0,0,0,,太空船启动",
            String(decoded, 4, decoded.size - 4, Charsets.UTF_8),
        )
    }

    @Test
    fun decodeCompressedMatroskaBlockHandlesXiphAndFixedLacedZlibFrames() {
        val f1 = zlibCompress("第一句字幕".toByteArray(Charsets.UTF_8))
        val f2 = zlibCompress("第二句字幕".toByteArray(Charsets.UTF_8))
        // Xiph lacing (flags = 0x02)
        val rawXiph = byteArrayOf(0x83.toByte(), 0x00, 0x00, 0x02, 0x01, f1.size.toByte()) + f1 + f2
        val decodedXiph = FastStartMatroskaExtractor.decodeCompressedMatroskaBlock(
            rawXiph,
            listOf(FastStartMatroskaExtractor.MkvFrameDecoder.Zlib),
        )
        val expectedF1 = "第一句字幕".toByteArray(Charsets.UTF_8)
        val expectedF2 = "第二句字幕".toByteArray(Charsets.UTF_8)
        val expectedXiph = byteArrayOf(0x83.toByte(), 0x00, 0x00, 0x02, 0x01, expectedF1.size.toByte()) +
            expectedF1 + expectedF2
        assertArrayEquals(expectedXiph, decodedXiph)

        // Fixed-size lacing (flags = 0x04) with two identically sized compressed frames
        val same = zlibCompress("收到".toByteArray(Charsets.UTF_8))
        val rawFixed = byteArrayOf(0x83.toByte(), 0x00, 0x00, 0x04, 0x01) + same + same
        val decodedFixed = FastStartMatroskaExtractor.decodeCompressedMatroskaBlock(
            rawFixed,
            listOf(FastStartMatroskaExtractor.MkvFrameDecoder.Zlib),
        )
        val plain = "收到".toByteArray(Charsets.UTF_8)
        val expectedFixed = byteArrayOf(0x83.toByte(), 0x00, 0x00, 0x02, 0x01, plain.size.toByte()) + plain + plain
        assertArrayEquals(expectedFixed, decodedFixed)
    }

    @Test
    fun decodeCompressedMatroskaBlockFallsBackGracefullyOnMalformedBytes() {
        val raw = byteArrayOf(0x83.toByte(), 0x00, 0x00, 0x00) + "plain fallback".toByteArray(Charsets.UTF_8)
        val decoded = FastStartMatroskaExtractor.decodeCompressedMatroskaBlock(
            raw,
            listOf(FastStartMatroskaExtractor.MkvFrameDecoder.Zlib),
        )
        assertArrayEquals(raw, decoded)
    }

    @Test
    fun cinemaSubtitleParserFactoryNormalizesGb18030Utf16AndStripsAssDrawings() {
        val capturedPayloads = mutableListOf<String>()
        var capturedInitHeader: String? = null
        val stubFactory = object : SubtitleParser.Factory {
            override fun supportsFormat(format: Format) = true
            override fun getCueReplacementBehavior(format: Format) = Format.CUE_REPLACEMENT_BEHAVIOR_MERGE
            override fun create(format: Format): SubtitleParser {
                if (format.initializationData.size >= 2) {
                    capturedInitHeader = String(format.initializationData[1], Charsets.UTF_8)
                }
                return object : SubtitleParser {
                    override fun getCueReplacementBehavior() = Format.CUE_REPLACEMENT_BEHAVIOR_MERGE
                    override fun parse(
                        data: ByteArray,
                        offset: Int,
                        length: Int,
                        outputOptions: SubtitleParser.OutputOptions,
                        output: androidx.media3.common.util.Consumer<CuesWithTiming>,
                    ) {
                        capturedPayloads += String(data, offset, length, Charsets.UTF_8)
                    }
                }
            }
        }
        val factory = CinemaSubtitleParserFactory(stubFactory)

        // 1. SubRip with Matroska 32-byte ASCII prefix + GB18030 payload (short 7-char cue, no language hint).
        val srtPrefix = "1\n00:00:00,000 --> 00:00:02,000\n".toByteArray(Charsets.US_ASCII)
        val gbBody = "欢迎回到太空船".toByteArray(Charset.forName("GB18030"))
        val srtParser = factory.create(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build())
        srtParser.parse(srtPrefix + gbBody, 0, srtPrefix.size + gbBody.size, SubtitleParser.OutputOptions.allCues()) {}
        assertEquals("1\n00:00:00,000 --> 00:00:02,000\n欢迎回到太空船", capturedPayloads.last())

        // 2. SubRip with Matroska 32-byte ASCII prefix + UTF-16LE BOM payload.
        val utf16Body = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "双语测试".toByteArray(Charsets.UTF_16LE)
        srtParser.parse(srtPrefix + utf16Body, 0, srtPrefix.size + utf16Body.size, SubtitleParser.OutputOptions.allCues()) {}
        assertEquals("1\n00:00:00,000 --> 00:00:02,000\n双语测试", capturedPayloads.last())

        // 3. ASS with GB18030 CodecPrivate header + vector drawing line (dropped) + mixed line (cleaned).
        val gbHeader = "[Script Info]\nTitle: 简体字幕\n".toByteArray(Charset.forName("GB18030"))
        val ssaFormat = Format.Builder()
            .setSampleMimeType(MimeTypes.TEXT_SSA)
            .setInitializationData(listOf("Format: Start, End, Text".toByteArray(Charsets.UTF_8), gbHeader))
            .build()
        val ssaParser = factory.create(ssaFormat)
        assertTrue(capturedInitHeader!!.contains("简体字幕"))

        val ssaPrefix = "Dialogue: 0:00:00:00,0:00:02:00,".toByteArray(Charsets.US_ASCII)
        val countBeforeDrawing = capturedPayloads.size
        val drawingOnly = "0,0,OP,,0,0,0,,{\\an7\\p1}m 0 0 l 100 0 100 100{\\p0}".toByteArray(Charsets.UTF_8)
        ssaParser.parse(ssaPrefix + drawingOnly, 0, ssaPrefix.size + drawingOnly.size, SubtitleParser.OutputOptions.allCues()) {}
        assertEquals("Drawing-only ASS cue should be skipped", countBeforeDrawing, capturedPayloads.size)

        val mixed = "0,0,Default,,0,0,0,,{\\p1}m 0 0{\\p0\\an8}西罗大人".toByteArray(Charsets.UTF_8)
        ssaParser.parse(ssaPrefix + mixed, 0, ssaPrefix.size + mixed.size, SubtitleParser.OutputOptions.allCues()) {}
        assertEquals("Dialogue: 0:00:00:00,0:00:02:00,0,0,Default,,0,0,0,,{\\an8}西罗大人", capturedPayloads.last())
    }

    private fun zlibCompress(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}
