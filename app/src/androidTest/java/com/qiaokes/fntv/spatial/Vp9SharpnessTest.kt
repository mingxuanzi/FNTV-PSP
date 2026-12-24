package com.qiaokes.fntv.spatial

import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.GlYuvVideoOutputRenderer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class Vp9SharpnessTest {
    @Test
    fun paddedFullWidthLumaKeepsEveryColumnInBothEyes() {
        val width = 4320
        val height = 64
        val stride = 4384
        val output = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        val thread = HandlerThread("luma-readback").apply { start() }
        val received = CountDownLatch(1)
        val renderer = GlYuvVideoOutputRenderer()
        try {
            output.setOnImageAvailableListener({ received.countDown() }, Handler(thread.looper))
            renderer.setOutputSurface(output.surface)
            val frame = VideoDecoderOutputBuffer {}
            frame.init(0L, C.VIDEO_OUTPUT_MODE_YUV, null)
            check(frame.initForYuvFrame(width, height, stride, stride / 2, VideoDecoderOutputBuffer.COLORSPACE_BT709))
            val planes = checkNotNull(frame.yuvPlanes)
            val line = ByteArray(stride) { x -> if (x >= width || x % 2 == 0) 16 else 235.toByte() }
            repeat(height) { planes[0].put(line) }
            planes[0].flip()
            for (i in 1..2) {
                planes[i].put(ByteArray(stride * height / 4) { 128.toByte() }).flip()
            }
            renderer.setOutputBuffer(frame)
            assertTrue("No output", received.await(3, TimeUnit.SECONDS))
            checkNotNull(output.acquireNextImage()).use { image ->
                val rgb = image.planes.single()
                val row = rgb.rowStride * (height / 2)
                var mismatches = 0
                for (x in 0 until width) {
                    val red = rgb.buffer.get(row + x * rgb.pixelStride).toInt() and 255
                    if (if (x % 2 == 0) red > 5 else red < 250) mismatches++
                }
                assertTrue("$mismatches of $width single-pixel stripes lost contrast", mismatches == 0)
            }
        } finally {
            renderer.release()
            thread.quitSafely()
            thread.join(2000)
            output.close()
        }
    }
}

