package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import android.os.SystemClock

/**
 * Shared SLAM-breathing coordinator for Hexagon HTP V81.
 *
 * PICO OS 6's 6DoF head tracking (SLAM), hand tracking and spatial anchors share
 * the Hexagon CDSP domain. Enforcing a small idle cooldown between app NPU bursts
 * (used only by Depth Anything 3 2D-to-3D) keeps spatial window positioning 100%
 * rock-solid with zero jitter.
 */
internal object HtpInferenceLock {
    @Volatile
    var lastFinishedMs: Long = 0L

    fun isCoolingDown(minGapMs: Long): Boolean {
        val elapsed = SystemClock.elapsedRealtime() - lastFinishedMs
        return elapsed in 0 until minGapMs
    }

    fun markFinished() {
        lastFinishedMs = SystemClock.elapsedRealtime()
    }
}

enum class SrAccelerator(val displayName: String, val modelLabel: String) {
    UNINITIALIZED("未启动", "智能 4K 超分"),
    LOADING("编译 GPU 神经网络中", "GPU 神经网络"),
    GPU_ARTCNN_C4F16("Adreno GPU", "ArtCNN C4F16 2×"),
    GPU_ARTCNN_C4F16_DS("Adreno GPU", "ArtCNN C4F16-DS 2×"),
    GPU_FSRCNNX_8("Adreno GPU", "FSRCNNX-8 2×"),
    GPU_NATIVE_4K("Adreno GPU (原生 4K)", "原生 4K 细节精修"),
    FAILED("GPU 精修回退", "4K 细节精修"),
}

data class SrTelemetry(
    val accelerator: SrAccelerator = SrAccelerator.UNINITIALIZED,
    val inferenceMs: Float = 0f,
    val inputWidth: Int = 0,
    val inputHeight: Int = 0,
    val outputWidth: Int = 0,
    val outputHeight: Int = 0,
    val error: String? = null,
)
