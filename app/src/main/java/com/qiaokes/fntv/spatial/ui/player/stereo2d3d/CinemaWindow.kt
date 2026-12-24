package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.DataSpace
import android.hardware.display.DisplayManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.util.Log
import android.view.Display
import android.view.Surface

/** The EGL tag and the transform applied by the shader must always travel together. */
internal enum class CinemaColor(val shader: Int, val label: String, val egl: Int, val space: Int) {
    SDR(0, "SDR", 0, 0),
    PQ(1, "BT.2020 PQ", 0x3340, DataSpace.DATASPACE_BT2020_PQ),
    HLG(2, "BT.2020 HLG", 0x3540, DataSpace.DATASPACE_BT2020_HLG),
    P3(3, "Display P3", 0x3490, DataSpace.DATASPACE_DISPLAY_P3),
}

internal data class CinemaCapabilities(val pq: Boolean, val hlg: Boolean, val p3: Boolean) {
    fun select(mode: ToneMapMode, depth: Int, frame: Int): CinemaColor {
        val limited = DataSpace.STANDARD_BT2020 or DataSpace.RANGE_LIMITED
        val full = DataSpace.STANDARD_BT2020 or DataSpace.RANGE_FULL
        val transfer = frame and (0x1f shl 22) // android/dataspace.h ADATASPACE_TRANSFER_MASK
        val primariesAndRange = frame xor transfer
        if (primariesAndRange != limited && primariesAndRange != full) return CinemaColor.SDR
        val wide = if (p3) CinemaColor.P3 else CinemaColor.SDR
        return when {
            depth == 10 && mode == ToneMapMode.PQ_BT2020 && transfer == DataSpace.TRANSFER_ST2084 ->
                if (pq) CinemaColor.PQ else wide
            depth == 10 && mode == ToneMapMode.HLG_BT2020 && transfer == DataSpace.TRANSFER_HLG ->
                if (hlg) CinemaColor.HLG else wide
            mode == ToneMapMode.SDR_BT2020 &&
                (transfer == DataSpace.TRANSFER_SMPTE_170M || transfer == DataSpace.TRANSFER_SRGB) -> wide
            else -> CinemaColor.SDR
        }
    }

    companion object {
        val SDR = CinemaCapabilities(false, false, false)

        fun read(context: Context, extensions: String): CinemaCapabilities {
            val display = context.getSystemService(DisplayManager::class.java)
                ?.getDisplay(Display.DEFAULT_DISPLAY) ?: return SDR
            val types = display.mode.supportedHdrTypes
            return CinemaCapabilities(
                Display.HdrCapabilities.HDR_TYPE_HDR10 in types && "EGL_EXT_gl_colorspace_bt2020_pq" in extensions,
                Display.HdrCapabilities.HDR_TYPE_HLG in types && "EGL_EXT_gl_colorspace_bt2020_hlg" in extensions,
                display.isWideColorGamut && "EGL_EXT_gl_colorspace_display_p3_passthrough" in extensions,
            )
        }
    }
}

/** Negotiates the producer only. Spatial's compositor and panel are downstream. */
internal object CinemaWindow {
    private const val TAG = "CinemaWindow"
    private const val COLORSPACE = 0x309d // EGL_GL_COLORSPACE_KHR
    private val nativeAvailable = runCatching { System.loadLibrary("cinema_output") }
        .onFailure { Log.w(TAG, "Native output probe unavailable", it) }.isSuccess

    private external fun createFlexibleContext(display: Long, pbuffer: Long, lowPriority: Boolean): Boolean
    private external fun bufferInfo(surface: Surface): Long

    fun useFlexibleContext(display: EGLDisplay, buffer: EGLSurface, extensions: String): Boolean {
        if (!nativeAvailable || "EGL_KHR_no_config_context" !in extensions) return false
        val low = "EGL_IMG_context_priority" in extensions
        return createFlexibleContext(display.nativeHandle, buffer.nativeHandle, low)
    }

    fun config(display: EGLDisplay, bits: Int): EGLConfig? {
        val alpha = if (bits == 10) 2 else 8
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, bits, EGL14.EGL_GREEN_SIZE, bits,
            EGL14.EGL_BLUE_SIZE, bits, EGL14.EGL_ALPHA_SIZE, alpha,
            EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT_KHR
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val value = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attrs, 0, null, 0, 0, value, 0) || value[0] == 0) return null
        val configs = arrayOfNulls<EGLConfig>(value[0])
        if (!EGL14.eglChooseConfig(display, attrs, 0, configs, 0, configs.size, value, 0)) return null
        // eglChooseConfig treats component sizes as minima. Do not accidentally select FP16 or MSAA.
        return configs.filterNotNull().firstOrNull { c ->
            fun exact(key: Int, expected: Int) =
                EGL14.eglGetConfigAttrib(display, c, key, value, 0) && value[0] == expected
            exact(EGL14.EGL_RED_SIZE, bits) && exact(EGL14.EGL_GREEN_SIZE, bits) &&
                exact(EGL14.EGL_BLUE_SIZE, bits) && exact(EGL14.EGL_ALPHA_SIZE, alpha) &&
                exact(EGL14.EGL_SAMPLES, 0)
        }
    }

    fun bind(
        display: EGLDisplay, config: EGLConfig, surface: Surface, color: CinemaColor,
        bits: Int, makeCurrent: (EGLSurface) -> Boolean, park: () -> Unit,
    ): EGLSurface? {
        val attrs = if (color == CinemaColor.SDR) intArrayOf(EGL14.EGL_NONE)
        else intArrayOf(COLORSPACE, color.egl, EGL14.EGL_NONE)
        val out = try {
            EGL14.eglCreateWindowSurface(display, config, surface, attrs, 0)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Window rejected ${bits}bpc $color", e)
            return null
        }
        if (out == EGL14.EGL_NO_SURFACE) {
            Log.w(TAG, "Window rejected ${bits}bpc $color egl=${EGL14.eglGetError().toString(16)}")
            return null
        }
        var accepted = false
        try {
            if (!makeCurrent(out)) return null
            // A previously bound offscreen FBO would give a false positive here.
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            val v = IntArray(1)
            fun read(key: Int): Int {
                GLES30.glGetIntegerv(key, v, 0)
                return v[0]
            }
            val r = read(GLES30.GL_RED_BITS)
            val g = read(GLES30.GL_GREEN_BITS)
            val b = read(GLES30.GL_BLUE_BITS)
            val a = read(GLES30.GL_ALPHA_BITS)
            val info = if (nativeAvailable) bufferInfo(surface) else -1L
            val format = (info shr 32).toInt()
            val space = info.toInt()
            val tagged = if (color == CinemaColor.SDR) {
                info == -1L || space == 0 || space == DataSpace.DATASPACE_SRGB
            } else {
                EGL14.eglQuerySurface(display, out, COLORSPACE, v, 0) && v[0] == color.egl && space == color.space
            }
            accepted = tagged && r == bits && g == bits && b == bits &&
                (bits == 8 || (a == 2 && format == PixelFormat.RGBA_1010102))
            Log.i(TAG, "target=$color rgba=$r/$g/$b/$a format=$format dataSpace=0x${space.toString(16)} accepted=$accepted")
            return if (accepted) out else null
        } finally {
            if (!accepted) {
                park()
                EGL14.eglDestroySurface(display, out)
            }
        }
    }
}
