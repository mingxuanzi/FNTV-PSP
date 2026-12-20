package com.qiaokes.fntv.spatial

import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the real decoder and its first-frame handshake without a network session. */
@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class CinemaStartTest {
    @Test
    fun pauseDuringFirstRoomLoadIsRetained() = runStart(waitForTimeout = false)

    @Test
    fun missingRoomCallbackFallsBackToPlayback() = runStart(waitForTimeout = true)

    @Test
    fun slowStageDoesNotLoseOpeningFrames() = runStart(waitForTimeout = false, delayedSurface = true)

    @Test
    fun hdEntranceAlsoWaitsForTheReveal() = runStart(waitForTimeout = false, hdEntrance = true)

    @Test
    fun directVrWaitsForLateSurfaceAndReveal() =
        runStart(waitForTimeout = false, delayedSurface = true, hdEntrance = true, direct = true)

    @Test
    fun directVrWithMissingRevealCallbackCanStillPlay() =
        runStart(waitForTimeout = true, hdEntrance = true, direct = true)

    private fun runStart(
        waitForTimeout: Boolean,
        delayedSurface: Boolean = false,
        hdEntrance: Boolean = false,
        direct: Boolean = false,
    ) {
        val host = InstrumentationRegistry.getInstrumentation()
        val context = host.targetContext
        val firstFrame = CountDownLatch(1)
        val started = CountDownLatch(1)
        val prepared = CountDownLatch(1)
        val startCount = AtomicInteger()
        val failure = AtomicReference<String>()
        val player = Stereo2D3DPlaybackEngine(context, object : Stereo2D3DPlaybackListener {
            override fun onPrepared(durationMs: Long, videoWidth: Int, videoHeight: Int) = prepared.countDown()
            override fun onStarted() {
                startCount.incrementAndGet()
                started.countDown()
            }
            override fun onError(message: String) {
                failure.set(message)
                firstFrame.countDown()
            }
            override fun onPaused() = Unit
            override fun onCompleted() = Unit
            override fun onSeekCompleted() = Unit
            override fun onVideoSizeChanged(width: Int, height: Int) = Unit
            override fun onTelemetry(telemetry: DepthTelemetry) = Unit
            override fun onSrTelemetry(telemetry: SrTelemetry) = Unit
            override fun onColorPipelineChanged(description: String) = Unit
            override fun onEmbeddedSubtitle(text: String) = Unit
            override fun onAmbientLight(sample: AmbientLightSample) = Unit
            override fun onSmartSrProfile(profile: SmartSrProfile) = Unit
        })
        val drain = HandlerThread("cinema-start-output").apply { start() }
        val output = if (direct) {
            // MediaCodec owns the output format in the zero-copy path.
            ImageReader.newInstance(1920, 1080, ImageFormat.PRIVATE, 4)
        } else {
            ImageReader.newInstance(960, 540, PixelFormat.RGBA_8888, 4)
        }
        try {
            output.setOnImageAvailableListener({ reader ->
                reader.acquireNextImage()?.use { firstFrame.countDown() }
            }, Handler(drain.looper))
            // Exercise both a 4K plan hint and the entrance hold on the local HD demo.
            player.start(
                mediaUrl = "asset:///demo/dusk_2D.mp4",
                isHls = false, startPositionMs = 0L, volume = 0f, speed = 1f,
                stereoLevel = Stereo3DLevel.OFF, superResolutionMode = SuperResolutionMode.OFF,
                preferDolbyVisionDecoder = false, directDataSourceFactory = DefaultDataSource.Factory(context),
                initialVideoWidth = if (hdEntrance) 1920 else 3840,
                initialVideoHeight = if (hdEntrance) 1080 else 2160,
                waitForEntrance = hdEntrance,
                directSurfaceMode = direct,
            )
            if (delayedSurface) {
                assertFalse("Playing without a visible surface", started.await(4, TimeUnit.SECONDS))
                assertEquals(1L, prepared.count)
            }
            player.bindOutputSurface(output.surface, output.width, output.height)
            assertTrue("Decoder did not deliver a poster frame", firstFrame.await(6, TimeUnit.SECONDS))
            assertNull(failure.get())
            runBlocking { withTimeout(1_000L) { player.awaitFirstOutput() } }
            assertFalse("Clock started before the room", started.await(180, TimeUnit.MILLISECONDS))
            var openingPosition = -1L
            host.runOnMainSync { openingPosition = player.getCurrentPosition() }
            assertEquals("Opening lost before reveal", 0L, openingPosition)
            if (!waitForTimeout) {
                player.pause()
                host.runOnMainSync { player.onFirstRoomReady() }
                assertTrue("Prepare ignored room readiness", prepared.await(1, TimeUnit.SECONDS))
                assertFalse("Room overrode pause", started.await(180, TimeUnit.MILLISECONDS))
                player.play()
            }
            assertTrue("Transport stalled", started.await(5, TimeUnit.SECONDS))
            host.runOnMainSync { player.onFirstRoomReady() }
            assertNull(failure.get())
            assertEquals(1, startCount.get())
        } finally {
            player.release()
            output.setOnImageAvailableListener(null, null)
            drain.quitSafely()
            drain.join(2000)
            output.close()
        }
    }
}
