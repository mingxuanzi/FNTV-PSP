package com.qiaokes.fntv.spatial

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qiaokes.fntv.spatial.domain.model.DepthModel
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthAccelerator
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.SharedDepthEngine
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real HTP device test. Reference values are the 4×4 block means from CPU ONNX FP32. */
@RunWith(AndroidJUnit4::class)
class DepthModelSwitchTest {
    @Test
    fun switchingOnOneWorkerKeepsShapeAndDepthDirection() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val edgePad = floatArrayOf(
            0.322621f, 0.339100f, 0.343037f, 0.336273f,
            0.322176f, 0.382311f, 0.386535f, 0.347788f,
            0.342695f, 0.398565f, 0.403842f, 0.370104f,
            0.373006f, 0.392420f, 0.399339f, 0.397907f,
        )
        val zipDepth = floatArrayOf(
            0.023447f, 0.024770f, 0.025528f, 0.024796f,
            0.027155f, 0.031551f, 0.034648f, 0.027996f,
            0.033218f, 0.038429f, 0.043822f, 0.032802f,
            0.042781f, 0.039717f, 0.037689f, 0.039528f,
        )
        val order = listOf(DepthModel.DEFAULT, DepthModel.ZIPDEPTH, DepthModel.DA3_SMALL, DepthModel.EDGEPAD)
        for (model in order) {
            val estimator = SharedDepthEngine.estimator(context, model)
            val run = FutureTask<Unit> {
                val telemetry = estimator.initialize()
                assertEquals(DepthAccelerator.NPU_HTP, telemetry.accelerator)
                assertEquals(model, telemetry.model)
                val w = model.width
                val h = model.height
                val pixels = ByteArray(w * h * 4)
                for (y in 0 until h) for (x in 0 until w) {
                    val i = (y * w + x) * 4
                    val dx = x - w / 2
                    val dy = y - h / 2
                    val disk = dx * dx + dy * dy < (h / 3) * (h / 3)
                    pixels[i] = (if (disk) 240 else x * 255 / w).toByte()
                    pixels[i + 1] = (if (disk) 52 else y * 255 / h).toByte()
                    pixels[i + 2] = (if (disk) 32 else (x / 18 + y / 18) % 2 * 90 + 70).toByte()
                    pixels[i + 3] = 0xff.toByte()
                }
                val dst = ByteBuffer.allocateDirect(w * h * Float.SIZE_BYTES)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer()
                estimator.prepareInputBuffer(pixels, 0)
                val result = checkNotNull(estimator.estimatePreparedForGpu(0, dst))
                assertSame(dst, result.rawDepthBuffer)
                assertTrue(result.params.valid && result.params.isSceneCut)
                assertEquals(model.outputsDisparity, result.params.zFloor == 0f)
                if (model.outputsDisparity) {
                    val means = DoubleArray(16)
                    for (y in 0 until h) for (x in 0 until w) {
                        means[y * 4 / h * 4 + x * 4 / w] += dst.get(y * w + x).toDouble()
                    }
                    val reference = if (model == DepthModel.EDGEPAD) edgePad else zipDepth
                    val tolerance = (reference.max() - reference.min()) * 0.12f
                    for (i in means.indices) {
                        val mean = (means[i] * 16 / (w * h)).toFloat()
                        assertEquals("$model block $i", reference[i], mean, tolerance)
                    }
                }
            }
            SharedDepthEngine.handler().post(run)
            run.get(60, TimeUnit.SECONDS)
        }
    }
}
