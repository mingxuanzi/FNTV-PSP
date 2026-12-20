package com.qiaokes.fntv.spatial.ui.player

import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.VideoMaterial
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import com.pico.spatial.core.math.Color4
import com.qiaokes.fntv.spatial.domain.model.ProjectionMode
import com.qiaokes.fntv.spatial.domain.model.StereoMode
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.domain.model.VrProjectionType
import kotlin.math.min
import kotlin.math.roundToInt

internal data class VideoSpec(
    val mesh: MeshResource,
    val material: VideoMaterial,
    val stereo: Boolean,
)

internal fun PlayerUiState.effectiveFormat(): VideoFormat {
    val planFormat = plan?.format ?: VideoFormat.MONO_2D
    return if (format == VideoFormat.AUTO) planFormat else format
}

internal fun PlayerUiState.eyeAspect(): Float {
    val plan = plan
    val width = videoWidth.takeIf { it > 0 }
        ?: plan?.videoTracks?.getOrNull(plan.sourceIndex)?.width
        ?: 0
    val height = videoHeight.takeIf { it > 0 }
        ?: plan?.videoTracks?.getOrNull(plan.sourceIndex)?.height
        ?: 0
    val sourceAspect = if (width > 0 && height > 0) width.toFloat() / height.toFloat() else 16f / 9f
    if (ai2dTo3dActive) {
        return sourceAspect.takeIf { it.isFinite() && it > 0.1f } ?: (16f / 9f)
    }
    return when (effectiveFormat().stereo) {
        // Half-SBS / half-OU frames keep the full frame aspect for each eye;
        // only true full-SBS/full-OU frames need the 2x split.
        StereoMode.SIDE_BY_SIDE -> if (sourceAspect >= 2.4f) sourceAspect / 2f else sourceAspect
        StereoMode.TOP_AND_DOWN -> if (sourceAspect <= 1.0f) sourceAspect * 2f else sourceAspect
        else -> sourceAspect
    }.takeIf { it.isFinite() && it > 0.1f } ?: (16f / 9f)
}

internal fun VideoFormat.toDimensionMode(): VideoDimensionMode = when (stereo) {
    StereoMode.SIDE_BY_SIDE -> VideoDimensionMode.SIDE_BY_SIDE
    StereoMode.TOP_AND_DOWN -> VideoDimensionMode.TOP_AND_DOWN
    StereoMode.MULTIPLE_VIEW -> VideoDimensionMode.MULTIPLE_VIEW
    StereoMode.MONO -> VideoDimensionMode.MONO
}

/**
 * Computes optimal SurfaceRenderTexture dimensions for PICO's dual-4K Micro-OLED panels:
 * - Pure 2D / Native 3D + SR OFF: exact 1:1 native resolution up to 8K (8192x4320) — preserves
 *   DCI 4K (4096x2160), Full-SBS 4K (7680x2160), Full-OU 4K (3840x4320), and 8K 2D losslessly!
 * - Pure 2D / Native 3D + SR ON: only <=2K sources can be upscaled to the 3840x2160 box.
 * - AI 2D->3D active            : full crisp SBS up to 3840x1440 (1920px wide per eye, exact aspect).
 */
internal fun computeCinemaSurfaceSize(
    sourceWidth: Int,
    sourceHeight: Int,
    ai2dTo3dActive: Boolean,
    srMode: SuperResolutionMode,
): Pair<Int, Int> {
    val upscale = srMode.isEnabled && sourceWidth > 0 && sourceHeight > 0 &&
        !CinemaResolution.exceeds2K(sourceWidth, sourceHeight)
    val rawW = sourceWidth.takeIf { it > 0 } ?: 1920
    val rawH = sourceHeight.takeIf { it > 0 } ?: 1080
    val aspect = (rawW.toFloat() / rawH.toFloat()).coerceIn(0.4f, 4.0f)

    fun even(v: Int): Int = (v and 1.inv()).coerceAtLeast(2)

    if (ai2dTo3dActive) {
        // Target full 1920px wide per eye (3840 total SBS width) for crisp 3D on 4K Micro-OLED.
        val maxEyeW = 1920
        val maxEyeH = 1440
        val desiredEyeW = if (upscale) maxEyeW else rawW.coerceIn(640, maxEyeW)
        val scale = min(desiredEyeW.toFloat() / rawW.toFloat(), maxEyeH.toFloat() / rawH.toFloat())
            .let { if (upscale) min(maxEyeW.toFloat() / rawW.toFloat(), maxEyeH.toFloat() / rawH.toFloat()) else it }
        val eyeW = even((rawW * scale).roundToInt().coerceIn(640, maxEyeW))
        val eyeH = even((eyeW / aspect).roundToInt().coerceIn(360, maxEyeH))
        return (eyeW * 2) to eyeH
    }

    val maxNativeW = 8192
    val maxNativeH = 4320
    if (upscale) {
        // Upscale 720p/1080p/1440p sources to full 4K bounding box while preserving aspect ratio.
        val srMaxW = 3840
        val srMaxH = 2160
        val scale = min(srMaxW.toFloat() / rawW.toFloat(), srMaxH.toFloat() / rawH.toFloat())
            .coerceAtLeast(1f)
        val outW = even((rawW * scale).roundToInt().coerceIn(640, srMaxW))
        val outH = even((rawH * scale).roundToInt().coerceIn(360, srMaxH))
        return outW to outH
    }

    // Native lossless 1:1 up to full 8192x4320 (DCI 4K, Full-SBS 4K, Full-OU 4K, 8K).
    val downScale = min(1f, min(maxNativeW.toFloat() / rawW.toFloat(), maxNativeH.toFloat() / rawH.toFloat()))
    val outW = even((rawW * downScale).roundToInt().coerceIn(640, maxNativeW))
    val outH = even((rawH * downScale).roundToInt().coerceIn(360, maxNativeH))
    return outW to outH
}

/**
 * Computes native zero-copy SurfaceRenderTexture dimensions for VR180 / VR360
 * up to full 8K (8192x8192). SurfaceRenderTexture also auto-adapts to decoded
 * buffer changes without requiring recreation.
 */
internal fun computeVrDirectSurfaceSize(
    sourceWidth: Int,
    sourceHeight: Int,
): Pair<Int, Int> {
    val rawW = sourceWidth.takeIf { it > 0 } ?: 4096
    val rawH = sourceHeight.takeIf { it > 0 } ?: 2048
    val maxDim = 8192
    val scale = min(1f, min(maxDim.toFloat() / rawW.toFloat(), maxDim.toFloat() / rawH.toFloat()))
    val outW = ((rawW * scale).roundToInt() and 1.inv()).coerceIn(640, maxDim)
    val outH = ((rawH * scale).roundToInt() and 1.inv()).coerceIn(360, maxDim)
    return outW to outH
}

/**
 * Builds only the [MeshResource] for the Stage so FOV, distance, projection,
 * or scale changes can hot-swap the mesh via `setMesh(...)` without tearing
 * down the video surface or flickering playback.
 */
internal fun buildVideoMesh(state: PlayerUiState, flatPanel: Boolean = false): MeshResource {
    val format = state.effectiveFormat()
    val aspect = state.eyeAspect()
    val projection = if (flatPanel) ProjectionMode.FLAT else format.projection
    return when (projection) {
        ProjectionMode.FLAT -> {
            if (!flatPanel && state.cinemaMode) {
                CurvedScreenMeshFactory.createForEnvironment(
                    spec = state.immersiveEnvironment.screen,
                    aspect = aspect,
                )
            } else {
                val panelWidth = if (flatPanel) 1.6f else 2.8f * state.screenScale
                val panelHeight = (panelWidth / aspect).coerceIn(0.65f, 3.6f)
                MeshResource.createVideoPanel(panelWidth, panelHeight, 0.055f)
            }
        }
        ProjectionMode.VR180 -> when (state.vrProjection) {
            VrProjectionType.ERP -> SphereMeshFactory.createVr180Screen(
                radius = state.vrScreenDistance,
                fovDegrees = state.vrFov,
            )
            VrProjectionType.FISHEYE_180,
            VrProjectionType.FISHEYE_190,
            VrProjectionType.FISHEYE_200,
            -> SphereMeshFactory.createVr180Fisheye(
                radius = state.vrScreenDistance,
                fisheyeFovDegrees = state.vrProjection.fisheyeFovDegrees,
                displayFovDegrees = if (state.vrFov >= 179.5f) state.vrProjection.fisheyeFovDegrees else state.vrFov,
            )
        }
        ProjectionMode.VR360 -> SphereMeshFactory.createSphere(12f)
    }
}

/**
 * Builds the video surface for the immersive Full-Space Stage. Flat cinema
 * playback uses a giant scalable panel; VR180/VR360 use equirectangular or
 * fisheye hemisphere/sphere meshes.
 */
internal fun buildVideoSpec(state: PlayerUiState, flatPanel: Boolean = false): VideoSpec {
    val format = state.effectiveFormat()
    val projection = if (flatPanel) ProjectionMode.FLAT else format.projection
    val mesh = buildVideoMesh(state, flatPanel)
    val dimension = if (state.ai2dTo3dActive) {
        VideoDimensionMode.SIDE_BY_SIDE
    } else {
        format.toDimensionMode()
    }
    // The sphere/hemisphere is wound outward like PICO's SpatialVideo sample;
    // FRONT culling removes the outside faces and leaves the inside surface.
    // Flat panels keep BACK culling so their front face remains visible.
    val culling = if (projection == ProjectionMode.FLAT) {
        MaterialCullingMode.BACK
    } else {
        MaterialCullingMode.FRONT
    }
    val material = VideoMaterial(
        BlendingMode.OPAQUE,
        dimension,
        culling,
        Color4(0f, 0f, 0f, 1f),
    )
    return VideoSpec(
        mesh = mesh,
        material = material,
        stereo = state.ai2dTo3dActive || format.stereo != StereoMode.MONO,
    )
}
