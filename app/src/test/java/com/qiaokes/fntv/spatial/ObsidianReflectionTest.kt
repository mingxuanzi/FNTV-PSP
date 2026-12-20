package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.domain.model.ImmersiveEnvironment
import com.qiaokes.fntv.spatial.domain.model.StereoMode
import com.qiaokes.fntv.spatial.ui.player.ReflectionFilter
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.AmbientLightSampler
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.ScreenRadiance
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ObsidianReflectionTest {
    private fun sample(layout: StereoMode, pixel: (Int, Int) -> Int): ScreenRadiance {
        val raw = ByteArray(32 * 18 * 4)
        for (y in 0 until 18) for (x in 0 until 32) {
            val color = pixel(x, y)
            val start = (y * 32 + x) * 4
            raw[start] = (color shr 16).toByte()
            raw[start + 1] = (color shr 8).toByte()
            raw[start + 2] = color.toByte()
        }
        val result = AmbientLightSampler(32, 18).sample(raw, layout).reflection!!
        raw.fill(0)
        return result
    }

    @Test
    fun foldsBothEyeLayoutsOnceWithoutBorrowingRendererMemory() {
        fun gradient(x: Int, y: Int): Int = ((x * 16) shl 16) or ((y * 28) shl 8)
        val mono = sample(StereoMode.MONO) { x, y -> gradient(x / 2, y / 2) }
        val sbs = sample(StereoMode.SIDE_BY_SIDE) { x, y -> gradient(x % 16, y / 2) }
        val ou = sample(StereoMode.TOP_AND_DOWN) { x, y -> gradient(x / 2, y % 9) }
        assertEquals(mono, sbs)
        assertEquals(mono, ou)
        assertTrue(mono.rgb.max() > .8f)
        val differentEyes = sample(StereoMode.SIDE_BY_SIDE) { x, _ -> if (x < 16) 0xff0000 else 0x0000ff }
        assertEquals(.5f, differentEyes.rgb[0], 0f)
        assertEquals(.5f, differentEyes.rgb[2], 0f)
    }

    @Test
    fun reflectanceHasSoftBlackEdgesFollowsColourAndSettlesOnPause() {
        val filter = ReflectionFilter()
        val source = sample(StereoMode.MONO) { x, y ->
            if (y >= 9) 0x00ff00 else if (x < 16) 0xff0000 else 0x0000ff
        }
        repeat(20) { filter.step(source) }
        assertTrue(filter.lit)
        assertFalse(filter.step(source))
        val bytes = ByteBuffer.allocate(ReflectionFilter.COLS * ReflectionFilter.ROWS * 4)
        filter.write(bytes)
        assertEquals(bytes.capacity(), bytes.position())
        fun at(x: Int, y: Int, c: Int): Int = bytes.get((y * ReflectionFilter.COLS + x) * 4 + c).toInt() and 255
        for (y in 0 until ReflectionFilter.ROWS) for (x in 0 until ReflectionFilter.COLS) {
            if (x == 0 || x == ReflectionFilter.COLS - 1 || y == 0 || y == ReflectionFilter.ROWS - 1) {
                for (c in 0..2) assertEquals(0, at(x, y, c))
            }
        }
        assertTrue(at(10, 13, 0) > 100)
        assertTrue(at(18, 13, 2) > 100)
        assertTrue(at(14, 6, 1) > at(14, 6, 0))
        val dark = sample(StereoMode.MONO) { _, _ -> 0 }
        repeat(20) { filter.step(dark) }
        assertFalse(filter.lit)
        filter.step(source)
        filter.reset()
        assertFalse(filter.lit)
        assertFalse(filter.step(dark))
    }

    @Test
    fun virtualScreenOnlyCoversTheFloorForEverySeatAndAspect() {
        val room = ImmersiveEnvironment.VOID_CINEMA
        val positions = ByteBuffer.allocate(ReflectionFilter.COLS * ReflectionFilter.ROWS * 12)
            .order(ByteOrder.nativeOrder())
        ReflectionFilter.positions(positions)
        positions.flip()
        while (positions.hasRemaining()) {
            val x = positions.float
            val y = positions.float
            assertEquals(0f, positions.float, 0f)
            for (aspect in listOf(.4f, 4f / 3f, 16f / 9f, 2.39f, 4f)) {
                val (width, height) = room.screen.fitVideoSize(aspect)
                val below = room.screen.centerY - height * y
                assertTrue(below > 0f)
                for (seat in room.seats) {
                    val t = seat.eyeY / (seat.eyeY + below)
                    val floorZ = seat.eyeZ + t * (room.screen.centerZ - seat.eyeZ)
                    val floorX = seat.eyeX + t * (x * width - seat.eyeX)
                    assertTrue(floorZ in -10.4f..15f && floorX in -22f..22f)
                }
            }
        }
    }
}
