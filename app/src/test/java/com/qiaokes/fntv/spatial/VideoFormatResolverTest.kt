package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.data.repository.VideoFormatResolver
import com.qiaokes.fntv.spatial.domain.model.ProjectionMode
import com.qiaokes.fntv.spatial.domain.model.StereoMode
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.domain.model.VrProjectionType
import com.qiaokes.fntv.spatial.platform.DeviceCodecCapabilities
import com.qiaokes.fntv.spatial.ui.player.SphereMeshFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI

class VideoFormatResolverTest {
    @Test
    fun autoDetectsSideBySide() {
        val format = VideoFormatResolver.resolve(
            preferred = VideoFormat.AUTO,
            fileName = "movie.2025.hsbs.1080p.mkv",
            width = 3840,
            height = 1080,
            codecName = "hevc",
        )
        assertEquals(VideoFormat.SBS_3D, format)
        assertEquals(StereoMode.SIDE_BY_SIDE, format.stereo)
        assertEquals(ProjectionMode.FLAT, format.projection)
    }

    @Test
    fun autoDetectsTopBottomFromAspectRatio() {
        val format = VideoFormatResolver.resolve(
            preferred = VideoFormat.AUTO,
            fileName = "movie.mkv",
            width = 1920,
            height = 2160,
            codecName = "h264",
        )
        assertEquals(VideoFormat.TB_3D, format)
    }

    @Test
    fun autoDetectsVr180Stereo() {
        val format = VideoFormatResolver.resolve(
            preferred = VideoFormat.AUTO,
            fileName = "vr180_sbs_test.mp4",
            width = 4096,
            height = 2048,
            codecName = "hevc",
        )
        assertEquals(VideoFormat.VR180_3D, format)
        assertEquals(ProjectionMode.VR180, format.projection)
    }

    @Test
    fun autoDetectsVr360() {
        val format = VideoFormatResolver.resolve(
            preferred = VideoFormat.AUTO,
            fileName = "pano360.mp4",
            width = 8192,
            height = 4096,
            codecName = "hevc",
        )
        assertEquals(VideoFormat.VR360_2D, format)
    }

    @Test
    fun autoDetectsHalfOverUnderFromHouToken() {
        val format = VideoFormatResolver.resolve(
            preferred = VideoFormat.AUTO,
            fileName = "Thunderbolts.2025.3D.1080p.HOU.BDRip.mkv",
            width = 1920,
            height = 804,
            codecName = "h264",
        )
        assertEquals(VideoFormat.TB_3D, format)
    }

    @Test
    fun explicitChoiceWins() {
        val format = VideoFormatResolver.resolve(
            preferred = VideoFormat.MV_HEVC_3D,
            fileName = "plain.mp4",
            width = 1920,
            height = 1080,
            codecName = "hevc",
        )
        assertEquals(VideoFormat.MV_HEVC_3D, format)
        assertEquals(StereoMode.MULTIPLE_VIEW, format.stereo)
    }

    @Test
    fun detectsVr180ProjectionsFromFileName() {
        assertEquals(VrProjectionType.ERP, VideoFormatResolver.resolveVrProjection("SAMPLE-001_LR_180.mp4"))
        assertEquals(VrProjectionType.FISHEYE_200, VideoFormatResolver.resolveVrProjection("demo_8k_MKX200_LR.mp4"))
        assertEquals(VrProjectionType.FISHEYE_190, VideoFormatResolver.resolveVrProjection("clip_FISHEYE190_SBS.mp4"))
        assertEquals(VrProjectionType.FISHEYE_180, VideoFormatResolver.resolveVrProjection("canon_RF52_180_LR.mp4"))
    }

    @Test
    fun fisheyeUvMapsOpticalAxisAndCardinalEdges() {
        val halfFov = PI / 2.0
        val (cu, cv) = SphereMeshFactory.fisheyeUv(0.0, 0.0, halfFov)
        assertEquals(0.5f, cu, 1e-4f)
        assertEquals(0.5f, cv, 1e-4f)

        val (ru, rv) = SphereMeshFactory.fisheyeUv(halfFov, 0.0, halfFov)
        assertEquals(1.0f, ru, 1e-4f)
        assertEquals(0.5f, rv, 1e-4f)

        val (tu, tv) = SphereMeshFactory.fisheyeUv(halfFov, PI / 2.0, halfFov)
        assertEquals(0.5f, tu, 1e-4f)
        assertEquals(1.0f, tv, 1e-4f)

        val (lu, lv) = SphereMeshFactory.fisheyeUv(halfFov, PI, halfFov)
        assertEquals(0.0f, lu, 1e-4f)
        assertEquals(0.5f, lv, 1e-4f)

        val (bu, bv) = SphereMeshFactory.fisheyeUv(halfFov, 1.5 * PI, halfFov)
        assertEquals(0.5f, bu, 1e-4f)
        assertEquals(0.0f, bv, 1e-4f)
    }

    @Test
    fun normalizesCommonVideoCodecMimes() {
        assertEquals("video/hevc", DeviceCodecCapabilities.normalizeMimeType("hevc"))
        assertEquals("video/hevc", DeviceCodecCapabilities.normalizeMimeType("H.265"))
        assertEquals("video/avc", DeviceCodecCapabilities.normalizeMimeType("h264"))
        assertEquals("video/av01", DeviceCodecCapabilities.normalizeMimeType("av1"))
        assertEquals("video/x-vnd.on2.vp9", DeviceCodecCapabilities.normalizeMimeType("vp9"))
    }
}
