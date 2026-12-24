package com.qiaokes.fntv.spatial

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.VideoDecoderOutputBuffer
import com.qiaokes.fntv.spatial.platform.DeviceCodecCapabilities
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.SoftwareVp9ClockGovernor
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.YuvColorMatrix
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.computeNextPresentMonoNs
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.computeYuvPlaneUvBounds
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.isSoftwareVp9SafeFormat
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.selectSoftwareVp9ThreadCount
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.selectYuvColorMatrix
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.supportsParallelVp9
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoftwareVp9PlaybackTest {
    @Test
    fun parallelDecoderOnlyHandlesUnsupportedEightBit420Vp9() {
        val source = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_VP9)
            .setWidth(4320)
            .setHeight(2160)
            .setFrameRate(59.94f)
            .build()
        DeviceCodecCapabilities.testOverride = { _, w, _ -> w <= 4096 }
        try {
            assertTrue(supportsParallelVp9(source))
            assertTrue(supportsParallelVp9(source.buildUpon().setCodecs("vp09.00.51.08").build()))
            assertFalse(supportsParallelVp9(source.buildUpon().setWidth(4096).build()))
            assertFalse(supportsParallelVp9(source.buildUpon().setCodecs("vp09.01.51.08").build()))
            assertFalse(supportsParallelVp9(source.buildUpon().setCodecs("vp09.02.51.10").build()))
            assertFalse(supportsParallelVp9(source.buildUpon().setWidth(8192).setHeight(4096).build()))
            assertFalse(supportsParallelVp9(source.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).build()))
            assertFalse(supportsParallelVp9(source.buildUpon().setHeight(Format.NO_VALUE).build()))
        } finally {
            DeviceCodecCapabilities.testOverride = null
        }
    }

    @Test
    fun supportsSoftwareDirectDecodeAcceptsEightBitSdrVp9UpTo6k() {
        DeviceCodecCapabilities.softwareVp9AvailableOverride = { true }
        try {
            assertTrue(
                DeviceCodecCapabilities.supportsSoftwareDirectDecode(
                    codecName = "vp9",
                    width = 4320,
                    height = 2160,
                    bitDepth = 8,
                    hdrSource = false,
                    profile = "Profile 0",
                ),
            )
            assertTrue(
                DeviceCodecCapabilities.supportsSoftwareDirectDecode(
                    codecName = "vp9",
                    width = 5400,
                    height = 2700,
                    bitDepth = 8,
                    hdrSource = false,
                    profile = "Profile 0",
                ),
            )
        } finally {
            DeviceCodecCapabilities.softwareVp9AvailableOverride = null
        }
    }

    @Test
    fun supportsSoftwareDirectDecodeRejectsUnsupportedFormatsAndSizes() {
        DeviceCodecCapabilities.softwareVp9AvailableOverride = { true }
        try {
            // Too large (8K).
            assertFalse(
                DeviceCodecCapabilities.supportsSoftwareDirectDecode(
                    codecName = "vp9",
                    width = 8192,
                    height = 4096,
                    bitDepth = 8,
                    hdrSource = false,
                    profile = "Profile 0",
                ),
            )
            // Profile 2 / 10-bit / HDR.
            assertFalse(
                DeviceCodecCapabilities.supportsSoftwareDirectDecode(
                    codecName = "vp9",
                    width = 4320,
                    height = 2160,
                    bitDepth = 8,
                    hdrSource = false,
                    profile = "Profile 2",
                ),
            )
            assertFalse(
                DeviceCodecCapabilities.supportsSoftwareDirectDecode(
                    codecName = "vp9",
                    width = 4320,
                    height = 2160,
                    bitDepth = 10,
                    hdrSource = false,
                    profile = "Profile 0",
                ),
            )
            assertFalse(
                DeviceCodecCapabilities.supportsSoftwareDirectDecode(
                    codecName = "vp9",
                    width = 4320,
                    height = 2160,
                    bitDepth = 8,
                    hdrSource = true,
                    profile = "Profile 0",
                ),
            )
            // Other codecs must not route through SW VP9 direct decode.
            assertFalse(
                DeviceCodecCapabilities.supportsSoftwareDirectDecode(
                    codecName = "h264",
                    width = 1920,
                    height = 1080,
                    bitDepth = 10,
                    hdrSource = false,
                    profile = "High 10",
                ),
            )
            assertFalse(
                DeviceCodecCapabilities.supportsSoftwareDirectDecode(
                    codecName = "hevc",
                    width = 8192,
                    height = 4096,
                    bitDepth = 10,
                    hdrSource = false,
                ),
            )
            assertFalse(
                DeviceCodecCapabilities.supportsSoftwareDirectDecode(
                    codecName = "av1",
                    width = 8192,
                    height = 4096,
                    bitDepth = 10,
                    hdrSource = false,
                ),
            )
        } finally {
            DeviceCodecCapabilities.softwareVp9AvailableOverride = null
        }

        // Unavailable library.
        DeviceCodecCapabilities.softwareVp9AvailableOverride = { false }
        try {
            assertFalse(
                DeviceCodecCapabilities.supportsSoftwareDirectDecode(
                    codecName = "vp9",
                    width = 4320,
                    height = 2160,
                    bitDepth = 8,
                    hdrSource = false,
                    profile = "Profile 0",
                ),
            )
        } finally {
            DeviceCodecCapabilities.softwareVp9AvailableOverride = null
        }
    }

    @Test
    fun isSoftwareVp9SafeFormatFiltersProfilesBitDepthHdrAndResolution() {
        val vp94320 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_VP9)
            .setCodecs("vp09.00.51.08")
            .setWidth(4320)
            .setHeight(2160)
            .build()
        assertTrue(isSoftwareVp9SafeFormat(vp94320))

        val vp95400 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_VP9)
            .setCodecs("vp09.00.52.08")
            .setWidth(5400)
            .setHeight(2700)
            .build()
        assertTrue(isSoftwareVp9SafeFormat(vp95400))

        val vp9Profile2 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_VP9)
            .setCodecs("vp09.02.51.10")
            .setWidth(4320)
            .setHeight(2160)
            .build()
        assertFalse(isSoftwareVp9SafeFormat(vp9Profile2))

        val vp9TenBit = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_VP9)
            .setWidth(4320)
            .setHeight(2160)
            .setColorInfo(ColorInfo.Builder().setLumaBitdepth(10).build())
            .build()
        assertFalse(isSoftwareVp9SafeFormat(vp9TenBit))

        val vp9Pq = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_VP9)
            .setWidth(4320)
            .setHeight(2160)
            .setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084).build())
            .build()
        assertFalse(isSoftwareVp9SafeFormat(vp9Pq))

        val vp9Hlg = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_VP9)
            .setWidth(4320)
            .setHeight(2160)
            .setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_HLG).build())
            .build()
        assertFalse(isSoftwareVp9SafeFormat(vp9Hlg))

        val h264 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setWidth(1920)
            .setHeight(1080)
            .build()
        assertFalse(isSoftwareVp9SafeFormat(h264))

        val hevc = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setWidth(4320)
            .setHeight(2160)
            .build()
        assertFalse(isSoftwareVp9SafeFormat(hevc))

        val vp98k = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_VP9)
            .setWidth(8192)
            .setHeight(4096)
            .build()
        assertFalse(isSoftwareVp9SafeFormat(vp98k))
    }

    @Test
    fun selectYuvColorMatrixChoosesAppropriateStandard() {
        assertEquals(
            YuvColorMatrix.BT709_LIMITED,
            selectYuvColorMatrix(VideoDecoderOutputBuffer.COLORSPACE_UNKNOWN, 4320, 2160),
        )
        assertEquals(
            YuvColorMatrix.BT709_LIMITED,
            selectYuvColorMatrix(VideoDecoderOutputBuffer.COLORSPACE_UNKNOWN, 1280, 720),
        )
        assertEquals(
            YuvColorMatrix.BT601_LIMITED,
            selectYuvColorMatrix(VideoDecoderOutputBuffer.COLORSPACE_UNKNOWN, 640, 480),
        )
        assertEquals(
            YuvColorMatrix.BT601_LIMITED,
            selectYuvColorMatrix(VideoDecoderOutputBuffer.COLORSPACE_BT601, 4320, 2160),
        )
        assertEquals(
            YuvColorMatrix.BT709_LIMITED,
            selectYuvColorMatrix(VideoDecoderOutputBuffer.COLORSPACE_BT709, 640, 480),
        )
        assertEquals(
            YuvColorMatrix.BT2020_LIMITED,
            selectYuvColorMatrix(VideoDecoderOutputBuffer.COLORSPACE_BT2020, 3840, 2160),
        )
    }

    @Test
    fun selectSoftwareVp9ThreadCountUsesUpToEightThreads() {
        assertEquals(4, selectSoftwareVp9ThreadCount(2))
        assertEquals(4, selectSoftwareVp9ThreadCount(4))
        assertEquals(6, selectSoftwareVp9ThreadCount(6))
        assertEquals(8, selectSoftwareVp9ThreadCount(8))
        assertEquals(8, selectSoftwareVp9ThreadCount(12))
    }

    @Test
    fun computeYuvPlaneUvBoundsClampsRightEdgeStridePadding() {
        val exact = computeYuvPlaneUvBounds(activeWidth = 4320, texWidth = 4320)
        assertEquals(1.0f, exact.first, 1e-6f)
        assertEquals(1.0f, exact.second, 1e-6f)

        val padded = computeYuvPlaneUvBounds(activeWidth = 4320, texWidth = 4416)
        assertEquals(4320f / 4416f, padded.first, 1e-6f)
        assertEquals(4319.5f / 4416f, padded.second, 1e-6f)
        assertTrue(padded.second < padded.first)
        assertTrue(padded.first < 1.0f)

        val empty = computeYuvPlaneUvBounds(activeWidth = 0, texWidth = 128)
        assertEquals(1.0f, empty.first, 1e-6f)
        assertEquals(1.0f, empty.second, 1e-6f)
    }

    @Test
    fun softwareVp9ClockGovernorGuardsTransientSpikesAndRelaxesSmoothly() {
        val governor = SoftwareVp9ClockGovernor()

        // Not started or no decoded frame enqueued yet passes raw position through.
        assertEquals(
            1_000_000L,
            governor.effectivePositionUs(1_000_000L, 10_000_000L, 900_000L, isStarted = false),
        )
        assertEquals(0L, governor.clockLagUs)
        assertEquals(
            1_000_000L,
            governor.effectivePositionUs(1_000_000L, 10_016_000L, C.TIME_UNSET, isStarted = true),
        )
        assertEquals(0L, governor.clockLagUs)

        // Steady 60 fps playback keeps clockLagUs at 0.
        assertEquals(
            1_000_000L,
            governor.effectivePositionUs(1_000_000L, 10_032_000L, 1_000_000L, isStarted = true),
        )
        assertEquals(
            1_016_683L,
            governor.effectivePositionUs(1_016_683L, 10_048_683L, 1_006_683L, isStarted = true),
        )
        assertEquals(0L, governor.clockLagUs)

        // 55ms spike expands cushion while keeping effective position strictly monotonic
        // (cannot fall back below previous effective position 1_016_683L).
        val spikedEff = governor.effectivePositionUs(1_055_000L, 10_103_683L, 1_000_000L, isStarted = true)
        assertEquals(1_016_684L, spikedEff)
        assertEquals(38_316L, governor.clockLagUs)

        // Further stall while decoded PTS stays frozen expands monotonically up to MAX_CLOCK_LAG_US.
        val moreStall = governor.effectivePositionUs(1_065_000L, 10_113_683L, 1_000_000L, isStarted = true)
        assertTrue(moreStall > spikedEff)
        val cappedEff = governor.effectivePositionUs(1_300_000L, 10_348_683L, 1_000_000L, isStarted = true)
        assertEquals(1_300_000L - SoftwareVp9ClockGovernor.MAX_CLOCK_LAG_US, cappedEff)
        assertEquals(SoftwareVp9ClockGovernor.MAX_CLOCK_LAG_US, governor.clockLagUs)

        // Once decoder catches up ahead of candidate effectivePos, cushion relaxes smoothly all the way to 0.
        var rawPos = 1_300_000L
        var elapsed = 10_348_683L
        var prevEff = cappedEff
        repeat(160) {
            rawPos += 50_000L
            elapsed += 50_000L
            val candidateEff = rawPos - governor.clockLagUs
            val nextEff = governor.effectivePositionUs(
                rawPositionUs = rawPos,
                elapsedRealtimeUs = elapsed,
                lastEnqueuedPtsUs = candidateEff + 15_000L,
                isStarted = true,
            )
            assertTrue("effectivePositionUs must advance monotonically", nextEff > prevEff)
            prevEff = nextEff
        }
        assertEquals(0L, governor.clockLagUs)
        assertEquals(rawPos, prevEff)

        // Backward jump and explicit reset immediately clear lag.
        governor.effectivePositionUs(rawPos + 60_000L, elapsed + 60_000L, rawPos, isStarted = true)
        assertTrue(governor.clockLagUs > 0L)
        assertEquals(
            500_000L,
            governor.effectivePositionUs(500_000L, elapsed + 80_000L, 500_000L, isStarted = true),
        )
        assertEquals(0L, governor.clockLagUs)

        governor.effectivePositionUs(560_000L, elapsed + 140_000L, 500_000L, isStarted = true)
        assertTrue(governor.clockLagUs > 0L)
        governor.reset()
        assertEquals(0L, governor.clockLagUs)
    }

    @Test
    fun computeNextPresentMonoNsPacesSteadyFramesAndDropsWaitOnDiscontinuityOrBacklog() {
        val now = 1_000_000_000L
        val frameUs = 16_683L // 59.94 fps
        val frameNs = 16_683_000L

        // First frame (C.TIME_UNSET) presents immediately.
        assertEquals(
            now,
            computeNextPresentMonoNs(
                ptsUs = 0L,
                lastPresentedPtsUs = C.TIME_UNSET,
                lastPresentedMonoNs = 0L,
                nowNs = now,
                playbackSpeed = 1.0f,
                queuedBehind = 0,
            ),
        )

        // Backward or large (>250ms) discontinuity presents immediately.
        assertEquals(
            now,
            computeNextPresentMonoNs(
                ptsUs = 100_000L,
                lastPresentedPtsUs = 100_000L,
                lastPresentedMonoNs = now - frameNs,
                nowNs = now,
                playbackSpeed = 1.0f,
                queuedBehind = 0,
            ),
        )
        assertEquals(
            now,
            computeNextPresentMonoNs(
                ptsUs = 500_000L,
                lastPresentedPtsUs = 100_000L,
                lastPresentedMonoNs = now - frameNs,
                nowNs = now,
                playbackSpeed = 1.0f,
                queuedBehind = 0,
            ),
        )

        // Steady 59.94 fps pacing at 1.0x.
        assertEquals(
            now + frameNs,
            computeNextPresentMonoNs(
                ptsUs = 100_000L + frameUs,
                lastPresentedPtsUs = 100_000L,
                lastPresentedMonoNs = now,
                nowNs = now,
                playbackSpeed = 1.0f,
                queuedBehind = 0,
            ),
        )

        // 2.0x speed halves the presentation delta.
        assertEquals(
            now + frameNs / 2L,
            computeNextPresentMonoNs(
                ptsUs = 100_000L + frameUs,
                lastPresentedPtsUs = 100_000L,
                lastPresentedMonoNs = now,
                nowNs = now,
                playbackSpeed = 2.0f,
                queuedBehind = 0,
            ),
        )

        // 0.5x speed doubles the presentation delta, clamped at +25ms above nowNs.
        assertEquals(
            now + 25_000_000L,
            computeNextPresentMonoNs(
                ptsUs = 100_000L + frameUs,
                lastPresentedPtsUs = 100_000L,
                lastPresentedMonoNs = now,
                nowNs = now,
                playbackSpeed = 0.5f,
                queuedBehind = 0,
            ),
        )

        // Late frame returns nowNs.
        assertEquals(
            now,
            computeNextPresentMonoNs(
                ptsUs = 100_000L + frameUs,
                lastPresentedPtsUs = 100_000L,
                lastPresentedMonoNs = now - 30_000_000L,
                nowNs = now,
                playbackSpeed = 1.0f,
                queuedBehind = 0,
            ),
        )

        // Backlog of >=2 queued frames skips pacing wait to catch up immediately.
        assertEquals(
            now,
            computeNextPresentMonoNs(
                ptsUs = 100_000L + frameUs,
                lastPresentedPtsUs = 100_000L,
                lastPresentedMonoNs = now,
                nowNs = now,
                playbackSpeed = 1.0f,
                queuedBehind = 2,
            ),
        )
    }
}
