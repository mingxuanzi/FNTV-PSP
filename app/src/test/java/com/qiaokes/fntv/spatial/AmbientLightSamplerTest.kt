package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.domain.model.StereoMode
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.AmbientLightSampler
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.ScreenLight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AmbientLightSamplerTest {
    private fun frame(color: (Int, Int) -> Int): ByteArray {
        val pixels = ByteArray(32 * 18 * 4)
        for (y in 0 until 18) {
            for (x in 0 until 32) {
                val rgb = color(x, y)
                val i = (y * 32 + x) * 4
                pixels[i] = (rgb shr 16).toByte()
                pixels[i + 1] = (rgb shr 8).toByte()
                pixels[i + 2] = rgb.toByte()
                pixels[i + 3] = 0xff.toByte()
            }
        }
        return pixels
    }

    @Test
    fun leftAndRightColorsFollowEachEyeEvenWithBlackBars() {
        for (layout in listOf(StereoMode.MONO, StereoMode.SIDE_BY_SIDE)) {
            val eyeWidth = if (layout == StereoMode.MONO) 32 else 16
            val sample = AmbientLightSampler(32, 18).sample(frame { x, y ->
                when {
                    y !in 3..14 -> 0
                    x % eyeWidth < eyeWidth / 2 -> 0xff0000
                    else -> 0x0000ff
                }
            }, layout)
            assertTrue(sample.left.r > 4f * sample.left.b)
            assertTrue(sample.right.b > 4f * sample.right.r)
            assertEquals(sample.left.r, sample.right.b, 0.001f)
        }
    }

    @Test
    fun ouReadbackStartsAtBottomAndPreservesSceneAnalysis() {
        val sampler = AmbientLightSampler(32, 18)
        val sample = sampler.sample(frame { _, y ->
            if (y % 9 < 4) 0x00ff00 else 0xff0000
        }, StereoMode.TOP_AND_DOWN)
        assertTrue(sample.bottom.g > 3f * sample.bottom.r)
        assertTrue(sample.top.r > 3f * sample.top.g)
        assertEquals(0.7152f, sampler.luma.first(), 0.0001f)
        assertEquals(0.2126f, sampler.luma.last(), 0.0001f)
        assertTrue(sampler.saturation.all { it == 1f })
    }

    @Test
    fun fadesWithoutFlashingOrLeavingAGlowOnBlack() {
        val sampler = AmbientLightSampler(32, 18)
        val black = frame { _, _ -> 0 }
        val white = frame { _, _ -> 0xffffff }
        fun next(pixels: ByteArray) = sampler.sample(pixels, StereoMode.MONO).bottom.opacity(1f)
        assertEquals(0f, next(black), 0f)
        val flash = next(white)
        assertTrue(flash > 0f && flash < next(white))
        val fading = next(black)
        assertTrue(fading > 0f)
        repeat(12) { next(black) }
        assertEquals(0f, next(black), 0f)
    }

    @Test
    fun intensityFollowsBrightnessAndIsCapped() {
        val midtone = ScreenLight(0.45f, 0.36f, 0.6f)
        assertTrue(midtone.opacity(0.65f) < midtone.opacity(1f))
        assertEquals(0.32f, ScreenLight(1f, 1f, 1f).opacity(1.6f), 0.0001f)
        assertEquals(0f, ScreenLight(0.02f, 0.02f, 0.02f).opacity(1.6f), 0f)
    }
}
