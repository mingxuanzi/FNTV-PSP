package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.video.VideoDecoderOutputBufferRenderer
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoRenderer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Covers 4320x2160 and 5400x2700 VP9 VR180 while excluding 8192x4096 software decoding. */
internal const val MAX_SW_VP9_PIXELS = 6144L * 3072L

/** Uses up to 8 threads on 8-core devices for 4320x2160 16x1-tile VP9 software decoding. */
internal fun selectSoftwareVp9ThreadCount(availableProcessors: Int): Int =
    availableProcessors.coerceIn(4, 8)

/**
 * Returns `(scaleX, maxU)` for sampling the active region of a stride-padded
 * planar YUV texture without linear filtering bleeding into right-edge padding.
 */
internal fun computeYuvPlaneUvBounds(activeWidth: Int, texWidth: Int): Pair<Float, Float> {
    if (activeWidth <= 0 || texWidth <= activeWidth) {
        return 1.0f to 1.0f
    }
    return (activeWidth.toFloat() / texWidth.toFloat()) to ((activeWidth - 0.5f) / texWidth.toFloat())
}

/**
 * Smoothly cushions [androidx.media3.exoplayer.video.DecoderVideoRenderer]'s
 * clock during transient software VP9 decode spikes (HUD wake, scrubbing,
 * post-seek keyframes/superframes) so already-decoded frames are not discarded
 * by the fixed -30 ms late-drop cliff.
 */
internal class SoftwareVp9ClockGovernor {
    var clockLagUs: Long = 0L
        private set

    private var lastRawPositionUs: Long = C.TIME_UNSET
    private var lastEffectivePositionUs: Long = C.TIME_UNSET
    private var lastElapsedRealtimeUs: Long = C.TIME_UNSET

    fun reset() {
        clockLagUs = 0L
        lastRawPositionUs = C.TIME_UNSET
        lastEffectivePositionUs = C.TIME_UNSET
        lastElapsedRealtimeUs = C.TIME_UNSET
    }

    fun effectivePositionUs(
        rawPositionUs: Long,
        elapsedRealtimeUs: Long,
        lastEnqueuedPtsUs: Long,
        isStarted: Boolean,
    ): Long {
        if (!isStarted || lastEnqueuedPtsUs == C.TIME_UNSET) {
            clockLagUs = 0L
            lastRawPositionUs = rawPositionUs
            lastEffectivePositionUs = rawPositionUs
            lastElapsedRealtimeUs = elapsedRealtimeUs
            return rawPositionUs
        }
        if (lastRawPositionUs == C.TIME_UNSET || rawPositionUs < lastRawPositionUs) {
            clockLagUs = 0L
            lastRawPositionUs = rawPositionUs
            lastEffectivePositionUs = rawPositionUs
            lastElapsedRealtimeUs = elapsedRealtimeUs
            return rawPositionUs
        }

        val dtElapsedUs = if (lastElapsedRealtimeUs == C.TIME_UNSET) {
            0L
        } else {
            (elapsedRealtimeUs - lastElapsedRealtimeUs).coerceIn(0L, 250_000L)
        }
        var nextLagUs = clockLagUs
        val candidateEff = rawPositionUs - nextLagUs
        val effectiveLagUs = candidateEff - lastEnqueuedPtsUs
        if (effectiveLagUs > EXPAND_TRIGGER_EFFECTIVE_LAG_US) {
            nextLagUs = (nextLagUs + (effectiveLagUs - EXPAND_TARGET_MARGIN_US))
                .coerceAtMost(MAX_CLOCK_LAG_US)
        } else if (nextLagUs > 0L && effectiveLagUs <= 0L && dtElapsedUs > 0L) {
            val ratePerSec = if (effectiveLagUs <= -10_000L) {
                RELAX_RATE_FAST_PER_SEC_US
            } else {
                RELAX_RATE_NORMAL_PER_SEC_US
            }
            val decayUs = (dtElapsedUs * ratePerSec) / 1_000_000L
            nextLagUs = (nextLagUs - decayUs).coerceAtLeast(0L)
        }

        val minEff = if (lastEffectivePositionUs == C.TIME_UNSET) {
            rawPositionUs
        } else if (rawPositionUs > lastRawPositionUs) {
            minOf(rawPositionUs, lastEffectivePositionUs + 1L)
        } else {
            lastEffectivePositionUs
        }
        val effectivePos = (rawPositionUs - nextLagUs).coerceIn(minEff, rawPositionUs)
        clockLagUs = (rawPositionUs - effectivePos).coerceIn(0L, MAX_CLOCK_LAG_US)
        lastRawPositionUs = rawPositionUs
        lastEffectivePositionUs = effectivePos
        lastElapsedRealtimeUs = elapsedRealtimeUs
        return effectivePos
    }

    internal companion object {
        const val MAX_CLOCK_LAG_US = 120_000L
        const val EXPAND_TRIGGER_EFFECTIVE_LAG_US = 15_000L
        const val EXPAND_TARGET_MARGIN_US = 10_000L
        const val RELAX_RATE_NORMAL_PER_SEC_US = 10_000L
        const val RELAX_RATE_FAST_PER_SEC_US = 20_000L
    }
}

/**
 * Computes the next monotonic presentation timestamp (ns) for paced software YUV
 * frames. Returns [nowNs] immediately on first frame, seek/discontinuity, or
 * queue backlog so bursts drain smoothly without stalling behind old PTS.
 */
internal fun computeNextPresentMonoNs(
    ptsUs: Long,
    lastPresentedPtsUs: Long,
    lastPresentedMonoNs: Long,
    nowNs: Long,
    playbackSpeed: Float,
    queuedBehind: Int,
): Long {
    if (queuedBehind >= 2 ||
        lastPresentedPtsUs == C.TIME_UNSET ||
        ptsUs <= lastPresentedPtsUs ||
        (ptsUs - lastPresentedPtsUs) > 250_000L
    ) {
        return nowNs
    }
    val speed = playbackSpeed.coerceIn(0.5f, 2.0f)
    val deltaNs = ((ptsUs - lastPresentedPtsUs) * 1000.0 / speed).toLong()
        .coerceIn(4_000_000L, 100_000_000L)
    val target = lastPresentedMonoNs + deltaNs
    return if (target <= nowNs) nowNs else minOf(target, nowNs + 25_000_000L)
}

/**
 * A sync frame can be decoded before its textures are uploaded. Keep audio and
 * video on the same stopped clock for a short decoder lead after a discontinuity.
 * A missing surface or a short stream must never leave the player waiting.
 */
internal class VideoPreroll {
    private var startMs = C.TIME_UNSET
    private var priming = false
    private var lagSinceMs = C.TIME_UNSET
    private var nextRecoveryMs = 0L

    fun reset() {
        startMs = C.TIME_UNSET
        lagSinceMs = C.TIME_UNSET
        nextRecoveryMs = 0L
        priming = true
    }

    // Once the governor reaches its limit, Media3 can discard nearly every
    // frame while the audio clock keeps advancing. Refill only on sustained lag.
    fun observe(nowMs: Long, lagUs: Long) {
        if (lagUs < SoftwareVp9ClockGovernor.MAX_CLOCK_LAG_US + 5_000L || priming || nowMs < nextRecoveryMs) {
            lagSinceMs = C.TIME_UNSET
        } else if (lagSinceMs == C.TIME_UNSET) {
            lagSinceMs = nowMs
        } else if (nowMs - lagSinceMs >= 80L) {
            startMs = nowMs
            lagSinceMs = C.TIME_UNSET
            nextRecoveryMs = nowMs + 2_000L
            priming = true
        }
    }

    fun ready(nowMs: Long, presented: Boolean): Boolean {
        if (!priming) return true
        if (startMs == C.TIME_UNSET) startMs = nowMs
        val elapsed = nowMs - startMs
        if (elapsed >= 235L || (presented && elapsed >= 165L)) priming = false
        return !priming
    }
}

internal enum class YuvColorMatrix(val glColumns: FloatArray) {
    // Column-major mat3 multiplying vec3(y, u, v) with limited-range offsets already removed.
    BT601_LIMITED(
        floatArrayOf(
            1.164383f, 1.164383f, 1.164383f,
            0.0f, -0.391762f, 2.017232f,
            1.596027f, -0.812968f, 0.0f,
        ),
    ),
    BT709_LIMITED(
        floatArrayOf(
            1.164383f, 1.164383f, 1.164383f,
            0.0f, -0.213249f, 2.112402f,
            1.792741f, -0.532909f, 0.0f,
        ),
    ),
    BT2020_LIMITED(
        floatArrayOf(
            1.164383f, 1.164383f, 1.164383f,
            0.0f, -0.187326f, 2.141772f,
            1.678674f, -0.650424f, 0.0f,
        ),
    ),
}

@OptIn(UnstableApi::class)
internal fun isSoftwareVp9SafeFormat(format: Format): Boolean {
    val mime = format.sampleMimeType
    if (mime != MimeTypes.VIDEO_VP9 && mime != MimeTypes.VIDEO_VP8) return false

    val lumaBitDepth = format.colorInfo?.lumaBitdepth ?: Format.NO_VALUE
    if (lumaBitDepth > 8) return false

    val transfer = format.colorInfo?.colorTransfer ?: Format.NO_VALUE
    if (transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG) return false

    val codec = format.codecs.orEmpty().trim().lowercase()
    if (codec.startsWith("vp09.")) {
        val parts = codec.split('.')
        val profile = parts.getOrNull(1)?.toIntOrNull()
        val bitDepth = parts.getOrNull(3)?.toIntOrNull()
        if ((profile != null && profile >= 2) || (bitDepth != null && bitDepth > 8)) {
            return false
        }
    }

    if (format.width > 0 && format.height > 0) {
        if (format.width.toLong() * format.height.toLong() > MAX_SW_VP9_PIXELS) return false
    }
    return true
}

@OptIn(UnstableApi::class)
internal fun selectYuvColorMatrix(bufferColorspace: Int, width: Int, height: Int): YuvColorMatrix =
    when (bufferColorspace) {
        VideoDecoderOutputBuffer.COLORSPACE_BT601 -> YuvColorMatrix.BT601_LIMITED
        VideoDecoderOutputBuffer.COLORSPACE_BT709 -> YuvColorMatrix.BT709_LIMITED
        VideoDecoderOutputBuffer.COLORSPACE_BT2020 -> YuvColorMatrix.BT2020_LIMITED
        else -> if (width >= 1280 || height >= 720) {
            YuvColorMatrix.BT709_LIMITED
        } else {
            YuvColorMatrix.BT601_LIMITED
        }
    }

/**
 * Renders planar 8-bit YUV420P [VideoDecoderOutputBuffer] frames on a dedicated
 * GLES 3.0 thread onto an Android [Surface].
 *
 * Thread/EGL creation is strictly lazy on the first [setOutputBuffer] call so
 * ExoPlayer can broadcast `MSG_SET_VIDEO_OUTPUT(surface)` to all renderers
 * without claiming `NATIVE_WINDOW_API_EGL` during hardware MediaCodec playback.
 */
@OptIn(UnstableApi::class)
internal class GlYuvVideoOutputRenderer : VideoDecoderOutputBufferRenderer {
    @Volatile
    private var targetSurface: Surface? = null

    @Volatile
    private var released = false

    private val surfaceVersion = AtomicInteger(0)
    private val queueLock = Object()
    private val pendingQueue = ArrayDeque<VideoDecoderOutputBuffer>(4)
    private val renderScheduled = AtomicBoolean(false)

    @Volatile
    private var flushEpoch = 0

    @Volatile
    private var playbackSpeed = 1.0f

    @Volatile
    private var lastPresentedPtsUs = C.TIME_UNSET
    val hasPresentedFrame: Boolean get() = lastPresentedPtsUs != C.TIME_UNSET

    @Volatile
    private var lastPresentedMonoNs = 0L

    @Volatile
    var lastEnqueuedPtsUs: Long = C.TIME_UNSET
        private set

    private var overflowDrops = 0

    private val threadLock = Any()
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    // GL thread only.
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outputEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var boundSurface: Surface? = null
    private var boundSurfaceVersion = -1
    private var windowSurfaceCurrent = false
    private var cachedSurfaceWidth = 0
    private var cachedSurfaceHeight = 0

    private var program = 0
    private var colorMatrixLoc = -1
    private var fullRangeLoc = -1
    private var yUvBoundsLoc = -1
    private var uUvBoundsLoc = -1
    private var vUvBoundsLoc = -1
    private val yuvTextureRing = Array(TEX_RING_SIZE) { IntArray(3) }
    private var texRingCursor = 0
    private val texPlaneWidths = IntArray(3)
    private var texActiveWidth = 0
    private var texHeight = 0

    // Rolling 2s telemetry (GL thread only).
    private var statsWindowStartMs = 0L
    private var statsFrames = 0
    private var statsUploadNsSum = 0L
    private var statsUploadNsMax = 0L
    private var statsSwapNsSum = 0L
    private var statsSwapNsMax = 0L
    private var statsLastSwapEndNs = 0L
    private var statsIntervalNsMax = 0L
    private var statsLastOverflowDrops = 0

    private val quadBuffer: FloatBuffer =
        ByteBuffer.allocateDirect(QUAD_VERTICES.size * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD_VERTICES)
                position(0)
            }

    fun setPlaybackSpeed(speed: Float) {
        playbackSpeed = speed.coerceIn(0.5f, 2.0f)
    }

    fun flushPending() {
        val toRelease = ArrayList<VideoDecoderOutputBuffer>(4)
        synchronized(queueLock) {
            flushEpoch++
            while (pendingQueue.isNotEmpty()) {
                toRelease.add(pendingQueue.removeFirst())
            }
            lastPresentedPtsUs = C.TIME_UNSET
            lastPresentedMonoNs = 0L
            lastEnqueuedPtsUs = C.TIME_UNSET
            queueLock.notifyAll()
        }
        for (buffer in toRelease) {
            runCatching { buffer.release() }
        }
    }

    fun setOutputSurface(surface: Surface?) {
        targetSurface = surface
        surfaceVersion.incrementAndGet()
        if (surface == null) {
            flushPending()
        }
        val handler = synchronized(threadLock) { glHandler }
        handler?.post {
            if (released) return@post
            if (targetSurface == null) {
                destroyWindowSurfaceOnGlThread(makeNoCurrent = true)
            } else if (boundSurface !== targetSurface || boundSurfaceVersion != surfaceVersion.get()) {
                destroyWindowSurfaceOnGlThread(makeNoCurrent = false)
            }
        }
    }

    fun detachSurface() {
        targetSurface = null
        surfaceVersion.incrementAndGet()
        flushPending()
        val handler = synchronized(threadLock) { glHandler } ?: return
        if (Thread.currentThread() === handler.looper.thread) {
            destroyWindowSurfaceOnGlThread(makeNoCurrent = true)
            return
        }
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                destroyWindowSurfaceOnGlThread(makeNoCurrent = true)
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            runCatching { latch.await(500L, TimeUnit.MILLISECONDS) }
        }
    }

    override fun setOutputBuffer(outputBuffer: VideoDecoderOutputBuffer) {
        if (released || targetSurface?.isValid != true) {
            runCatching { outputBuffer.release() }
            return
        }
        val evicted = ArrayList<VideoDecoderOutputBuffer>(1)
        synchronized(queueLock) {
            if (released || targetSurface?.isValid != true) {
                evicted.add(outputBuffer)
            } else {
                while (pendingQueue.size >= MAX_QUEUED_FRAMES) {
                    evicted.add(pendingQueue.removeFirst())
                    overflowDrops++
                }
                pendingQueue.addLast(outputBuffer)
                lastEnqueuedPtsUs = outputBuffer.timeUs
                queueLock.notifyAll()
            }
        }
        for (old in evicted) {
            runCatching { old.release() }
        }
        if (released || targetSurface?.isValid != true) return
        val handler = ensureGlHandler() ?: run {
            flushPending()
            return
        }
        if (renderScheduled.compareAndSet(false, true)) {
            if (!handler.post(::renderPendingLoop)) {
                renderScheduled.set(false)
                flushPending()
            }
        }
    }

    fun release() {
        if (released) return
        released = true
        targetSurface = null
        surfaceVersion.incrementAndGet()
        flushPending()
        val thread: HandlerThread?
        val handler: Handler?
        synchronized(threadLock) {
            thread = glThread
            handler = glHandler
            glThread = null
            glHandler = null
        }
        if (handler != null) {
            if (Thread.currentThread() === handler.looper.thread) {
                releaseGlOnGlThread()
            } else {
                val latch = CountDownLatch(1)
                val posted = handler.post {
                    try {
                        releaseGlOnGlThread()
                    } finally {
                        latch.countDown()
                    }
                }
                if (posted) {
                    runCatching { latch.await(1_000L, TimeUnit.MILLISECONDS) }
                }
            }
        }
        thread?.quitSafely()
    }

    private fun ensureGlHandler(): Handler? = synchronized(threadLock) {
        if (released) return@synchronized null
        glHandler?.let { return@synchronized it }
        val thread = HandlerThread("fntv-sw-yuv-gl", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val handler = Handler(thread.looper)
        glThread = thread
        glHandler = handler
        handler
    }

    private fun renderPendingLoop() {
        while (true) {
            val buffer: VideoDecoderOutputBuffer?
            val epoch: Int
            val queuedBehind: Int
            synchronized(queueLock) {
                if (pendingQueue.isEmpty()) {
                    renderScheduled.set(false)
                    if (pendingQueue.isNotEmpty() && renderScheduled.compareAndSet(false, true)) {
                        buffer = pendingQueue.removeFirst()
                        epoch = flushEpoch
                        queuedBehind = pendingQueue.size
                    } else {
                        return
                    }
                } else {
                    buffer = pendingQueue.removeFirst()
                    epoch = flushEpoch
                    queuedBehind = pendingQueue.size
                }
            }
            if (buffer == null) return
            try {
                renderSingleBuffer(buffer, epoch, queuedBehind)
            } catch (error: Throwable) {
                Log.e(TAG, "Failed rendering YUV frame to Surface", error)
            } finally {
                runCatching { buffer.release() }
            }
        }
    }

    private fun renderSingleBuffer(
        buffer: VideoDecoderOutputBuffer,
        epoch: Int,
        queuedBehind: Int,
    ) {
        val surface = targetSurface ?: return
        val version = surfaceVersion.get()
        if (released || !surface.isValid || flushEpoch != epoch) return

        val width = buffer.width
        val height = buffer.height
        val planes = buffer.yuvPlanes
        val strides = buffer.yuvStrides
        if (width <= 0 || height <= 0 || planes == null || strides == null || planes.size < 3 || strides.size < 3) {
            return
        }
        val plane0 = planes[0]?.duplicate() ?: return
        val plane1 = planes[1]?.duplicate() ?: return
        val plane2 = planes[2]?.duplicate() ?: return
        val dupPlanes = arrayOf(plane0, plane1, plane2)

        if (!ensureEglAndProgram()) return
        if (!ensureWindowSurface(surface, version)) return
        if (cachedSurfaceWidth <= 0 || cachedSurfaceHeight <= 0) {
            queryWindowSurfaceSize()
        }
        val surfaceW = if (cachedSurfaceWidth > 0) cachedSurfaceWidth else width
        val surfaceH = if (cachedSurfaceHeight > 0) cachedSurfaceHeight else height

        val slot = texRingCursor
        texRingCursor = (texRingCursor + 1) % TEX_RING_SIZE
        val planeWidths = IntArray(3)
        val planeHeights = IntArray(3)
        val planeStrides = IntArray(3)
        val planeContiguous = BooleanArray(3)
        val targetTexW = IntArray(3)
        for (i in 0..2) {
            val pw = if (i == 0) width else (width + 1) / 2
            val ph = if (i == 0) height else (height + 1) / 2
            val stride = strides[i].coerceAtLeast(pw)
            val contiguous = stride == pw || dupPlanes[i].remaining() >= stride * ph
            planeWidths[i] = pw
            planeHeights[i] = ph
            planeStrides[i] = stride
            planeContiguous[i] = contiguous
            targetTexW[i] = if (contiguous) stride else pw
        }
        val allocate = texActiveWidth != width ||
            texHeight != height ||
            texPlaneWidths[0] != targetTexW[0] ||
            texPlaneWidths[1] != targetTexW[1] ||
            texPlaneWidths[2] != targetTexW[2]

        val uploadStartNs = System.nanoTime()
        try {
            if (allocate) {
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
                for (s in 0 until TEX_RING_SIZE) {
                    if (s == slot) continue
                    for (i in 0..2) {
                        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + i)
                        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, yuvTextureRing[s][i])
                        GLES30.glTexImage2D(
                            GLES30.GL_TEXTURE_2D,
                            0,
                            GLES30.GL_R8,
                            targetTexW[i],
                            planeHeights[i],
                            0,
                            GLES30.GL_RED,
                            GLES30.GL_UNSIGNED_BYTE,
                            null,
                        )
                    }
                }
            }
            val slotTextures = yuvTextureRing[slot]
            for (i in 0..2) {
                val plane = dupPlanes[i]
                plane.position(0)
                val tw = targetTexW[i]
                val ph = planeHeights[i]
                if (planeContiguous[i]) {
                    val alignment = when {
                        tw % 8 == 0 -> 8
                        tw % 4 == 0 -> 4
                        else -> 1
                    }
                    GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
                    GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, alignment)
                } else {
                    GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, planeStrides[i])
                    GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
                }
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + i)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, slotTextures[i])
                if (allocate) {
                    GLES30.glTexImage2D(
                        GLES30.GL_TEXTURE_2D,
                        0,
                        GLES30.GL_R8,
                        tw,
                        ph,
                        0,
                        GLES30.GL_RED,
                        GLES30.GL_UNSIGNED_BYTE,
                        plane,
                    )
                } else {
                    GLES30.glTexSubImage2D(
                        GLES30.GL_TEXTURE_2D,
                        0,
                        0,
                        0,
                        tw,
                        ph,
                        GLES30.GL_RED,
                        GLES30.GL_UNSIGNED_BYTE,
                        plane,
                    )
                }
            }
            if (allocate) {
                texActiveWidth = width
                texHeight = height
                targetTexW.copyInto(texPlaneWidths)
                Log.i(
                    TAG,
                    "Allocated YUV textures ${width}x${height} strides=[${planeStrides[0]},${planeStrides[1]},${planeStrides[2]}] texW=[${targetTexW[0]},${targetTexW[1]},${targetTexW[2]}]",
                )
            }
        } finally {
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        }

        val matrix = selectYuvColorMatrix(buffer.colorspace, width, height)
        val (yScaleX, yMaxU) = computeYuvPlaneUvBounds(planeWidths[0], targetTexW[0])
        val (uScaleX, uMaxU) = computeYuvPlaneUvBounds(planeWidths[1], targetTexW[1])
        val (vScaleX, vMaxU) = computeYuvPlaneUvBounds(planeWidths[2], targetTexW[2])
        GLES30.glViewport(0, 0, surfaceW, surfaceH)
        GLES30.glUseProgram(program)
        GLES30.glUniformMatrix3fv(colorMatrixLoc, 1, false, matrix.glColumns, 0)
        GLES30.glUniform1i(fullRangeLoc, if (buffer.format?.colorInfo?.colorRange == C.COLOR_RANGE_FULL) 1 else 0)
        GLES30.glUniform2f(yUvBoundsLoc, yScaleX, yMaxU)
        GLES30.glUniform2f(uUvBoundsLoc, uScaleX, uMaxU)
        GLES30.glUniform2f(vUvBoundsLoc, vScaleX, vMaxU)

        quadBuffer.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 4 * Float.SIZE_BYTES, quadBuffer)
        quadBuffer.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 4 * Float.SIZE_BYTES, quadBuffer)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glFlush()
        val uploadElapsedNs = System.nanoTime() - uploadStartNs

        // Pace swaps smoothly across back-to-back decoder bursts while dropping wait on seek/backlog.
        val nowNs = System.nanoTime()
        val targetPresentNs = computeNextPresentMonoNs(
            ptsUs = buffer.timeUs,
            lastPresentedPtsUs = lastPresentedPtsUs,
            lastPresentedMonoNs = lastPresentedMonoNs,
            nowNs = nowNs,
            playbackSpeed = playbackSpeed,
            queuedBehind = queuedBehind,
        )
        if (targetPresentNs > nowNs) {
            synchronized(queueLock) {
                while (true) {
                    if (released || flushEpoch != epoch) return
                    if (pendingQueue.size >= 2) break
                    val remainingNs = targetPresentNs - System.nanoTime()
                    if (remainingNs <= 0L) break
                    val waitMs = remainingNs / 1_000_000L
                    val waitSubNs = (remainingNs % 1_000_000L).toInt()
                    try {
                        queueLock.wait(waitMs, waitSubNs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
            }
        }

        if (released || flushEpoch != epoch) return

        val swapStartNs = System.nanoTime()
        EGLExt.eglPresentationTimeANDROID(eglDisplay, outputEglSurface, swapStartNs)
        if (!EGL14.eglSwapBuffers(eglDisplay, outputEglSurface)) {
            val err = EGL14.eglGetError()
            Log.w(TAG, "eglSwapBuffers failed: 0x${Integer.toHexString(err)}")
            if (err == EGL14.EGL_BAD_SURFACE || err == EGL14.EGL_BAD_NATIVE_WINDOW) {
                destroyWindowSurfaceOnGlThread(makeNoCurrent = true)
            }
            return
        }
        val swappedNs = System.nanoTime()
        val swapElapsedNs = swappedNs - swapStartNs

        synchronized(queueLock) {
            if (flushEpoch == epoch) {
                lastPresentedPtsUs = buffer.timeUs
                lastPresentedMonoNs = if (targetPresentNs in (swappedNs - 8_000_000L)..(swappedNs + 4_000_000L)) {
                    targetPresentNs
                } else {
                    swappedNs
                }
            }
        }

        recordTelemetry(uploadElapsedNs, swapElapsedNs, swappedNs)
    }

    private fun recordTelemetry(uploadElapsedNs: Long, swapElapsedNs: Long, swapEndNs: Long) {
        val nowMs = SystemClock.elapsedRealtime()
        if (statsWindowStartMs == 0L) {
            statsWindowStartMs = nowMs
            statsLastOverflowDrops = overflowDrops
        }
        statsFrames++
        statsUploadNsSum += uploadElapsedNs
        if (uploadElapsedNs > statsUploadNsMax) statsUploadNsMax = uploadElapsedNs
        statsSwapNsSum += swapElapsedNs
        if (swapElapsedNs > statsSwapNsMax) statsSwapNsMax = swapElapsedNs
        if (statsLastSwapEndNs > 0L) {
            val intervalNs = swapEndNs - statsLastSwapEndNs
            if (intervalNs > statsIntervalNsMax) statsIntervalNsMax = intervalNs
        }
        statsLastSwapEndNs = swapEndNs

        val elapsedMs = nowMs - statsWindowStartMs
        if (elapsedMs >= TELEMETRY_WINDOW_MS && statsFrames > 0) {
            val fps = statsFrames * 1000.0 / elapsedMs.toDouble()
            val drops = overflowDrops - statsLastOverflowDrops
            val avgUploadMs = (statsUploadNsSum / statsFrames) / 1_000_000.0
            val maxUploadMs = statsUploadNsMax / 1_000_000.0
            val avgSwapMs = (statsSwapNsSum / statsFrames) / 1_000_000.0
            val maxSwapMs = statsSwapNsMax / 1_000_000.0
            val maxIntervalMs = statsIntervalNsMax / 1_000_000.0
            Log.i(
                TAG,
                String.format(
                    Locale.US,
                    "frames=%d fps=%.1f overflowDrops=%d avgUploadMs=%.2f maxUploadMs=%.2f avgSwapMs=%.2f maxSwapMs=%.2f maxIntervalMs=%.2f",
                    statsFrames,
                    fps,
                    drops,
                    avgUploadMs,
                    maxUploadMs,
                    avgSwapMs,
                    maxSwapMs,
                    maxIntervalMs,
                ),
            )
            statsWindowStartMs = nowMs
            statsFrames = 0
            statsUploadNsSum = 0L
            statsUploadNsMax = 0L
            statsSwapNsSum = 0L
            statsSwapNsMax = 0L
            statsIntervalNsMax = 0L
            statsLastOverflowDrops = overflowDrops
        }
    }

    private fun queryWindowSurfaceSize() {
        val queriedW = IntArray(1)
        val queriedH = IntArray(1)
        val hasW = EGL14.eglQuerySurface(eglDisplay, outputEglSurface, EGL14.EGL_WIDTH, queriedW, 0)
        val hasH = EGL14.eglQuerySurface(eglDisplay, outputEglSurface, EGL14.EGL_HEIGHT, queriedH, 0)
        cachedSurfaceWidth = if (hasW && queriedW[0] > 0) queriedW[0] else 0
        cachedSurfaceHeight = if (hasH && queriedH[0] > 0) queriedH[0] else 0
    }

    private fun ensureEglAndProgram(): Boolean {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT && program != 0) {
            return true
        }
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return false
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return false
            eglDisplay = display
        }
        if (eglConfig == null) {
            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT or EGLEXT_OPENGL_ES3_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0 || configs[0] == null
            ) {
                Log.e(TAG, "eglChooseConfig failed")
                return false
            }
            eglConfig = configs[0]
        }
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            val ctx = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (ctx == EGL14.EGL_NO_CONTEXT) {
                Log.e(TAG, "eglCreateContext failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                return false
            }
            eglContext = ctx
        }
        if (pbufferSurface == EGL14.EGL_NO_SURFACE) {
            val pbAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbAttribs, 0)
            if (pbufferSurface == EGL14.EGL_NO_SURFACE) return false
        }
        windowSurfaceCurrent = false
        if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            Log.e(TAG, "eglMakeCurrent(pbuffer) failed")
            return false
        }
        if (program == 0) {
            val built = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            if (built == 0) return false
            program = built
            colorMatrixLoc = GLES30.glGetUniformLocation(program, "uColorMatrix")
            fullRangeLoc = GLES30.glGetUniformLocation(program, "uFullRange")
            yUvBoundsLoc = GLES30.glGetUniformLocation(program, "uYUvBounds")
            uUvBoundsLoc = GLES30.glGetUniformLocation(program, "uUUvBounds")
            vUvBoundsLoc = GLES30.glGetUniformLocation(program, "uVUvBounds")
            GLES30.glUseProgram(program)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uTexY"), 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uTexU"), 1)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uTexV"), 2)

            for (slotTextures in yuvTextureRing) {
                GLES30.glGenTextures(3, slotTextures, 0)
                for (tex in slotTextures) {
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                }
            }
            texRingCursor = 0
            texActiveWidth = 0
            texHeight = 0
            texPlaneWidths.fill(0)
        }
        return true
    }

    private fun ensureWindowSurface(surface: Surface, version: Int): Boolean {
        if (outputEglSurface != EGL14.EGL_NO_SURFACE &&
            boundSurface === surface &&
            boundSurfaceVersion == version &&
            windowSurfaceCurrent
        ) {
            return true
        }
        if (outputEglSurface != EGL14.EGL_NO_SURFACE &&
            boundSurface === surface &&
            boundSurfaceVersion == version
        ) {
            if (EGL14.eglMakeCurrent(eglDisplay, outputEglSurface, outputEglSurface, eglContext)) {
                windowSurfaceCurrent = true
                if (cachedSurfaceWidth <= 0 || cachedSurfaceHeight <= 0) {
                    queryWindowSurfaceSize()
                }
                return true
            }
        }
        destroyWindowSurfaceOnGlThread(makeNoCurrent = false)
        if (!surface.isValid) return false
        val attribs = intArrayOf(EGL14.EGL_NONE)
        val eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            Log.e(TAG, "eglCreateWindowSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
            return false
        }
        outputEglSurface = eglSurface
        boundSurface = surface
        boundSurfaceVersion = version
        if (!EGL14.eglMakeCurrent(eglDisplay, outputEglSurface, outputEglSurface, eglContext)) {
            Log.e(TAG, "eglMakeCurrent(window) failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
            destroyWindowSurfaceOnGlThread(makeNoCurrent = true)
            return false
        }
        windowSurfaceCurrent = true
        queryWindowSurfaceSize()
        return true
    }

    private fun destroyWindowSurfaceOnGlThread(makeNoCurrent: Boolean) {
        windowSurfaceCurrent = false
        cachedSurfaceWidth = 0
        cachedSurfaceHeight = 0
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (makeNoCurrent || pbufferSurface == EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT,
                )
            } else {
                EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            }
            if (outputEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, outputEglSurface)
            }
        }
        outputEglSurface = EGL14.EGL_NO_SURFACE
        boundSurface = null
        boundSurfaceVersion = -1
    }

    private fun releaseGlOnGlThread() {
        destroyWindowSurfaceOnGlThread(makeNoCurrent = true)
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT) {
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            }
            for (slotTextures in yuvTextureRing) {
                if (slotTextures[0] != 0 || slotTextures[1] != 0 || slotTextures[2] != 0) {
                    GLES30.glDeleteTextures(3, slotTextures, 0)
                    slotTextures.fill(0)
                }
            }
            if (program != 0) {
                GLES30.glDeleteProgram(program)
                program = 0
            }
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT,
            )
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                pbufferSurface = EGL14.EGL_NO_SURFACE
            }
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            eglContext = EGL14.EGL_NO_CONTEXT
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
        eglConfig = null
        texActiveWidth = 0
        texHeight = 0
        texPlaneWidths.fill(0)
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        if (vs == 0 || fs == 0) {
            if (vs != 0) GLES30.glDeleteShader(vs)
            if (fs != 0) GLES30.glDeleteShader(fs)
            return 0
        }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linked, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linked[0] == 0) {
            Log.e(TAG, "YUV shader link failed: ${GLES30.glGetProgramInfoLog(prog)}")
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "YUV shader compile failed: ${GLES30.glGetShaderInfoLog(shader)}")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private companion object {
        const val TAG = "SwYuvGlRenderer"
        const val EGLEXT_OPENGL_ES3_BIT = 0x0040
        const val MAX_QUEUED_FRAMES = 3
        const val TEX_RING_SIZE = 3
        const val TELEMETRY_WINDOW_MS = 2_000L

        // glTexImage2D uploads row 0 (top of video frame) at v=0; Android Surface top is NDC y=+1.
        val QUAD_VERTICES = floatArrayOf(
            -1f, -1f, 0f, 1f,
            1f, -1f, 1f, 1f,
            -1f, 1f, 0f, 0f,
            1f, 1f, 1f, 0f,
        )

        const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aTexCoord;
out highp vec2 vTexCoord;
void main() {
    vTexCoord = aTexCoord;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        const val FRAGMENT_SHADER = """#version 300 es
precision highp float;
// At 4320+ columns mediump can collapse adjacent luma coordinates into one.
in highp vec2 vTexCoord;
out vec4 fragColor;
uniform sampler2D uTexY;
uniform sampler2D uTexU;
uniform sampler2D uTexV;
uniform mat3 uColorMatrix;
uniform bool uFullRange;
uniform vec2 uYUvBounds;
uniform vec2 uUUvBounds;
uniform vec2 uVUvBounds;
void main() {
    vec2 tcY = vec2(min(vTexCoord.x * uYUvBounds.x, uYUvBounds.y), vTexCoord.y);
    vec2 tcU = vec2(min(vTexCoord.x * uUUvBounds.x, uUUvBounds.y), vTexCoord.y);
    vec2 tcV = vec2(min(vTexCoord.x * uVUvBounds.x, uVUvBounds.y), vTexCoord.y);
    float y = texture(uTexY, tcY).r;
    float u = texture(uTexU, tcU).r - (128.0 / 255.0);
    float v = texture(uTexV, tcV).r - (128.0 / 255.0);
    vec3 yuv = uFullRange ? vec3(y, u, v) * (vec3(219.0, 224.0, 224.0) / 255.0)
                          : vec3(y - (16.0 / 255.0), u, v);
    vec3 rgb = uColorMatrix * yuv;
    fragColor = vec4(clamp(rgb, 0.0, 1.0), 1.0);
}
"""
    }
}

/**
 * Adapts both software decoders so they only claim 8-bit SDR VP9/VP8
 * streams within [MAX_SW_VP9_PIXELS] and renders via [GlYuvVideoOutputRenderer]
 * (`C.VIDEO_OUTPUT_MODE_YUV`) instead of `ANativeWindow_lock` + YV12.
 */
@OptIn(UnstableApi::class)
internal class SoftwareVp9VideoRenderer(
    delegate: Renderer,
    private val yuvRenderer: GlYuvVideoOutputRenderer = GlYuvVideoOutputRenderer(),
) : ForwardingRenderer(delegate) {
    private val baseCapabilities = delegate.capabilities
    private val filteredCapabilities = object : RendererCapabilities by baseCapabilities {
        override fun supportsFormat(format: Format): Int {
            if (!isSoftwareVp9SafeFormat(format)) {
                return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
            }
            return baseCapabilities.supportsFormat(format)
        }
    }

    private val clockGovernor = SoftwareVp9ClockGovernor()
    private val preroll = VideoPreroll()
    private val needsBoost = delegate is FfmpegVideoRenderer
    private var decoderThreadBoosted = false
    private var boostAttempts = 0
    private var highResolutionVp9 = false

    override fun getCapabilities(): RendererCapabilities = filteredCapabilities

    override fun enable(
        configuration: RendererConfiguration,
        formats: Array<out Format>,
        stream: SampleStream,
        positionUs: Long,
        joining: Boolean,
        mayRenderStartOfStream: Boolean,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaPeriodId,
    ) {
        clockGovernor.reset()
        decoderThreadBoosted = false
        boostAttempts = 0
        val fmt = formats.firstOrNull()
        highResolutionVp9 = fmt != null && fmt.sampleMimeType == MimeTypes.VIDEO_VP9 &&
            (fmt.width > 4096 || fmt.height > 2176)
        preroll.reset()
        Log.i(
            TAG,
            "Software VP9 renderer=$name format=${fmt?.let { "${it.width}x${it.height} ${it.sampleMimeType} ${it.codecs}" }}",
        )
        super.enable(
            configuration,
            formats,
            stream,
            positionUs,
            joining,
            mayRenderStartOfStream,
            startPositionUs,
            offsetUs,
            mediaPeriodId,
        )
    }

    override fun isReady(): Boolean {
        if (!super.isReady()) return false
        return !highResolutionVp9 || isEnded || preroll.ready(
            SystemClock.elapsedRealtime(),
            yuvRenderer.hasPresentedFrame,
        )
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        if (needsBoost && !decoderThreadBoosted && boostAttempts < MAX_BOOST_ATTEMPTS) {
            boostAttempts++
            if (boostSimpleDecoderThreadPriority()) {
                decoderThreadBoosted = true
            }
        }
        val effPosUs = clockGovernor.effectivePositionUs(
            rawPositionUs = positionUs,
            elapsedRealtimeUs = elapsedRealtimeUs,
            lastEnqueuedPtsUs = yuvRenderer.lastEnqueuedPtsUs,
            isStarted = state == Renderer.STATE_STARTED,
        )
        super.render(effPosUs, elapsedRealtimeUs)
        val lastSubmitted = yuvRenderer.lastEnqueuedPtsUs
        if (highResolutionVp9 && state == Renderer.STATE_STARTED && lastSubmitted != C.TIME_UNSET) {
            preroll.observe(elapsedRealtimeUs / 1_000L, positionUs - lastSubmitted)
        }
    }

    private fun boostSimpleDecoderThreadPriority(): Boolean {
        var group: ThreadGroup? = Thread.currentThread().threadGroup ?: return false
        while (group?.parent != null) {
            group = group.parent
        }
        val root = group ?: return false
        val threads = arrayOfNulls<Thread>(root.activeCount().coerceAtLeast(16) * 2)
        val count = root.enumerate(threads, true)
        for (i in 0 until count) {
            val thread = threads[i] ?: continue
            if (thread.isAlive && thread.name == SIMPLE_DECODER_THREAD_NAME) {
                return runCatching {
                    thread.priority = Thread.MAX_PRIORITY
                    Log.i(TAG, "Boosted thread=${thread.name} priority=${thread.priority}")
                    true
                }.getOrElse { error ->
                    Log.w(TAG, "Failed boosting thread=${thread.name}", error)
                    true
                }
            }
        }
        return false
    }

    override fun handleMessage(messageType: Int, message: Any?) {
        if (messageType == Renderer.MSG_SET_VIDEO_OUTPUT) {
            when (message) {
                is Surface -> {
                    yuvRenderer.setOutputSurface(message)
                    super.handleMessage(messageType, yuvRenderer)
                }
                null -> {
                    yuvRenderer.setOutputSurface(null)
                    super.handleMessage(messageType, null)
                }
                else -> super.handleMessage(messageType, message)
            }
            return
        }
        super.handleMessage(messageType, message)
    }

    override fun resetPosition(positionUs: Long) {
        clockGovernor.reset()
        yuvRenderer.flushPending()
        preroll.reset()
        super.resetPosition(positionUs)
    }

    override fun stop() {
        clockGovernor.reset()
        yuvRenderer.flushPending()
        super.stop()
    }

    override fun setPlaybackSpeed(currentPlaybackSpeed: Float, targetPlaybackSpeed: Float) {
        yuvRenderer.setPlaybackSpeed(currentPlaybackSpeed)
        super.setPlaybackSpeed(currentPlaybackSpeed, targetPlaybackSpeed)
    }

    override fun disable() {
        clockGovernor.reset()
        decoderThreadBoosted = false
        boostAttempts = 0
        super.disable()
        yuvRenderer.detachSurface()
    }

    override fun reset() {
        clockGovernor.reset()
        decoderThreadBoosted = false
        boostAttempts = 0
        super.reset()
        yuvRenderer.detachSurface()
    }

    override fun release() {
        clockGovernor.reset()
        decoderThreadBoosted = false
        boostAttempts = 0
        super.release()
        yuvRenderer.release()
    }

    private companion object {
        const val TAG = "Cinema4KEngine"
        const val SIMPLE_DECODER_THREAD_NAME = "ExoPlayer:SimpleDecoder"
        const val MAX_BOOST_ATTEMPTS = 120
    }
}
