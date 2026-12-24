package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.VideoPreroll
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPrerollTest {
    @Test
    fun waitsForUploadAndShortDecodeLeadOncePerSeek() {
        val gate = VideoPreroll()
        gate.reset()
        assertFalse(gate.ready(0, presented = false))
        assertFalse(gate.ready(20, presented = true))
        assertFalse(gate.ready(180, presented = false))
        assertTrue(gate.ready(190, presented = true))
        assertTrue(gate.ready(191, presented = false))
        gate.reset()
        assertFalse(gate.ready(200, presented = true))
        assertTrue(gate.ready(500, presented = false))
    }

    @Test
    fun onlySustainedLatenessRebuffersAndCooldownPreventsLoops() {
        val gate = VideoPreroll()
        gate.observe(0, 150_000)
        gate.observe(50, 20_000)
        gate.observe(100, 150_000)
        assertTrue(gate.ready(100, presented = true))
        gate.observe(200, 160_000)
        assertFalse(gate.ready(200, presented = true))
        assertTrue(gate.ready(450, presented = false))
        gate.observe(500, 160_000)
        gate.observe(650, 160_000)
        assertTrue(gate.ready(650, presented = true))
        gate.observe(2500, 160_000)
        gate.observe(2600, 160_000)
        assertFalse(gate.ready(2600, presented = true))
    }
}
