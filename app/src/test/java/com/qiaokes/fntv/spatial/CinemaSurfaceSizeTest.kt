package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.data.repository.AnimeContentClassifier
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.ui.player.computeCinemaSurfaceSize
import com.qiaokes.fntv.spatial.ui.player.computeVrDirectSurfaceSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaSurfaceSizeTest {
    @Test
    fun native4kRemainsLossless3840x2160() {
        val (w, h) = computeCinemaSurfaceSize(
            sourceWidth = 3840,
            sourceHeight = 2160,
            ai2dTo3dActive = false,
            srMode = SuperResolutionMode.OFF,
        )
        assertEquals(3840, w)
        assertEquals(2160, h)
    }

    @Test
    fun wideCinema4kPreservesExactAspectWithoutDownscale() {
        val (w, h) = computeCinemaSurfaceSize(
            sourceWidth = 3840,
            sourceHeight = 1608,
            ai2dTo3dActive = false,
            srMode = SuperResolutionMode.OFF,
        )
        assertEquals(3840, w)
        assertEquals(1608, h)
    }

    @Test
    fun superResolutionUpscales1080pAnd720pToFull4k() {
        val (w1080, h1080) = computeCinemaSurfaceSize(
            sourceWidth = 1920,
            sourceHeight = 1080,
            ai2dTo3dActive = false,
            srMode = SuperResolutionMode.SMART,
        )
        assertEquals(3840, w1080)
        assertEquals(2160, h1080)

        val (w720, h720) = computeCinemaSurfaceSize(
            sourceWidth = 1280,
            sourceHeight = 720,
            ai2dTo3dActive = false,
            srMode = SuperResolutionMode.SMART,
        )
        assertEquals(3840, w720)
        assertEquals(2160, h720)
    }

    @Test
    fun legacySuperResolutionStoredValuesMigrateToSmart() {
        assertEquals(SuperResolutionMode.SMART, SuperResolutionMode.fromStored("CINEMA"))
        assertEquals(SuperResolutionMode.SMART, SuperResolutionMode.fromStored("ANIME"))
        assertEquals(SuperResolutionMode.SMART, SuperResolutionMode.fromStored("SMART"))
        assertEquals(SuperResolutionMode.OFF, SuperResolutionMode.fromStored("OFF"))
        assertEquals(SuperResolutionMode.OFF, SuperResolutionMode.fromStored(""))
    }

    @Test
    fun animeContentClassifierDistinguishesAnimeFromLiveAction() {
        assertTrue(
            AnimeContentClassifier.isLikelyAnime(
                ancestorName = "番剧",
                ancestorCategory = "TV",
                title = "葬送的芙莉莲",
                fileName = "Frieren.S01E01.1080p.mkv",
            ),
        )
        assertTrue(
            AnimeContentClassifier.isLikelyAnime(
                ancestorName = "电影",
                ancestorCategory = "Movie",
                title = "铃芽之旅",
                fileName = "[VCB-Studio] Suzume [Ma10p_1080p].mkv",
            ),
        )
        assertFalse(
            AnimeContentClassifier.isLikelyAnime(
                ancestorName = "电视剧",
                ancestorCategory = "TV",
                title = "示例剧集 A",
                fileName = "Sample.Drama.S01E01.720p.BluRay.x264.mkv",
            ),
        )
        assertFalse(
            AnimeContentClassifier.isLikelyAnime(
                ancestorName = "电视剧",
                ancestorCategory = "TV",
                title = "示例剧集 B",
                fileName = "Sample.Show.2023.S02E06.2160p.WEB-DL.DDP5.1.Atmos.DV.HDR.H.265.mkv",
            ),
        )
    }

    @Test
    fun ai2dTo3dUsesFullHdPerEyeSbsSurface() {
        val (w, h) = computeCinemaSurfaceSize(
            sourceWidth = 3840,
            sourceHeight = 2160,
            ai2dTo3dActive = true,
            srMode = SuperResolutionMode.OFF,
        )
        assertEquals(3840, w)
        assertEquals(1080, h)
    }

    @Test
    fun stereoPresetsAreMonotonicAndConservative() {
        assertEquals(0f, Stereo3DLevel.OFF.maxShift, 1e-6f)
        assertTrue(Stereo3DLevel.LIGHT.maxShift > 0f)
        assertTrue(Stereo3DLevel.STANDARD.maxShift > Stereo3DLevel.LIGHT.maxShift)
        assertTrue(Stereo3DLevel.STRONG.maxShift > Stereo3DLevel.STANDARD.maxShift)
        // Stay comfortably below the old jello-inducing 0.026 disparity shift.
        assertTrue(Stereo3DLevel.STRONG.maxShift <= 0.021f)
    }

    @Test
    fun dci4kFullSbs4kAnd8kRemainLossless() {
        assertEquals(
            4096 to 2160,
            computeCinemaSurfaceSize(4096, 2160, ai2dTo3dActive = false, srMode = SuperResolutionMode.OFF),
        )
        assertEquals(
            7680 to 2160,
            computeCinemaSurfaceSize(7680, 2160, ai2dTo3dActive = false, srMode = SuperResolutionMode.OFF),
        )
        assertEquals(
            3840 to 4320,
            computeCinemaSurfaceSize(3840, 4320, ai2dTo3dActive = false, srMode = SuperResolutionMode.OFF),
        )
        assertEquals(
            7680 to 4320,
            computeCinemaSurfaceSize(7680, 4320, ai2dTo3dActive = false, srMode = SuperResolutionMode.OFF),
        )
        // SR ON must never downscale >=4K sources either.
        assertEquals(
            4096 to 2160,
            computeCinemaSurfaceSize(4096, 2160, ai2dTo3dActive = false, srMode = SuperResolutionMode.SMART),
        )
    }

    @Test
    fun vrDirectSurfaceSizePreservesFull8k() {
        assertEquals(8192 to 4096, computeVrDirectSurfaceSize(8192, 4096))
        assertEquals(7680 to 3840, computeVrDirectSurfaceSize(7680, 3840))
        assertEquals(4096 to 2048, computeVrDirectSurfaceSize(4096, 2048))
    }
}
