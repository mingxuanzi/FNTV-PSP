package com.qiaokes.fntv.spatial

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLUtils
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qiaokes.fntv.spatial.domain.model.DepthModel
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthAnythingEstimator
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.GpuDepthFrameParams
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.Stereo2D3DRenderer
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real-content temporal harness for the 2D-to-3D depth chain (D0..D4 + V15 stereo before M3).
 *
 * Feeds real photographs (pushed to `<externalFiles>/harness/`) through the real Depth
 * Anything 3 HTP model as synthetic video:
 * - PAN / ZOOM: camera motion. A lagging depth chain shows up as a difference between the
 *   history-carrying chain and a fresh (no-history) chain.
 * - STATIC: still shot with per-frame noise + sub-pixel jitter: depth flicker, and the
 *   stereo flicker it causes on a clean (noise-free) frame.
 * - OBJECT: a keyed foreground sprite (sample_07 flower) moving over a background photo
 *   (sample_04). Output is scored against an IDEAL layered render (background-only stereo +
 *   rigidly shifted sprite) in a band around the silhouette: ghost rims, halos and smears
 *   raise `bandErr`; frame-to-frame variation of the error is the "jelly" (`bandJitter`).
 *
 * Metrics go to logcat (`TemporalHarness`) and `<externalFiles>/harness/out/summary.txt`,
 * with PNG crops in the same folder.
 */
@RunWith(AndroidJUnit4::class)
class Stereo2D3DTemporalHarnessTest {

    @Test
    fun measureTemporalGhostingAndFlickerOnRealDa3() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val harnessDir = File(ctx.getExternalFilesDir(null), "harness")
        val fgFile = File(harnessDir, "sample_07.png")
        val bgFile = File(harnessDir, "sample_04.png")
        assumeTrue("Push sample PNGs to ${harnessDir.absolutePath}", fgFile.isFile && bgFile.isFile)
        val outDir = File(harnessDir, "out").apply { mkdirs() }

        val estimator = DepthAnythingEstimator(ctx, DepthModel.DA3_SMALL)
        val egl = EglEnv()
        try {
            val tel = estimator.initialize()
            Log.i(TAG, "DA3 accel=${tel.accelerator} err=${tel.error}")
            assumeTrue("DA3 HTP must be available", estimator.isReady)
            val gl = Harness(outDir)
            val summary = StringBuilder()
            fun report(line: String) {
                Log.i(TAG, "RESULT $line")
                summary.append(line).append('\n')
            }

            val fgBmp = BitmapFactory.decodeFile(fgFile.absolutePath)
            gl.uploadFg(fgBmp)
            gl.uploadSource(fgBmp)
            fgBmp.recycle()
            for (scenario in listOf(Scenario.PAN, Scenario.STATIC)) {
                estimator.resetTemporalState()
                report("sample_07/${scenario.name}: ${gl.runCameraScenario(estimator, scenario, "sample_07")}")
            }
            val bgBmp = BitmapFactory.decodeFile(bgFile.absolutePath)
            gl.uploadSource(bgBmp)
            bgBmp.recycle()
            for (scenario in listOf(Scenario.PAN, Scenario.STATIC)) {
                estimator.resetTemporalState()
                report("sample_04/${scenario.name}: ${gl.runCameraScenario(estimator, scenario, "sample_04")}")
            }
            estimator.resetTemporalState()
            report("OBJECT: ${gl.runObjectScenario(estimator)}")

            File(outDir, "summary.txt").writeText(summary.toString())
            assertTrue(summary.isNotEmpty())
        } finally {
            estimator.close()
            egl.release()
        }
    }

    @Test
    fun inspectStageByStageDepthOnRealFrames() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val harnessDir = File(ctx.getExternalFilesDir(null), "harness")
        val targets = listOf("live_0_left.png", "live_anime_left.png")
            .map { File(harnessDir, it) }
            .filter { it.isFile }
        assumeTrue("Push real frames first", targets.isNotEmpty())
        val outDir = File(harnessDir, "diag").apply { mkdirs() }
        val estimator = DepthAnythingEstimator(ctx, DepthModel.DA3_SMALL)
        val egl = EglEnv()
        try {
            estimator.initialize()
            assumeTrue(estimator.isReady)
            val gl = Harness(outDir)
            for (f in targets) {
                estimator.resetTemporalState()
                val bmp = BitmapFactory.decodeFile(f.absolutePath) ?: continue
                gl.uploadSource(bmp)
                bmp.recycle()
                gl.dumpStageByStage(estimator, f.nameWithoutExtension)
            }
        } finally {
            estimator.close()
            egl.release()
        }
    }

    private enum class Scenario { PAN, STATIC }

    private class EglEnv {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val context: android.opengl.EGLContext
        val surface: android.opengl.EGLSurface

        init {
            val ver = IntArray(2)
            check(EGL14.eglInitialize(display, ver, 0, ver, 1))
            val cfgs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            EGL14.eglChooseConfig(
                display,
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, 0x0040, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
                ),
                0, cfgs, 0, 1, num, 0,
            )
            context = EGL14.eglCreateContext(
                display, cfgs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
            )
            surface = EGL14.eglCreatePbufferSurface(
                display, cfgs[0], intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0,
            )
            check(EGL14.eglMakeCurrent(display, surface, surface, context))
        }

        fun release() {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
        }
    }

    /** Depth chain state (history ping-pong + intermediates + final 1280x720 depth). */
    private inner class Chain(val n: Int, val cw: Int, val ch: Int) {
        val stable = IntArray(2) { tex(GLES30.GL_R16F, n, n, GLES30.GL_RED, GLES30.GL_FLOAT) }
        val stableFbo = IntArray(2) { fbo(stable[it]) }
        var writeIdx = 0
        var hasPrev = false
        val temp = tex(GLES30.GL_RGBA16F, n, n, GLES30.GL_RGBA, GLES30.GL_FLOAT)
        val tempFbo = fbo(temp)
        val refined = tex(GLES30.GL_RGBA16F, n, n, GLES30.GL_RGBA, GLES30.GL_FLOAT)
        val refinedFbo = fbo(refined)
        val jbu = tex(GLES30.GL_RGBA16F, cw, ch, GLES30.GL_RGBA, GLES30.GL_FLOAT)
        val jbuFbo = fbo(jbu)
        val depth = tex(GLES30.GL_RGBA16F, cw, ch, GLES30.GL_RGBA, GLES30.GL_FLOAT)
        val depthFbo = fbo(depth)
    }

    /** Foreground sprite placement in output UV (top-left origin) + crop in fg source UV. */
    private data class Sprite(val ox: Float, val oy: Float, val sw: Float, val sh: Float)

    private inner class Harness(private val outDir: File) {
        private val n = DepthAnythingEstimator.MODEL_SIZE
        private val cw = Stereo2D3DRenderer.CONTOUR_W
        private val ch = Stereo2D3DRenderer.CONTOUR_H
        private val vw = 1920
        private val vh = 1080
        private val outW = 3840
        private val outH = 1080
        private val tileCols = (outW + Stereo2D3DRenderer.TILE_PX - 1) / Stereo2D3DRenderer.TILE_PX
        private val tileRows = (outH + Stereo2D3DRenderer.TILE_PX - 1) / Stereo2D3DRenderer.TILE_PX
        private val level = com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel.STANDARD
        private val guides518 = Stereo2D3DRenderer.D0_GUIDES_TOP_DOWN

        private val quadVao: Int
        private val emptyVao: Int
        private var srcTex = 0
        private var srcW = 1
        private var srcH = 1
        private var fgTex = 0
        // Flower crop inside sample_07 (normalized source coordinates, top-left origin).
        private val fgCrop = floatArrayOf(0.29f, 0.18f, 0.43f, 0.56f)
        private val videoTex = tex(GLES30.GL_RGBA8, vw, vh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        private val videoFbo = fbo(videoTex)
        private val cleanTex = tex(GLES30.GL_RGBA8, vw, vh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        private val cleanFbo = fbo(cleanTex)
        private val guideTex = IntArray(2) { tex(GLES30.GL_RGBA8, cw, ch, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE) }
        private val guideFbo = IntArray(2) { fbo(guideTex[it]) }
        private val downTex = IntArray(2) { tex(GLES30.GL_RGBA8, n, n, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE) }
        private val downFbo = IntArray(2) { fbo(downTex[it]) }
        private val rawTex = tex(GLES30.GL_R32F, n, n, GLES30.GL_RED, GLES30.GL_FLOAT, GLES30.GL_NEAREST)
        private val visTex = tex(GLES30.GL_RGBA8, cw, ch, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        private val visFbo = fbo(visTex)
        private val tileTex = tex(GLES30.GL_R8, tileCols, tileRows, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, GLES30.GL_NEAREST)
        private val tileFbo = fbo(tileTex)
        private val stereoTex = tex(GLES30.GL_RGBA8, outW, outH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        private val stereoFbo = fbo(stereoTex)
        private val bgStereoTex = tex(GLES30.GL_RGBA8, outW, outH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        private val bgStereoFbo = fbo(bgStereoTex)
        private val idealTex = tex(GLES30.GL_RGBA8, vw, vh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        private val idealFbo = fbo(idealTex)
        private val dummyOes: Int

        private val pCrop = program(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, CROP_FS)
        private val pIdeal = program(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, IDEAL_FS)
        private val pCopy = program(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.COPY_2D_FRAGMENT_SHADER)
        private val pVis = program(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, VIS_FS)
        private val pStab = program(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.DEPTH_V12_STABILIZE_FS)
        private val pH = program(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.DEPTH_V8_GUIDED_H_FS)
        private val pV = program(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.DEPTH_V8_GUIDED_V_FS)
        private val pJbu = program(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.DEPTH_V8_JBU_UPSAMPLE_FS)
        private val pContour = program(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.DEPTH_V8_CONTOUR_UPSAMPLE_FS)
        private val pTile = program(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.STEREO_V13_TILE_MASK_FS)
        private val pInterior = program(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.STEREO_V13_INTERIOR_FS)
        private val pEdge = program(Stereo2D3DRenderer.STEREO_V13_TILE_VS, Stereo2D3DRenderer.STEREO_V15_EDGE_FS)

        private val readBuf518 = ByteBuffer.allocateDirect(n * n * 4).order(ByteOrder.nativeOrder())
        private val bytes518 = ByteArray(n * n * 4)
        private val visBuf = ByteBuffer.allocateDirect(cw * ch * 4).order(ByteOrder.nativeOrder())
        private val stereoBuf = ByteBuffer.allocateDirect(outW * outH * 4).order(ByteOrder.nativeOrder())
        private val eyeBuf = ByteBuffer.allocateDirect(vw * vh * 4).order(ByteOrder.nativeOrder())
        private val identity = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

        init {
            val vaos = IntArray(2)
            GLES30.glGenVertexArrays(2, vaos, 0)
            quadVao = vaos[0]
            emptyVao = vaos[1]
            val vbo = IntArray(1)
            GLES30.glGenBuffers(1, vbo, 0)
            val quad = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
                position(0)
            }
            GLES30.glBindVertexArray(quadVao)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 64, quad, GLES30.GL_STATIC_DRAW)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
            GLES30.glBindVertexArray(0)
            val oes = IntArray(1)
            GLES30.glGenTextures(1, oes, 0)
            dummyOes = oes[0]
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, dummyOes)
        }

        private fun uploadBitmap(target: Int, bmp: Bitmap): Int {
            val id = if (target != 0) target else IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            return id
        }

        fun uploadSource(bmp: Bitmap) {
            srcTex = uploadBitmap(srcTex, bmp)
            srcW = bmp.width
            srcH = bmp.height
        }

        fun uploadFg(bmp: Bitmap) {
            fgTex = uploadBitmap(fgTex, bmp)
        }

        fun dumpStageByStage(estimator: DepthAnythingEstimator, name: String) {
            val c = Chain(n, cw, ch)
            renderComposite(videoFbo, 0f, 0f, 1f, 1f, 0f, 0, null)
            val params = cascadeAndEstimate(estimator, 0) ?: return
            runChain(c, params, 0, forceCut = true)
            val stableTex = c.stable[c.writeIdx xor 1]
            saveDepthPng(stableTex, File(outDir, "diag_${name}_D0.png"))
            saveDepthPng(c.refined, File(outDir, "diag_${name}_D2.png"))
            saveDepthPng(c.depth, File(outDir, "diag_${name}_D4.png"))
            renderStereo(c.depth, guideTex[0], videoTex)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, stereoFbo)
            stereoBuf.rewind()
            GLES30.glReadPixels(0, 0, outW, outH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, stereoBuf)
            val arr = ByteArray(outW * outH * 4)
            stereoBuf.rewind()
            stereoBuf.get(arr)
            saveRgba(arr, outW, 0, 0, vw, vh, File(outDir, "diag_${name}_stereoL.png"))
            saveRgba(arr, outW, vw, 0, vw, vh, File(outDir, "diag_${name}_stereoR.png"))
        }

        // ---- Camera scenarios ------------------------------------------------------------

        fun runCameraScenario(estimator: DepthAnythingEstimator, scenario: Scenario, name: String): String {
            val temporal = Chain(n, cw, ch)
            val fresh = Chain(n, cw, ch)
            val frames = 32
            var lagSum = 0.0
            var lagCount = 0L
            var lagEdgeSum = 0.0
            var lagEdgeCount = 0L
            var flickT = 0.0
            var flickF = 0.0
            var flickCount = 0
            var stereoFlickT = 0.0
            var stereoFlickF = 0.0
            var stereoFlickCount = 0
            var prevT: FloatArray? = null
            var prevF: FloatArray? = null
            var prevStereoT: ByteArray? = null
            var prevStereoF: ByteArray? = null

            val aspectSrc = srcW.toFloat() / srcH
            val cropW = 0.70f
            val cropH = cropW * aspectSrc * 9f / 16f
            val baseX = 0.5f - cropW * 0.5f - 0.10f
            val baseY = (1f - cropH) * 0.5f
            if (scenario == Scenario.STATIC) {
                renderComposite(cleanFbo, baseX, baseY, cropW, cropH, 0f, 0, null)
            }

            for (k in 0 until frames) {
                val panX = if (scenario == Scenario.PAN) k * 7f / vw * cropW else 0f
                val jitterX = if (scenario == Scenario.STATIC) ((k * 37) % 7 - 3) * 0.12f / vw * cropW else 0f
                val jitterY = if (scenario == Scenario.STATIC) ((k * 53) % 5 - 2) * 0.12f / vh * cropH else 0f
                val noise = if (scenario == Scenario.PAN) 1.5f / 255f else 2.5f / 255f
                val gIdx = k and 1
                renderComposite(videoFbo, baseX + panX + jitterX, baseY + jitterY, cropW, cropH, noise, k, null)
                val params = cascadeAndEstimate(estimator, gIdx) ?: continue
                runChain(temporal, params, gIdx, forceCut = k == 0)
                runChain(fresh, params, gIdx, forceCut = true)
                val dT = readDepth(temporal.depth)
                val dF = readDepth(fresh.depth)
                if (k >= 6) {
                    for (y in 1 until ch - 1) {
                        for (x in 1 until cw - 1) {
                            val i = y * cw + x
                            val e = abs(dT[i] - dF[i])
                            lagSum += e
                            lagCount++
                            val g = abs(dF[i + 1] - dF[i - 1]) + abs(dF[i + cw] - dF[i - cw])
                            if (g > 0.08f) {
                                lagEdgeSum += e
                                lagEdgeCount++
                            }
                        }
                    }
                }
                if (scenario == Scenario.STATIC) {
                    if (prevT != null && prevF != null) {
                        var sT = 0.0
                        var sF = 0.0
                        for (i in dT.indices) {
                            sT += abs(dT[i] - prevT[i])
                            sF += abs(dF[i] - prevF[i])
                        }
                        flickT += sT / dT.size
                        flickF += sF / dF.size
                        flickCount++
                    }
                    if (k >= 4) {
                        // Depth-induced stereo flicker on a clean, noise-free frame.
                        val sT = renderStereoAndRead(temporal.depth, guideTex[gIdx], cleanTex)
                        val sF = renderStereoAndRead(fresh.depth, guideTex[gIdx], cleanTex)
                        if (prevStereoT != null && prevStereoF != null) {
                            stereoFlickT += meanAbsDiff(sT, prevStereoT)
                            stereoFlickF += meanAbsDiff(sF, prevStereoF)
                            stereoFlickCount++
                        }
                        prevStereoT = sT
                        prevStereoF = sF
                    }
                }
                prevT = dT
                prevF = dF
                if (k == frames - 1) {
                    saveDepthPng(temporal.depth, File(outDir, "${name}_${scenario.name}_depthTemporal.png"))
                }
            }
            return "lagMean=${f4(lagSum / lagCount.coerceAtLeast(1))} lagEdge=${f4(lagEdgeSum / lagEdgeCount.coerceAtLeast(1))} " +
                "flickerTemporal=${f4(flickT / flickCount.coerceAtLeast(1))} flickerFresh=${f4(flickF / flickCount.coerceAtLeast(1))} " +
                "stereoFlicker=${f3(stereoFlickT / stereoFlickCount.coerceAtLeast(1))} " +
                "stereoFlickerFresh=${f3(stereoFlickF / stereoFlickCount.coerceAtLeast(1))}"
        }

        // ---- Moving foreground object scored against an ideal layered render -------------

        fun runObjectScenario(estimator: DepthAnythingEstimator): String {
            val temporal = Chain(n, cw, ch)
            val fresh = Chain(n, cw, ch)
            val aspectSrc = srcW.toFloat() / srcH
            val cropW = 0.62f
            val cropH = cropW * aspectSrc * 9f / 16f
            val baseX = 0.20f
            val baseY = (1f - cropH) * 0.5f
            val spriteW = 0.34f
            val spriteH = spriteW * (16f / 9f) * (fgCrop[3] / fgCrop[2]) * (2296f / 4082f)
            val frames = 30
            val speed = 6f / vw

            // 1. Background-only reference: depth + stereo of the clean background.
            renderComposite(videoFbo, baseX, baseY, cropW, cropH, 0f, 0, null)
            val bgParams = cascadeAndEstimate(estimator, 0)
            check(bgParams != null)
            runChain(fresh, bgParams, 0, forceCut = true)
            renderStereo(fresh.depth, guideTex[0], videoTex)
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, stereoFbo)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, bgStereoFbo)
            GLES30.glBlitFramebuffer(0, 0, outW, outH, 0, 0, outW, outH, GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_NEAREST)
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
            estimator.resetTemporalState()

            val errT = ArrayList<Double>()
            val errF = ArrayList<Double>()
            val ringT = ArrayList<Double>()
            val rimT = ArrayList<Double>()
            for (k in 0 until frames) {
                val sprite = Sprite(0.12f + k * speed, 0.24f, spriteW, spriteH)
                val gIdx = k and 1
                renderComposite(videoFbo, baseX, baseY, cropW, cropH, 1.5f / 255f, k, sprite)
                val params = cascadeAndEstimate(estimator, gIdx) ?: continue
                runChain(temporal, params, gIdx, forceCut = k == 0)
                runChain(fresh, params, gIdx, forceCut = true)
                if (k < 4) continue
                val maskLo = readSpriteMask(sprite)
                val dT = readDepth(temporal.depth)
                val dFgT = medianInMask(dT, maskLo)
                val sT = scoreAgainstIdeal(temporal.depth, gIdx, sprite, dFgT, if (k in 14..16) "OBJECT_f${k}_temporal" else null)
                errT.add(sT[0]); ringT.add(sT[1]); rimT.add(sT[2])
                val dF = readDepth(fresh.depth)
                val dFgF = medianInMask(dF, maskLo)
                val sF = scoreAgainstIdeal(fresh.depth, gIdx, sprite, dFgF, null)
                errF.add(sF[0])
            }
            fun mean(l: List<Double>) = if (l.isEmpty()) 0.0 else l.average()
            fun jitter(l: List<Double>): Double {
                if (l.size < 2) return 0.0
                var s = 0.0
                for (i in 1 until l.size) s += abs(l[i] - l[i - 1])
                return s / (l.size - 1)
            }
            return "bandErr=${f3(mean(errT))} ringErr=${f3(mean(ringT))} rimErr=${f3(mean(rimT))} " +
                "bandJitter=${f3(jitter(errT))} bandErrFresh=${f3(mean(errF))} bandJitterFresh=${f3(jitter(errF))}"
        }

        /** Returns [bandErr, ringErr(outside silhouette), rimErr(inside rim)] in 0..255 RGB units. */
        private fun scoreAgainstIdeal(depthTex: Int, gIdx: Int, sprite: Sprite, dFg: Float, saveName: String?): DoubleArray {
            renderStereo(depthTex, guideTex[gIdx], videoTex)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, stereoFbo)
            eyeBuf.rewind()
            GLES30.glReadPixels(0, 0, vw, vh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, eyeBuf)
            val out = ByteArray(vw * vh * 4)
            eyeBuf.rewind()
            eyeBuf.get(out)

            // Ideal left eye: background-only stereo + sprite shifted by its own disparity.
            val shiftUv = (dFg - level.convergence) * level.maxShift
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, idealFbo)
            GLES30.glViewport(0, 0, vw, vh)
            GLES30.glUseProgram(pIdeal)
            bind(0, bgStereoTex, pIdeal, "uBgStereo")
            bind(1, fgTex, pIdeal, "uFg")
            GLES30.glUniform4f(GLES30.glGetUniformLocation(pIdeal, "uSprite"), sprite.ox, sprite.oy, sprite.sw, sprite.sh)
            GLES30.glUniform4f(GLES30.glGetUniformLocation(pIdeal, "uFgCrop"), fgCrop[0], fgCrop[1], fgCrop[2], fgCrop[3])
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pIdeal, "uShift"), shiftUv)
            draw()
            eyeBuf.rewind()
            GLES30.glReadPixels(0, 0, vw, vh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, eyeBuf)
            val ideal = ByteArray(vw * vh * 4)
            eyeBuf.rewind()
            eyeBuf.get(ideal)

            val mask = BooleanArray(vw * vh) { (ideal[it * 4 + 3].toInt() and 0xFF) >= 128 }
            val dil = boxAny(mask, vw, vh, 40)
            val inv = BooleanArray(mask.size) { !mask[it] }
            val ero = BooleanArray(mask.size).also { e -> val d = boxAny(inv, vw, vh, 6); for (i in e.indices) e[i] = !d[i] }
            var bandS = 0.0; var bandC = 0L
            var ringS = 0.0; var ringC = 0L
            var rimS = 0.0; var rimC = 0L
            for (i in mask.indices) {
                if (!dil[i] || ero[i]) continue
                val p = i * 4
                val e = (abs((out[p].toInt() and 0xFF) - (ideal[p].toInt() and 0xFF)) +
                    abs((out[p + 1].toInt() and 0xFF) - (ideal[p + 1].toInt() and 0xFF)) +
                    abs((out[p + 2].toInt() and 0xFF) - (ideal[p + 2].toInt() and 0xFF))) / 3.0
                bandS += e; bandC++
                if (mask[i]) { rimS += e; rimC++ } else { ringS += e; ringC++ }
            }
            if (saveName != null) {
                var minX = vw; var maxX = 0; var minY = vh; var maxY = 0
                for (y in 0 until vh) for (x in 0 until vw) if (dil[y * vw + x]) {
                    if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y
                }
                if (maxX > minX && maxY > minY) {
                    saveRgba(out, vw, minX, minY, maxX - minX + 1, maxY - minY + 1, File(outDir, "${saveName}_out.png"))
                    saveRgba(ideal, vw, minX, minY, maxX - minX + 1, maxY - minY + 1, File(outDir, "${saveName}_ideal.png"))
                }
            }
            return doubleArrayOf(bandS / bandC.coerceAtLeast(1), ringS / ringC.coerceAtLeast(1), rimS / rimC.coerceAtLeast(1))
        }

        private fun boxAny(src: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
            val tmp = BooleanArray(src.size)
            for (y in 0 until h) {
                var count = 0
                val row = y * w
                for (x in 0 until minOf(r, w)) if (src[row + x]) count++
                for (x in 0 until w) {
                    val add = x + r
                    if (add < w && src[row + add]) count++
                    tmp[row + x] = count > 0
                    val rem = x - r
                    if (rem >= 0 && src[row + rem]) count--
                }
            }
            val out = BooleanArray(src.size)
            for (x in 0 until w) {
                var count = 0
                for (y in 0 until minOf(r, h)) if (tmp[y * w + x]) count++
                for (y in 0 until h) {
                    val add = y + r
                    if (add < h && tmp[add * w + x]) count++
                    out[y * w + x] = count > 0
                    val rem = y - r
                    if (rem >= 0 && tmp[rem * w + x]) count--
                }
            }
            return out
        }

        private fun readSpriteMask(sprite: Sprite): BooleanArray {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, visFbo)
            GLES30.glViewport(0, 0, cw, ch)
            setCropUniforms(0f, 0f, 1f, 1f, 0f, 0, sprite, maskOnly = true)
            draw()
            visBuf.rewind()
            GLES30.glReadPixels(0, 0, cw, ch, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, visBuf)
            return BooleanArray(cw * ch) { (visBuf.get(it * 4).toInt() and 0xFF) >= 200 }
        }

        private fun medianInMask(d: FloatArray, mask: BooleanArray): Float {
            val vals = ArrayList<Float>()
            for (i in d.indices) if (mask[i]) vals.add(d[i])
            if (vals.isEmpty()) return 0.5f
            vals.sort()
            return vals[vals.size / 2]
        }

        // ---- Shared helpers ------------------------------------------------------------

        private fun setCropUniforms(x0: Float, y0: Float, w: Float, h: Float, noise: Float, seed: Int, sprite: Sprite?, maskOnly: Boolean) {
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glUseProgram(pCrop)
            bind(0, srcTex, pCrop, "uSrc")
            bind(1, if (fgTex != 0) fgTex else srcTex, pCrop, "uFg")
            GLES30.glUniform4f(GLES30.glGetUniformLocation(pCrop, "uCrop"), x0, y0, w, h)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pCrop, "uNoise"), noise)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pCrop, "uSeed"), seed * 17.31f)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pCrop, "uFgEnable"), if (sprite != null) 1 else 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pCrop, "uMaskOnly"), if (maskOnly) 1 else 0)
            if (sprite != null) {
                GLES30.glUniform4f(GLES30.glGetUniformLocation(pCrop, "uSprite"), sprite.ox, sprite.oy, sprite.sw, sprite.sh)
            }
            GLES30.glUniform4f(GLES30.glGetUniformLocation(pCrop, "uFgCrop"), fgCrop[0], fgCrop[1], fgCrop[2], fgCrop[3])
        }

        private fun renderComposite(target: Int, x0: Float, y0: Float, w: Float, h: Float, noise: Float, seed: Int, sprite: Sprite?) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target)
            GLES30.glViewport(0, 0, vw, vh)
            setCropUniforms(x0, y0, w, h, noise, seed, sprite, maskOnly = false)
            draw()
        }

        /** Production cascade (paired -> 1280x720 guide -> 518 top-down) + real DA3 inference. */
        private fun cascadeAndEstimate(estimator: DepthAnythingEstimator, gIdx: Int): GpuDepthFrameParams? {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, guideFbo[gIdx])
            GLES30.glViewport(0, 0, cw, ch)
            GLES30.glUseProgram(pCopy)
            bind(0, videoTex, pCopy, "uTex")
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pCopy, "uFlipY"), 0)
            draw()
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, downFbo[gIdx])
            GLES30.glViewport(0, 0, n, n)
            bind(0, guideTex[gIdx], pCopy, "uTex")
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pCopy, "uFlipY"), 1)
            draw()
            readBuf518.rewind()
            GLES30.glReadPixels(0, 0, n, n, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readBuf518)
            readBuf518.rewind()
            readBuf518.get(bytes518)
            estimator.prepareInputBuffer(bytes518, 0)
            val est = estimator.estimatePreparedForGpu(0) ?: return null
            val raw = est.rawDepthBuffer
            raw.rewind()
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, n, n, GLES30.GL_RED, GLES30.GL_FLOAT, raw)
            return est.params
        }

        private fun meanAbsDiff(a: ByteArray, b: ByteArray): Double {
            var s = 0L
            var i = 0
            while (i < a.size) {
                s += abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF))
                i += 4
            }
            return s.toDouble() / (a.size / 4)
        }

        private fun runChain(c: Chain, p: GpuDepthFrameParams, gIdx: Int, forceCut: Boolean) {
            val guide = guideTex[gIdx]
            val dst = c.writeIdx
            val prev = dst xor 1
            val cut = forceCut || !c.hasPrev || p.isSceneCut
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, c.stableFbo[dst])
            GLES30.glViewport(0, 0, n, n)
            GLES30.glUseProgram(pStab)
            bind(0, rawTex, pStab, "uRawDepthTex")
            bind(1, c.stable[prev], pStab, "uPrevStableTex")
            bind(2, if (guides518) downTex[gIdx] else guide, pStab, "uCurrGuideTex")
            bind(3, if (guides518) downTex[gIdx xor 1] else guideTex[gIdx xor 1], pStab, "uPrevGuideTex")
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pStab, "uZFloor"), p.zFloor)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pStab, "uEmaLow"), p.emaLow)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pStab, "uInvEmaSpan"), p.invEffectiveSpan)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pStab, "uIsSceneCut"), if (cut) 1 else 0)
            draw()
            c.hasPrev = true
            c.writeIdx = prev
            val stableTex = c.stable[dst]

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, c.tempFbo)
            GLES30.glUseProgram(pH)
            bind(0, stableTex, pH, "uRawDepthTex")
            bind(1, guide, pH, "uGuideRgbTex")
            GLES30.glUniform2f(GLES30.glGetUniformLocation(pH, "uTexelSize"), 1f / n, 1f / n)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pH, "uFlipInputY"), 0)
            draw()
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, c.refinedFbo)
            GLES30.glUseProgram(pV)
            bind(0, c.temp, pV, "uTempDepthTex")
            bind(1, guide, pV, "uGuideRgbTex")
            GLES30.glUniform2f(GLES30.glGetUniformLocation(pV, "uTexelSize"), 1f / n, 1f / n)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pV, "uFlipInputY"), 0)
            draw()
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, c.jbuFbo)
            GLES30.glViewport(0, 0, cw, ch)
            GLES30.glUseProgram(pJbu)
            bind(0, c.refined, pJbu, "uRefinedDepthTex")
            bind(1, guide, pJbu, "uHiResGuideTex")
            GLES30.glUniform2f(GLES30.glGetUniformLocation(pJbu, "uSrcDepthTexel"), 1f / n, 1f / n)
            draw()
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, c.depthFbo)
            GLES30.glUseProgram(pContour)
            bind(0, c.jbu, pContour, "uJbuDepthTex")
            bind(1, guide, pContour, "uHiResGuideTex")
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pContour, "uAspect"), 16f / 9f)
            draw()
        }

        private fun readDepth(depthTex: Int): FloatArray {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, visFbo)
            GLES30.glViewport(0, 0, cw, ch)
            GLES30.glUseProgram(pVis)
            bind(0, depthTex, pVis, "uDepth")
            draw()
            visBuf.rewind()
            GLES30.glReadPixels(0, 0, cw, ch, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, visBuf)
            val out = FloatArray(cw * ch)
            for (i in out.indices) {
                val hi = visBuf.get(i * 4).toInt() and 0xFF
                val lo = visBuf.get(i * 4 + 1).toInt() and 0xFF
                out[i] = (hi * 256 + lo) / 65535f
            }
            return out
        }

        private fun renderStereo(depthTex: Int, guide: Int, video: Int) {
            val shift = level.maxShift
            val conv = level.convergence
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tileFbo)
            GLES30.glViewport(0, 0, tileCols, tileRows)
            GLES30.glUseProgram(pTile)
            bind(0, depthTex, pTile, "uDepthTex")
            GLES30.glUniform2f(GLES30.glGetUniformLocation(pTile, "uOutputSize"), outW.toFloat(), outH.toFloat())
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pTile, "uMaxShift"), shift)
            draw()

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, stereoFbo)
            GLES30.glViewport(0, 0, outW, outH)
            GLES30.glUseProgram(pInterior)
            bind(0, tileTex, pInterior, "uTileMaskTex")
            bind(1, depthTex, pInterior, "uDepthTex")
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, dummyOes)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pInterior, "uVideoTex"), 2)
            bind(3, video, pInterior, "uVideoTex2D")
            GLES30.glUniform2i(GLES30.glGetUniformLocation(pInterior, "uTileGrid"), tileCols, tileRows)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pInterior, "uUseTex2D"), 1)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(pInterior, "uStMatrix"), 1, false, identity, 0)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pInterior, "uMaxShift"), shift)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pInterior, "uConvergence"), conv)
            draw()

            GLES30.glUseProgram(pEdge)
            bind(0, tileTex, pEdge, "uTileMaskTex")
            bind(1, depthTex, pEdge, "uDepthTex")
            bind(2, guide, pEdge, "uGuideTex")
            GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, dummyOes)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pEdge, "uVideoTex"), 3)
            bind(4, video, pEdge, "uVideoTex2D")
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pEdge, "uTileCols"), tileCols)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(pEdge, "uOutputSize"), outW.toFloat(), outH.toFloat())
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pEdge, "uUseTex2D"), 1)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(pEdge, "uStMatrix"), 1, false, identity, 0)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(pEdge, "uDepthTexel"), 1f / cw, 1f / ch)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pEdge, "uEyeWidth"), outW * 0.5f)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pEdge, "uEyeHeight"), outH.toFloat())
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pEdge, "uMaxShift"), shift)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pEdge, "uConvergence"), conv)
            GLES30.glBindVertexArray(emptyVao)
            GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, tileCols * tileRows)
            GLES30.glBindVertexArray(0)
        }

        private fun renderStereoAndRead(depthTex: Int, guide: Int, video: Int): ByteArray {
            renderStereo(depthTex, guide, video)
            stereoBuf.rewind()
            GLES30.glReadPixels(0, 0, outW, outH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, stereoBuf)
            val arr = ByteArray(outW * outH * 4)
            stereoBuf.rewind()
            stereoBuf.get(arr)
            return arr
        }

        private fun saveDepthPng(depthTex: Int, file: File) {
            val d = readDepth(depthTex)
            val px = IntArray(cw * ch)
            for (y in 0 until ch) {
                for (x in 0 until cw) {
                    val v = (d[y * cw + x] * 255f).toInt().coerceIn(0, 255)
                    px[(ch - 1 - y) * cw + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                }
            }
            writePng(px, cw, ch, file)
        }

        /** Saves a crop of a bottom-up RGBA buffer with row stride [stride] pixels. */
        private fun saveRgba(buf: ByteArray, stride: Int, x0: Int, y0: Int, w: Int, h: Int, file: File) {
            val px = IntArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val i = ((y0 + y) * stride + (x0 + x)) * 4
                    val r = buf[i].toInt() and 0xFF
                    val g = buf[i + 1].toInt() and 0xFF
                    val b = buf[i + 2].toInt() and 0xFF
                    px[(h - 1 - y) * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            writePng(px, w, h, file)
        }

        private fun writePng(px: IntArray, w: Int, h: Int, file: File) {
            val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
            FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }

        private fun draw() {
            GLES30.glBindVertexArray(quadVao)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glBindVertexArray(0)
        }
    }

    private fun f3(v: Double) = "%.3f".format(v)
    private fun f4(v: Double) = "%.4f".format(v)

    private fun tex(intFmt: Int, w: Int, h: Int, fmt: Int, type: Int, filter: Int = GLES30.GL_LINEAR): Int {
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, intFmt, w, h, 0, fmt, type, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    private fun fbo(tex: Int): Int {
        val f = IntArray(1)
        GLES30.glGenFramebuffers(1, f, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) { "FBO incomplete" }
        return f[0]
    }

    private fun bind(unit: Int, tex: Int, prog: Int, uniform: String) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, uniform), unit)
    }

    private fun program(vs: String, fs: String): Int {
        fun sh(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val st = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, st, 0)
            check(st[0] != 0) { "Compile failed: ${GLES30.glGetShaderInfoLog(s)}" }
            return s
        }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, sh(GLES30.GL_VERTEX_SHADER, vs))
        GLES30.glAttachShader(p, sh(GLES30.GL_FRAGMENT_SHADER, fs))
        GLES30.glLinkProgram(p)
        val st = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, st, 0)
        check(st[0] != 0) { "Link failed: ${GLES30.glGetProgramInfoLog(p)}" }
        return p
    }

    companion object {
        private const val TAG = "TemporalHarness"

        private const val SPRITE_GLSL = """
float spriteAlpha(sampler2D fg, vec2 uv, vec4 sprite, vec4 fgCrop, out vec3 color) {
    vec2 local = (uv - sprite.xy) / sprite.zw;
    color = vec3(0.0);
    if (any(lessThan(local, vec2(0.0))) || any(greaterThan(local, vec2(1.0)))) return 0.0;
    vec2 src = fgCrop.xy + local * fgCrop.zw;
    color = texture(fg, src).rgb;
    float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));
    float key = smoothstep(0.10, 0.20, luma);
    float ell = 1.0 - smoothstep(0.80, 0.98, length((local - 0.5) / 0.5));
    return key * ell;
}
"""

        private const val CROP_FS = """#version 300 es
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform sampler2D uSrc;
uniform sampler2D uFg;
uniform vec4 uCrop;
uniform vec4 uSprite;
uniform vec4 uFgCrop;
uniform int uFgEnable;
uniform int uMaskOnly;
uniform float uNoise;
uniform float uSeed;
float hash(vec2 p) {
    p = fract(p * vec2(443.897, 441.423) + uSeed);
    p += dot(p, p.yx + 19.19);
    return fract((p.x + p.y) * p.x);
}
""" + SPRITE_GLSL + """
void main() {
    vec2 uv = vec2(vTexCoord.x, 1.0 - vTexCoord.y);
    vec3 fgc;
    float a = (uFgEnable != 0) ? spriteAlpha(uFg, uv, uSprite, uFgCrop, fgc) : 0.0;
    if (uMaskOnly != 0) {
        fragColor = vec4(vec3(a), 1.0);
        return;
    }
    vec2 p = vec2(uCrop.x + uv.x * uCrop.z, uCrop.y + uv.y * uCrop.w);
    vec3 c = mix(texture(uSrc, p).rgb, fgc, a);
    float nz = (hash(gl_FragCoord.xy) - 0.5) * 2.0 * uNoise;
    fragColor = vec4(clamp(c + nz, 0.0, 1.0), 1.0);
}
"""

        /** Ideal left eye: background-only stereo (left half) + sprite shifted by its disparity. */
        private const val IDEAL_FS = """#version 300 es
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform sampler2D uBgStereo;
uniform sampler2D uFg;
uniform vec4 uSprite;
uniform vec4 uFgCrop;
uniform float uShift;
""" + SPRITE_GLSL + """
void main() {
    vec3 bg = texture(uBgStereo, vec2(vTexCoord.x * 0.5, vTexCoord.y)).rgb;
    vec2 uv = vec2(vTexCoord.x - uShift, 1.0 - vTexCoord.y);
    vec3 fgc;
    float a = spriteAlpha(uFg, uv, uSprite, uFgCrop, fgc);
    fragColor = vec4(mix(bg, fgc, a), a);
}
"""

        private const val VIS_FS = """#version 300 es
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform sampler2D uDepth;
void main() {
    float d = clamp(texture(uDepth, vTexCoord).r, 0.0, 1.0);
    float v = floor(d * 65535.0 + 0.5);
    float hi = floor(v / 256.0);
    float lo = v - hi * 256.0;
    fragColor = vec4(hi / 255.0, lo / 255.0, 0.0, 1.0);
}
"""
    }
}
