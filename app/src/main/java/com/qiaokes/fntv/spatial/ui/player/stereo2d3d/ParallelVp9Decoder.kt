package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import android.os.Handler
import android.os.Process
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.qiaokes.fntv.spatial.platform.DeviceCodecCapabilities
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue

/** JNI entry points for the isolated arm64 build in tools/vp9. */
internal object Vp9Native {
    val available = runCatching { System.loadLibrary("fntv_vp9") }.isSuccess
    external fun open(threads: Int): Long
    external fun send(context: Long, packet: ByteBuffer?, length: Int, pts: Long): Int
    external fun receive(context: Long, planes: Array<out ByteBuffer>, strides: IntArray, info: LongArray): Int
    external fun releaseFrame(frame: Long)
    external fun flush(context: Long)
    external fun close(context: Long)
}

@OptIn(UnstableApi::class)
internal fun supportsParallelVp9(format: Format): Boolean {
    if (format.sampleMimeType != MimeTypes.VIDEO_VP9 || format.drmInitData != null ||
        format.width !in 1..8192 || format.height !in 1..8192 || !isSoftwareVp9SafeFormat(format)
    ) return false
    // The uploader expects 4:2:0. Keep Profile 1 (4:2:2 or 4:4:4) on the fallback.
    val codec = format.codecs.orEmpty().trim()
    if (codec.startsWith("vp09.", ignoreCase = true) &&
        codec.substringAfter('.').substringBefore('.').toIntOrNull() != 0
    ) return false
    return !DeviceCodecCapabilities.supportsHardwareDecode("vp9", format.width, format.height)
}

@OptIn(UnstableApi::class)
internal class ParallelVp9Renderer(
    joiningTimeMs: Long,
    handler: Handler,
    listener: VideoRendererEventListener,
    droppedFrameThreshold: Int,
) : DecoderVideoRenderer(joiningTimeMs, handler, listener, droppedFrameThreshold) {
    override fun getName() = "ParallelVp9"
    override fun supportsFormat(format: Format): Int {
        val supported = supportsParallelVp9(format) && Vp9Native.available
        return RendererCapabilities.create(if (supported) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE)
    }

    override fun createDecoder(
        format: Format,
        cryptoConfig: CryptoConfig?,
    ): Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> = ParallelVp9Decoder(format)

    override fun setDecoderOutputMode(outputMode: Int) = Unit
    override fun renderOutputBufferToSurface(buffer: VideoDecoderOutputBuffer, surface: Surface) {
        buffer.release()
        throw DecoderException("Expected the YUV output adapter")
    }
}

// A submitted packet can produce zero or multiple frames. Keep the packet queue
// independent of frame ownership, and drain delayed frames before signalling EOS.
@OptIn(UnstableApi::class)
private class ParallelVp9Decoder(private val format: Format) :
    Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> {
    private companion object {
        const val INPUT_COUNT = 20
        const val OUTPUT_COUNT = 12
        val EMPTY_PLANE: ByteBuffer = ByteBuffer.allocate(0)
    }

    private val freeInputs = ArrayBlockingQueue<DecoderInputBuffer>(INPUT_COUNT).apply {
        repeat(INPUT_COUNT) { add(DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)) }
    }
    private val freeOutputs = ArrayBlockingQueue<VideoDecoderOutputBuffer>(OUTPUT_COUNT).apply {
        repeat(OUTPUT_COUNT) { add(VideoDecoderOutputBuffer(::recycle)) }
    }
    private val lock = Object()
    private val packets = ArrayDeque<DecoderInputBuffer>()
    private val frames = ArrayDeque<VideoDecoderOutputBuffer>()
    private var writing: DecoderInputBuffer? = null
    private var startUs = C.TIME_UNSET
    private var epoch = 0
    private var stopped = false
    private var failure: DecoderException? = null

    private val worker = Thread(::decode, "fntv-vp9").apply { start() }

    override fun getName() = "ffmpeg-vp9-frame"
    override fun setOutputStartTimeUs(timeUs: Long) = synchronized(lock) { startUs = timeUs }

    override fun dequeueInputBuffer(): DecoderInputBuffer? = synchronized(lock) {
        failure?.let { throw it }
        check(writing == null)
        freeInputs.poll()?.also {
            it.clear()
            writing = it
        }
    }

    override fun queueInputBuffer(input: DecoderInputBuffer) = synchronized(lock) {
        failure?.let { throw it }
        check(input === writing)
        writing = null
        packets.addLast(input)
        lock.notifyAll()
    }

    override fun dequeueOutputBuffer(): VideoDecoderOutputBuffer? = synchronized(lock) {
        failure?.let { throw it }
        frames.removeFirstOrNull()
    }

    override fun flush() = synchronized(lock) {
        epoch++
        startUs = C.TIME_UNSET
        writing?.let(freeInputs::add)
        writing = null
        while (packets.isNotEmpty()) freeInputs.add(packets.removeFirst())
        while (frames.isNotEmpty()) frames.removeFirst().release()
        lock.notifyAll()
    }

    override fun release() {
        synchronized(lock) {
            stopped = true
            flush()
        }
        worker.interrupt()
        worker.join()
    }

    private fun recycle(frame: VideoDecoderOutputBuffer) {
        if (frame.decoderPrivate != 0L) Vp9Native.releaseFrame(frame.decoderPrivate)
        frame.decoderPrivate = 0L
        frame.clear()
        freeOutputs.add(frame)
    }

    private fun decode() {
        var context = 0L
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            context = Vp9Native.open(selectSoftwareVp9ThreadCount(Runtime.getRuntime().availableProcessors()))
            check(context != 0L) { "VP9 decoder unavailable" }
            var current = 0
            val info = LongArray(5)
            var skipped = 0
            while (true) {
                val packetEpoch: Int
                val input = synchronized(lock) {
                    while (packets.isEmpty() && !stopped) lock.wait()
                    if (stopped) return
                    packetEpoch = epoch
                    packets.removeFirst()
                }
                // Flush can join the frame workers. Never hold the playback
                // thread's queue lock across a native operation.
                if (current != packetEpoch) {
                    current = packetEpoch
                    skipped = 0
                    Vp9Native.flush(context)
                }
                val end = input.isEndOfStream
                val data = if (end) null else checkNotNull(input.data)
                val sent = Vp9Native.send(context, data?.slice(), data?.remaining() ?: 0, input.timeUs)
                freeInputs.add(input)
                check(sent >= 0) { "VP9 packet error $sent" }

                while (true) {
                    val out = freeOutputs.take()
                    val planes = out.yuvPlanes ?: Array(3) { EMPTY_PLANE }
                    val strides = out.yuvStrides ?: IntArray(3)
                    val result = Vp9Native.receive(context, planes, strides, info)
                    check(result >= 0) { "VP9 decode error $result" }
                    if (result == 0) {
                        if (end) {
                            out.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
                            synchronized(lock) {
                                if (current == epoch) frames.addLast(out) else out.release()
                            }
                        } else out.release()
                        break
                    }
                    out.init(info[0], C.VIDEO_OUTPUT_MODE_YUV, null)
                    out.decoderPrivate = info[4]
                    out.width = info[1].toInt()
                    out.height = info[2].toInt()
                    out.format = format
                    out.yuvPlanes = planes
                    out.yuvStrides = strides
                    out.colorspace = when (info[3].toInt()) {
                        1 -> VideoDecoderOutputBuffer.COLORSPACE_BT709
                        5, 6 -> VideoDecoderOutputBuffer.COLORSPACE_BT601
                        9, 10 -> VideoDecoderOutputBuffer.COLORSPACE_BT2020
                        else -> VideoDecoderOutputBuffer.COLORSPACE_UNKNOWN
                    }
                    synchronized(lock) {
                        if (current != epoch || out.timeUs < startUs) {
                            skipped++
                            out.release()
                        } else {
                            out.skippedOutputBufferCount = skipped
                            skipped = 0
                            frames.addLast(out)
                        }
                    }
                }
            }
        } catch (error: Exception) {
            synchronized(lock) { if (!stopped) failure = DecoderException(error) }
        } finally {
            if (context != 0L) Vp9Native.close(context)
        }
    }
}

