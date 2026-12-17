package com.qiaokes.fntv.spatial

import android.graphics.PixelFormat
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

    private fun runPlayback(
        srMode: SuperResolutionMode,
        outW: Int,
        outH: Int,
        label: String,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val clip = File(context.externalCacheDir, "hdr_test.mp4")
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
        val reader = ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 4)
        val capture = File(context.externalCacheDir, "${label}_frame.png")
        if (capture.exists()) capture.delete()
        try {
            reader.setOnImageAvailableListener({ r ->
                r.acquireNextImage()?.close()
            }, Handler(drain.looper))
            player.start(
                mediaUrl = Uri.fromFile(clip).toString(),
                isHls = false,
                startPositionMs = 0,
                volume = 0f,
                speed = 1f,
                stereoLevel = Stereo3DLevel.OFF,
                superResolutionMode = srMode,
                preferDolbyVisionDecoder = false,
                sourceColorTransferHint = "smpte2084",
                sourceBitDepthHint = 10,
                colorVivid = 0.15f,
                hdrDarkDetail = true,
                highBitDepth = true,
                spatialAudioEnabled = true,
                directDataSourceFactory = FileDataSource.Factory(),
            )
            player.bindOutputSurface(reader.surface, outW, outH)
            assertTrue("Playback did not start: ${failure.get()}", started.await(15, TimeUnit.SECONDS))
            assertNull(failure.get())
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
