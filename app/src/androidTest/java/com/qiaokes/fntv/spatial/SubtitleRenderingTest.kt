package com.qiaokes.fntv.spatial

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.SubtitleParser
import androidx.test.platform.app.InstrumentationRegistry
import com.qiaokes.fntv.spatial.data.local.ConfigStore
import com.qiaokes.fntv.spatial.domain.model.SubtitleSettings
import com.qiaokes.fntv.spatial.ui.player.SubtitleBitmapFactory
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.CinemaSubtitleParserFactory
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.EmbeddedSubtitleRequest
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.compositeBitmapCue
import java.io.ByteArrayOutputStream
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
}
