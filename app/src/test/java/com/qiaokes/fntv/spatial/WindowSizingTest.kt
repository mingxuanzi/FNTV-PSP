package com.qiaokes.fntv.spatial

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowSizingTest {
    @Test
    fun browseWindowPreservesFixed9By5Aspect() {
        val defaultSize = resolveBrowseWindowSize()
        assertEquals(1584f, defaultSize.width.value, 0.01f)
        assertEquals(880f, defaultSize.height.value, 0.01f)

        val small = resolveBrowseWindowSize(400.dp)
        assertEquals(792f, small.width.value, 0.01f)
        assertEquals(440f, small.height.value, 0.01f)

        val large = resolveBrowseWindowSize(3200.dp)
        assertEquals(9f / 5f, large.width.value / large.height.value, 0.01f)
        assertTrue(large.width.value <= 2700f)
        assertTrue(large.height.value <= 1800f)
    }

    @Test
    fun browseUiScaleTracksWindowSizeProportionally() {
        assertEquals(1.0f, computeBrowseUiScale(1584.dp, 880.dp), 0.001f)
        assertEquals(0.5f, computeBrowseUiScale(792.dp, 440.dp), 0.001f)
        assertEquals(1.5f, computeBrowseUiScale(2376.dp, 1320.dp), 0.001f)
    }

    @Test
    fun standard16By9PreservesExactAspect() {
        val size = resolvePlaybackWindowSize(16f / 9f)
        val ratio = size.width.value / size.height.value
        assertEquals(16f / 9f, ratio, 0.01f)
        assertTrue(size.width.value in 480f..2700f)
        assertTrue(size.height.value in 270f..1800f)
    }

    @Test
    fun cinemaUltrawidePreservesExactAspect() {
        val size = resolvePlaybackWindowSize(2.39f)
        val ratio = size.width.value / size.height.value
        assertEquals(2.39f, ratio, 0.01f)
        assertTrue(size.height.value >= 270f)
    }

    @Test
    fun portraitVideoClampsHeightAndPreservesAspect() {
        val size = resolvePlaybackWindowSize(9f / 16f)
        val ratio = size.width.value / size.height.value
        assertEquals(9f / 16f, ratio, 0.02f)
        assertTrue(size.height.value <= 1800f)
        assertTrue(size.width.value >= 480f)
    }

    @Test
    fun invalidAspectFallsBackTo16By9() {
        val nanSize = resolvePlaybackWindowSize(Float.NaN)
        val zeroSize = resolvePlaybackWindowSize(0f)
        assertEquals(16f / 9f, nanSize.width.value / nanSize.height.value, 0.01f)
        assertEquals(16f / 9f, zeroSize.width.value / zeroSize.height.value, 0.01f)
    }
}
