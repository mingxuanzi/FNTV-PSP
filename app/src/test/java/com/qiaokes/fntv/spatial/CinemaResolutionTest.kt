package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.domain.model.VideoTrack
import com.qiaokes.fntv.spatial.ui.player.CinemaResolution
import com.qiaokes.fntv.spatial.ui.player.PlayerUiState
import com.qiaokes.fntv.spatial.ui.player.computeCinemaSurfaceSize
import com.qiaokes.fntv.spatial.ui.player.superResolutionAvailable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaResolutionTest {
    private val smart = SuperResolutionMode.SMART
    private val off = SuperResolutionMode.OFF
    private val original = VideoTrack("video", "media", width = 3840, height = 2160)

    @Test
    fun keepsThe2KBoundaryAndRespectsRotation() {
        for ((w, h) in listOf(1920 to 1080, 2048 to 1080, 2560 to 1440, 1440 to 2560, 2560 to 1068)) {
            val resolution = CinemaResolution.resolve(null, w, h)
            assertTrue(PlayerUiState(videoWidth = w, videoHeight = h).superResolutionAvailable)
            assertEquals(smart, resolution.effectiveMode(smart))
            assertEquals(off, resolution.effectiveMode(off))
        }
        assertEquals(3840 to 2160, computeCinemaSurfaceSize(2560, 1440, false, smart))
    }

    @Test
    fun protectsNativeSizeForWidePortraitAndPackedStereo() {
        for ((w, h) in listOf(2562 to 1080, 2560 to 1442, 3440 to 1440, 2160 to 3840,
            3840 to 1080, 1920 to 2160, 3840 to 2160, 7680 to 4320)) {
            assertFalse(PlayerUiState(videoWidth = w, videoHeight = h).superResolutionAvailable)
            assertEquals(off, CinemaResolution.resolve(null, w, h).effectiveMode(smart))
            assertEquals(w to h, computeCinemaSurfaceSize(w, h, false, smart))
            assertEquals(computeCinemaSurfaceSize(w, h, true, off), computeCinemaSurfaceSize(w, h, true, smart))
        }
        assertTrue(CinemaResolution.exceeds2K(2561, 1440))
        assertTrue(CinemaResolution.exceeds2K(2560, 1441))
    }

    @Test
    fun aTranscodeOrDolbyDecoderCannotReenableUhdSuperResolution() {
        for ((w, h) in listOf(0 to 0, 1920 to 1080, 2560 to 1440)) {
            assertEquals(CinemaResolution.ABOVE_2K, CinemaResolution.resolve(original, w, h))
        }
        val hd = original.copy(width = 1920, height = 1080)
        assertEquals(CinemaResolution.UP_TO_2K, CinemaResolution.resolve(hd, 0, 0))
        assertEquals(CinemaResolution.ABOVE_2K, CinemaResolution.resolve(hd, 3840, 1608))
    }

    @Test
    fun waitsForRealDimensionsAndUsesUhdLabelsWhenMetadataIsMissing() {
        val unknown = original.copy(width = 0, height = 0)
        assertEquals(CinemaResolution.UNKNOWN, CinemaResolution.resolve(unknown, 0, 0))
        assertEquals(off, CinemaResolution.UNKNOWN.effectiveMode(smart))
        assertFalse(PlayerUiState().superResolutionAvailable)
        assertEquals(1920 to 1080, computeCinemaSurfaceSize(0, 0, false, smart))
        assertEquals(CinemaResolution.UP_TO_2K, CinemaResolution.resolve(unknown, 1920, 1080))
        for (quality in listOf("1080p", "2k", "1440", "1440 × 2160", "2160x1080", "FHD")) {
            val tagged = unknown.copy(resolutionType = quality)
            assertEquals(quality, CinemaResolution.UP_TO_2K, CinemaResolution.resolve(tagged, 1280, 720))
        }
        for (quality in listOf("4K", "2160p", "8k HDR", "4320P", "UHD", "UHD HDR", "2160", "4320", "3840 × 1608", "3440x1440")) {
            val tagged = unknown.copy(resolutionType = quality)
            assertEquals(quality, CinemaResolution.ABOVE_2K, CinemaResolution.resolve(tagged, 1280, 720))
        }
    }
}
