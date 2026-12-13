package com.qiaokes.fntv.spatial

import android.content.res.AssetManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES30
import android.opengl.GLES31
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthAccelerator
import com.qiaokes.fntv.spatial.domain.model.DepthModel
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthAnythingEstimator
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Da3AndSrBenchmarkTest {

    @Test
    fun verifyDepthAnything3OnRealHexagonHtpNpu() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val estimator = DepthAnythingEstimator(ctx, DepthModel.DA3_SMALL)
        try {
            val tInit0 = SystemClock.elapsedRealtime()
            val tel = estimator.initialize()
            val initMs = SystemClock.elapsedRealtime() - tInit0
            Log.i(TAG, "DA3 init result: accel=${tel.accelerator}, initMs=$initMs, warmupMs=${tel.inferenceMs}, err=${tel.error}")
            assertEquals("Expected Hexagon HTP NPU for DA3", DepthAccelerator.NPU_HTP, tel.accelerator)

            // Build a clear natural perspective scene:
            // - Top half: blue sky gradient (far background)
            // - Bottom half: perspective checkered ground plane receding to horizon (closer at bottom)
            // - Center-bottom foreground: crisp dark vertical pillar/person silhouette in near field
            val n = DepthAnythingEstimator.MODEL_SIZE
            val rgba = ByteArray(n * n * 4)
            for (y in 0 until n) {
                val fy = y.toFloat() / (n - 1) // 0=top (sky), 1=bottom (near ground)
                for (x in 0 until n) {
                    val fx = x.toFloat() / (n - 1)
                    val idx = (y * n + x) * 4
                    val r: Int
                    val g: Int
                    val b: Int
                    val inPersonHead = hypot(fx - 0.50f, fy - 0.48f) < 0.11f
                    val inPersonTorso = kotlin.math.abs(fx - 0.50f) < 0.16f && fy in 0.56f..0.98f
                    if (inPersonHead || inPersonTorso) {
                        // Near foreground person with facial/clothing shading
                        val shade = (90 + 80 * (1f - kotlin.math.abs(fx - 0.50f) * 4f)).toInt().coerceIn(40, 220)
                        r = if (inPersonHead) (shade + 35).coerceAtMost(240) else shade / 2
                        g = if (inPersonHead) shade else shade / 2
                        b = if (inPersonHead) (shade - 20).coerceAtLeast(20) else (shade * 0.7f).toInt()
                    } else if (fy < 0.42f) {
                        // Sky (very far)
                        r = (110 + fy * 160).toInt().coerceIn(0, 255)
                        g = (170 + fy * 100).toInt().coerceIn(0, 255)
                        b = 245
                    } else {
                        // Perspective road/floor receding to horizon at fy=0.42
                        val depthRow = (fy - 0.42f) / 0.58f
                        val tile = (((fx - 0.5f) / (depthRow + 0.08f) * 3f).toInt() + (1f / (depthRow + 0.08f)).toInt()) and 1
                        val base = if (tile == 0) 150 else 95
                        r = base
                        g = (base * 0.95f).toInt()
                        b = (base * 0.85f).toInt()
                    }
                    rgba[idx] = r.toByte()
                    rgba[idx + 1] = g.toByte()
                    rgba[idx + 2] = b.toByte()
                    rgba[idx + 3] = 255.toByte()
                }
            }

            val dstDepth = FloatArray(n * n)
            // Warm up 2 passes then average 8 passes for exact steady-state NPU latency
            assertTrue(estimator.estimate(rgba, dstDepth))
            assertTrue(estimator.estimate(rgba, dstDepth))
            val t0 = SystemClock.elapsedRealtimeNanos()
            repeat(8) { assertTrue(estimator.estimate(rgba, dstDepth)) }
            val avgTotalMs = (SystemClock.elapsedRealtimeNanos() - t0) / 8_000_000f

            fun meanBox(x0: Int, y0: Int, x1: Int, y1: Int): Float {
                var sum = 0.0
                var c = 0
                for (yy in y0..y1) {
                    for (xx in x0..x1) {
                        sum += dstDepth[yy * n + xx]
                        c++
                    }
                }
                return (sum / c.coerceAtLeast(1)).toFloat()
            }

            val skyDisp = meanBox(40, 20, 140, 90)
            val fgTorsoDisp = meanBox(220, 360, 298, 460)
            val nearFloorDisp = meanBox(40, 440, 130, 500)
            val farFloorDisp = meanBox(40, 230, 130, 265)
            Log.i(
                TAG,
                "DA3 HTP BENCHMARK: avgTotal=${"%.2f".format(avgTotalMs)}ms | " +
                    "disparity(larger=closer): sky=${"%.3f".format(skyDisp)}, " +
                    "farFloor=${"%.3f".format(farFloorDisp)}, nearFloor=${"%.3f".format(nearFloorDisp)}, " +
                    "fgPerson=${"%.3f".format(fgTorsoDisp)}",
            )
            assertTrue("Foreground person ($fgTorsoDisp) must have higher disparity than sky ($skyDisp)", fgTorsoDisp > skyDisp + 0.25f)
            assertTrue("Near floor ($nearFloorDisp) must have higher disparity than sky ($skyDisp)", nearFloorDisp > skyDisp + 0.15f)
        } finally {
            estimator.close()
        }
    }

    @Test
    fun verifyProductionArtCnnSrModelsOnAdreno840() {
        val appAssets = InstrumentationRegistry.getInstrumentation().targetContext.assets

        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        assertTrue(display != EGL14.EGL_NO_DISPLAY)
        val ver = IntArray(2)
        assertTrue(EGL14.eglInitialize(display, ver, 0, ver, 1))
        val cfgArr = arrayOfNulls<EGLConfig>(1)
        val numCfg = IntArray(1)
        EGL14.eglChooseConfig(
            display,
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RENDERABLE_TYPE, 0x0040,
                EGL14.EGL_NONE,
            ),
            0, cfgArr, 0, 1, numCfg, 0,
        )
        val eglCtx = EGL14.eglCreateContext(
            display, cfgArr[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                0x3100, 0x3103, // LOW priority
                EGL14.EGL_NONE,
            ),
            0,
        )
        val pbuf = EGL14.eglCreatePbufferSurface(
            display, cfgArr[0], intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0,
        )
        assertTrue(EGL14.eglMakeCurrent(display, pbuf, pbuf, eglCtx))

        try {
            data class ModelSpec(
                val name: String,
                val assets: AssetManager,
                val files: List<String>,
                val featScaleX: Int,
                val featScaleY: Int,
                val isArtCnn: Boolean,
            )

            val models = listOf(
                ModelSpec(
                    "FSRCNNX-8 (Zero-Stutter 720p/1080p->4K)",
                    appAssets,
                    listOf(
                        "shaders/sr/fsrcnnx8_0_feat.comp",
                        "shaders/sr/fsrcnnx8_1_map1.comp",
                        "shaders/sr/fsrcnnx8_2_map2.comp",
                        "shaders/sr/fsrcnnx8_3_map3.comp",
                        "shaders/sr/fsrcnnx8_4_map4.comp",
                        "shaders/sr/fsrcnnx8_5_res.comp",
                        "shaders/sr/fsrcnnx8_6_subconv.comp",
                    ),
                    featScaleX = 2, featScaleY = 1, isArtCnn = false,
                ),
            )

            // Build a 512x512 high-frequency ground-truth image (sharp diagonal edges, circles, fine lines)
            // and box-downsample 2x to 256x256 to measure real 2x reconstruction PSNR!
            val gtW = 512
            val gtH = 512
            val gtLuma = FloatArray(gtW * gtH)
            for (y in 0 until gtH) {
                for (x in 0 until gtW) {
                    val fx = x.toFloat() / gtW
                    val fy = y.toFloat() / gtH
                    val circle = if (hypot(fx - 0.5f, fy - 0.5f) < 0.25f) 0.82f else 0.18f
                    val diagLine = if (kotlin.math.abs((fx - 0.1f) * 1.4f - (fy - 0.15f)) < 0.012f) 0.92f else circle
                    val texture = (0.06f * sin(x * 0.45f) * cos(y * 0.35f))
                    gtLuma[y * gtW + x] = (diagLine + texture).coerceIn(0f, 1f)
                }
            }
            val lrW = gtW / 2
            val lrH = gtH / 2
            val lrBuf = ByteBuffer.allocateDirect(lrW * lrH * 4).order(ByteOrder.nativeOrder())
            for (y in 0 until lrH) {
                for (x in 0 until lrW) {
                    val avg = 0.25f * (
                        gtLuma[(y * 2) * gtW + (x * 2)] +
                            gtLuma[(y * 2) * gtW + (x * 2 + 1)] +
                            gtLuma[(y * 2 + 1) * gtW + (x * 2)] +
                            gtLuma[(y * 2 + 1) * gtW + (x * 2 + 1)]
                        )
                    val b = (avg * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                    lrBuf.put(b).put(128.toByte()).put(128.toByte()).put(255.toByte())
                }
            }
            lrBuf.rewind()

            for (spec in models) {
                val tComp0 = SystemClock.elapsedRealtime()
                val progs = IntArray(spec.files.size) { idx ->
                    val src = spec.assets.open(spec.files[idx]).bufferedReader().use { it.readText() }
                    compileCompute(src, spec.files[idx])
                }
                val compileMs = SystemClock.elapsedRealtime() - tComp0

                fun runModel(w: Int, h: Int, initBytes: ByteBuffer?, iters: Int): Pair<Float, ByteBuffer?> {
                    val texs = IntArray(5)
                    GLES30.glGenTextures(5, texs, 0)
                    val inTex = texs[0]
                    val featTex = texs[1]
                    val pingTex = texs[2]
                    val pongTex = texs[3]
                    val outTex = texs[4]

                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inTex)
                    GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, initBytes)
                    setTexParams(GLES30.GL_NEAREST)
                    allocTex(featTex, GLES30.GL_RGBA16F, w * spec.featScaleX, h * spec.featScaleY, GLES30.GL_NEAREST)
                    allocTex(pingTex, GLES30.GL_RGBA16F, w * spec.featScaleX, h * spec.featScaleY, GLES30.GL_NEAREST)
                    allocTex(pongTex, GLES30.GL_RGBA16F, w * spec.featScaleX, h * spec.featScaleY, GLES30.GL_NEAREST)
                    allocTex(outTex, GLES30.GL_RGBA8, w * 2, h * 2, GLES30.GL_LINEAR)

                    val gx = (w + 15) / 16
                    val gy = (h + 7) / 8
                    fun once() {
                        dispatch(progs[0], inTex, 0, featTex, GLES30.GL_RGBA16F, w, h, gx, gy)
                        dispatch(progs[1], featTex, 0, pingTex, GLES30.GL_RGBA16F, w, h, gx, gy)
                        dispatch(progs[2], pingTex, 0, pongTex, GLES30.GL_RGBA16F, w, h, gx, gy)
                        dispatch(progs[3], pongTex, 0, pingTex, GLES30.GL_RGBA16F, w, h, gx, gy)
                        dispatch(progs[4], pingTex, 0, pongTex, GLES30.GL_RGBA16F, w, h, gx, gy)
                        if (spec.isArtCnn) {
                            dispatch(progs[5], pongTex, 0, pingTex, GLES30.GL_RGBA16F, w, h, gx, gy)
                            dispatch(progs[6], pingTex, featTex, outTex, GLES30.GL_RGBA8, w, h, gx, gy)
                        } else {
                            dispatch(progs[5], pongTex, featTex, pingTex, GLES30.GL_RGBA16F, w, h, gx, gy)
                            dispatch(progs[6], pingTex, 0, outTex, GLES30.GL_RGBA8, w, h, gx, gy)
                        }
                    }

                    repeat(2) { once() }
                    GLES30.glFinish()
                    val t0 = SystemClock.elapsedRealtimeNanos()
                    repeat(iters) { once() }
                    GLES30.glFinish()
                    val ms = (SystemClock.elapsedRealtimeNanos() - t0) / (iters * 1_000_000f)
                    assertEquals("GL error in ${spec.name}", GLES30.GL_NO_ERROR, GLES30.glGetError())

                    var readback: ByteBuffer? = null
                    if (initBytes != null) {
                        val fboArr = IntArray(1)
                        GLES30.glGenFramebuffers(1, fboArr, 0)
                        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboArr[0])
                        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, outTex, 0)
                        readback = ByteBuffer.allocateDirect(w * 2 * h * 2 * 4).order(ByteOrder.nativeOrder())
                        GLES30.glReadPixels(0, 0, w * 2, h * 2, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readback)
                        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                        GLES30.glDeleteFramebuffers(1, fboArr, 0)
                    }
                    GLES30.glDeleteTextures(5, texs, 0)
                    return ms to readback
                }

                // 1. PSNR test on 256x256 -> 512x512 (ignoring 8px border)
                lrBuf.rewind()
                val (_, outBuf) = runModel(lrW, lrH, lrBuf, 1)
                var mse = 0.0
                var cnt = 0
                for (y in 8 until gtH - 8) {
                    for (x in 8 until gtW - 8) {
                        val pred = ((outBuf!!.get((y * gtW + x) * 4).toInt() and 0xFF) / 255.0)
                        val diff = pred - gtLuma[y * gtW + x]
                        mse += diff * diff
                        cnt++
                    }
                }
                val psnr = if (mse > 1e-12) 10.0 * (ln(1.0 / (mse / cnt)) / ln(10.0)) else 99.0

                // 2. Real Adreno 840 speed at 720p -> 1440p and 1080p -> 4K
                val (ms720, _) = runModel(1280, 720, null, 8)
                val (ms1080, _) = runModel(1920, 1080, null, 6)

                Log.i(
                    TAG,
                    "SR VERIFY [${spec.name}]: compile=${compileMs}ms | " +
                        "720p->2.5K=${"%.2f".format(ms720)}ms | 1080p->4K=${"%.2f".format(ms1080)}ms | " +
                        "PSNR=${"%.2f".format(psnr)}dB",
                )
                val minPsnr = if (spec.isArtCnn) 35.5 else 34.5
                assertTrue("Expected PSNR >= $minPsnr dB for ${spec.name}, got $psnr", psnr >= minPsnr)
                assertTrue("Expected 720p SR < 18ms, got ${ms720}ms", ms720 < 18.0f)
                assertTrue("Expected 1080p->4K fast SR < 20ms even warm, got ${ms1080}ms", ms1080 < 20.0f)
                progs.forEach { GLES30.glDeleteProgram(it) }
            }
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, pbuf)
            EGL14.eglDestroyContext(display, eglCtx)
            EGL14.eglTerminate(display)
        }
    }

    private fun dispatch(prog: Int, in0: Int, in1: Int, outImg: Int, outFmt: Int, w: Int, h: Int, gx: Int, gy: Int) {
        GLES30.glUseProgram(prog)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, in0)
        if (in1 != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, in1)
        }
        GLES31.glBindImageTexture(0, outImg, 0, false, 0, GLES31.GL_WRITE_ONLY, outFmt)
        GLES30.glUniform2i(GLES30.glGetUniformLocation(prog, "uInputSize"), w, h)
        GLES31.glDispatchCompute(gx, gy, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
    }

    private fun allocTex(id: Int, fmt: Int, w: Int, h: Int, filter: Int) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, fmt, w, h)
        setTexParams(filter)
    }

    private fun setTexParams(filter: Int) {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun compileCompute(src: String, label: String): Int {
        val cs = GLES30.glCreateShader(GLES31.GL_COMPUTE_SHADER)
        GLES30.glShaderSource(cs, src)
        GLES30.glCompileShader(cs)
        val st = IntArray(1)
        GLES30.glGetShaderiv(cs, GLES30.GL_COMPILE_STATUS, st, 0)
        check(st[0] != 0) { "Compile $label failed: ${GLES30.glGetShaderInfoLog(cs)}" }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, cs)
        GLES30.glLinkProgram(prog)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, st, 0)
        GLES30.glDeleteShader(cs)
        check(st[0] != 0) { "Link $label failed: ${GLES30.glGetProgramInfoLog(prog)}" }
        return prog
    }

    companion object {
        private const val TAG = "Da3SrBench"
    }
}
