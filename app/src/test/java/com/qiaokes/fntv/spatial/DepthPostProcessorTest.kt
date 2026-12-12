package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.domain.model.DepthModel
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthPostProcessor
import java.nio.FloatBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthPostProcessorTest {
    @Test
    fun depthModelPreferenceDefaultsToEdgePadAndHonorsSavedChoices() {
        assertEquals(DepthModel.EDGEPAD, DepthModel.fromStored(null))
        assertEquals(DepthModel.EDGEPAD, DepthModel.fromStored("unknown"))
        DepthModel.entries.forEach { assertEquals(it, DepthModel.fromStored(it.name)) }
    }

    @Test
    fun zipDepthKeepsZeroBackgroundAndPositiveNearDisparityOnCpuAndGpu() {
        val model = DepthModel.ZIPDEPTH
        val processor = DepthPostProcessor(model.width, model.height, model.outputsDisparity)
        val raw = FloatArray(model.width * model.height) { pixel ->
            if (pixel / model.width < model.height / 2) 0f else 0.08f
        }
        val dst = FloatArray(raw.size)
        processor.stabilizeDepth(raw, dst)
        assertEquals(0f, dst.first(), 1e-5f)
        assertEquals(1f, dst.last(), 1e-5f)
        processor.reset()
        val gpu = processor.analyzeRawDepthForGpu(FloatBuffer.wrap(raw))
        assertTrue(gpu.valid)
        assertEquals(0f, gpu.zFloor, 0f)
        assertEquals(0f, gpu.emaLow, 1e-6f)
        assertEquals(12.5f, gpu.invEffectiveSpan, 1e-3f)
        assertTrue(gpu.isSceneCut)
        assertFalse(processor.analyzeRawDepthForGpu(FloatBuffer.wrap(raw)).isSceneCut)
        raw.reverse()
        assertTrue(processor.analyzeRawDepthForGpu(FloatBuffer.wrap(raw)).isSceneCut)
    }

    @Test
    fun zipDepthIgnoresOutliersAndRejectsFlatOrNonFiniteMaps() {
        val processor = DepthPostProcessor(64, 32, outputsDisparity = true)
        val raw = FloatArray(64 * 32) { if (it % 2 == 0) 0.01f else 0.11f }
        raw[0] = Float.POSITIVE_INFINITY
        raw[1] = Float.NaN
        raw[2] = 900f
        val gpu = processor.analyzeRawDepthForGpu(FloatBuffer.wrap(raw))
        assertTrue(gpu.valid)
        assertEquals(0.01f, gpu.emaLow, 1e-5f)
        assertEquals(10f, gpu.invEffectiveSpan, 1e-3f)
        raw.fill(0f)
        assertFalse(processor.analyzeRawDepthForGpu(FloatBuffer.wrap(raw)).valid)
        raw.fill(Float.NaN)
        assertFalse(processor.analyzeRawDepthForGpu(FloatBuffer.wrap(raw)).valid)
    }

    @Test
    fun rgbaBytesConvertToNormalizedRgbFloats() {
        val processor = DepthPostProcessor(width = 2, height = 1)
        val rgba = byteArrayOf(
            0, 128.toByte(), 255.toByte(), 255.toByte(),
            255.toByte(), 0, 51, 0,
        )
        val rgb = FloatArray(6)
        processor.rgbaBytesToRgbFloats(rgba, rgb)

        assertEquals(0f, rgb[0], 1e-4f)
        assertEquals(128f / 255f, rgb[1], 1e-4f)
        assertEquals(1f, rgb[2], 1e-4f)
        assertEquals(1f, rgb[3], 1e-4f)
        assertEquals(0f, rgb[4], 1e-4f)
        assertEquals(51f / 255f, rgb[5], 1e-4f)
    }

    @Test
    fun rgbaBytesConvertToNormalizedRgbNchwFloats() {
        val processor = DepthPostProcessor(width = 2, height = 1)
        val rgba = byteArrayOf(
            0, 128.toByte(), 255.toByte(), 255.toByte(),
            255.toByte(), 0, 51, 0,
        )
        val nchw = FloatArray(6)
        processor.rgbaBytesToRgbNchwFloats(rgba, nchw)

        // Planar layout: [R0, R1, G0, G1, B0, B1]
        assertEquals(0f, nchw[0], 1e-4f)
        assertEquals(1f, nchw[1], 1e-4f)
        assertEquals(128f / 255f, nchw[2], 1e-4f)
        assertEquals(0f, nchw[3], 1e-4f)
        assertEquals(1f, nchw[4], 1e-4f)
        assertEquals(51f / 255f, nchw[5], 1e-4f)
    }

    @Test
    fun outlierPixelsDoNotCollapseDynamicRange() {
        val w = 32
        val h = 32
        val processor = DepthPostProcessor(width = w, height = h)
        val raw = FloatArray(w * h) { idx ->
            // Smooth ramp from 10.0 to 20.0, with one extreme spike at index 0.
            if (idx == 0) 9999f else 10f + (idx.toFloat() / (w * h)) * 10f
        }
        val out = FloatArray(w * h)
        val firstCut = processor.stabilize(raw, out)
        assertTrue(firstCut)
        // Mid-frame pixel should still sit near 0.5 rather than crushed near 0.
        assertEquals(0.5f, out[w * h / 2], 0.08f)
        assertEquals(1.0f, out[0], 1e-4f)
    }

    @Test
    fun temporalFilterSuppressesSmallJitterAndSnapsOnSceneCut() {
        val w = 32
        val h = 32
        val processor = DepthPostProcessor(width = w, height = h)
        val base = FloatArray(w * h) { idx -> if (idx < w * h / 2) 10f else 20f }
        val jitter = FloatArray(w * h) { idx -> base[idx] + if (idx == 100) 0.5f else 0f }
        val invertedCut = FloatArray(w * h) { idx -> if (idx < w * h / 2) 20f else 10f }

        val out1 = FloatArray(w * h)
        val out2 = FloatArray(w * h)
        val out3 = FloatArray(w * h)

        assertTrue(processor.stabilize(base, out1))
        assertFalse(processor.stabilize(jitter, out2))
        // Small noise at pixel 100 should be damped rather than applied 100%.
        assertTrue(out2[100] < 0.04f)
        // Hard scene inversion must trigger scene-cut reset immediately (no ghosting).
        assertTrue(processor.stabilize(invertedCut, out3))
        assertEquals(1.0f, out3[10], 0.05f)
        assertEquals(0.0f, out3[w * h - 10], 0.05f)
    }

    @Test
    fun microShimmerInsideDeadbandDoesNotWobbleStaticSurfaces() {
        val w = 32
        val h = 32
        val processor = DepthPostProcessor(width = w, height = h)
        val base = FloatArray(w * h) { idx -> 10f + (idx.toFloat() / (w * h)) * 10f }
        // 1% ViT micro-shimmer on every pixel (common source of "jello" wobble).
        val shimmer = FloatArray(w * h) { idx -> base[idx] + if (idx % 2 == 0) 0.12f else -0.12f }

        val out1 = FloatArray(w * h)
        val out2 = FloatArray(w * h)
        assertTrue(processor.stabilize(base, out1))
        assertFalse(processor.stabilize(shimmer, out2))

        val mid = w * h / 2
        // Inside deadband, output must stay virtually locked (< 0.002 drift).
        assertEquals(out1[mid], out2[mid], 0.002f)
    }

    @Test
    fun depthAnything3DepthConvertsToReciprocalNearHighDisparity() {
        val w = 32
        val h = 32
        val processor = DepthPostProcessor(width = w, height = h)
        // DA3 outputs positive depth (smaller = closer foreground, larger = farther background/sky).
        val da3Depth = FloatArray(w * h) { idx ->
            when {
                idx < w * h / 3 -> 1.0f    // near foreground actor
                idx < 2 * w * h / 3 -> 4.0f // midground wall
                else -> 50.0f              // distant sky
            }
        }
        // Inject one invalid near-zero glitch & one NaN to verify outlier robustness.
        da3Depth[0] = 0.0f
        da3Depth[1] = Float.NaN

        processor.depthToDisparityInPlace(da3Depth)
        val out = FloatArray(w * h)
        assertTrue(processor.stabilize(da3Depth, out))

        val fgDisp = out[10]
        val midDisp = out[w * h / 2]
        val skyDisp = out[w * h - 10]
        assertTrue("Foreground must have highest disparity ($fgDisp vs $midDisp)", fgDisp > 0.90f)
        assertTrue("Midground must sit between foreground and sky ($midDisp)", midDisp in 0.12f..0.45f)
        assertTrue("Far sky must compress near 0 ($skyDisp)", skyDisp < 0.05f)
        assertTrue("NaN pixel must stay finite", out[1].isFinite())
    }

    @Test
    fun movingEdgeSnapsImmediatelyWithoutResidualGhostTail() {
        val w = 32
        val h = 32
        val processor = DepthPostProcessor(width = w, height = h)
        // Frame 1: left half foreground (20), right half background (10)
        val frame1 = FloatArray(w * h) { idx -> if ((idx % w) < 12) 20f else 10f }
        // Frame 2: actor shifts 2 columns right (moderate moving silhouette band, NOT a full scene cut!)
        val frame2 = FloatArray(w * h) { idx -> if ((idx % w) < 14) 20f else 10f }

        val out1 = FloatArray(w * h)
        val out2 = FloatArray(w * h)
        assertTrue(processor.stabilize(frame1, out1))
        assertFalse(processor.stabilize(frame2, out2))

        // Newly covered column (x = 13) must snap 100% to foreground (zero 4% trailing ghost lag!).
        val movedIdx = 16 * w + 13
        assertEquals(1.0f, out2[movedIdx], 1e-4f)
    }

    @Test
    fun gpuRawDepthAnalyzerComputesReciprocalBoundsAndDetectsSceneCuts() {
        val w = 32
        val h = 32
        val processor = DepthPostProcessor(width = w, height = h)

        val buf1 = java.nio.ByteBuffer.allocateDirect(w * h * 4)
            .order(java.nio.ByteOrder.nativeOrder())
            .asFloatBuffer()
        for (i in 0 until w * h) {
            // Left half close (z=1.0), right half far (z=20.0), with outlier glitch at 0.
            buf1.put(if (i == 0) 0f else if ((i % w) < 16) 1.0f else 20.0f)
        }
        buf1.rewind()
        val p1 = processor.analyzeRawDepthForGpu(buf1)
        assertTrue(p1.valid)
        assertTrue("First frame must flag scene cut", p1.isSceneCut)
        assertTrue("zFloor must guard zero glitch (${p1.zFloor})", p1.zFloor >= 0.45f)
        assertTrue("invEffectiveSpan must be finite positive", p1.invEffectiveSpan > 0f && p1.invEffectiveSpan.isFinite())

        // Identical second frame must NOT trigger scene cut.
        val p2 = processor.analyzeRawDepthForGpu(buf1)
        assertTrue(p2.valid)
        assertFalse("Steady frame must not flag scene cut", p2.isSceneCut)

        // Inverted scene (left far, right close) must snap immediately via scene cut.
        val buf3 = java.nio.ByteBuffer.allocateDirect(w * h * 4)
            .order(java.nio.ByteOrder.nativeOrder())
            .asFloatBuffer()
        for (i in 0 until w * h) {
            buf3.put(if ((i % w) < 16) 20.0f else 1.0f)
        }
        buf3.rewind()
        val p3 = processor.analyzeRawDepthForGpu(buf3)
        assertTrue(p3.valid)
        assertTrue("Hard scene inversion must flag scene cut", p3.isSceneCut)
    }
}
