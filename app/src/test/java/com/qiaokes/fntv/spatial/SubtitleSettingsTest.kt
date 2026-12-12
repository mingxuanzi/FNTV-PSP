package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.domain.model.SubtitleCue
import com.qiaokes.fntv.spatial.domain.model.SubtitleSettings
import com.qiaokes.fntv.spatial.domain.usecase.SubtitleParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleSettingsTest {
    @Test
    fun defaultsAreNearTheBottomAndInSync() {
        val settings = SubtitleSettings()
        assertEquals(2, settings.heightPercent)
        assertEquals(100, settings.fontSizePercent)
        assertEquals(1f, settings.fontScale)
        assertEquals(-0.964f, settings.bottomNdc(0.2f), 0.00001f)
        assertEquals(1234L, settings.cueTimeMs(1234L))
    }

    @Test
    fun multiLineTextAndBitmapsFitThroughoutTheTravel() {
        for (height in listOf(0.04f, 0.25f, 1.1f, 1.98f)) {
            assertEquals(-1f, SubtitleSettings(0).bottomNdc(height), 0.00001f)
            assertEquals(0f, SubtitleSettings(50).bottomNdc(height) + height / 2, 0.00001f)
            assertEquals(1f, SubtitleSettings(100).bottomNdc(height) + height, 0.00001f)
            for (percent in 0..100) {
                val bottom = SubtitleSettings(percent).bottomNdc(height)
                assertTrue(bottom >= -1f && bottom + height <= 1.00001f)
            }
        }
    }

    @Test
    fun positiveDelayDoesNotShowFirstCueEarlyAndNegativeDelayPreviewsNextCue() {
        val cues = listOf(SubtitleCue(0, 500, "first"), SubtitleCue(1000, 1300, "second"))
        val late = SubtitleSettings(delayMs = 300)
        val early = SubtitleSettings(delayMs = -300)
        assertEquals("", SubtitleParser.cueAt(cues, late.cueTimeMs(299)))
        assertEquals("first", SubtitleParser.cueAt(cues, late.cueTimeMs(300)))
        assertEquals("first", SubtitleParser.cueAt(cues, late.cueTimeMs(750)))
        assertEquals("second", SubtitleParser.cueAt(cues, early.cueTimeMs(750)))
        assertEquals("", SubtitleParser.cueAt(cues, early.cueTimeMs(1001)))
    }

    @Test
    fun embeddedAndExternalClocksAgreeAfterSeeking() {
        for (delay in listOf(-10000, -100, 0, 100, 10000)) {
            val settings = SubtitleSettings(delayMs = delay)
            for (position in listOf(0L, 7_200_000L, 1_500L)) {
                assertEquals(settings.cueTimeMs(position) * 1000L, settings.cueTimeUs(position * 1000L))
            }
        }
    }

    @Test
    fun boundsProtectAllSliders() {
        assertEquals(SubtitleSettings(0, -10000), SubtitleSettings(-1, -12000).bounded())
        assertEquals(SubtitleSettings(100, 10000), SubtitleSettings(120, 11000).bounded())
        assertEquals(0.5f, SubtitleSettings(fontSizePercent = -1).bounded().fontScale)
        assertEquals(2f, SubtitleSettings(fontSizePercent = 250).bounded().fontScale)
    }

    @Test
    fun bitmapScalingKeepsTheCentreAndFitsBothLanguagesInEachEye() {
        val settings = SubtitleSettings(heightPercent = 100, delayMs = 350, fontSizePercent = 150)
        val normal = settings.bitmapBounds(position = 0.3f, width = 0.4f, height = 0.1f)
        assertEquals(0.2f, normal.left, 0.00001f)
        assertEquals(0.6f, normal.width, 0.00001f)
        assertEquals(0.15f, normal.height, 0.00001f)
        val wide = settings.bitmapBounds(0.15f, 0.8f, 0.1f, maxWidth = 0.92f)
        assertEquals(0.92f, wide.width, 0.00001f)
        assertEquals(0.115f, wide.height, 0.00001f)
        assertTrue(wide.left + wide.width <= 1f)
        assertEquals(1f, settings.bottomNdc(wide.height * 2) + wide.height * 2, 0.00001f)
        assertEquals(650L, settings.cueTimeMs(1000))
        val tall = settings.bitmapBounds(0f, 0.4f, 0.8f)
        assertEquals(1f, tall.height)
        assertEquals(0f, tall.left)
        assertEquals(0.5f, tall.width)
    }
}
