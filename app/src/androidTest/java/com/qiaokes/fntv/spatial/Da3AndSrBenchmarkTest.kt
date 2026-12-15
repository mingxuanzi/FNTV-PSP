package com.qiaokes.fntv.spatial

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES30
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qiaokes.fntv.spatial.domain.model.DepthModel
import com.qiaokes.fntv.spatial.domain.model.SmartSrProfile
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthAccelerator
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthAnythingEstimator
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.GpuNeuralSrPipeline
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

            val n = DepthAnythingEstimator.MODEL_SIZE
            val rgba = ByteArray(n * n * 4)
            for (y in 0 until n) {
                val fy = y.toFloat() / (n - 1)
                for (x in 0 until n) {
                    val fx = x.toFloat() / (n - 1)
                    val idx = (y * n + x) * 4
                    val r: Int
                    val g: Int
                    val b: Int
                    val inPersonHead = hypot(fx - 0.50f, fy - 0.48f) < 0.11f
                    val inPersonTorso = abs(fx - 0.50f) < 0.16f && fy in 0.56f..0.98f
                    if (inPersonHead || inPersonTorso) {
                        val shade = (90 + 80 * (1f - abs(fx - 0.50f) * 4f)).toInt().coerceIn(40, 220)
                        r = if (inPersonHead) (shade + 35).coerceAtMost(240) else shade / 2
                        g = if (inPersonHead) shade else shade / 2
                        b = if (inPersonHead) (shade - 20).coerceAtLeast(20) else (shade * 0.7f).toInt()
                    } else if (fy < 0.42f) {
                        r = (110 + fy * 160).toInt().coerceIn(0, 255)
                        g = (170 + fy * 100).toInt().coerceIn(0, 255)
                        b = 245
                    } else {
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
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val appAssets = ctx.assets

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
            // 1. Verify exact raw 6-pass FragMRT FSRCNNX-8 PSNR on 256x256 -> 512x512 (>= 34.5 dB, exact ~34.86 dB)
            val gtW = 512
            val gtH = 512
            val gtLuma = FloatArray(gtW * gtH)
            for (y in 0 until gtH) {
                for (x in 0 until gtW) {
                    val fx = x.toFloat() / gtW
                    val fy = y.toFloat() / gtH
                    val circle = if (hypot(fx - 0.5f, fy - 0.5f) < 0.25f) 0.82f else 0.18f
                    val diagLine = if (abs((fx - 0.1f) * 1.4f - (fy - 0.15f)) < 0.012f) 0.92f else circle
                    val texture = 0.06f * sin(x * 0.45f) * cos(y * 0.35f)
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

            val tComp0 = SystemClock.elapsedRealtime()
            val files = GpuNeuralSrPipeline.FSRCNNX_8_MRT_FILES
            val progs = IntArray(files.size) { i ->
                val src = appAssets.open(files[i]).bufferedReader().use { it.readText() }
                compileRender(if (i == 0) FULLSCREEN_TRI_VS_310 else FULLSCREEN_TRI_VS, src, i)
            }
            val compileMs = SystemClock.elapsedRealtime() - tComp0

            val vaoArr = IntArray(1)
            GLES30.glGenVertexArrays(1, vaoArr, 0)
            val emptyVao = vaoArr[0]

            fun runRawMrt(w: Int, h: Int, initBytes: ByteBuffer?, iters: Int): Pair<Float, ByteBuffer?> {
                val texs = IntArray(8)
                GLES30.glGenTextures(8, texs, 0)
                val inTex = texs[0]
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inTex)
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, initBytes)
                setTexParams(GLES30.GL_LINEAR)
                for (i in 1..6) allocTex(texs[i], GLES30.GL_RGBA16F, w, h, GLES30.GL_NEAREST)
                allocTex(texs[7], GLES30.GL_RGBA8, w, h, GLES30.GL_NEAREST)

                val fbos = IntArray(4)
                GLES30.glGenFramebuffers(4, fbos, 0)
                for (i in 0..2) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[i])
                    GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texs[1 + i * 2], 0)
                    GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT1, GLES30.GL_TEXTURE_2D, texs[2 + i * 2], 0)
                    GLES30.glDrawBuffers(2, intArrayOf(GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_COLOR_ATTACHMENT1), 0)
                    assertEquals(GLES30.GL_FRAMEBUFFER_COMPLETE, GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER))
                }
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[3])
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texs[7], 0)
                GLES30.glDrawBuffers(1, intArrayOf(GLES30.GL_COLOR_ATTACHMENT0), 0)
                assertEquals(GLES30.GL_FRAMEBUFFER_COMPLETE, GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER))

                fun pass(p: Int, fbo: Int, a: Int, b: Int = 0, c: Int = 0, d: Int = 0) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
                    GLES30.glViewport(0, 0, w, h)
                    GLES30.glUseProgram(p)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, a)
                    if (b != 0) { GLES30.glActiveTexture(GLES30.GL_TEXTURE1); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, b) }
                    if (c != 0) { GLES30.glActiveTexture(GLES30.GL_TEXTURE2); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, c) }
                    if (d != 0) { GLES30.glActiveTexture(GLES30.GL_TEXTURE3); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, d) }
                    val locInv = GLES30.glGetUniformLocation(p, "uInvSize")
                    if (locInv >= 0) GLES30.glUniform2f(locInv, 1f / w, 1f / h)
                    val locSz = GLES30.glGetUniformLocation(p, "uInputSize")
                    if (locSz >= 0) GLES30.glUniform2i(locSz, w, h)
                    GLES30.glBindVertexArray(emptyVao)
                    GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
                    GLES30.glBindVertexArray(0)
                    GLES30.glFlush()
                }

                fun once() {
                    pass(progs[0], fbos[0], inTex)
                    pass(progs[1], fbos[1], texs[1], texs[2])
                    pass(progs[2], fbos[2], texs[3], texs[4])
                    pass(progs[3], fbos[1], texs[5], texs[6])
                    pass(progs[4], fbos[2], texs[3], texs[4], texs[1], texs[2])
                    pass(progs[5], fbos[3], texs[5], texs[6])
                }

                repeat(if (initBytes != null) 1 else 30) { once() }
                GLES30.glFinish()
                val t0 = SystemClock.elapsedRealtimeNanos()
                repeat(iters) { once() }
                GLES30.glFinish()
                val ms = (SystemClock.elapsedRealtimeNanos() - t0) / (iters * 1_000_000f)
                assertEquals("GL error in FragMRT FSRCNNX-8", GLES30.GL_NO_ERROR, GLES30.glGetError())

                var readback: ByteBuffer? = null
                if (initBytes != null) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[3])
                    readback = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
                    GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readback)
                    readback.rewind()
                }
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glDeleteFramebuffers(4, fbos, 0)
                GLES30.glDeleteTextures(8, texs, 0)
                return ms to readback
            }

            val (_, packedBuf) = runRawMrt(lrW, lrH, lrBuf, 1)
            var mse = 0.0
            var cnt = 0
            for (y in 8 until gtH - 8) {
                for (x in 8 until gtW - 8) {
                    val bx = x shr 1
                    val by = y shr 1
                    val ch = (x and 1) * 2 + (y and 1)
                    val pred = (packedBuf!!.get((by * lrW + bx) * 4 + ch).toInt() and 0xFF) / 255.0
                    val diff = pred - gtLuma[y * gtW + x]
                    mse += diff * diff
                    cnt++
                }
            }
            val psnr = if (mse > 1e-12) 10.0 * (ln(1.0 / (mse / cnt)) / ln(10.0)) else 99.0

            val (ms720Dense, _) = runRawMrt(1280, 720, null, 20)
            val (ms1080Dense, _) = runRawMrt(1920, 1080, null, 20)
            Log.i(
                TAG,
                "SR VERIFY [FSRCNNX-8 FragMRT V2]: compile=${compileMs}ms | " +
                    "720p->2.5K=${"%.2f".format(ms720Dense)}ms | 1080p->4K=${"%.2f".format(ms1080Dense)}ms | " +
                    "PSNR=${"%.2f".format(psnr)}dB",
            )
            assertTrue("Expected PSNR >= 34.5 dB, got $psnr", psnr >= 34.5)
            assertTrue("Expected 720p FragMRT CNN < 4.5ms, got ${ms720Dense}ms", ms720Dense < 4.5f)
            assertTrue("Expected 1080p->4K FragMRT CNN < 7.0ms, got ${ms1080Dense}ms", ms1080Dense < 7.0f)

            progs.forEach { GLES30.glDeleteProgram(it) }
            GLES30.glDeleteVertexArrays(1, vaoArr, 0)

            // 2. End-to-end production GpuNeuralSrPipeline verification:
            //    - Poisoned-FBO tiled vs dense seam check (proves 0 stale pixels ever leak into COMPOSITE_4K!)
            //    - Adaptive SSBO Tiled <-> Dense switcher check
            //    - Non-2x (720p -> 4K), Exact-2x (1080p -> 4K), SBS/OU stereo, and Anime/Cinema benchmarks!
            verifyEndToEndProductionPipeline(ctx)
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, pbuf)
            EGL14.eglDestroyContext(display, eglCtx)
            EGL14.eglTerminate(display)
        }
    }

    private fun verifyEndToEndProductionPipeline(ctx: android.content.Context) {
        val pipeline = GpuNeuralSrPipeline(ctx) {}
        val texs = IntArray(6)
        val fbos = IntArray(3)
        GLES30.glGenTextures(texs.size, texs, 0)
        GLES30.glGenFramebuffers(fbos.size, fbos, 0)
        try {
            val animeTex512 = texs[0]
            val out512DenseTex = texs[1]
            val out512TiledTex = texs[2]
            val anime1080Tex = texs[3]
            val busy1080Tex = texs[4]
            val out4kTex = texs[5]

            uploadSyntheticScene(animeTex512, 512, 512, busy = false)
            allocTex(out512DenseTex, GLES30.GL_RGBA8, 1024, 1024, GLES30.GL_LINEAR)
            allocTex(out512TiledTex, GLES30.GL_RGBA8, 1024, 1024, GLES30.GL_LINEAR)

            uploadSyntheticScene(anime1080Tex, 1920, 1080, busy = false)
            uploadSyntheticScene(busy1080Tex, 1920, 1080, busy = true)
            allocTex(out4kTex, GLES30.GL_RGBA8, 3840, 2160, GLES30.GL_LINEAR)

            fun bindFbo(fbo: Int, tex: Int) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
                assertEquals(GLES30.GL_FRAMEBUFFER_COMPLETE, GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER))
            }
            bindFbo(fbos[0], out512DenseTex)
            bindFbo(fbos[1], out512TiledTex)
            bindFbo(fbos[2], out4kTex)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

            // 2a. Exact 2x seam test: poison all work FBOs to bright magenta (1,0,1,1) before tiled run!
            assertTrue(pipeline.runFromRgba2DForTest(animeTex512, 512, 512, fbos[0], 1024, 1024, SmartSrProfile.ANIME, forceTiled = false))
            assertTrue(pipeline.runFromRgba2DForTest(animeTex512, 512, 512, fbos[1], 1024, 1024, SmartSrProfile.ANIME, forceTiled = true, clearWorkFbos = true))
            GLES30.glFinish()
            assertEquals(GLES30.GL_NO_ERROR, GLES30.glGetError())

            val denseImg = readFbo(fbos[0], 1024, 1024)
            val tiledImg = readFbo(fbos[1], 1024, 1024)
            var mse = 0.0
            var maxChannelDiff = 0
            for (i in 0 until 1024 * 1024 * 4) {
                if ((i and 3) == 3) continue
                val d = abs((denseImg.get(i).toInt() and 0xFF) - (tiledImg.get(i).toInt() and 0xFF))
                if (d > maxChannelDiff) maxChannelDiff = d
                val f = d / 255.0
                mse += f * f
            }
            val seamPsnr = if (mse > 1e-12) 10.0 * (ln(1.0 / (mse / (1024 * 1024 * 3))) / ln(10.0)) else 99.0
            Log.i(TAG, "E2E SEAM CHECK (poisoned FBOs, 512->1024 ANIME): PSNR_vs_Dense=${"%.2f".format(seamPsnr)}dB | maxDiff=$maxChannelDiff/255")
            assertTrue("Expected tiled vs dense PSNR >= 45 dB, got $seamPsnr", seamPsnr >= 45.0)
            // Any leaked magenta poison texel would produce diff >= 120/255!
            assertTrue("Stale FBO leak detected! maxDiff=$maxChannelDiff/255", maxChannelDiff <= 32)

            // 2b. Non-2x (720p -> 4K) & SBS/OU stereo smoke checks (zero GL errors)
            assertTrue(pipeline.runFromRgba2DForTest(animeTex512, 512, 512, fbos[2], 3840, 2160, SmartSrProfile.CINEMA, stereoLayout = 1, forceTiled = true, clearWorkFbos = true))
            assertTrue(pipeline.runFromRgba2DForTest(animeTex512, 512, 512, fbos[2], 3840, 2160, SmartSrProfile.ANIME, stereoLayout = 2, forceTiled = false))
            GLES30.glFinish()
            assertEquals(GLES30.GL_NO_ERROR, GLES30.glGetError())

            // 2c. Adaptive Tiled <-> Dense SSBO switcher verification on 1080p -> 4K
            // Start with anime (~21% active) -> stays tiled
            repeat(3) {
                assertTrue(pipeline.runFromRgba2DForTest(anime1080Tex, 1920, 1080, fbos[2], 3840, 2160, SmartSrProfile.ANIME))
                GLES30.glFinish()
            }
            assertTrue("Expected adaptive SR to use TILED on anime scene (ratio=${pipeline.lastMeasuredActiveTileRatio})", pipeline.isUsingTiledPath)

            // Switch to 100% busy frame -> auto-switches to DENSE
            repeat(3) {
                assertTrue(pipeline.runFromRgba2DForTest(busy1080Tex, 1920, 1080, fbos[2], 3840, 2160, SmartSrProfile.CINEMA))
                GLES30.glFinish()
            }
            assertFalse("Expected adaptive SR to switch to DENSE on 100% busy scene (ratio=${pipeline.lastMeasuredActiveTileRatio})", pipeline.isUsingTiledPath)

            // Switch back to anime -> probes T0 and auto-returns to TILED
            repeat(8) {
                assertTrue(pipeline.runFromRgba2DForTest(anime1080Tex, 1920, 1080, fbos[2], 3840, 2160, SmartSrProfile.ANIME))
                GLES30.glFinish()
            }
            assertTrue("Expected adaptive SR to return to TILED on anime scene (ratio=${pipeline.lastMeasuredActiveTileRatio})", pipeline.isUsingTiledPath)

            // 2d. Full End-to-End 1080p -> 4K & 720p -> 4K steady-state latency (PREP + T0 + 6-pass FragMRT + 4K COMPOSITE)
            fun benchE2e(srcTex: Int, srcW: Int, srcH: Int, profile: SmartSrProfile, iters: Int = 25): Pair<Float, Boolean> {
                // Warm up Adreno KGSL DVFS governor (~250ms) and settle the adaptive SSBO fence before timing.
                repeat(35) { pipeline.runFromRgba2DForTest(srcTex, srcW, srcH, fbos[2], 3840, 2160, profile) }
                GLES30.glFinish()
                // One extra frame so pollActiveTileCounterNonBlocking() consumes the signaled fence before timed loop.
                pipeline.runFromRgba2DForTest(srcTex, srcW, srcH, fbos[2], 3840, 2160, profile)
                GLES30.glFinish()
                val t0 = SystemClock.elapsedRealtimeNanos()
                repeat(iters) { pipeline.runFromRgba2DForTest(srcTex, srcW, srcH, fbos[2], 3840, 2160, profile) }
                GLES30.glFinish()
                assertEquals(GLES30.GL_NO_ERROR, GLES30.glGetError())
                val ms = (SystemClock.elapsedRealtimeNanos() - t0) / (iters * 1_000_000f)
                return ms to pipeline.isUsingTiledPath
            }
            val (e2eBusyMs, busyTiled) = benchE2e(busy1080Tex, 1920, 1080, SmartSrProfile.CINEMA)
            val (e2eAnimeMs, animeTiled) = benchE2e(anime1080Tex, 1920, 1080, SmartSrProfile.ANIME)
            Log.i(
                TAG,
                "E2E 1080p->4K TOTAL (PREP+T0+CNN+COMPOSITE): animeTiled=${"%.2f".format(e2eAnimeMs)}ms (tiled=$animeTiled) | " +
                    "busy100%Dense=${"%.2f".format(e2eBusyMs)}ms (tiled=$busyTiled)",
            )
            assertTrue("Expected anime E2E to use tiled path", animeTiled)
            assertFalse("Expected 100% busy E2E to use dense path", busyTiled)
            assertTrue("Expected E2E 1080p->4K anime tiled < 4.5ms, got ${e2eAnimeMs}ms", e2eAnimeMs < 4.5f)
            assertTrue("Expected E2E 1080p->4K 100% busy dense < 7.5ms, got ${e2eBusyMs}ms", e2eBusyMs < 7.5f)
        } finally {
            pipeline.release()
            GLES30.glDeleteFramebuffers(fbos.size, fbos, 0)
            GLES30.glDeleteTextures(texs.size, texs, 0)
        }
    }

    private fun uploadSyntheticScene(tex: Int, w: Int, h: Int, busy: Boolean) {
        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        for (y in 0 until h) {
            val fy = y.toFloat() / h
            for (x in 0 until w) {
                val fx = x.toFloat() / w
                val l = if (busy) {
                    (0.5f + 0.35f * sin(x * 0.6f) * cos(y * 0.5f) + 0.1f * ((x xor y) and 1)).coerceIn(0f, 1f)
                } else {
                    when {
                        fy < 0.12f || fy > 0.88f -> 0.0f
                        fy < 0.45f -> {
                            val sky = 0.55f + 0.22f * ((fy - 0.12f) / 0.33f) + 0.04f * fx
                            if (fx > 0.65f && abs((fx - 0.65f) * 1.2f - (fy - 0.20f)) < 0.0025f) 0.08f else sky
                        }
                        else -> {
                            val d = hypot(fx - 0.5f, fy - 0.66f)
                            when {
                                abs(d - 0.15f) < 0.003f -> 0.05f
                                d < 0.15f -> (0.76f + 0.08f * sin(x * 0.4f) * cos(y * 0.35f)).coerceIn(0f, 1f)
                                else -> 0.18f + 0.03f * (fy - 0.45f)
                            }
                        }
                    }
                }
                val b = (l * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                buf.put(b).put(b).put(b).put(255.toByte())
            }
        }
        buf.rewind()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        setTexParams(GLES30.GL_LINEAR)
    }

    private fun readFbo(fbo: Int, w: Int, h: Int): ByteBuffer {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        buf.rewind()
        return buf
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

    private fun compileRender(vsSrc: String, fsSrc: String, passIndex: Int): Int {
        val vs = GLES30.glCreateShader(GLES30.GL_VERTEX_SHADER)
        GLES30.glShaderSource(vs, vsSrc)
        GLES30.glCompileShader(vs)
        val st = IntArray(1)
        GLES30.glGetShaderiv(vs, GLES30.GL_COMPILE_STATUS, st, 0)
        check(st[0] != 0) { "VS $passIndex failed: ${GLES30.glGetShaderInfoLog(vs)}" }
        val fs = GLES30.glCreateShader(GLES30.GL_FRAGMENT_SHADER)
        GLES30.glShaderSource(fs, fsSrc)
        GLES30.glCompileShader(fs)
        GLES30.glGetShaderiv(fs, GLES30.GL_COMPILE_STATUS, st, 0)
        check(st[0] != 0) { "FS $passIndex failed: ${GLES30.glGetShaderInfoLog(fs)}" }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, st, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        check(st[0] != 0) { "Link $passIndex failed: ${GLES30.glGetProgramInfoLog(prog)}" }
        GLES30.glUseProgram(prog)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uIn0"), 0)
        if (passIndex > 0) GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uIn1"), 1)
        if (passIndex == 4) {
            GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uSkip0"), 2)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uSkip1"), 3)
        }
        return prog
    }

    companion object {
        private const val TAG = "Da3SrBench"

        private const val FULLSCREEN_TRI_VS = """#version 300 es
void main() {
    vec2 p = vec2((gl_VertexID & 1) * 4 - 1, (gl_VertexID & 2) * 2 - 1);
    gl_Position = vec4(p, 0.0, 1.0);
}
"""
        private const val FULLSCREEN_TRI_VS_310 = """#version 310 es
void main() {
    vec2 p = vec2((gl_VertexID & 1) * 4 - 1, (gl_VertexID & 2) * 2 - 1);
    gl_Position = vec4(p, 0.0, 1.0);
}
"""
    }
}
