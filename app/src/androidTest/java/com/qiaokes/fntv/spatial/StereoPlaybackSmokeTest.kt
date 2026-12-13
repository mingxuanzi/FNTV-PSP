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
import com.qiaokes.fntv.spatial.domain.model.DepthModel
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.AmbientLightSample
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthAccelerator
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthTelemetry
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.SharedDepthEngine
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.SrTelemetry
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.Stereo2D3DPlaybackEngine
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.Stereo2D3DPlaybackListener
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in on-device MediaCodec -> HTP -> stereo test without NAS playback history.
 * Stage a 24 s AVC clip as v14-edge24.mp4 in the app's external cache.
 * For 30 or 60 fps change the rate, filename and runner argument (-e stereoFps 30).
 * Add -e stereoToggle true to start flat and enable conversion after two seconds.
 * Example input: ffmpeg -f lavfi -i testsrc2=size=1920x1080:rate=24:duration=24
 * -c:v libx264 -preset veryfast -crf 18 -pix_fmt yuv420p -an v14-edge24.mp4
 * Inspect Cinema4KRenderer's 240-frame stats for exact, nearest and dropped counts.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class StereoPlaybackSmokeTest {
    @Test
    fun playLocalClip() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val arguments = InstrumentationRegistry.getArguments()
        val fps = arguments.getString("stereoFps", "24").toInt()
        val model = DepthModel.fromStored(arguments.getString("depthModel"))
        val level = Stereo3DLevel.fromStored(arguments.getString("stereoLevel", "STRONG"))
        val toggle = arguments.getString("stereoToggle", "false").toBoolean()
        require(fps in listOf(24, 25, 30, 60))
        val expected = 24 * fps
        val clip = File(context.externalCacheDir, "v14-edge$fps.mp4")
        assumeTrue("Missing test video $clip", clip.isFile)
        val ready = CountDownLatch(1)
        val estimator = SharedDepthEngine.estimator(context, model)
        SharedDepthEngine.handler().post {
            estimator.initialize()
            ready.countDown()
        }
        assertTrue("$model warmup timeout", ready.await(60, TimeUnit.SECONDS))
        assertEquals(DepthAccelerator.NPU_HTP, estimator.telemetry.accelerator)

        val complete = CountDownLatch(1)
        val drained = CountDownLatch(expected)
        val failure = AtomicReference<String>()
        val frames = AtomicInteger()
        val arrivalsNs = LongArray(expected)
        val player = Stereo2D3DPlaybackEngine(context, object : Stereo2D3DPlaybackListener {
            override fun onPrepared(durationMs: Long, videoWidth: Int, videoHeight: Int) = Unit
            override fun onStarted() = Unit
            override fun onPaused() = Unit
            override fun onCompleted() = complete.countDown()
            override fun onSeekCompleted() = Unit
            override fun onVideoSizeChanged(width: Int, height: Int) = Unit
            override fun onError(message: String) {
                failure.set(message)
                complete.countDown()
            }
            override fun onTelemetry(telemetry: DepthTelemetry) = Unit
            override fun onSrTelemetry(telemetry: SrTelemetry) = Unit
            override fun onColorPipelineChanged(description: String) = Unit
            override fun onEmbeddedSubtitle(text: String) = Unit
            override fun onAmbientLight(sample: AmbientLightSample) = Unit
            override fun onSmartSrProfile(profile: SmartSrProfile) = Unit
        }, depthModel = model)
        val drain = HandlerThread("stereo-test-output").apply { start() }
        val output = ImageReader.newInstance(3840, 1080, PixelFormat.RGBA_8888, 4)
        try {
            output.setOnImageAvailableListener({ reader ->
                reader.acquireNextImage()?.use {
                    val index = frames.get()
                    if (index < expected) arrivalsNs[index] = System.nanoTime()
                    if (frames.incrementAndGet() == 2 * fps && toggle) {
                        player.updateStereoLevel(level)
                    }
                    drained.countDown()
                }
            }, Handler(drain.looper))
            player.start(
                mediaUrl = Uri.fromFile(clip).toString(), isHls = false, startPositionMs = 0,
                volume = 0f, speed = 1f,
                stereoLevel = if (toggle) Stereo3DLevel.OFF else level,
                superResolutionMode = SuperResolutionMode.OFF, preferDolbyVisionDecoder = false,
                directDataSourceFactory = FileDataSource.Factory(),
            )
            player.bindOutputSurface(output.surface, output.width, output.height)
            assertTrue("Playback did not finish", complete.await(45, TimeUnit.SECONDS))
            assertNull(failure.get())
            // ExoPlayer EOS precedes the last scheduled presentation.
            drained.await(500, TimeUnit.MILLISECONDS)
            val count = frames.get()
            // Interval between ImageReader callbacks, excluding the first second.
            // This includes scheduling jitter and is independent of headset refresh.
            val gaps = (fps until minOf(count, expected)).map {
                (arrivalsNs[it] - arrivalsNs[it - 1]) / 1_000_000f
            }.sorted()
            val p95 = gaps.getOrNull(gaps.size * 95 / 100)
            Log.i("StereoPlayback", "Presented $count/$expected buffers @ ${fps}fps, " +
                "p95 interval=${p95}ms, max=${gaps.lastOrNull()}ms, toggle=$toggle, level=$level, $model=${estimator.telemetry}")
            // Permit pending presentation slots at EOS, but catch a stalled renderer.
            assertTrue("Only $count/$expected output buffers", count >= expected - 6)
        } finally {
            player.release()
            output.setOnImageAvailableListener(null, null)
            drain.quitSafely()
            drain.join(2000)
            output.close()
        }
    }
}
