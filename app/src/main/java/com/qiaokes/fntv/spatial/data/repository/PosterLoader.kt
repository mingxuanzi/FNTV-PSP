package com.qiaokes.fntv.spatial.data.repository

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.LruCache
import com.qiaokes.fntv.spatial.data.local.PosterDiskCache
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal data class PosterRequest(val path: String, val width: Int)

/** One loader per signed-in session. Leaving a lazy list cancels work still waiting for a worker. */
internal class PosterLoader(
    private val disk: PosterDiskCache,
    val namespace: String,
    private val fetch: (String) -> ByteArray?,
) {
    private val workers = Dispatchers.IO.limitedParallelism(6)
    private val lookAhead = Semaphore(2)
    private val active = ConcurrentHashMap<PosterRequest, CompletableDeferred<Bitmap?>>()
    private val memory = object : LruCache<PosterRequest, Bitmap>(96 * 1024 * 1024) {
        override fun sizeOf(key: PosterRequest, value: Bitmap) = value.allocationByteCount
    }

    fun cached(request: PosterRequest): Bitmap? = memory.get(request)

    suspend fun prefetch(requests: List<PosterRequest>, firstScreen: Boolean = false) = coroutineScope {
        for (request in requests) {
            if (request.path.isBlank() || cached(request) != null) continue
            // Shelf prefetch is often called from Compose. Keep child work off the UI thread.
            launch(workers) {
                if (firstScreen) load(request) else lookAhead.withPermit { load(request) }
            }
        }
    }

    suspend fun load(request: PosterRequest): Bitmap? {
        if (request.path.isBlank()) return null
        cached(request)?.let { return it }
        return withContext(workers) {
            val result = CompletableDeferred<Bitmap?>()
            active.putIfAbsent(request, result)?.let { return@withContext it.await() }
            var bitmap: Bitmap? = null
            try {
                bitmap = cached(request) ?: read(request)?.also { memory.put(request, it) }
                bitmap
            } finally {
                result.complete(bitmap)
                active.remove(request, result)
            }
        }
    }

    private fun read(request: PosterRequest): Bitmap? {
        val file = disk.fileFor(namespace, request.path)
        if (disk.available(file)) {
            decode(ImageDecoder.createSource(file), request.width)?.let { return it }
        }
        val bytes = runCatching { fetch(request.path) }.getOrNull() ?: return null
        val bitmap = decode(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), request.width) ?: return null
        // Cache only verified images. A full cache partition must not hide a usable network result.
        runCatching { disk.write(file, bytes) }
        return bitmap
    }

    private fun decode(source: ImageDecoder.Source, width: Int): Bitmap? = try {
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val size = info.size
            val scale = minOf(1f, width.toFloat() / size.width, 2f * width / size.height)
            if (scale < 1f) {
                decoder.setTargetSize(
                    (size.width * scale).roundToInt().coerceAtLeast(1),
                    (size.height * scale).roundToInt().coerceAtLeast(1),
                )
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }.also { it.prepareToDraw() }
    } catch (_: Exception) {
        null
    }
}
