package com.qiaokes.fntv.spatial

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.CueDecoder
import androidx.media3.extractor.text.SubtitleParser
import androidx.test.platform.app.InstrumentationRegistry
import com.qiaokes.fntv.spatial.data.local.ConfigStore
import com.qiaokes.fntv.spatial.domain.model.SubtitleSettings
import com.qiaokes.fntv.spatial.ui.player.SubtitleBitmapFactory
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.CinemaSubtitleParserFactory
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.EmbeddedSubtitleRequest
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.FastStartMatroskaExtractor
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.compositeBitmapCue
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class SubtitleRenderingTest {
    private val parser = CinemaSubtitleParserFactory().create(
        Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_PGS).build(),
    )

    private fun decode(data: ByteArray): List<Cue> {
        val cues = mutableListOf<Cue>()
        val padded = byteArrayOf(0, 0) + data + byteArrayOf(0)
        parser.parse(padded, 2, data.size, SubtitleParser.OutputOptions.allCues()) { cues.addAll(it.cues) }
        return cues
    }

    @Test
    fun twoPgsObjectsKeepTheirOwnPositionsAcrossFragmentsAndCompression() {
        // A 100x100 plane. References are in reading order, object data in reverse order.
        val sample = byteArrayOf(
            0x16, 0, 27, 0, 100, 0, 100, 0, 0, 0, 0, 0, 0, 2,
            0, 7, 0, 0, 0, 47, 0, 80, 0, 9, 0, 0, 0, 48, 0, 84,
            0x14, 0, 7, 0, 0, 1, -1, -128, -128, -1,
            0x15, 0, 13, 0, 9, 0, -64, 0, 0, 6, 0, 2, 0, 1, 1, 1,
            0x15, 0, 13, 0, 7, 0, -128, 0, 0, 8, 0, 4, 0, 1, 1, 1,
            0x15, 0, 6, 0, 7, 0, 64, 1, 1,
            -128, 0, 0,
        )
        val compressed = ByteArrayOutputStream().apply {
            DeflaterOutputStream(this).use { it.write(sample) }
        }.toByteArray()
        for (bytes in listOf(sample, compressed)) {
            val cues = decode(bytes)
            assertEquals(2, cues.size)
            val combined = checkNotNull(compositeBitmapCue(cues))
            val bitmap = checkNotNull(combined.bitmap)
            assertEquals(0.47f, combined.position)
            assertEquals(0.8f, combined.line)
            assertEquals(0.04f, combined.size)
            assertEquals(0.05f, combined.bitmapHeight)
            assertEquals(Color.WHITE, bitmap.getPixel(0, 0))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(0, 4))
            assertEquals(Color.WHITE, bitmap.getPixel(1, 4))
            assertSame(cues.first(), compositeBitmapCue(cues.take(1)))
        }
        assertNull(compositeBitmapCue(decode(byteArrayOf(-128, 0, 0))))
    }

    @Test
    fun sameLanguageAndReorderedSubtitlesUseTheSelectedTrack() {
        val formats = listOf("English", "SDR简英双语", "HDR简英双语").map {
            Format.Builder().setLanguage("en").setLabel(it).build()
        }
        val request = EmbeddedSubtitleRequest(true, 2, "en", "简英双语")
        assertEquals(2, request.match(formats))
        assertEquals(2, request.copy(preferredLabel = "").match(formats))
        assertEquals(1, request.copy(preferredLabel = "SDR简英双语").match(formats))
        assertNull(request.match(emptyList()))
    }

    @Test
    fun fontSizePersistsWithOtherSettingsAndResetsToDefault() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        // Isolate the test from the viewer's saved account and preferences.
        val prefs = "subtitle-test-${System.nanoTime()}"
        val context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int) = target.getSharedPreferences(prefs, mode)
        }
        try {
            val settings = SubtitleSettings(heightPercent = 27, delayMs = -300, fontSizePercent = 145)
            val store = ConfigStore(context)
            assertEquals(SubtitleSettings(), store.getSubtitleSettings())
            store.setSubtitleSettings(settings)
            assertEquals(settings, ConfigStore(context).getSubtitleSettings())
            store.setSubtitleSettings(SubtitleSettings())
            assertEquals(SubtitleSettings(), ConfigStore(context).getSubtitleSettings())
        } finally {
            target.deleteSharedPreferences(prefs)
        }
    }

    @Test
    fun bothLinesScaleOnTheGpuTextLayer() {
        val heights = listOf(0.5f, 1f, 2f).map { scale ->
            val bitmap = checkNotNull(SubtitleBitmapFactory.create("出发！\nLet's go!", scale))
            try {
                bitmap.height
            } finally {
                bitmap.recycle()
            }
        }
        assertTrue(heights[0] < heights[1] && heights[1] < heights[2])
    }

    @Test
    fun embeddedSubripAndSsaDecodeNonUtf8AndStripAssDrawings() {
        val factory = CinemaSubtitleParserFactory()

        val srtPrefix = "1\n00:00:00,000 --> 00:00:02,000\n".toByteArray(Charsets.US_ASCII)
        val gbPayload = "敌方太空盗贼舰船已击沉两艘".toByteArray(java.nio.charset.Charset.forName("GB18030"))
        val srtCues = mutableListOf<Cue>()
        factory.create(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build())
            .parse(srtPrefix + gbPayload, 0, srtPrefix.size + gbPayload.size, SubtitleParser.OutputOptions.allCues()) {
                srtCues.addAll(it.cues)
            }
        assertEquals("敌方太空盗贼舰船已击沉两艘", srtCues.single().text.toString())

        val ssaHeader = """
            [Script Info]
            ScriptType: v4.00+
            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Default,Arial,24,&H00FFFFFF,&H0000FFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,1,0,2,10,10,10,1
        """.trimIndent().toByteArray(java.nio.charset.Charset.forName("GB18030"))
        val ssaFormat = Format.Builder()
            .setSampleMimeType(MimeTypes.TEXT_SSA)
            .setInitializationData(
                listOf(
                    "Format: Start, End, ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text"
                        .toByteArray(Charsets.UTF_8),
                    ssaHeader,
                ),
            )
            .build()
        val ssaParser = factory.create(ssaFormat)
        val ssaPrefix = "Dialogue: 0:00:00:00,0:00:02:00,".toByteArray(Charsets.US_ASCII)
        val drawingOnly = "0,0,Default,,0,0,0,,{\\p1}m 0 0 l 100 0 100 100{\\p0}".toByteArray(Charsets.UTF_8)
        val drawingCues = mutableListOf<Cue>()
        ssaParser.parse(ssaPrefix + drawingOnly, 0, ssaPrefix.size + drawingOnly.size, SubtitleParser.OutputOptions.allCues()) {
            drawingCues.addAll(it.cues)
        }
        assertTrue(drawingCues.isEmpty())

        val mixedGb = "0,0,Default,,0,0,0,,{\\p1}m 0 0{\\p0\\an8}西罗大人".toByteArray(java.nio.charset.Charset.forName("GB18030"))
        val mixedCues = mutableListOf<Cue>()
        ssaParser.parse(ssaPrefix + mixedGb, 0, ssaPrefix.size + mixedGb.size, SubtitleParser.OutputOptions.allCues()) {
            mixedCues.addAll(it.cues)
        }
        assertEquals("西罗大人", mixedCues.single().text.toString())
    }

    @Test
    fun matroskaExtractorDecompressesZlibSubripAssCodecPrivateAndLegacySsaEndToEnd() {
        // 1. Exact S01E01.mkv default-algo (omitted ContentCompAlgo=0) zlib S_TEXT/UTF8 packets
        //    with embedded 0x00 bytes -> decoded cleanly through FastStartMatroskaExtractor + SubripParser.
        val pkt1 = hexBytes("78da011800e7ffe6958ce696b9e5a4aae7a9bae79b97e8b4bce888b0e888b9dae31174")
        val pkt2 = hexBytes("78da7bba7dd3d3f6ddcf36753ed9b1e445e70c0059a40ae0")
        val srtMkv = buildMkv(
            codecId = "S_TEXT/UTF8",
            contentEncodings = ebmlMaster(0x6D80, ebmlMaster(0x6240, ebmlMaster(0x5034, ByteArray(0)))),
            blocks = listOf(Triple(7237, 1042, pkt1), Triple(8279, 1293, pkt2)),
        )
        val srtSamples = extractSamples(srtMkv)
        assertEquals(2, srtSamples.size)
        val factory = CinemaSubtitleParserFactory()
        val srtParser = factory.create(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build())
        val cues = mutableListOf<Cue>()
        for (sample in srtSamples) {
            srtParser.parse(sample, 0, sample.size, SubtitleParser.OutputOptions.allCues()) { cues.addAll(it.cues) }
        }
        assertEquals(listOf("敌方太空盗贼舰船", "已击沉两艘"), cues.map { it.text.toString() })

        // 2. Explicit ContentCompAlgo=0 + scope=3 zlib-compressed ASS CodecPrivate + Block.
        val assHeader = (
            "[Script Info]\nScriptType: v4.00+\n[V4+ Styles]\n" +
                "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n" +
                "Style: Default,Arial,24,&H00FFFFFF,&H0000FFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,1,0,2,10,10,10,1\n"
            ).toByteArray(Charsets.UTF_8)
        val assMkv = buildMkv(
            codecId = "S_TEXT/SSA",
            codecPrivate = zlib(assHeader),
            contentEncodings = ebmlMaster(
                0x6D80,
                ebmlMaster(0x6240, ebmlUInt(0x5032, 3), ebmlMaster(0x5034, ebmlUInt(0x4254, 0))),
            ),
            blocks = listOf(Triple(1000, 2000, zlib("0,0,Default,,0,0,0,,太空船启动".toByteArray(Charsets.UTF_8)))),
        )
        val (assFormat, assSamples) = extractFormatAndSamples(assMkv)
        assertEquals(MimeTypes.TEXT_SSA, assFormat?.sampleMimeType)
        val assCues = mutableListOf<Cue>()
        factory.create(checkNotNull(assFormat))
            .parse(assSamples.single(), 0, assSamples.single().size, SubtitleParser.OutputOptions.allCues()) {
                assCues.addAll(it.cues)
            }
        assertEquals("太空船启动", assCues.single().text.toString())

        // 3. Default ExoPlayer transcoding path (flags = 0 -> SubtitleTranscodingTrackOutput -> APPLICATION_MEDIA3_CUES).
        val (transcodedFormat, transcodedSamples) = extractFormatAndSamples(srtMkv, flags = 0)
        assertEquals(MimeTypes.APPLICATION_MEDIA3_CUES, transcodedFormat?.sampleMimeType)
        assertEquals(2, transcodedSamples.size)
        val cueDecoder = CueDecoder()
        val decodedTexts = transcodedSamples.map { sample ->
            cueDecoder.decode(0L, sample, 0, sample.size).cues.joinToString("\n") { it.text.toString() }
        }
        assertEquals(listOf("敌方太空盗贼舰船", "已击沉两艘"), decodedTexts)
    }

    private fun extractSamples(mkv: ByteArray, flags: Int = MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA): List<ByteArray> =
        extractFormatAndSamples(mkv, flags).second

    private fun extractFormatAndSamples(
        mkv: ByteArray,
        flags: Int = MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
    ): Pair<Format?, List<ByteArray>> {
        var fmt: Format? = null
        val samples = mutableListOf<ByteArray>()
        val pending = ByteArrayOutputStream()
        val trackOutput = object : TrackOutput {
            override fun format(format: Format) { fmt = format }
            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                val buf = ByteArray(length)
                val read = input.read(buf, 0, length)
                if (read > 0) pending.write(buf, 0, read)
                return read
            }
            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                val buf = ByteArray(length)
                data.readBytes(buf, 0, length)
                pending.write(buf)
            }
            override fun sampleMetadata(
                timeUs: Long,
                flags: Int,
                size: Int,
                offset: Int,
                cryptoData: TrackOutput.CryptoData?,
            ) {
                samples += pending.toByteArray()
                pending.reset()
            }
        }
        val extractor = FastStartMatroskaExtractor(
            subtitleParserFactory = CinemaSubtitleParserFactory(),
            flags = flags,
        )
        extractor.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = trackOutput
            override fun endTracks() = Unit
            override fun seekMap(seekMap: SeekMap) = Unit
        })
        var cursor = 0
        val input = DefaultExtractorInput(
            DataReader { buf, off, len ->
                val rem = mkv.size - cursor
                if (rem <= 0) C.RESULT_END_OF_INPUT else {
                    val n = minOf(rem, len)
                    System.arraycopy(mkv, cursor, buf, off, n)
                    cursor += n
                    n
                }
            },
            0L,
            mkv.size.toLong(),
        )
        val pos = PositionHolder()
        while (extractor.read(input, pos) != Extractor.RESULT_END_OF_INPUT) Unit
        extractor.release()
        return fmt to samples
    }

    private fun buildMkv(
        codecId: String,
        codecPrivate: ByteArray? = null,
        contentEncodings: ByteArray = ByteArray(0),
        blocks: List<Triple<Int, Int, ByteArray>>,
    ): ByteArray {
        val ebml = ebmlMaster(0x1A45DFA3, ebmlStr(0x4282, "matroska"), ebmlUInt(0x4287, 4), ebmlUInt(0x4285, 2))
        val info = ebmlMaster(0x1549A966, ebmlUInt(0x2AD7B1, 1_000_000L))
        val parts = mutableListOf(ebmlUInt(0xD7, 3), ebmlUInt(0x83, 17), ebmlStr(0x86, codecId))
        if (codecPrivate != null) parts += ebmlEl(0x63A2, codecPrivate)
        if (contentEncodings.isNotEmpty()) parts += contentEncodings
        val tracks = ebmlMaster(0x1654AE6B, ebmlMaster(0xAE, *parts.toTypedArray()))
        val clusterParts = mutableListOf(ebmlUInt(0xE7, 0))
        for ((pts, dur, payload) in blocks) {
            val block = byteArrayOf(0x83.toByte(), ((pts shr 8) and 0xFF).toByte(), (pts and 0xFF).toByte(), 0) + payload
            clusterParts += ebmlMaster(0xA0, ebmlEl(0xA1, block), ebmlUInt(0x9B, dur.toLong()))
        }
        return ebml + ebmlMaster(0x18538067, info, tracks, ebmlMaster(0x1F43B675, *clusterParts.toTypedArray()))
    }

    private fun ebmlMaster(id: Int, vararg children: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (c in children) out.write(c)
        return ebmlEl(id, out.toByteArray())
    }

    private fun ebmlStr(id: Int, v: String) = ebmlEl(id, v.toByteArray(Charsets.UTF_8))

    private fun ebmlUInt(id: Int, v: Long): ByteArray = ebmlEl(
        id,
        when {
            v <= 0xFFL -> byteArrayOf(v.toByte())
            v <= 0xFFFFL -> byteArrayOf((v shr 8).toByte(), v.toByte())
            v <= 0xFFFFFFL -> byteArrayOf((v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
            else -> byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        },
    )

    private fun ebmlEl(id: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        when {
            id <= 0xFF -> out.write(id)
            id <= 0xFFFF -> { out.write((id shr 8) and 0xFF); out.write(id and 0xFF) }
            id <= 0xFFFFFF -> { out.write((id shr 16) and 0xFF); out.write((id shr 8) and 0xFF); out.write(id and 0xFF) }
            else -> {
                out.write((id shr 24) and 0xFF); out.write((id shr 16) and 0xFF)
                out.write((id shr 8) and 0xFF); out.write(id and 0xFF)
            }
        }
        when {
            payload.size < 0x7F -> out.write(0x80 or payload.size)
            payload.size < 0x3FFF -> { out.write(0x40 or ((payload.size shr 8) and 0x3F)); out.write(payload.size and 0xFF) }
            else -> {
                out.write(0x20 or ((payload.size shr 16) and 0x1F))
                out.write((payload.size shr 8) and 0xFF)
                out.write(payload.size and 0xFF)
            }
        }
        out.write(payload)
        return out.toByteArray()
    }

    private fun zlib(input: ByteArray): ByteArray {
        val d = Deflater(Deflater.BEST_COMPRESSION)
        try {
            d.setInput(input); d.finish()
            val out = ByteArrayOutputStream(); val buf = ByteArray(512)
            while (!d.finished()) { val n = d.deflate(buf); if (n > 0) out.write(buf, 0, n) }
            return out.toByteArray()
        } finally { d.end() }
    }

    private fun hexBytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
