package com.qiaokes.fntv.spatial

import android.hardware.DataSpace
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.NativeCinemaColorLut
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.ToneMapMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaSignalTest {
    private val pq = ToneMapMode.PQ_BT2020
    private val hlg = ToneMapMode.HLG_BT2020
    private val videoRange = DataSpace.STANDARD_BT2020 or DataSpace.RANGE_LIMITED

    @Test
    fun matchesTenBitVideoRangeAndTransfer() {
        // Captured SurfaceTexture dataSpace for a decoded 7680 x 4320 HDR10 frame.
        assertTrue(NativeCinemaColorLut.supportsLimitedYuv(0x11c60000, pq, 10))
        assertTrue(NativeCinemaColorLut.supportsLimitedYuv(videoRange or DataSpace.TRANSFER_HLG, hlg, 10))
        assertFalse(NativeCinemaColorLut.supportsLimitedYuv(videoRange or DataSpace.TRANSFER_HLG, pq, 10))
        assertFalse(NativeCinemaColorLut.supportsLimitedYuv(videoRange or DataSpace.TRANSFER_ST2084, hlg, 10))
    }

    @Test
    fun unknownOrDifferentDecoderOutputRetainsExternalRgbSampler() {
        for (depth in listOf(-1, 0, 8, 12)) {
            assertFalse(NativeCinemaColorLut.supportsLimitedYuv(0x11c60000, pq, depth))
        }
        for (space in listOf(
            0, DataSpace.DATASPACE_BT2020_PQ, DataSpace.DATASPACE_BT2020_HLG,
            DataSpace.DATASPACE_BT709, DataSpace.DATASPACE_SRGB, DataSpace.DATASPACE_BT2020,
            DataSpace.STANDARD_BT2020_CONSTANT_LUMINANCE or DataSpace.RANGE_LIMITED or DataSpace.TRANSFER_ST2084,
        )) {
            assertFalse(NativeCinemaColorLut.supportsLimitedYuv(space, pq, 10))
            assertFalse(NativeCinemaColorLut.supportsLimitedYuv(space, hlg, 10))
        }
        assertFalse(NativeCinemaColorLut.supportsLimitedYuv(0x11c60000, ToneMapMode.NONE, 10))
        assertFalse(NativeCinemaColorLut.supportsLimitedYuv(0x11c60000, ToneMapMode.SDR_BT2020, 10))
    }
}
