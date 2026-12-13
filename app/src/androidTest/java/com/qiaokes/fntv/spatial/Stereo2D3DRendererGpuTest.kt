package com.qiaokes.fntv.spatial

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.CinemaStereoPass
import com.qiaokes.fntv.spatial.domain.model.DepthModel
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthAnythingEstimator
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.Stereo2D3DRenderer
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device Adreno verification for the production 2D-to-3D shaders:
 * - EGL_CONTEXT_PRIORITY_LOW_IMG, PBO readback, depth D0..D4 and tiled stereo T1..M3.
 * - Native RGB edge coverage and signed per-eye parallax at all playback strengths.
 * - Verifies zero contour linear distortion ("轮廓向的线形扭曲"):
 *   * Wide 6-texel (~22px) DA3 halo stripping & vertical straight-line invariance
 *   * 4-texel DA3 soft jelly-skirt flattening
 *   * Thin 3px foreground pole preservation across disocclusion trimming
 *   * Left & right eye occlusion symmetry (hardware Z-buffer + CCW culling)
 *   * Anime 3px pure-black ink outline retention with zero detached sky ghost
 *   * GPU brightness control
 */
@RunWith(AndroidJUnit4::class)
class Stereo2D3DRendererGpuTest {

    @Test
    fun compileBenchmarkAndVerifyV12StereoPipelineOnRealGpu() {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        assertTrue(display != EGL14.EGL_NO_DISPLAY)
        val ver = IntArray(2)
        assertTrue(EGL14.eglInitialize(display, ver, 0, ver, 1))

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT or 0x0040,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numCfg = IntArray(1)
        assertTrue(EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numCfg, 0))
        val cfg = configs[0]!!

        val exts = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS).orEmpty()
        val hasPriorityExt = exts.contains("EGL_IMG_context_priority")
        val eglCtx = if (hasPriorityExt) {
            EGL14.eglCreateContext(
                display, cfg, EGL14.EGL_NO_CONTEXT,
                intArrayOf(
                    EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                    Stereo2D3DRenderer.EGL_CONTEXT_PRIORITY_LEVEL_IMG,
                    Stereo2D3DRenderer.EGL_CONTEXT_PRIORITY_LOW_IMG,
                    EGL14.EGL_NONE,
                ),
                0,
            )
        } else {
            EGL14.eglCreateContext(
                display, cfg, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
                0,
            )
        }
        assertTrue(eglCtx != EGL14.EGL_NO_CONTEXT)
        var grantedPriority = -1
        if (hasPriorityExt) {
            val q = IntArray(1)
            if (EGL14.eglQueryContext(display, eglCtx, Stereo2D3DRenderer.EGL_CONTEXT_PRIORITY_LEVEL_IMG, q, 0)) {
                grantedPriority = q[0]
            }
        }
        Log.i(TAG, "EGL_IMG_context_priority supported=$hasPriorityExt granted=0x${Integer.toHexString(grantedPriority)}")

        val pbuf = EGL14.eglCreatePbufferSurface(
            display, cfg,
            intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE),
            0,
        )
        assertTrue(pbuf != EGL14.EGL_NO_SURFACE)
        assertTrue(EGL14.eglMakeCurrent(display, pbuf, pbuf, eglCtx))

        try {
            // 1. Compile ALL production V15 shaders directly on Adreno 840 driver.
            val pPass = compileProgram(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.PASSTHROUGH_FRAGMENT_SHADER)
            val pCopy = compileProgram(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.COPY_2D_FRAGMENT_SHADER)
            val pDown = compileProgram(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.DOWNSAMPLE_FRAGMENT_SHADER)
            val pStab = compileProgram(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.DEPTH_V12_STABILIZE_FS)
            val pH = compileProgram(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.DEPTH_V8_GUIDED_H_FS)
            val pV = compileProgram(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.DEPTH_V8_GUIDED_V_FS)
            val pJbu = compileProgram(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.DEPTH_V8_JBU_UPSAMPLE_FS)
            val pContour = compileProgram(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.DEPTH_V8_CONTOUR_UPSAMPLE_FS)
            val pTileMask = compileProgram(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.STEREO_V13_TILE_MASK_FS)
            val pInterior = compileProgram(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.STEREO_V13_INTERIOR_FS)
            val pEdge = compileProgram(Stereo2D3DRenderer.STEREO_V13_TILE_VS, Stereo2D3DRenderer.STEREO_V15_EDGE_FS)
            val pFinalCopy = compileProgram(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, Stereo2D3DRenderer.STEREO_V13_FINAL_COPY_FS)
            val pContourAa = compileProgram(Stereo2D3DRenderer.STEREO_V13_TILE_VS, Stereo2D3DRenderer.STEREO_V13_CONTOUR_AA_FS)
            val pSubtitle = compileProgram(Stereo2D3DRenderer.SUBTITLE_VERTEX_SHADER, Stereo2D3DRenderer.SUBTITLE_FRAGMENT_SHADER)
            assertEquals("Shader compile GL error", GLES30.GL_NO_ERROR, GLES30.glGetError())
            Log.i(TAG, "All 14 production V15 shaders compiled & linked cleanly on ${GLES30.glGetString(GLES30.GL_RENDERER)}")

            val srcW = 1920
            val srcH = 1080
            val modelN = DepthAnythingEstimator.MODEL_SIZE
            val outW = 3840
            val outH = 1080
            val tileCols = (outW + Stereo2D3DRenderer.TILE_PX - 1) / Stereo2D3DRenderer.TILE_PX
            val tileRows = (outH + Stereo2D3DRenderer.TILE_PX - 1) / Stereo2D3DRenderer.TILE_PX
            val cw = Stereo2D3DRenderer.CONTOUR_W
            val ch = Stereo2D3DRenderer.CONTOUR_H

            // 2. Build 1920x1080 synthetic scene: dark foreground head+shoulders over bright wall
            //    with crisp vertical architectural blinds (worst case for contour linear bending!).
            val srcRgb = ByteBuffer.allocateDirect(srcW * srcH * 4).order(ByteOrder.nativeOrder())
            for (y in 0 until srcH) {
                val ny = y.toFloat() / (srcH - 1)
                for (x in 0 until srcW) {
                    val nx = x.toFloat() / (srcW - 1)
                    val inFg = isForegroundSubject(nx, ny)
                    val r: Int
                    val g: Int
                    val b: Int
                    if (inFg) {
                        r = (42 + (nx * 45f).toInt()).coerceIn(0, 255)
                        g = (36 + (ny * 35f).toInt()).coerceIn(0, 255)
                        b = (48 + ((1f - nx) * 30f).toInt()).coerceIn(0, 255)
                    } else {
                        val blind = if (((x / 36) % 2) == 0) 232 else 172
                        r = blind
                        g = (blind - 6).coerceAtLeast(0)
                        b = (blind - 18).coerceAtLeast(0)
                    }
                    srcRgb.put(r.toByte()); srcRgb.put(g.toByte()); srcRgb.put(b.toByte()); srcRgb.put(255.toByte())
                }
            }
            srcRgb.rewind()

            // Top-down 518x518 coarse quantized depth + guide RGB (tests ViT staircase removal).
            val rawDepthBuf = ByteBuffer.allocateDirect(modelN * modelN * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val guideBuf = ByteBuffer.allocateDirect(modelN * modelN * 4).order(ByteOrder.nativeOrder())
            for (y in 0 until modelN) {
                val ny = 1f - y.toFloat() / (modelN - 1)
                for (x in 0 until modelN) {
                    val nx = x.toFloat() / (modelN - 1)
                    val qx = ((x / 2) * 2).toFloat() / (modelN - 1)
                    val qy = 1f - ((y / 2) * 2).toFloat() / (modelN - 1)
                    rawDepthBuf.put(if (isForegroundSubject(qx, qy)) 0.86f else 0.22f)
                    if (isForegroundSubject(nx, ny)) {
                        guideBuf.put(64.toByte()); guideBuf.put(52.toByte()); guideBuf.put(62.toByte()); guideBuf.put(255.toByte())
                    } else {
                        guideBuf.put(210.toByte()); guideBuf.put(204.toByte()); guideBuf.put(192.toByte()); guideBuf.put(255.toByte())
                    }
                }
            }
            rawDepthBuf.rewind()
            guideBuf.rewind()

            // Wide +5-texel (~18px at 1080p!) outward DA3 dilated halo onto bright wall.
            val haloDepthBuf = ByteBuffer.allocateDirect(modelN * modelN * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val dilate5 = 5.0f / (modelN - 1)
            for (y in 0 until modelN) {
                val ny = 1f - y.toFloat() / (modelN - 1)
                for (x in 0 until modelN) {
                    val nx = x.toFloat() / (modelN - 1)
                    val dilatedFg = isForegroundSubject(nx, ny) ||
                        isForegroundSubject(nx - dilate5, ny) ||
                        isForegroundSubject(nx + dilate5, ny)
                    haloDepthBuf.put(if (dilatedFg) 0.86f else 0.22f)
                }
            }
            haloDepthBuf.rewind()

            // Realistic 5-texel (~18px) DA3 soft "jelly skirt" sloping onto the wall.
            val skirtDepthBuf = ByteBuffer.allocateDirect(modelN * modelN * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (y in 0 until modelN) {
                val ny = 1f - y.toFloat() / (modelN - 1)
                for (x in 0 until modelN) {
                    val nx = x.toFloat() / (modelN - 1)
                    val t1 = 1f / (modelN - 1)
                    val t2 = 2f / (modelN - 1)
                    val t3 = 3.5f / (modelN - 1)
                    val t4 = 5.0f / (modelN - 1)
                    val d = when {
                        isForegroundSubject(nx, ny) -> 0.86f
                        isForegroundSubject(nx - t1, ny) || isForegroundSubject(nx + t1, ny) ||
                            isForegroundSubject(nx, ny - t1) || isForegroundSubject(nx, ny + t1) -> 0.72f
                        isForegroundSubject(nx - t2, ny) || isForegroundSubject(nx + t2, ny) ||
                            isForegroundSubject(nx, ny - t2) || isForegroundSubject(nx, ny + t2) -> 0.56f
                        isForegroundSubject(nx - t3, ny) || isForegroundSubject(nx + t3, ny) -> 0.42f
                        isForegroundSubject(nx - t4, ny) || isForegroundSubject(nx + t4, ny) -> 0.32f
                        else -> 0.22f
                    }
                    skirtDepthBuf.put(d)
                }
            }
            skirtDepthBuf.rewind()

            // Create textures & FBOs (V15 needs ZERO splat/class MRT FBOs!).
            val texs = IntArray(21)
            GLES30.glGenTextures(texs.size, texs, 0)
            val srcTex = texs[0]
            val guideTex = texs[1]
            val rawDepthTex = texs[2]
            val haloDepthTex = texs[3]
            val skirtDepthTex = texs[4]
            val tempDepthTex = texs[5]
            val refinedDepthTex = texs[6]
            val jbuDepthTex = texs[7]
            val contourDepthTex = texs[8]
            val finalTex = texs[9]
            val dummyOesTex = texs[10]
            val animeSrcTex = texs[11]
            val animeGuideTex = texs[12]
            val animeDepthTex = texs[13]
            val stableTex = texs[14]
            val rawZTex = texs[15]
            val tileMaskTex = texs[16]
            val poleSrcTex = texs[17]
            val poleGuideTex = texs[18]
            val poleDepthTex = texs[19]
            val stereoTex = texs[20]

            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, dummyOesTex)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

            setupTex(srcTex, GLES30.GL_RGBA8, srcW, srcH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, srcRgb)
            setupTex(guideTex, GLES30.GL_RGBA8, modelN, modelN, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, guideBuf)
            setupTex(rawDepthTex, GLES30.GL_R16F, modelN, modelN, GLES30.GL_RED, GLES30.GL_FLOAT, rawDepthBuf)
            setupTex(haloDepthTex, GLES30.GL_R16F, modelN, modelN, GLES30.GL_RED, GLES30.GL_FLOAT, haloDepthBuf)
            setupTex(skirtDepthTex, GLES30.GL_R16F, modelN, modelN, GLES30.GL_RED, GLES30.GL_FLOAT, skirtDepthBuf)
            setupTex(rawZTex, GLES30.GL_R32F, modelN, modelN, GLES30.GL_RED, GLES30.GL_FLOAT, rawDepthBuf, filter = GLES30.GL_NEAREST)
            setupTex(stableTex, GLES30.GL_R16F, modelN, modelN, GLES30.GL_RED, GLES30.GL_FLOAT, null)
            setupTex(tempDepthTex, GLES30.GL_RGBA16F, modelN, modelN, GLES30.GL_RGBA, GLES30.GL_FLOAT, null)
            setupTex(refinedDepthTex, GLES30.GL_RGBA16F, modelN, modelN, GLES30.GL_RGBA, GLES30.GL_FLOAT, null)
            setupTex(jbuDepthTex, GLES30.GL_RGBA16F, cw, ch, GLES30.GL_RGBA, GLES30.GL_FLOAT, null)
            setupTex(contourDepthTex, GLES30.GL_RGBA16F, cw, ch, GLES30.GL_RGBA, GLES30.GL_FLOAT, null)
            setupTex(tileMaskTex, GLES30.GL_R8, tileCols, tileRows, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, null, filter = GLES30.GL_NEAREST)
            setupTex(stereoTex, GLES30.GL_RGBA8, outW, outH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null, filter = GLES30.GL_LINEAR)
            setupTex(finalTex, GLES30.GL_RGBA8, outW, outH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)

            val fbos = IntArray(8)
            GLES30.glGenFramebuffers(fbos.size, fbos, 0)
            val stableFbo = attachFbo(fbos[0], stableTex)
            val tempFbo = attachFbo(fbos[1], tempDepthTex)
            val refinedFbo = attachFbo(fbos[2], refinedDepthTex)
            val jbuFbo = attachFbo(fbos[3], jbuDepthTex)
            val contourFbo = attachFbo(fbos[4], contourDepthTex)
            val finalFbo = attachFbo(fbos[5], finalTex)
            val tileMaskFbo = attachFbo(fbos[6], tileMaskTex)
            val stereoFbo = attachFbo(fbos[7], stereoTex)
            assertEquals("FBO setup GL error", GLES30.GL_NO_ERROR, GLES30.glGetError())

            // Zero-VBO/Zero-IBO empty VAO + fullscreen quad VAO.
            val vaos = IntArray(2)
            val bufs = IntArray(1)
            GLES30.glGenVertexArrays(2, vaos, 0)
            GLES30.glGenBuffers(1, bufs, 0)
            val quadVao = vaos[0]
            val emptyVao = vaos[1]
            val quadVbo = bufs[0]

            val quadData = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
                position(0)
            }
            GLES30.glBindVertexArray(quadVao)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 16 * 4, quadData, GLES30.GL_STATIC_DRAW)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

            fun drawQuadVao() {
                GLES30.glBindVertexArray(quadVao)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                GLES30.glBindVertexArray(0)
            }

            // 3. Test async PBO glReadPixels + glMapBufferRange on 518x518.
            val pboArr = IntArray(1)
            GLES30.glGenBuffers(1, pboArr, 0)
            val pbo = pboArr[0]
            val pboBytes = modelN * modelN * 4
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo)
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, pboBytes, null, GLES30.GL_STREAM_READ)
            val readTestFboArr = IntArray(1)
            GLES30.glGenFramebuffers(1, readTestFboArr, 0)
            attachFbo(readTestFboArr[0], guideTex)
            GLES30.glReadPixels(0, 0, modelN, modelN, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
            val mapped = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, pboBytes, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
            assertNotNull("PBO glMapBufferRange must succeed", mapped)
            val checkR = mapped!!.get(0).toInt() and 0xFF
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            assertTrue("Expected bright background pixel from PBO, got $checkR", checkR > 180)

            // Verify Pass D0 (DEPTH_V12_STABILIZE_FS) executes cleanly with GL_R32F texelFetch.
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, stableFbo)
            GLES30.glViewport(0, 0, modelN, modelN)
            GLES30.glUseProgram(pStab)
            bind2D(0, rawZTex, pStab, "uRawDepthTex")
            bind2D(1, stableTex, pStab, "uPrevStableTex")
            bind2D(2, srcTex, pStab, "uCurrGuideTex")
            bind2D(3, srcTex, pStab, "uPrevGuideTex")
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pStab, "uZFloor"), 0.1f)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pStab, "uEmaLow"), 1.0f)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pStab, "uInvEmaSpan"), 0.25f)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pStab, "uIsSceneCut"), 1)
            drawQuadVao()
            assertEquals("Pass D0 GL error", GLES30.GL_NO_ERROR, GLES30.glGetError())

            val identity = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

            // 4. Depth Pre-Filter (D1..D4: Wide Halo Strip + 13-tap Star JBU + RGB-Locked Contour).
            fun runDepthPasses(
                depthInputTex: Int,
                guide518Tex: Int = guideTex,
                hiResGuideTex: Int = srcTex,
                flipInputY: Int = 1,
            ) {
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tempFbo)
                GLES30.glViewport(0, 0, modelN, modelN)
                GLES30.glUseProgram(pH)
                bind2D(0, depthInputTex, pH, "uRawDepthTex")
                bind2D(1, guide518Tex, pH, "uGuideRgbTex")
                GLES30.glUniform2f(GLES30.glGetUniformLocation(pH, "uTexelSize"), 1f / modelN, 1f / modelN)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pH, "uFlipInputY"), flipInputY)
                drawQuadVao()

                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, refinedFbo)
                GLES30.glViewport(0, 0, modelN, modelN)
                GLES30.glUseProgram(pV)
                bind2D(0, tempDepthTex, pV, "uTempDepthTex")
                bind2D(1, guide518Tex, pV, "uGuideRgbTex")
                GLES30.glUniform2f(GLES30.glGetUniformLocation(pV, "uTexelSize"), 1f / modelN, 1f / modelN)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pV, "uFlipInputY"), flipInputY)
                drawQuadVao()

                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, jbuFbo)
                GLES30.glViewport(0, 0, cw, ch)
                GLES30.glUseProgram(pJbu)
                bind2D(0, refinedDepthTex, pJbu, "uRefinedDepthTex")
                bind2D(1, hiResGuideTex, pJbu, "uHiResGuideTex")
                GLES30.glUniform2f(GLES30.glGetUniformLocation(pJbu, "uSrcDepthTexel"), 1f / modelN, 1f / modelN)
                drawQuadVao()

                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, contourFbo)
                GLES30.glViewport(0, 0, cw, ch)
                GLES30.glUseProgram(pContour)
                bind2D(0, jbuDepthTex, pContour, "uJbuDepthTex")
                bind2D(1, hiResGuideTex, pContour, "uHiResGuideTex")
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pContour, "uAspect"), 16f / 9f)
                drawQuadVao()
            }

            repeat(8) { runDepthPasses(rawDepthTex) }
            GLES30.glFinish()
            val tD0 = SystemClock.elapsedRealtimeNanos()
            repeat(15) { runDepthPasses(rawDepthTex) }
            GLES30.glFinish()
            val depthPassMs = (SystemClock.elapsedRealtimeNanos() - tD0) / 15_000_000f

            // 5. V15 Pass T1 (160x45 TileMask) + M2a (100% Interior) + M2b (Tile-Culled Continuous IVT) + M3a/M3b!
            fun runTileMaskOnly(maxShift: Float = 0.0135f) {
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tileMaskFbo)
                GLES30.glViewport(0, 0, tileCols, tileRows)
                GLES30.glUseProgram(pTileMask)
                bind2D(0, contourDepthTex, pTileMask, "uDepthTex")
                GLES30.glUniform2f(GLES30.glGetUniformLocation(pTileMask, "uOutputSize"), outW.toFloat(), outH.toFloat())
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pTileMask, "uMaxShift"), maxShift)
                drawQuadVao()
            }

            fun runInteriorOnly(
                videoRgbTex: Int = srcTex,
                maxShift: Float = 0.0135f,
                convergence: Float = 0.54f,
            ) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, stereoFbo)
                GLES30.glViewport(0, 0, outW, outH)
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glUseProgram(pInterior)
                bind2D(0, tileMaskTex, pInterior, "uTileMaskTex")
                bind2D(1, contourDepthTex, pInterior, "uDepthTex")
                GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, dummyOesTex)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pInterior, "uVideoTex"), 2)
                bind2D(3, videoRgbTex, pInterior, "uVideoTex2D")
                GLES30.glUniform2i(GLES30.glGetUniformLocation(pInterior, "uTileGrid"), tileCols, tileRows)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pInterior, "uUseTex2D"), 1)
                GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(pInterior, "uStMatrix"), 1, false, identity, 0)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pInterior, "uMaxShift"), maxShift)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pInterior, "uConvergence"), convergence)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pInterior, "uToneMapMode"), 0)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pInterior, "uApplyLook"), 0)
                drawQuadVao()
            }

            fun runEdgeTilesOnly(
                videoRgbTex: Int = srcTex,
                guideRgbTex: Int = srcTex,
                maxShift: Float = 0.0135f,
                convergence: Float = 0.54f,
            ) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, stereoFbo)
                GLES30.glViewport(0, 0, outW, outH)
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glUseProgram(pEdge)
                bind2D(0, tileMaskTex, pEdge, "uTileMaskTex")
                bind2D(1, contourDepthTex, pEdge, "uDepthTex")
                bind2D(2, guideRgbTex, pEdge, "uGuideTex")
                GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, dummyOesTex)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pEdge, "uVideoTex"), 3)
                bind2D(4, videoRgbTex, pEdge, "uVideoTex2D")
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pEdge, "uTileCols"), tileCols)
                GLES30.glUniform2f(GLES30.glGetUniformLocation(pEdge, "uOutputSize"), outW.toFloat(), outH.toFloat())
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pEdge, "uUseTex2D"), 1)
                GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(pEdge, "uStMatrix"), 1, false, identity, 0)
                GLES30.glUniform2f(GLES30.glGetUniformLocation(pEdge, "uDepthTexel"), 1f / cw, 1f / ch)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pEdge, "uEyeWidth"), outW * 0.5f)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pEdge, "uEyeHeight"), outH.toFloat())
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pEdge, "uMaxShift"), maxShift)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pEdge, "uConvergence"), convergence)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pEdge, "uToneMapMode"), 0)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pEdge, "uApplyLook"), 0)
                GLES30.glBindVertexArray(emptyVao)
                GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, tileCols * tileRows)
                GLES30.glBindVertexArray(0)
            }

            fun runContourAaPass(
                brightness: Float = 1.0f,
                videoRgbTex: Int = srcTex,
            ) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, finalFbo)
                GLES30.glViewport(0, 0, outW, outH)
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glUseProgram(pFinalCopy)
                bind2D(0, stereoTex, pFinalCopy, "uStereoTex")
                bind2D(1, tileMaskTex, pFinalCopy, "uTileMaskTex")
                GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, dummyOesTex)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pFinalCopy, "uVideoTex"), 2)
                bind2D(3, videoRgbTex, pFinalCopy, "uVideoTex2D")
                GLES30.glUniform2i(GLES30.glGetUniformLocation(pFinalCopy, "uTileGrid"), tileCols, tileRows)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pFinalCopy, "uUseTex2D"), 1)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pFinalCopy, "uSbsBypass"), 0)
                GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(pFinalCopy, "uStMatrix"), 1, false, identity, 0)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pFinalCopy, "uToneMapMode"), 0)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pFinalCopy, "uBrightness"), brightness)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pFinalCopy, "uRevealProgress"), -1f)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pFinalCopy, "uApplyLook"), 0)
                drawQuadVao()

                GLES30.glUseProgram(pContourAa)
                bind2D(0, stereoTex, pContourAa, "uStereoTex")
                bind2D(1, tileMaskTex, pContourAa, "uTileMaskTex")
                GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, dummyOesTex)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pContourAa, "uVideoTex"), 2)
                bind2D(3, videoRgbTex, pContourAa, "uVideoTex2D")
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pContourAa, "uTileCols"), tileCols)
                GLES30.glUniform2f(GLES30.glGetUniformLocation(pContourAa, "uOutputSize"), outW.toFloat(), outH.toFloat())
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pContourAa, "uUseTex2D"), 1)
                GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(pContourAa, "uStMatrix"), 1, false, identity, 0)
                GLES30.glUniform2f(GLES30.glGetUniformLocation(pContourAa, "uTexelSize"), 1f / outW, 1f / outH)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pContourAa, "uToneMapMode"), 0)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pContourAa, "uBrightness"), brightness)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pContourAa, "uRevealProgress"), -1f)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pContourAa, "uApplyLook"), 0)
                GLES30.glBindVertexArray(emptyVao)
                GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, tileCols * tileRows)
                GLES30.glBindVertexArray(0)
            }

            fun runStereoPasses(
                brightness: Float = 1.0f,
                videoRgbTex: Int = srcTex,
                guideRgbTex: Int = srcTex,
                maxShift: Float = 0.0135f,
                convergence: Float = 0.54f,
                updateMask: Boolean = true,
            ) {
                if (updateMask) {
                    runTileMaskOnly(maxShift)
                }
                runInteriorOnly(videoRgbTex, maxShift, convergence)
                runEdgeTilesOnly(videoRgbTex, guideRgbTex, maxShift, convergence)
                runContourAaPass(brightness, videoRgbTex)
            }

            repeat(3) { runStereoPasses() }
            GLES30.glFinish()
            val tM175 = SystemClock.elapsedRealtimeNanos()
            repeat(20) { runTileMaskOnly() }
            GLES30.glFinish()
            val tileMaskMs = (SystemClock.elapsedRealtimeNanos() - tM175) / 20_000_000f

            val tM2a = SystemClock.elapsedRealtimeNanos()
            repeat(20) { runInteriorOnly() }
            GLES30.glFinish()
            val interiorMs = (SystemClock.elapsedRealtimeNanos() - tM2a) / 20_000_000f

            val tM2b = SystemClock.elapsedRealtimeNanos()
            repeat(20) { runEdgeTilesOnly() }
            GLES30.glFinish()
            val edgeTilesMs = (SystemClock.elapsedRealtimeNanos() - tM2b) / 20_000_000f

            val tM3 = SystemClock.elapsedRealtimeNanos()
            repeat(20) { runContourAaPass() }
            GLES30.glFinish()
            val contourAaMs = (SystemClock.elapsedRealtimeNanos() - tM3) / 20_000_000f

            val tS0 = SystemClock.elapsedRealtimeNanos()
            repeat(20) { runStereoPasses(updateMask = true) }
            GLES30.glFinish()
            val stereoFullMs = (SystemClock.elapsedRealtimeNanos() - tS0) / 20_000_000f

            val tCached0 = SystemClock.elapsedRealtimeNanos()
            repeat(20) { runStereoPasses(updateMask = false) }
            GLES30.glFinish()
            val stereoCachedMs = (SystemClock.elapsedRealtimeNanos() - tCached0) / 20_000_000f
            assertEquals("Stereo render GL error", GLES30.GL_NO_ERROR, GLES30.glGetError())

            Log.i(
                TAG,
                "V15 GPU BENCHMARK (Adreno 840 @ 3840x1080, depth=${cw}x${ch}): " +
                    "depthD1..D4=${"%.2f".format(depthPassMs)}ms, " +
                    "tileMaskT1=${"%.2f".format(tileMaskMs)}ms, " +
                    "interiorM2a=${"%.2f".format(interiorMs)}ms, " +
                    "edgeM2b=${"%.2f".format(edgeTilesMs)}ms, " +
                    "contourAA_M3=${"%.2f".format(contourAaMs)}ms, " +
                    "cachedM2M3=${"%.2f".format(stereoCachedMs)}ms, " +
                    "totalFull=${"%.2f".format(stereoFullMs)}ms, " +
                    "lowPriorityGranted=${grantedPriority == Stereo2D3DRenderer.EGL_CONTEXT_PRIORITY_LOW_IMG}",
            )

            // 6. Verify silhouette integrity in BOTH Left AND Right eyes (zero rubber stretch,
            //    zero background overwriting foreground, zero holes in head).
            val rowW = 480
            val rowBuf = ByteBuffer.allocateDirect(rowW * 4).order(ByteOrder.nativeOrder())
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, finalFbo)
            GLES30.glReadPixels(720, 689, rowW, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowBuf)
            rowBuf.rewind()
            fun redAt(sx: Int): Int = rowBuf.get(sx * 4).toInt() and 0xFF
            // Exact left-eye disocclusion gap spans sx=75..90 (795..810px); true left cheek sits at sx=91.3 (811.3px)!
            for (sx in 76..90) {
                assertTrue("Left eye disocclusion gap contaminated at sx=$sx, got R=${redAt(sx)}", redAt(sx) >= 165)
            }
            for (sx in 100..395) {
                assertTrue("Left eye foreground head broken at sx=$sx, got R=${redAt(sx)}", redAt(sx) <= 85)
            }
            assertTrue("Left eye right cheek failed to exit cleanly, got R=${redAt(406)}", redAt(406) >= 160)

            // Right eye symmetry check (offset +1920px; head shifts LEFT by ~8px!).
            rowBuf.rewind()
            GLES30.glReadPixels(1920 + 720, 689, rowW, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowBuf)
            rowBuf.rewind()
            for (sx in 90..380) {
                assertTrue("Right eye foreground head overwritten at sx=$sx, got R=${redAt(sx)}", redAt(sx) <= 85)
            }
            for (sx in 395..410) {
                assertTrue("Right eye disocclusion gap contaminated at sx=$sx, got R=${redAt(sx)}", redAt(sx) >= 165)
            }

            // 7. Verify WIDE +5-texel (~18px!) DA3 halo stripping & ZERO straight-line contour bending!
            runDepthPasses(haloDepthTex)
            runStereoPasses()
            GLES30.glFinish()
            val haloDepthRow = ByteBuffer.allocateDirect(cw * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, contourFbo)
            GLES30.glReadPixels(0, (689 * ch) / srcH, cw, 1, GLES30.GL_RGBA, GLES30.GL_FLOAT, haloDepthRow)
            haloDepthRow.rewind()
            val leftHaloIdx = (425 * cw) / 1024
            val rightHaloIdx = (598 * cw) / 1024
            val centerIdx = cw / 2
            val leftHaloD = haloDepthRow.get(leftHaloIdx * 4)
            val rightHaloD = haloDepthRow.get(rightHaloIdx * 4)
            val headCenterD = haloDepthRow.get(centerIdx * 4)
            assertTrue("Left +5-texel DA3 halo was NOT stripped (d=$leftHaloD)", leftHaloD <= 0.30f)
            assertTrue("Right +5-texel DA3 halo was NOT stripped (d=$rightHaloD)", rightHaloD <= 0.30f)
            assertTrue("Head interior depth corrupted (d=$headCenterD)", headCenterD >= 0.80f)

            // Straight-line vertical blind invariance right outside the contour!
            // Blind boundary at x=756 (36*21) sits just outside left cheek (x=797..803);
            // compare its warped screen X at y=980 (far above head) vs y=689 (right beside cheek!).
            fun findBlindEdgeX(yRow: Int, startX: Int = 700, width: Int = 36): Int {
                val strip = ByteBuffer.allocateDirect(width * 4).order(ByteOrder.nativeOrder())
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, finalFbo)
                GLES30.glReadPixels(startX, yRow, width, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, strip)
                strip.rewind()
                var bestX = -1
                var bestDiff = 0
                for (dx in 2 until (width - 2)) {
                    val rPrev = strip.get((dx - 1) * 4).toInt() and 0xFF
                    val rNext = strip.get((dx + 1) * 4).toInt() and 0xFF
                    val diff = abs(rNext - rPrev)
                    if (diff > bestDiff && rPrev >= 150 && rNext >= 150) {
                        bestDiff = diff
                        bestX = startX + dx
                    }
                }
                return bestX
            }
            val blindRefX = findBlindEdgeX(980)
            val blindNearContourX = findBlindEdgeX(689)
            assertTrue("Could not detect vertical blind edge (ref=$blindRefX near=$blindNearContourX)", blindRefX > 0 && blindNearContourX > 0)
            assertTrue(
                "Vertical background line bent near contour! refX=$blindRefX nearContourX=$blindNearContourX",
                abs(blindNearContourX - blindRefX) <= 1,
            )
            // Also verify vertical blind straightness right above the 45° left sloped shoulder (y=448,
            // where the shoulder edge sits at y=435 at x=711 — right in the disocclusion zone!).
            val blindNearShoulderX = findBlindEdgeX(448)
            assertTrue(
                "Vertical background line bent along 45° sloped shoulder! refX=$blindRefX nearShoulderX=$blindNearShoulderX",
                abs(blindNearShoulderX - blindRefX) <= 1,
            )

            // Save a 600x600 visual diagnostic PNG of the +5-texel halo-stripped left-eye contour +
            // vertical blinds so we can visually inspect contour linearity pixel-by-pixel!
            saveCropPng(finalFbo, 660, 260, 600, 600, "v12_diag_halo_blinds.png")

            // 8. Verify 5-texel (~18px) DA3 soft "jelly skirt" flattening.
            runDepthPasses(skirtDepthTex)
            runStereoPasses(brightness = 1.0f)
            GLES30.glFinish()
            haloDepthRow.rewind()
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, contourFbo)
            GLES30.glReadPixels(0, (689 * ch) / srcH, cw, 1, GLES30.GL_RGBA, GLES30.GL_FLOAT, haloDepthRow)
            haloDepthRow.rewind()
            val leftSkirtD = haloDepthRow.get(leftHaloIdx * 4)
            val rightSkirtD = haloDepthRow.get(rightHaloIdx * 4)
            val skirtHeadD = haloDepthRow.get(centerIdx * 4)
            assertTrue("Left soft DA3 jelly skirt was NOT flattened (d=$leftSkirtD)", leftSkirtD <= 0.30f)
            assertTrue("Right soft DA3 jelly skirt was NOT flattened (d=$rightSkirtD)", rightSkirtD <= 0.30f)
            assertTrue("Head interior depth corrupted on skirt input (d=$skirtHeadD)", skirtHeadD >= 0.80f)

            // 9. Verify GPU video brightness control (0.50 dim + 1.40 highlight-safe brighten).
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, finalFbo)
            rowBuf.rewind()
            GLES30.glReadPixels(720, 689, rowW, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowBuf)
            rowBuf.rewind()
            val headRBase = redAt(240)

            runStereoPasses(brightness = 0.50f, updateMask = false)
            GLES30.glFinish()
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, finalFbo)
            rowBuf.rewind()
            GLES30.glReadPixels(720, 689, rowW, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowBuf)
            rowBuf.rewind()
            val headRDim = redAt(240)
            assertTrue("Expected 50% dim to darken head (base=$headRBase, dim=$headRDim)", headRDim in (headRBase / 3)..(headRBase * 2 / 3))

            runStereoPasses(brightness = 1.40f, updateMask = false)
            GLES30.glFinish()
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, finalFbo)
            rowBuf.rewind()
            GLES30.glReadPixels(720, 689, rowW, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowBuf)
            rowBuf.rewind()
            val headRBright = redAt(240)
            assertTrue("Expected 140% brightness to lift dark head (base=$headRBase, bright=$headRBright)", headRBright > headRBase + 15)

            // 10. Cel-Shaded Anime Black-Ink-Outline Regression Check.
            val animeSrcBuf = ByteBuffer.allocateDirect(srcW * srcH * 4).order(ByteOrder.nativeOrder())
            for (y in 0 until srcH) {
                val ny = y.toFloat() / (srcH - 1)
                for (x in 0 until srcW) {
                    val nx = x.toFloat() / (srcW - 1)
                    val headDist = hypot((nx - 0.50f) * (16f / 9f), ny - 0.64f)
                    val r: Int; val g: Int; val b: Int
                    when {
                        headDist < 0.141f -> { r = 245; g = 198; b = 162 }
                        headDist < 0.145f -> { r = 15; g = 15; b = 15 }
                        else -> { r = 105; g = 185; b = 245 }
                    }
                    animeSrcBuf.put(r.toByte()); animeSrcBuf.put(g.toByte()); animeSrcBuf.put(b.toByte()); animeSrcBuf.put(255.toByte())
                }
            }
            animeSrcBuf.rewind()
            val animeGuideBuf = ByteBuffer.allocateDirect(modelN * modelN * 4).order(ByteOrder.nativeOrder())
            val animeDepthBuf = ByteBuffer.allocateDirect(modelN * modelN * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (y in 0 until modelN) {
                val ny = 1f - y.toFloat() / (modelN - 1)
                for (x in 0 until modelN) {
                    val nx = x.toFloat() / (modelN - 1)
                    val headDist = hypot((nx - 0.50f) * (16f / 9f), ny - 0.64f)
                    when {
                        headDist < 0.141f -> {
                            animeGuideBuf.put(245.toByte()); animeGuideBuf.put(198.toByte()); animeGuideBuf.put(162.toByte()); animeGuideBuf.put(255.toByte())
                            animeDepthBuf.put(0.86f)
                        }
                        headDist < 0.146f -> {
                            animeGuideBuf.put(15.toByte()); animeGuideBuf.put(15.toByte()); animeGuideBuf.put(15.toByte()); animeGuideBuf.put(255.toByte())
                            animeDepthBuf.put(0.50f)
                        }
                        else -> {
                            animeGuideBuf.put(105.toByte()); animeGuideBuf.put(185.toByte()); animeGuideBuf.put(245.toByte()); animeGuideBuf.put(255.toByte())
                            animeDepthBuf.put(0.18f)
                        }
                    }
                }
            }
            animeGuideBuf.rewind()
            animeDepthBuf.rewind()
            setupTex(animeSrcTex, GLES30.GL_RGBA8, srcW, srcH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, animeSrcBuf)
            setupTex(animeGuideTex, GLES30.GL_RGBA8, modelN, modelN, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, animeGuideBuf)
            setupTex(animeDepthTex, GLES30.GL_R16F, modelN, modelN, GLES30.GL_RED, GLES30.GL_FLOAT, animeDepthBuf)

            runDepthPasses(animeDepthTex, animeGuideTex, animeSrcTex)
            runStereoPasses(brightness = 1.0f, videoRgbTex = animeSrcTex, guideRgbTex = animeSrcTex)
            GLES30.glFinish()
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, finalFbo)
            rowBuf.rewind()
            GLES30.glReadPixels(720, 689, rowW, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowBuf)
            rowBuf.rewind()
            fun blueAt(sx: Int): Int = rowBuf.get(sx * 4 + 2).toInt() and 0xFF
            for (sx in 74..88) {
                val r = redAt(sx)
                val b = blueAt(sx)
                assertTrue("Anime black outline detached/smeared into sky gap at sx=$sx (R=$r, B=$b)", b >= 210 && r in 80..145)
            }
            var minLeftOutlineR = 255
            for (sx in 92..112) minLeftOutlineR = minOf(minLeftOutlineR, redAt(sx))
            var minRightOutlineR = 255
            for (sx in 390..414) minRightOutlineR = minOf(minRightOutlineR, redAt(sx))
            assertTrue("Anime left cheek black outline was erased! (minR=$minLeftOutlineR)", minLeftOutlineR <= 80)
            assertTrue("Anime right cheek black outline was erased! (minR=$minRightOutlineR)", minRightOutlineR <= 80)
            for (sx in 114..388) {
                val r = redAt(sx)
                val b = blueAt(sx)
                assertTrue("Anime face interior corrupted at sx=$sx (R=$r, B=$b)", r >= 220 && b <= 185)
            }
            for (checkY in intArrayOf(854, 528)) {
                rowBuf.rewind()
                GLES30.glReadPixels(720, checkY, rowW, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowBuf)
                rowBuf.rewind()
                for (sx in 180..310) {
                    val b = blueAt(sx)
                    assertTrue("Detached anime outline ghost arc at y=$checkY sx=$sx (B=$b)", b >= 210)
                }
            }

            // 11. Thin Sub-Cell (7px < 7.5px splat cell!) Foreground Vertical Rod Preservation Check:
            //     verifies Thin-Object Catch recovers sub-cell foreground rods cleanly in BOTH eyes!
            val poleSrcBuf = ByteBuffer.allocateDirect(srcW * srcH * 4).order(ByteOrder.nativeOrder())
            for (y in 0 until srcH) {
                for (x in 0 until srcW) {
                    val onPole = x in 957..963 && y in 200..880
                    val r = if (onPole) 28 else 224
                    val g = if (onPole) 30 else 220
                    val b = if (onPole) 36 else 210
                    poleSrcBuf.put(r.toByte()); poleSrcBuf.put(g.toByte()); poleSrcBuf.put(b.toByte()); poleSrcBuf.put(255.toByte())
                }
            }
            poleSrcBuf.rewind()
            val poleGuideBuf = ByteBuffer.allocateDirect(modelN * modelN * 4).order(ByteOrder.nativeOrder())
            val poleDepthBuf = ByteBuffer.allocateDirect(modelN * modelN * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (y in 0 until modelN) {
                val ny = 1f - y.toFloat() / (modelN - 1)
                for (x in 0 until modelN) {
                    val nx = x.toFloat() / (modelN - 1)
                    val onPole = nx in (956f / srcW)..(964f / srcW) && ny in (200f / srcH)..(880f / srcH)
                    if (onPole) {
                        poleGuideBuf.put(28.toByte()); poleGuideBuf.put(30.toByte()); poleGuideBuf.put(36.toByte()); poleGuideBuf.put(255.toByte())
                        poleDepthBuf.put(0.86f)
                    } else {
                        poleGuideBuf.put(224.toByte()); poleGuideBuf.put(220.toByte()); poleGuideBuf.put(210.toByte()); poleGuideBuf.put(255.toByte())
                        poleDepthBuf.put(0.22f)
                    }
                }
            }
            poleGuideBuf.rewind()
            poleDepthBuf.rewind()
            setupTex(poleSrcTex, GLES30.GL_RGBA8, srcW, srcH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, poleSrcBuf)
            setupTex(poleGuideTex, GLES30.GL_RGBA8, modelN, modelN, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, poleGuideBuf)
            setupTex(poleDepthTex, GLES30.GL_R16F, modelN, modelN, GLES30.GL_RED, GLES30.GL_FLOAT, poleDepthBuf)

            runDepthPasses(poleDepthTex, poleGuideTex, poleSrcTex)
            runStereoPasses(brightness = 1.0f, videoRgbTex = poleSrcTex, guideRgbTex = poleSrcTex)
            GLES30.glFinish()
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, finalFbo)
            rowBuf.rewind()
            GLES30.glReadPixels(920, 540, 100, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowBuf)
            rowBuf.rewind()
            var poleSolidL = 0
            var poleAaL = 0
            for (dx in 0 until 100) {
                val r = redAt(dx)
                if (r < 90) poleSolidL++
                if (r < 160) poleAaL++
            }
            rowBuf.rewind()
            GLES30.glReadPixels(1920 + 920, 540, 100, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowBuf)
            rowBuf.rewind()
            var poleSolidR = 0
            var poleAaR = 0
            for (dx in 0 until 100) {
                val r = redAt(dx)
                if (r < 90) poleSolidR++
                if (r < 160) poleAaR++
            }
            Log.i(TAG, "Thin sub-cell 7px foreground rod: leftEye=${poleSolidL}px solid (${poleAaL}px w/AA), rightEye=${poleSolidR}px solid (${poleAaR}px w/AA)")
            assertTrue("Thin sub-cell foreground rod erased in left eye! (solid=$poleSolidL)", poleSolidL >= 2)
            assertTrue("Thin sub-cell foreground rod erased in right eye! (solid=$poleSolidR)", poleSolidR >= 2)

            assertTrue("V15 Stereo pass took too long: ${stereoFullMs}ms", stereoFullMs < 5.0f)
            assertTrue("V15 Cached M2+M3 pass took too long: ${stereoCachedMs}ms", stereoCachedMs < 4.5f)

            // 12. REALISTIC CINEMA CURVED-3D SCENE AT level=LIGHT (0.0080, conv=0.58):
            //     Curved 3D foreground depth (0.56 at rim -> 0.88 at center), receding perspective
            //     background wall (0.18 -> 0.42) with vertical blinds + dark shadow behind dark hair,
            //     4:2:0-style chroma blocks, AND full Pass D0 -> D1..D4 pipeline!
            val realSrcBuf = ByteBuffer.allocateDirect(srcW * srcH * 4).order(ByteOrder.nativeOrder())
            for (y in 0 until srcH) {
                val ny = y.toFloat() / (srcH - 1)
                for (x in 0 until srcW) {
                    val nx = x.toFloat() / (srcW - 1)
                    val dx = (nx - 0.50f) * (16f / 9f)
                    val headR = hypot(dx, ny - 0.64f)
                    val shoulderTop = 0.50f - 0.42f * abs(dx)
                    val inHead = headR < 0.145f
                    val inBody = ny < shoulderTop && abs(dx) < 0.34f
                    val r: Int; val g: Int; val b: Int
                    if (inHead) {
                        val isHair = ny > 0.67f || abs(dx) > 0.105f
                        if (isHair) {
                            r = 34; g = 28; b = 26
                        } else {
                            // Soft 3D shaded skin (matches bright/warm live-action face)
                            val shade = (1f - (headR / 0.145f) * 0.35f).coerceIn(0.55f, 1.0f)
                            r = (224f * shade).toInt(); g = (176f * shade).toInt(); b = (148f * shade).toInt()
                        }
                    } else if (inBody) {
                        // Textured dark jacket (with subtle 4:2:0-like block variation)
                        val weave = (((x / 4) + (y / 4)) and 1) * 8
                        r = 46 + weave; g = 52 + weave; b = 64 + weave
                    } else {
                        // Background: vertical blinds on right, dim shadowed wall on left behind dark hair!
                        val blind = if (((x / 36) % 2) == 0) 226 else 174
                        val shadow = if (nx < 0.46f && ny > 0.48f && ny < 0.80f) 0.28f else 1.0f
                        r = (blind * shadow).toInt()
                        g = ((blind - 8) * shadow).toInt()
                        b = ((blind - 18) * shadow).toInt()
                    }
                    realSrcBuf.put(r.toByte()); realSrcBuf.put(g.toByte()); realSrcBuf.put(b.toByte()); realSrcBuf.put(255.toByte())
                }
            }
            realSrcBuf.rewind()

            // Top-down 518x518 realistic curved continuous raw depth Z (fed through Pass D0!) + guide.
            val realZBuf = ByteBuffer.allocateDirect(modelN * modelN * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val realGuideBuf = ByteBuffer.allocateDirect(modelN * modelN * 4).order(ByteOrder.nativeOrder())
            for (y in 0 until modelN) {
                val ny = 1f - y.toFloat() / (modelN - 1)
                for (x in 0 until modelN) {
                    val nx = x.toFloat() / (modelN - 1)
                    val dx = (nx - 0.50f) * (16f / 9f)
                    val headR = hypot(dx, ny - 0.64f)
                    val shoulderTop = 0.50f - 0.42f * abs(dx)
                    val inHead = headR < 0.145f
                    val inBody = ny < shoulderTop && abs(dx) < 0.34f
                    val targetDisp = when {
                        inHead -> {
                            // Realistic curved 3D head dome: 0.58 at rim -> 0.88 at center!
                            val t = (1f - (headR / 0.145f).coerceIn(0f, 1f))
                            0.58f + 0.30f * kotlin.math.sqrt(t)
                        }
                        inBody -> {
                            // Realistic curved 3D torso/shoulders: 0.56 at outer sleeve -> 0.82 at chest!
                            val edgeDist = minOf((0.34f - abs(dx)) / 0.34f, (shoulderTop - ny) / 0.22f).coerceIn(0f, 1f)
                            0.56f + 0.26f * kotlin.math.sqrt(edgeDist)
                        }
                        else -> {
                            // Receding perspective hallway wall + floor (continuous gradient 0.18..0.44!)
                            (0.18f + 0.24f * (1f - ny) + 0.06f * abs(nx - 0.5f)).coerceIn(0.16f, 0.46f)
                        }
                    }
                    // Invert into raw Z so Pass D0 recovers `disp = 1 / z` (range 1..5 -> norm 0..1).
                    val rawDisp = 1.0f + targetDisp * 4.0f
                    realZBuf.put(1.0f / rawDisp)

                    val pxX = (nx * (srcW - 1)).toInt()
                    val pxY = (ny * (srcH - 1)).toInt()
                    val srcIdx = (pxY * srcW + pxX) * 4
                    realGuideBuf.put(realSrcBuf.get(srcIdx))
                    realGuideBuf.put(realSrcBuf.get(srcIdx + 1))
                    realGuideBuf.put(realSrcBuf.get(srcIdx + 2))
                    realGuideBuf.put(255.toByte())
                }
            }
            realZBuf.rewind()
            realGuideBuf.rewind()

            val realTexs = IntArray(3)
            GLES30.glGenTextures(3, realTexs, 0)
            val realSrcTex = realTexs[0]
            val realGuideTex = realTexs[1]
            val realRawZTex = realTexs[2]
            setupTex(realSrcTex, GLES30.GL_RGBA8, srcW, srcH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, realSrcBuf)
            setupTex(realGuideTex, GLES30.GL_RGBA8, modelN, modelN, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, realGuideBuf)
            setupTex(realRawZTex, GLES30.GL_R32F, modelN, modelN, GLES30.GL_RED, GLES30.GL_FLOAT, realZBuf, filter = GLES30.GL_NEAREST)

            // Run REAL Pass D0 -> D1..D4 (exact production path: D0 flips rawZ to upright, D1/D2 use flipInputY=0!).
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, stableFbo)
            GLES30.glViewport(0, 0, modelN, modelN)
            GLES30.glUseProgram(pStab)
            bind2D(0, realRawZTex, pStab, "uRawDepthTex")
            bind2D(1, stableTex, pStab, "uPrevStableTex")
            bind2D(2, realSrcTex, pStab, "uCurrGuideTex")
            bind2D(3, realSrcTex, pStab, "uPrevGuideTex")
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pStab, "uZFloor"), 0.05f)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pStab, "uEmaLow"), 1.0f)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pStab, "uInvEmaSpan"), 0.25f)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pStab, "uIsSceneCut"), 1)
            drawQuadVao()

            runDepthPasses(stableTex, realSrcTex, realSrcTex, flipInputY = 0)
            repeat(3) { runStereoPasses(videoRgbTex = realSrcTex, guideRgbTex = realSrcTex, maxShift = 0.0080f, convergence = 0.58f) }
            GLES30.glFinish()
            val tReal = SystemClock.elapsedRealtimeNanos()
            repeat(15) { runStereoPasses(videoRgbTex = realSrcTex, guideRgbTex = realSrcTex, maxShift = 0.0080f, convergence = 0.58f) }
            GLES30.glFinish()
            val realLightMs = (SystemClock.elapsedRealtimeNanos() - tReal) / 15_000_000f
            Log.i(TAG, "V15 REALISTIC CURVED CINEMA @ LIGHT(0.0080): totalFull=${"%.2f".format(realLightMs)}ms")
            saveCropPng(finalFbo, 660, 260, 600, 600, "diag_realistic_light_v15.png")
            // Verify smooth hair-to-face interior & zero vertical tear on curved 3D head!
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, finalFbo)
            rowBuf.rewind()
            GLES30.glReadPixels(720, 650, rowW, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowBuf)
            rowBuf.rewind()
            // Face interior (sx=145..340) must remain 100% solid warm skin with ZERO dark tears or background leaks!
            for (sx in 150..335) {
                val r = redAt(sx)
                assertTrue("Curved 3D face interior torn at sx=$sx (R=$r)", r >= 135)
            }
            // Right-shoulder contour monotonicity check (zero sawtooth horizontal spikes along 45° diagonal!):
            var prevEdgeX = -1
            var maxJumpPx = 0
            for (yRow in 340..470 step 2) {
                rowBuf.rewind()
                GLES30.glReadPixels(960, yRow, 360, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowBuf)
                rowBuf.rewind()
                var edgeX = -1
                for (dx in 4 until 350) {
                    if (redAt(dx) >= 130) {
                        edgeX = dx
                        break
                    }
                }
                if (edgeX > 0 && prevEdgeX > 0) {
                    val jump = abs(edgeX - prevEdgeX)
                    if (jump > maxJumpPx) maxJumpPx = jump
                }
                if (edgeX > 0) prevEdgeX = edgeX
            }
            Log.i(TAG, "V15 Curved 3D right-shoulder max 2-row horizontal jump @ LIGHT: ${maxJumpPx}px")
            assertTrue("Right shoulder contour has sawtooth spikes @ LIGHT! maxJumpPx=$maxJumpPx", maxJumpPx <= 7)

            // Also verify STRONG (0.0162, conv=0.50) curved 3D contours (worst-case parallax stress test!).
            runStereoPasses(videoRgbTex = realSrcTex, guideRgbTex = realSrcTex, maxShift = 0.0162f, convergence = 0.50f)
            GLES30.glFinish()
            saveCropPng(finalFbo, 660, 260, 600, 600, "diag_realistic_strong_v15.png")
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, finalFbo)
            rowBuf.rewind()
            GLES30.glReadPixels(720, 650, rowW, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowBuf)
            rowBuf.rewind()
            for (sx in 155..330) {
                val r = redAt(sx)
                assertTrue("Curved 3D face interior torn @ STRONG at sx=$sx (R=$r)", r >= 135)
            }
            var prevEdgeStrong = -1
            var maxJumpStrong = 0
            for (yRow in 340..470 step 2) {
                rowBuf.rewind()
                GLES30.glReadPixels(960, yRow, 360, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowBuf)
                rowBuf.rewind()
                var edgeX = -1
                for (dx in 4 until 350) {
                    if (redAt(dx) >= 130) {
                        edgeX = dx
                        break
                    }
                }
                if (edgeX > 0 && prevEdgeStrong > 0) {
                    val jump = abs(edgeX - prevEdgeStrong)
                    if (jump > maxJumpStrong) maxJumpStrong = jump
                }
                if (edgeX > 0) prevEdgeStrong = edgeX
            }
            Log.i(TAG, "V15 Curved 3D right-shoulder max 2-row horizontal jump @ STRONG: ${maxJumpStrong}px")
            assertTrue("Right shoulder contour has sawtooth spikes @ STRONG! maxJumpStrong=$maxJumpStrong", maxJumpStrong <= 7)
            GLES30.glDeleteTextures(3, realTexs, 0)

            // Reuse the test buffers for the playback RGB -> 720p -> 518 guide chain.
            setupTex(guideTex, GLES30.GL_RGBA8, cw, ch, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            fun copyGuide(from: Int, to: Int, w: Int, h: Int) {
                attachFbo(readTestFboArr[0], to)
                GLES30.glViewport(0, 0, w, h)
                GLES30.glUseProgram(pCopy)
                bind2D(0, from, pCopy, "uTex")
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pCopy, "uFlipY"), 0)
                drawQuadVao()
            }
            val strip = ByteBuffer.allocateDirect(384 * 880 * 4)
            fun checkEdges(check: (Stereo3DLevel, Int, Int) -> Unit) {
                copyGuide(srcTex, guideTex, cw, ch)
                copyGuide(guideTex, animeGuideTex, modelN, modelN)
                runDepthPasses(rawDepthTex, animeGuideTex, guideTex, flipInputY = 0)
                for (level in Stereo3DLevel.entries.filter { it.isEnabled }) {
                    runStereoPasses(guideRgbTex = guideTex, maxShift = level.maxShift, convergence = level.convergence)
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, finalFbo)
                    for (eye in 0..1) for (side in listOf(-1, 1)) check(level, eye, side)
                }
                assertEquals("Edge readback", GLES30.GL_NO_ERROR, GLES30.glGetError())
            }
            uploadSlantedEdges(srcTex, rawDepthTex, srcRgb, rawDepthBuf, srcW, srcH, modelN)
            checkEdges { level, eye, side -> verifySlantedEdge(strip, srcW, srcH, level, eye, side) }
            for (stroke in listOf(0f, 2f, 3.5f)) {
                uploadInkScene(srcTex, rawDepthTex, srcRgb, rawDepthBuf, srcW, srcH, modelN, stroke)
                checkEdges { level, eye, side ->
                    checkInkScene(strip, srcW, srcH, level, eye, side, stroke)
                    if (stroke == 3.5f && level == Stereo3DLevel.STRONG && eye == 0 && side == -1) {
                        saveCropPng(finalFbo, 508, 160, 340, 620, "diag_ink_strong.png")
                    }
                }
            }

            // Live action uses the stabilized model field before RGB edge snapping.
            // A horizontal ramp encodes the sampled source coordinate in red.
            // Its ordering must survive a jagged depth boundary in both eyes.
            for (model in DepthModel.entries) {
                for (tex in listOf(tempDepthTex, refinedDepthTex)) {
                    setupTex(tex, GLES30.GL_RGBA16F, model.width, model.height, GLES30.GL_RGBA, GLES30.GL_FLOAT, null)
                }
                val cinema = CinemaStereoPass(
                    ::compileProgram, { drawQuadVao() }, tempFbo, tempDepthTex, refinedFbo, refinedDepthTex,
                    model.width, model.height,
                )
                try {
                    uploadCinemaRamp(srcTex, stableTex, srcRgb, srcW, srcH, model)
                    fun drawCinema(level: Stereo3DLevel, version: Long, gain: Float = 1f) {
                        cinema.render(
                            stableTex, version, level, level.maxShift, outW, outH, srcTex, dummyOesTex, identity,
                            gain = gain, outputFbo = finalFbo,
                        )
                    }
                    // Keep version fixed while changing strength, as when paused.
                    for (level in Stereo3DLevel.entries) {
                        drawCinema(level, 0)
                        for (eye in 0..1) verifyCinemaRamp(strip, srcW, level, eye)
                    }
                    drawCinema(Stereo3DLevel.STRONG, 0, gain = 0.5f)
                    GLES30.glReadPixels(960, 540, 1, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, strip)
                    assertTrue("Cinema brightness", (strip.get(2).toInt() and 255) in 79..81)
                    GLES30.glFinish()
                    val start = SystemClock.elapsedRealtimeNanos()
                    repeat(24) { drawCinema(Stereo3DLevel.STRONG, it + 1L) }
                    GLES30.glFinish()
                    val cinemaMs = (SystemClock.elapsedRealtimeNanos() - start) / 24_000_000f
                    Log.i(TAG, "V16 Cinema $model STRONG full maps + stereo=${cinemaMs}ms")
                    assertTrue("Cinema warp exceeded 5ms: $cinemaMs", cinemaMs < 5f)
                    // Match the renderer's unsigned fallback, including negative offsets.
                    for (tex in listOf(tempDepthTex, refinedDepthTex)) {
                        setupTex(tex, GLES30.GL_RGBA8, model.width, model.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
                    }
                    drawCinema(Stereo3DLevel.STRONG, 25)
                    for (eye in 0..1) verifyCinemaRamp(strip, srcW, Stereo3DLevel.STRONG, eye)
                    assertEquals("Cinema GL error", GLES30.GL_NO_ERROR, GLES30.glGetError())
                } finally {
                    cinema.release()
                }
            }

            listOf(pPass, pCopy, pDown, pStab, pH, pV, pJbu, pContour, pTileMask, pInterior, pEdge, pFinalCopy, pContourAa, pSubtitle).forEach { GLES30.glDeleteProgram(it) }
            GLES30.glDeleteFramebuffers(fbos.size, fbos, 0)
            GLES30.glDeleteFramebuffers(1, readTestFboArr, 0)
            GLES30.glDeleteTextures(texs.size, texs, 0)
            GLES30.glDeleteBuffers(bufs.size, bufs, 0)
            GLES30.glDeleteBuffers(1, pboArr, 0)
            GLES30.glDeleteVertexArrays(vaos.size, vaos, 0)
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, pbuf)
            EGL14.eglDestroyContext(display, eglCtx)
            EGL14.eglTerminate(display)
        }
    }

    @Test
    fun benchmarkOverlappedHexagonHtpDepthThroughput() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val estimator = DepthAnythingEstimator(ctx, DepthModel.DA3_SMALL)
        val prepThread = android.os.HandlerThread("test-prep", android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE).apply { start() }
        val prepHandler = android.os.Handler(prepThread.looper)
        try {
            estimator.initialize()
            assertTrue("DepthAnythingEstimator failed to init: ${estimator.telemetry}", estimator.isReady)
            val modelN = DepthAnythingEstimator.MODEL_SIZE
            val dummyRgba = ByteArray(modelN * modelN * 4) { i -> ((i * 73) and 0xFF).toByte() }
            val legacyDst = FloatArray(modelN * modelN)

            // Warmup HTP V81 clocks.
            repeat(5) {
                estimator.prepareInputBuffer(dummyRgba, 0)
                assertNotNull(estimator.estimatePreparedForGpu(0))
            }

            // 1. Legacy synchronous path (`estimate`, CPU pre + NPU + 268k-pixel CPU post).
            val tLegacy0 = SystemClock.elapsedRealtimeNanos()
            val iters = 24
            repeat(iters) {
                assertTrue(estimator.estimate(dummyRgba, legacyDst))
            }
            val legacyMs = (SystemClock.elapsedRealtimeNanos() - tLegacy0) / (iters * 1_000_000f)

            // 2. New V12 overlapped GPU-post path (parallel Oryon prep thread + HTP V81 + <0.15ms strided GPU stats).
            estimator.prepareInputBuffer(dummyRgba, 0)
            val tV12Start = SystemClock.elapsedRealtimeNanos()
            var nextPrepDone = java.util.concurrent.CountDownLatch(0)
            for (i in 0 until iters) {
                val curBuf = i and 1
                val nxtBuf = curBuf xor 1
                nextPrepDone.await()
                val prepLatch = java.util.concurrent.CountDownLatch(1)
                if (i + 1 < iters) {
                    prepHandler.post {
                        estimator.prepareInputBuffer(dummyRgba, nxtBuf)
                        prepLatch.countDown()
                    }
                } else {
                    prepLatch.countDown()
                }
                val out = estimator.estimatePreparedForGpu(curBuf)
                assertNotNull("Overlapped HTP depth output null at iter $i", out)
                assertTrue("GPU depth params invalid", out!!.params.valid)
                nextPrepDone = prepLatch
            }
            nextPrepDone.await()
            val v12Ms = (SystemClock.elapsedRealtimeNanos() - tV12Start) / (iters * 1_000_000f)
            Log.i(
                TAG,
                "HEXAGON HTP V81 BENCHMARK (real DA3 model): " +
                    "legacyCpuPost=${"%.2f".format(legacyMs)}ms (${"%.1f".format(1000f / legacyMs)} fps) -> " +
                    "v12OverlappedGpuPost=${"%.2f".format(v12Ms)}ms (${"%.1f".format(1000f / v12Ms)} fps), " +
                    "speedup=${"%.2f".format(legacyMs / v12Ms)}x, backend=${estimator.telemetry.accelerator.displayName}",
            )
            assertTrue("V12 overlapped HTP must hold >= 24fps (<41.6ms), got ${v12Ms}ms", v12Ms < 41.0f)
        } finally {
            prepThread.quitSafely()
            estimator.close()
        }
    }

    private fun saveCropPng(fbo: Int, x: Int, y: Int, w: Int, h: Int, fileName: String) {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.externalCacheDir ?: return
        val outFile = File(dir, fileName)
        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glReadPixels(x, y, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        buf.rewind()
        val pixels = IntArray(w * h)
        for (row in 0 until h) {
            val dstRow = h - 1 - row
            for (col in 0 until w) {
                val i = (row * w + col) * 4
                val r = buf.get(i).toInt() and 0xFF
                val g = buf.get(i + 1).toInt() and 0xFF
                val b = buf.get(i + 2).toInt() and 0xFF
                pixels[dstRow * w + col] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        FileOutputStream(outFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        Log.i(TAG, "Saved diagnostic crop: ${outFile.absolutePath}")
    }

    // Two parallel edges with independently sampled coverage at video and DA3
    // resolution. The white slab has normalized inverse depth .8, the wall .2.
    private fun slabCenter(w: Int, h: Int, y: Float) = w * 0.5f + 0.25f + (y - h * 0.5f) * 0.317f

    // Blue painted stripes behind a warm slab with an optional dark outline.
    // The soft model boundary wanders +/-7 px (about two DA3 samples).
    private fun inkCenter(w: Int, h: Int, y: Float) =
        w * 0.5f + 0.23f * (y - h * 0.5f) + 11f * kotlin.math.sin(y * 0.018f)

    private fun stripeRed(x: Float, y: Float): Int =
        if (((y + 0.33f * x) / 17f).toInt() % 2 == 0) 77 else 133

    private fun uploadInkScene(
        src: Int, depth: Int, rgb: ByteBuffer, depths: java.nio.FloatBuffer, w: Int, h: Int, n: Int, stroke: Float,
    ) {
        fun fade(d: Float): Float {
            val t = (0.5f + 0.5f * d).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
        rgb.clear()
        for (y in 0 until h) {
            val center = inkCenter(w, h, y + 0.5f)
            for (x in 0 until w) {
                val d = 240f - abs(x + 0.5f - center)
                val red = stripeRed(x + 0.5f, y + 0.5f)
                val wall = 1f - fade(d)
                val body = fade(d - stroke)
                val ink = 1f - wall - body
                rgb.put((red * wall + 14 * ink + 245 * body).toInt().toByte())
                rgb.put(((red + 80) * wall + 10 * ink + 198 * body).toInt().toByte())
                rgb.put((245 * wall + 16 * ink + 162 * body).toInt().toByte())
                rgb.put(255.toByte())
            }
        }
        rgb.flip()
        setupTex(src, GLES30.GL_RGBA8, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rgb)
        depths.clear()
        for (y in 0 until n) {
            val py = (y + 0.5f) * h / n
            val center = inkCenter(w, h, py)
            val offset = 7f * kotlin.math.sin(py * 0.015f)
            for (x in 0 until n) {
                val dist = 240f - abs((x + 0.5f) * w / n - center)
                depths.put(0.18f + 0.68f * fade((dist + offset) / 8f))
            }
        }
        depths.flip()
        setupTex(depth, GLES30.GL_R16F, n, n, GLES30.GL_RED, GLES30.GL_FLOAT, depths)
    }

    private fun checkInkScene(
        pixels: ByteBuffer, w: Int, h: Int, level: Stereo3DLevel, eye: Int, side: Int, stroke: Float,
    ) {
        val x0 = w / 2 + 240 * side - 192
        val sign = 1 - 2 * eye
        val revealsWall = sign * side < 0
        val shift = sign * (0.86f - level.convergence) * level.maxShift * w
        val wallShift = sign * (0.18f - level.convergence) * level.maxShift * w
        val gap = abs(shift - wallShift)
        pixels.clear()
        GLES30.glReadPixels(eye * w + x0, 100, 384, 880, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
        var wideRows = 0
        var missingRows = 0
        var error = 0
        var samples = 0
        for (row in 0 until 880) {
            val y = row + 100.5f
            val edge = inkCenter(w, h, y) + 240f * side + shift - x0
            var foundInk = false
            var spill = 0
            for (i in -6..(gap.toInt() + 4)) {
                val x = edge.toInt() + i * side
                val dist = (x + 0.5f - edge) * side
                val index = (row * 384 + x) * 4
                val r = pixels.get(index).toInt() and 255
                val b = pixels.get(index + 2).toInt() and 255
                if (dist in (-stroke - 1f)..0.5f && r < 120 && b < 115) foundInk = true
                // Two pixels of coverage are allowed. Three or more additional
                // non-wall pixels outside that fringe constitute a wide halo.
                if (dist > 2f && b < 190) spill++
                if (dist > 2f && dist <= gap) {
                    error += abs(r - stripeRed(x0 + x + 0.5f - wallShift, y))
                    samples++
                }
            }
            if (spill >= 3) wideRows++
            if (stroke > 0f && !foundInk) missingRows++
        }
        val mae = error.toFloat() / samples
        val label = "Ink $level eye=$eye side=$side reveal=$revealsWall wide=$wideRows lost=$missingRows stripeMAE=$mae stroke=$stroke"
        Log.i(TAG, label)
        assertTrue(label, wideRows == 0 && missingRows == 0 && mae < 4f)
    }

    private fun uploadCinemaRamp(
        src: Int, depth: Int, rgb: ByteBuffer, w: Int, h: Int, model: DepthModel,
    ) {
        rgb.clear()
        for (y in 0 until h) {
            val edge = w / 2 + (21 * kotlin.math.sin(y * 0.012)).toInt()
            for (x in 0 until w) {
                rgb.put((128 + x - w / 2).coerceIn(0, 255).toByte())
                rgb.put((if (x >= edge) 220 else 20).toByte())
                rgb.put(160.toByte())
                rgb.put(255.toByte())
            }
        }
        rgb.flip()
        setupTex(src, GLES30.GL_RGBA8, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rgb)
        val depths = ByteBuffer.allocateDirect(model.width * model.height * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (y in 0 until model.height) {
            val wobble = 7 * kotlin.math.sin(y * 0.63)
            val edge = 21 * kotlin.math.sin((y + 0.5) * h / model.height * 0.012) + wobble
            for (x in 0 until model.width) {
                depths.put(if ((x + 0.5) * w / model.width - w / 2 >= edge) 0.88f else 0.12f)
            }
        }
        depths.flip()
        setupTex(depth, GLES30.GL_R16F, model.width, model.height, GLES30.GL_RED, GLES30.GL_FLOAT, depths)
    }

    private fun verifyCinemaRamp(buf: ByteBuffer, w: Int, level: Stereo3DLevel, eye: Int) {
        val sign = 1 - 2 * eye
        val stride = 201
        buf.clear()
        GLES30.glReadPixels(eye * w + w / 2 - 100, 100, stride, 880, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        fun red(i: Int) = buf.get(i * 4).toInt() and 255
        var reversals = 0
        var maxDx = 0
        var maxDy = 0
        var badRows = 0
        var maxError = 0f
        for (row in 0 until 880) {
            var crossings = 0
            for (x in 0 until stride) {
                val i = row * stride + x
                val r = red(i)
                if (x > 0) {
                    val dx = r - red(i - 1)
                    if (dx < 0) reversals++
                    maxDx = maxOf(maxDx, dx)
                    val g = buf.get(4 * i + 1).toInt() and 255
                    val prev = buf.get(4 * (i - 1) + 1).toInt() and 255
                    if ((g > 120) != (prev > 120)) crossings++
                }
                if (row > 0) maxDy = maxOf(maxDy, abs(r - red(i - stride)))
                if (x == 0 || x == stride - 1) {
                    val d = if (x == 0) 0.12f else 0.88f
                    val expected = 28 + x - sign * (d - level.convergence) * level.maxShift * w
                    maxError = maxOf(maxError, abs(r - expected))
                }
            }
            if (crossings != 1) badRows++
        }
        val label = "V16 $level eye=$eye reverse=$reversals badRows=$badRows dx=$maxDx dy=$maxDy shiftErr=$maxError"
        Log.i(TAG, label)
        assertTrue(label, reversals == 0 && badRows == 0 && maxDx <= 2 && maxDy <= 1 && maxError < 0.75f)
    }

    private fun uploadSlantedEdges(
        src: Int, depth: Int, rgb: ByteBuffer, depths: java.nio.FloatBuffer, w: Int, h: Int, n: Int,
    ) {
        rgb.clear()
        for (y in 0 until h) {
            val center = slabCenter(w, h, y + 0.5f)
            for (x in 0 until w) {
                val coverage = (220.5f - abs(x + 0.5f - center)).coerceIn(0f, 1f)
                val v = (26f + 203f * coverage).toInt().toByte()
                rgb.put(v).put(v).put(v).put(0xff.toByte())
            }
        }
        rgb.flip()
        setupTex(src, GLES30.GL_RGBA8, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rgb)
        depths.clear()
        for (y in 0 until n) {
            val center = slabCenter(w, h, (y + 0.5f) * h / n)
            for (x in 0 until n) {
                val dist = 220f - abs((x + 0.5f) * w / n - center)
                depths.put(0.2f + 0.6f * (0.5f + dist * n / w).coerceIn(0f, 1f))
            }
        }
        depths.flip()
        setupTex(depth, GLES30.GL_R16F, n, n, GLES30.GL_RED, GLES30.GL_FLOAT, depths)
    }

    private fun verifySlantedEdge(
        pixels: ByteBuffer, w: Int, h: Int, level: Stereo3DLevel, eye: Int, side: Int,
    ) {
        val x0 = w / 2 + 220 * side - 192
        val shift = (1 - 2 * eye) * (0.8f - level.convergence) * level.maxShift * w
        pixels.clear()
        GLES30.glReadPixels(eye * w + x0, 100, 384, 880, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
        var totalError = 0f
        var badRows = 0
        var maxStepError = 0f
        var previous = 0f
        for (row in 0 until 880) {
            val target = slabCenter(w, h, row + 100.5f) + side * 220f + shift - x0
            var hits = 0
            var error = 0f
            for (x in target.toInt() - 26..target.toInt() + 26) {
                val i = (row * 384 + x) * 4
                val a = (pixels.get(i).toInt() and 255) - 127.5f
                val b = (pixels.get(i + 4).toInt() and 255) - 127.5f
                if (side * a > 0 && side * b < 0) {
                    if (hits++ == 0) error = x + 0.5f + a / (a - b) - target
                }
            }
            if (hits != 1) badRows++
            totalError += abs(error)
            if (row > 0) maxStepError = maxOf(maxStepError, abs(error - previous))
            previous = error
        }
        val label = "Slanted edge $level eye=$eye side=$side MAE=${totalError / 880} jump=$maxStepError bad=$badRows"
        Log.i(TAG, label)
        assertTrue(label, badRows == 0 && totalError / 880 < 0.35f && maxStepError < 0.8f)
    }

    /** Curved head + sloped diagonal shoulders silhouette (tests vertical, 45° diagonal, and shallow top arcs). */
    private fun isForegroundSubject(nx: Float, ny: Float): Boolean {
        val headDist = hypot((nx - 0.50f) * (16f / 9f), ny - 0.64f)
        if (headDist < 0.145f) return true
        val shoulderDx = (nx - 0.50f) * (16f / 9f)
        val shoulderTop = 0.50f - 0.42f * kotlin.math.abs(shoulderDx)
        return ny < shoulderTop && kotlin.math.abs(shoulderDx) < 0.34f
    }

    private fun setupTex(
        id: Int,
        intFmt: Int,
        w: Int,
        h: Int,
        fmt: Int,
        type: Int,
        data: java.nio.Buffer?,
        filter: Int = GLES30.GL_LINEAR,
    ) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, intFmt, w, h, 0, fmt, type, data)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun attachFbo(fbo: Int, tex: Int): Int {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        assertEquals(GLES30.GL_FRAMEBUFFER_COMPLETE, GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER))
        return fbo
    }

    private fun bind2D(unit: Int, tex: Int, prog: Int, uniform: String) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, uniform), unit)
    }

    private fun compileProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vs)
        GLES30.glAttachShader(p, fs)
        GLES30.glLinkProgram(p)
        val st = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, st, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        assertTrue("Link failed: ${GLES30.glGetProgramInfoLog(p)}", st[0] != 0)
        return p
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val st = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, st, 0)
        assertTrue("Compile failed: ${GLES30.glGetShaderInfoLog(s)}", st[0] != 0)
        return s
    }

    companion object {
        private const val TAG = "V12GpuTest"
    }
}
