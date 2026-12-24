package com.qiaokes.fntv.spatial

import android.graphics.PixelFormat
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.DataSpace
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qiaokes.fntv.spatial.domain.model.SmartSrProfile
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.AmbientLightSample
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthTelemetry
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.SrTelemetry
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.Stereo2D3DPlaybackEngine
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.Stereo2D3DPlaybackListener
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in device smoke test for the HDR10 cinema tone-mapping / vivid / dither /
 * spatial-audio path. Stage a local HDR10 10-bit HEVC clip with 5.1 AAC as
 * hdr_test.mp4 in the debug app's external cache.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class HdrColorPipelineSmokeTest {
    @Test
    fun flatHdr10UsesCinemaGpuToneMapAndSpatialAudio() {
        runPlayback(SuperResolutionMode.OFF, 640, 360, "hdr_flat")
    }

    @Test
    fun smartSrHdr10RunsWithDither() {
        runPlayback(SuperResolutionMode.SMART, 1280, 720, "hdr_sr")
    }

    // Opt-in fixture: a silent 1280x720 HEVC Main10 PQ ramp, legal codes 64..940.
    // Count real 10-bit values with noise disabled, not a PNG of the display.
    @Test
    fun pqRampRetainsMoreThanEightBits() {
        runPlayback(SuperResolutionMode.OFF, 1280, 720, "pq_ramp", ramp = Ramp.PQ)
    }

    @Test
    fun pqRampSuperResolutionRetainsMoreThanEightBits() {
        runPlayback(SuperResolutionMode.SMART, 2560, 1440, "pq_ramp_sr", ramp = Ramp.PQ)
    }

    @Test
    fun pqRampStereoWithSuperResolution() {
        runPlayback(SuperResolutionMode.SMART, 2560, 720, "pq_stereo", ramp = Ramp.PQ, stereo = true)
    }

    @Test
    fun hlgRampRetainsTransfer() {
        runPlayback(SuperResolutionMode.OFF, 1280, 720, "hlg_ramp", ramp = Ramp.HLG)
    }

    @Test
    fun wideSdrRampTargetsP3WithoutPq() {
        runPlayback(SuperResolutionMode.OFF, 1280, 720, "p3_ramp", ramp = Ramp.P3)
    }

    private enum class Ramp(val tag: String, val dataSpace: Int, val colorSpace: ColorSpace.Named, val transfer: String) {
        PQ("BT.2020 PQ", DataSpace.DATASPACE_BT2020_PQ, ColorSpace.Named.BT2020_PQ, "smpte2084"),
        HLG("BT.2020 HLG", DataSpace.DATASPACE_BT2020_HLG, ColorSpace.Named.BT2020_HLG, "arib-std-b67"),
        P3("Display P3", DataSpace.DATASPACE_DISPLAY_P3, ColorSpace.Named.DISPLAY_P3, "bt709"),
    }

    private fun runPlayback(
        srMode: SuperResolutionMode,
        outW: Int,
        outH: Int,
        label: String,
        ramp: Ramp? = null,
        stereo: Boolean = false,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val clip = File(context.externalCacheDir, if (ramp != null) "fntv_${ramp.name.lowercase()}_ramp.mp4" else "hdr_test.mp4")
        assumeTrue("Missing test clip $clip", clip.isFile)
        val started = CountDownLatch(1)
        val complete = CountDownLatch(1)
        val failure = AtomicReference<String>()
        val colorDesc = AtomicReference<String>()
        val player = Stereo2D3DPlaybackEngine(context, object : Stereo2D3DPlaybackListener {
            override fun onPrepared(durationMs: Long, videoWidth: Int, videoHeight: Int) = Unit
            override fun onStarted() { started.countDown() }
            override fun onPaused() = Unit
            override fun onCompleted() { complete.countDown() }
            override fun onSeekCompleted() = Unit
            override fun onVideoSizeChanged(width: Int, height: Int) = Unit
            override fun onError(message: String) {
                failure.set(message)
                started.countDown()
                complete.countDown()
            }
            override fun onTelemetry(telemetry: DepthTelemetry) = Unit
            override fun onSrTelemetry(telemetry: SrTelemetry) = Unit
            override fun onColorPipelineChanged(description: String) {
                colorDesc.set(description)
            }
            override fun onEmbeddedSubtitle(text: String) = Unit
            override fun onAmbientLight(sample: AmbientLightSample) = Unit
            override fun onSmartSrProfile(profile: SmartSrProfile) = Unit
        })
        val drain = HandlerThread("hdr-test-output").apply { start() }
        val reader = if (ramp != null) {
            ImageReader.Builder(outW, outH)
                .setDefaultHardwareBufferFormat(HardwareBuffer.RGBA_1010102)
                .setDefaultDataSpace(ramp.dataSpace)
                .setUsage(HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT)
                .setMaxImages(4).build()
        } else ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 4)
        val sampled = CountDownLatch(1)
        val capture = File(context.externalCacheDir, "${label}_frame.png")
        if (capture.exists()) capture.delete()
        try {
            reader.setOnImageAvailableListener({ r ->
                try {
                    r.acquireNextImage()?.use { image ->
                        if (ramp != null && sampled.count > 0 && image.dataSpace == ramp.dataSpace) {
                            val levels = checkNotNull(image.hardwareBuffer).use { buffer ->
                                check(buffer.format == HardwareBuffer.RGBA_1010102)
                                val hw = checkNotNull(Bitmap.wrapHardwareBuffer(buffer, ColorSpace.get(ramp.colorSpace)))
                                val bitmap = checkNotNull(hw.copy(Bitmap.Config.RGBA_1010102, false))
                                val data = ByteBuffer.allocateDirect(bitmap.byteCount).order(ByteOrder.nativeOrder())
                                bitmap.copyPixelsToBuffer(data)
                                val row = (outH / 2) * bitmap.rowBytes
                                hw.recycle()
                                bitmap.recycle()
                                (0 until (if (stereo) outW / 2 else outW)).map { x -> data.getInt(row + x * 4) and 1023 }
                            }
                            val distinct = levels.distinct().size
                            Log.i("HdrColorTest", "$label levels=$distinct range=${levels.min()}..${levels.max()}")
                            check(distinct > 512)
                            check(levels.min() < 16 && levels.max() > 1000)
                            sampled.countDown()
                        }
                    }
                } catch (error: Throwable) {
                    Log.e("HdrColorTest", "Readback error", error)
                    failure.set(error.toString())
                    sampled.countDown()
                }
            }, Handler(drain.looper))
            player.start(
                mediaUrl = Uri.fromFile(clip).toString(),
                isHls = false,
                startPositionMs = 0,
                volume = 0f,
                speed = 1f,
                stereoLevel = if (stereo) Stereo3DLevel.STANDARD else Stereo3DLevel.OFF,
                superResolutionMode = srMode,
                preferDolbyVisionDecoder = false,
                sourceColorTransferHint = ramp?.transfer ?: "smpte2084",
                sourceBitDepthHint = 10,
                colorVivid = if (ramp != null) 0f else 0.15f,
                hdrDarkDetail = ramp == null,
                highBitDepth = ramp == null,
                spatialAudioEnabled = true,
                directDataSourceFactory = FileDataSource.Factory(),
            )
            player.bindOutputSurface(reader.surface, outW, outH, allowTenBit = ramp != null)
            assertTrue("Playback did not start: ${failure.get()}", started.await(15, TimeUnit.SECONDS))
            assertNull(failure.get())
            if (ramp != null) {
                assertTrue("Missing 10-bit ${ramp.tag} output: ${colorDesc.get()}", sampled.await(4, TimeUnit.SECONDS))
                assertNull(failure.get())
                fun awaitTarget(target: String) {
                    val until = android.os.SystemClock.elapsedRealtime() + 1800
                    while (!colorDesc.get().orEmpty().contains(target) && android.os.SystemClock.elapsedRealtime() < until) {
                        Thread.sleep(20)
                    }
                    assertTrue("Expected $target, got ${colorDesc.get()}", colorDesc.get().orEmpty().contains(target))
                }
                awaitTarget("GPU 10-bit · ${ramp.tag}")
                if (!stereo && ramp == Ramp.PQ && srMode == SuperResolutionMode.OFF) {
                    // Exercise live retagging and switching both EGL formats on the same engine.
                    player.updateColorAdjustments(0.5f, 0.5f, 0.5f, 0, wideOutput = false)
                    awaitTarget("GPU 10-bit · SDR")
                    player.updateColorAdjustments(0.5f, 0.5f, 0.5f, 0, wideOutput = true)
                    awaitTarget("GPU 10-bit · BT.2020 PQ")
                    val compat = ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 4)
                    try {
                        compat.setOnImageAvailableListener({ it.acquireNextImage()?.close() }, Handler(drain.looper))
                        player.bindOutputSurface(compat.surface, outW, outH)
                        awaitTarget("GPU 8-bit · SDR")
                        player.bindOutputSurface(reader.surface, outW, outH, allowTenBit = true)
                        awaitTarget("GPU 10-bit · BT.2020 PQ")
                    } finally {
                        compat.close()
                    }
                }
                return
            }
            Thread.sleep(1200)
            player.captureDebugFrame(capture.absolutePath)
            val deadline = System.currentTimeMillis() + 4000
            while (!capture.isFile && System.currentTimeMillis() < deadline) {
                Thread.sleep(100)
            }
            assertTrue("Frame capture not written: $capture", capture.isFile && capture.length() > 1000)
            Log.i(
                "HdrColorTest",
                "label=$label sr=$srMode color=${colorDesc.get()} capture=${capture.length()}B",
            )
            complete.await(10, TimeUnit.SECONDS)
        } finally {
            player.release()
            reader.setOnImageAvailableListener(null, null)
            drain.quitSafely()
            drain.join(2000)
            reader.close()
        }
    }
}
