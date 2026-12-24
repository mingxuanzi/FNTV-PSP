package com.qiaokes.fntv.spatial

import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qiaokes.fntv.spatial.data.cache.PlaybackCacheManager
import com.qiaokes.fntv.spatial.data.remote.FntvOkHttpDataSource
import com.qiaokes.fntv.spatial.data.remote.PlaybackCacheDataSource
import com.qiaokes.fntv.spatial.domain.model.SmartSrProfile
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.AmbientLightSample
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthTelemetry
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.SrTelemetry
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.Stereo2D3DPlaybackEngine
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.Stereo2D3DPlaybackListener
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt in with -e vrSeekTitle <continue-watching title> -e vrSeekSeconds 128,580,4.
 * Measures actual native-size deliveries offscreen, without reporting playback progress. */
@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class VrSeekPlaybackTest {
    @Test
    fun originalVp9SurvivesRepeatedSeeks() {
        val args = InstrumentationRegistry.getArguments()
        val title = args.getString("vrSeekTitle").orEmpty()
        assumeTrue(title.isNotBlank())
        val positions = args.getString("vrSeekSeconds", "0,30,5").split(',').map { it.toLong() * 1000 }
        val host = InstrumentationRegistry.getInstrumentation()
        val context = host.targetContext
        host.runOnMainSync { AppGraph.init(context) }
        val plan = runBlocking {
            checkNotNull(AppGraph.authRepository.restore())
            val repo = AppGraph.mediaRepository
            val item = repo.continueWatching().firstOrNull {
                it.title.contains(title, true) || it.tvTitle.contains(title, true)
            } ?: error("Requested title missing from continue watching")
            repo.resolvePlayback(item.guid, preferredFormat = VideoFormat.AUTO, autoSubtitle = false)
        }
        assertFalse(plan.isTranscoding)
        val track = plan.videoTracks[plan.sourceIndex]
        check(track.codecName.contains("vp9", true) && plan.format.isImmersive)
        val factory = FntvOkHttpDataSource.Factory(
            AppGraph.playbackProxy.sharedRelayClient(), plan.target, plan.fallbackTarget,
            AppGraph.playbackProxy.cloudProbeClient(),
        )
        val started = CountDownLatch(1)
        val seeks = Semaphore(0)
        val failure = AtomicReference<String>()
        val frames = AtomicInteger()
        val engine = Stereo2D3DPlaybackEngine(context, object : Stereo2D3DPlaybackListener {
            override fun onPrepared(durationMs: Long, videoWidth: Int, videoHeight: Int) = Unit
            override fun onStarted() = started.countDown()
            override fun onPaused() = Unit
            override fun onCompleted() = Unit
            override fun onSeekCompleted() = seeks.release()
            override fun onVideoSizeChanged(width: Int, height: Int) = Unit
            override fun onError(message: String) { failure.set(message) }
            override fun onTelemetry(telemetry: DepthTelemetry) = Unit
            override fun onSrTelemetry(telemetry: SrTelemetry) = Unit
            override fun onColorPipelineChanged(description: String) = Unit
            override fun onEmbeddedSubtitle(text: String) = Unit
            override fun onAmbientLight(sample: AmbientLightSample) = Unit
            override fun onSmartSrProfile(profile: SmartSrProfile) = Unit
        })
        val drain = HandlerThread("vr-seek-output").apply { start() }
        val output = ImageReader.newInstance(track.width, track.height, PixelFormat.RGBA_8888, 4)
        val cacheDir = if (args.getString("vrSeekCache") == "true") {
            Files.createTempDirectory(context.cacheDir.toPath(), "seek-test-").toFile()
        } else null
        val cache = cacheDir?.let {
            PlaybackCacheManager({ true }, {}, { 1 }, {}, it)
                .createSession("vr-test", plan.target, plan.fallbackTarget, factory).apply {
                    if (plan.contentLength > 0L) noteProgressiveTotalLength(plan.contentLength)
                    warmStartInitialBlock()
                }
        }
        var activity: android.app.Activity? = null
        try {
            if (args.getString("vrForeground") == "true") {
                activity = host.startActivitySync(context.packageManager.getLaunchIntentForPackage(context.packageName))
            }
            output.setOnImageAvailableListener({ reader ->
                reader.acquireNextImage()?.use {
                    if (it.width == track.width && it.height == track.height) frames.incrementAndGet()
                }
            }, Handler(drain.looper))
            engine.start(
                mediaUrl = plan.target.url, isHls = false, startPositionMs = positions.first(),
                volume = 0f, speed = 1f, stereoLevel = Stereo3DLevel.OFF,
                superResolutionMode = SuperResolutionMode.OFF, preferDolbyVisionDecoder = false,
                directDataSourceFactory = cache?.let { PlaybackCacheDataSource.Factory(factory, it) } ?: factory,
                directSurfaceMode = true,
                initialVideoWidth = track.width, initialVideoHeight = track.height,
            )
            engine.bindOutputSurface(output.surface, output.width, output.height)
            assertTrue("Start failed", started.await(10, TimeUnit.SECONDS))
            val floor = args.getString("vrSeekMinFps", "54").toInt()
            val rates = positions.mapIndexed { i, pos ->
                val begin = SystemClock.elapsedRealtime()
                if (i > 0) {
                    engine.seekTo(pos)
                    assertTrue("Seek timed out", seeks.tryAcquire(8, TimeUnit.SECONDS))
                }
                val ready = SystemClock.elapsedRealtime()
                frames.set(0)
                Thread.sleep(4500)
                val elapsed = SystemClock.elapsedRealtime() - ready
                val fps = frames.get() * 1000f / elapsed
                Log.i("VrSeekTest", "posMs=$pos readyMs=${ready - begin} fps=$fps")
                assertNull(failure.get())
                fps
            }
            assertTrue("Delivery rates $rates below $floor", rates.all { it >= floor })
            engine.pause()
            engine.seekTo(positions.first())
            assertTrue("Paused seek timed out", seeks.tryAcquire(8, TimeUnit.SECONDS))
            var before = 0L
            host.runOnMainSync { before = engine.getCurrentPosition() }
            Thread.sleep(400)
            var after = 0L
            host.runOnMainSync { after = engine.getCurrentPosition() }
            assertTrue("Seek resumed paused video", after == before)
        } finally {
            engine.release()
            cache?.close()
            cacheDir?.deleteRecursively()
            output.setOnImageAvailableListener(null, null)
            drain.quitSafely()
            drain.join(2000)
            output.close()
            host.runOnMainSync { activity?.finish() }
        }
    }
}
