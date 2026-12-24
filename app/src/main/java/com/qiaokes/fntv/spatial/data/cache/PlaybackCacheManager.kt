package com.qiaokes.fntv.spatial.data.cache

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.qiaokes.fntv.spatial.data.local.ConfigStore
import com.qiaokes.fntv.spatial.data.remote.FntvOkHttpDataSource
import com.qiaokes.fntv.spatial.data.remote.StreamTarget
import com.qiaokes.fntv.spatial.data.remote.parseContentRangeTotalLength
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@OptIn(UnstableApi::class)
internal fun buildProgressiveBlockSpec(
    uri: Uri?,
    fallbackUrl: String,
    position: Long,
    length: Long,
): DataSpec {
    val resolvedUri = uri ?: Uri.parse(fallbackUrl)
    return DataSpec.Builder()
        .setUri(resolvedUri)
        .setPosition(position)
        .setLength(length)
        .build()
}

internal fun progressiveCacheRangeLength(
    position: Long,
    blockSize: Long,
    knownTotalLength: Long,
    bytesRemaining: Long,
): Long {
    if (position < 0L || blockSize <= 0L) return 0L
    val blockEnd = ((position / blockSize) + 1L) * blockSize
    var length = blockEnd - position
    if (knownTotalLength > 0L) {
        length = min(length, (knownTotalLength - position).coerceAtLeast(0L))
    }
    if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
        length = min(length, bytesRemaining.coerceAtLeast(0L))
    }
    return length.coerceAtLeast(0L)
}

internal data class ProgressiveCacheMeta(
    val totalLength: Long,
    val contentType: String,
)

/**
 * Owns playback cache policy (enable switch, GB capacity, clear) and tracks
 * the progressive prefetch sessions for active playback.
 */
class PlaybackCacheManager internal constructor(
    private val readEnabled: () -> Boolean,
    private val writeEnabled: (Boolean) -> Unit,
    private val readCapacityGb: () -> Int,
    private val writeCapacityGb: (Int) -> Unit,
    val rootDir: File,
    blockSize: Int = PlaybackDiskCache.DEFAULT_BLOCK_SIZE,
) {
    constructor(
        configStore: ConfigStore,
        rootDir: File,
    ) : this(
        readEnabled = { configStore.getPlaybackCacheEnabled() },
        writeEnabled = { configStore.setPlaybackCacheEnabled(it) },
        readCapacityGb = { configStore.getPlaybackCacheCapacityGb() },
        writeCapacityGb = { configStore.setPlaybackCacheCapacityGb(it) },
        rootDir = rootDir,
    )

    @Volatile
    private var enabledValue: Boolean = readEnabled()

    @Volatile
    private var capacityGbValue: Int = readCapacityGb().coerceIn(MIN_CAPACITY_GB, MAX_CAPACITY_GB)

    internal val disk: PlaybackDiskCache = PlaybackDiskCache(
        rootDir = rootDir,
        maxBytes = capacityGbValue.toLong() * GIB,
        blockSize = blockSize,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = CopyOnWriteArrayList<PlaybackCacheSession>()

    @Volatile
    internal var clearGeneration: Long = 0L
        private set

    private val _stats = MutableStateFlow(disk.snapshot())
    val stats: StateFlow<PlaybackCacheStats> = _stats.asStateFlow()

    val enabled: Boolean
        get() = enabledValue

    val capacityGb: Int
        get() = capacityGbValue

    init {
        disk.onChanged = { publishStats() }
        publishStats()
    }

    fun setEnabled(enabled: Boolean) {
        if (enabledValue == enabled) return
        enabledValue = enabled
        writeEnabled(enabled)
        if (!enabled) {
            clearGeneration++
            sessions.forEach { it.onCacheDisabled() }
        }
        publishStats()
    }

    fun setCapacityGb(gb: Int) {
        val bounded = gb.coerceIn(MIN_CAPACITY_GB, MAX_CAPACITY_GB)
        capacityGbValue = bounded
        writeCapacityGb(bounded)
        disk.setMaxBytes(bounded.toLong() * GIB)
        publishStats()
    }

    /**
     * Stops active prefetchers and deletes every cached file. Current playback
     * keeps running (subsequent reads simply go back to the media source).
     */
    fun clearCache() {
        clearGeneration++
        sessions.forEach { it.onCacheCleared() }
        scope.launch {
            disk.clearAll()
            publishStats()
        }
    }

    internal fun createSession(
        identity: String,
        primary: StreamTarget,
        fallback: StreamTarget?,
        upstreamFactory: DataSource.Factory,
    ): PlaybackCacheSession {
        val session = PlaybackCacheSession(
            manager = this,
            identity = identity,
            primary = primary,
            fallback = fallback,
            upstreamFactory = upstreamFactory,
        )
        sessions += session
        return session
    }

    internal fun removeSession(session: PlaybackCacheSession) {
        sessions.remove(session)
    }

    internal fun hasCachedObject(key: String): Boolean = disk.hasObject(key)

    internal fun readCachedObject(key: String): File? = disk.readObjectFile(key)

    internal fun readCachedObjectBytes(key: String): ByteArray? = disk.readObjectBytes(key)

    internal fun writeCachedObject(key: String, bytes: ByteArray): Boolean = disk.writeObject(key, bytes)

    internal fun openCachedObjectWriter(key: String): PlaybackDiskCache.ObjectWriter? =
        disk.openObjectWriter(key)

    internal fun removeCachedObject(key: String) = disk.removeObject(key)

    private fun publishStats() {
        _stats.value = disk.snapshot()
    }

    companion object {
        const val DEFAULT_CAPACITY_GB = 5
        const val MIN_CAPACITY_GB = 1
        const val MAX_CAPACITY_GB = 50
        const val GIB = 1024L * 1024L * 1024L
        val CAPACITY_OPTIONS_GB = listOf(1, 2, 5, 10, 20)
    }
}

/**
 * Per-playback cache context. Shared by the Media3 cache data source and the
 * local proxy (HLS + native player paths) so both use the same cache keys.
 */
internal class PlaybackCacheSession(
    internal val manager: PlaybackCacheManager,
    val identity: String,
    private val primary: StreamTarget,
    private val fallback: StreamTarget?,
    private val upstreamFactory: DataSource.Factory,
) : Closeable {
    val blockSize: Int
        get() = manager.disk.blockSize

    val progressiveKey: String = "$identity|progressive"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightBlocks = ConcurrentHashMap.newKeySet<Long>()
    private val lock = Any()

    @OptIn(UnstableApi::class)
    internal var blockSpecBuilder: (Uri?, String, Long, Long) -> DataSpec = ::buildProgressiveBlockSpec

    @Volatile
    private var closed = false

    @Volatile
    private var playheadBlock = 0L

    @Volatile
    private var lastNotifiedBlock = -1L

    @Volatile
    private var prefetchJob: Job? = null

    @Volatile
    private var prefetchGeneration = -1L

    @Volatile
    private var prefetchDeferUntilNanos: Long = 0L

    @Volatile
    private var activeInFlight: InFlightBlock? = null

    @Volatile
    private var prefetchInFlight: InFlightBlock? = null

    @Volatile
    private var eofBlockIndex = Long.MAX_VALUE

    @Volatile
    private var cachedMeta: ProgressiveCacheMeta? = null

    private var metaLoaded = false

    @Volatile
    private var playbackThroughputBytesPerSec = 0.0

    @Volatile
    private var knownTotalLength = -1L

    fun cacheEnabled(): Boolean = !closed && manager.enabled

    fun isInSeekCooldown(): Boolean = prefetchDeferUntilNanos > System.nanoTime()

    fun progressiveTotalLength(): Long {
        val known = knownTotalLength
        if (known > 0L) return known
        val meta = readProgressiveMeta()?.totalLength ?: return -1L
        knownTotalLength = meta
        return meta
    }

    fun noteProgressiveTotalLength(totalLength: Long) {
        if (totalLength > 0L) knownTotalLength = totalLength
    }

    /**
     * Pre-warms block 0 on [Dispatchers.IO] as soon as playback metadata resolves,
     * overlapping TCP/HTTP startup with window resize, EGL setup and ExoPlayer init.
     */
    fun warmStartInitialBlock(uriHint: Uri? = null) {
        if (!cacheEnabled()) return
        if (!hasBlock(0L)) {
            getOrStartInFlightBlock(0L, uriHint)
        }
    }

    fun findInFlightBlock(blockIndex: Long, offsetInBlock: Long = 0L): InFlightBlock? {
        if (!cacheEnabled()) return null
        val gen = manager.clearGeneration
        activeInFlight?.takeIf { it.matches(blockIndex, offsetInBlock, gen) }?.let { return it }
        prefetchInFlight?.takeIf { it.matches(blockIndex, offsetInBlock, gen) }?.let { return it }
        return null
    }

    private fun InFlightBlock.matches(
        blockIndex: Long,
        offsetInBlock: Long,
        expectedGeneration: Long,
    ): Boolean {
        if (!isActiveFor(blockIndex, expectedGeneration) || hasFailed()) return false
        val start = startOffsetInBlock.toLong()
        val end = start + expectedLength.toLong()
        return offsetInBlock in start until end
    }

    @OptIn(UnstableApi::class)
    fun getOrStartInFlightBlock(
        blockIndex: Long,
        uriHint: Uri? = null,
        startOffsetInBlock: Int = 0,
    ): InFlightBlock? {
        if (!cacheEnabled() || blockIndex < 0L || startOffsetInBlock < 0 || startOffsetInBlock >= blockSize) {
            return null
        }
        val flightToStart: InFlightBlock
        synchronized(lock) {
            if (!cacheEnabled()) return null
            val gen = manager.clearGeneration
            val totalLength = progressiveTotalLength()
            val tailBlockIndex = if (totalLength > 0L) (totalLength - 1L) / blockSize.toLong() else Long.MAX_VALUE
            val existing = activeInFlight
            if (existing != null) {
                if (existing.matches(blockIndex, startOffsetInBlock.toLong(), gen)) {
                    return existing
                }
                if (!existing.isDone()) {
                    // Keep block 0 alive across tail-block Cues/moov probes near EOF,
                    // but allow cancelling block 0 when the extractor jumps into an
                    // interior media block (e.g. skipping a 40 MiB MKV font attachment).
                    val isTailProbe = blockIndex >= tailBlockIndex && blockIndex > 1L
                    if (existing.activeReaders.get() > 0 || (existing.blockIndex == 0L && isTailProbe)) {
                        return null
                    }
                    existing.cancel()
                    activeInFlight = null
                }
            }
            val matchingPrefetch = prefetchInFlight?.takeIf {
                it.matches(blockIndex, startOffsetInBlock.toLong(), gen)
            }
            if (matchingPrefetch != null) {
                return matchingPrefetch
            }
            if (startOffsetInBlock == 0 && manager.disk.hasBlock(progressiveKey, blockIndex)) return null
            val openPosition = blockIndex * blockSize.toLong() + startOffsetInBlock.toLong()
            if (totalLength > 0L && openPosition >= totalLength) return null
            val requestLength = progressiveCacheRangeLength(
                openPosition,
                blockSize.toLong(),
                totalLength,
                C.LENGTH_UNSET.toLong(),
            )
            if (requestLength <= 0L || requestLength > blockSize.toLong()) return null
            inFlightBlocks.add(blockIndex)
            flightToStart = InFlightBlock(
                blockIndex = blockIndex,
                startOffsetInBlock = startOffsetInBlock,
                expectedLength = requestLength.toInt(),
                generation = gen,
            )
            activeInFlight = flightToStart
        }
        scope.launch {
            pumpInFlightBlock(flightToStart, uriHint)
        }
        return flightToStart
    }

    @OptIn(UnstableApi::class)
    private fun pumpInFlightBlock(flight: InFlightBlock, uriHint: Uri? = null) {
        val index = flight.blockIndex
        val gen = flight.generation
        val openPosition = index * blockSize.toLong() + flight.startOffsetInBlock.toLong()
        val requestLength = flight.expectedLength.toLong()
        var ds: DataSource? = null
        val openedAtNanos = System.nanoTime()
        var total = 0
        try {
            if (!isActiveScope(gen) || flight.isCancelled()) {
                flight.cancel()
                return
            }
            val spec = blockSpecBuilder(uriHint, primary.url, openPosition, requestLength)
            val created = upstreamFactory.createDataSource()
            ds = created
            if (!flight.bindSource(created)) {
                runCatching { created.close() }
                return
            }
            created.open(spec)
            recordTotalLengthFromSource(created, openPosition)
            val scratch = ByteArray(64 * 1024)
            while (total < flight.expectedLength) {
                if (!isActiveScope(gen) || flight.isCancelled()) {
                    flight.cancel()
                    return
                }
                val want = min(scratch.size, flight.expectedLength - total)
                val read = created.read(scratch, 0, want)
                if (read == C.RESULT_END_OF_INPUT) break
                if (read > 0) {
                    flight.append(scratch, 0, read)
                    total += read
                }
            }
            val knownTotal = progressiveTotalLength()
            val hitEof = total < flight.expectedLength ||
                (knownTotal > 0L && openPosition + total >= knownTotal)
            if (total < flight.expectedLength && total > 0) {
                noteProgressiveTotalLength(openPosition + total)
            }
            if (hitEof) {
                eofBlockIndex = min(eofBlockIndex, index)
            }
            val (completedBuf, completedLen) = flight.complete(eof = hitEof)
            runCatching { created.close() }
            ds = null
            if (completedLen > 0 && isActiveScope(gen)) {
                // Only persist blocks that start at aligned block offset 0.
                if (flight.startOffsetInBlock == 0) {
                    writeBlock(index, completedBuf, completedLen, gen)
                }
                val elapsed = System.nanoTime() - openedAtNanos
                if (elapsed > 0L) recordPlaybackBlockFetch(completedLen.toLong(), elapsed)
            }
        } catch (error: Throwable) {
            if (error is HttpDataSource.InvalidResponseCodeException && error.responseCode == 416) {
                eofBlockIndex = min(eofBlockIndex, index)
                flight.complete(eof = true)
            } else if (!isActiveScope(gen) || flight.isCancelled()) {
                flight.cancel()
            } else {
                flight.fail(error)
            }
        } finally {
            runCatching { ds?.close() }
            inFlightBlocks.remove(index)
            synchronized(lock) {
                if (activeInFlight === flight) {
                    activeInFlight = null
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    internal fun recordTotalLengthFromSource(source: DataSource, openPosition: Long) {
        val headers = when (source) {
            is FntvOkHttpDataSource -> runCatching { source.getResponseHeaders() }.getOrNull()
            is HttpDataSource -> runCatching { source.responseHeaders }.getOrNull()
            else -> null
        } ?: return
        val contentRange = headers.entries
            .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull()
        val rangeTotal = parseContentRangeTotalLength(contentRange)
        if (rangeTotal > 0L) {
            noteProgressiveTotalLength(rangeTotal)
            return
        }
        if (openPosition == 0L) {
            val contentLength = headers.entries
                .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
                ?.value?.firstOrNull()?.trim()?.toLongOrNull()
            if (contentLength != null && contentLength > 0L) {
                noteProgressiveTotalLength(contentLength)
            }
        }
    }

    fun generation(): Long = manager.clearGeneration

    fun isActiveGeneration(expectedGeneration: Long): Boolean =
        !closed && manager.enabled && manager.clearGeneration == expectedGeneration

    fun hlsKey(canonicalResource: String): String = "$identity|hls|$canonicalResource"

    fun readBlockFile(blockIndex: Long): File? {
        if (!cacheEnabled()) return null
        return manager.disk.readBlockFile(progressiveKey, blockIndex)
    }

    fun hasBlock(blockIndex: Long): Boolean =
        cacheEnabled() && manager.disk.hasBlock(progressiveKey, blockIndex)

    fun writeBlock(
        blockIndex: Long,
        data: ByteArray,
        length: Int,
        expectedGeneration: Long,
    ): Boolean {
        if (!isActiveGeneration(expectedGeneration)) return false
        return manager.disk.writeBlock(progressiveKey, blockIndex, data, length)
    }

    fun writeBlockAsync(
        blockIndex: Long,
        data: ByteArray,
        length: Int,
        expectedGeneration: Long,
    ) {
        if (!isActiveGeneration(expectedGeneration)) return
        scope.launch {
            writeBlock(blockIndex, data, length, expectedGeneration)
        }
    }

    /** True when every block needed for [startInclusive]..[endInclusive] is cached. */
    fun hasCachedRange(startInclusive: Long, endInclusive: Long): Boolean {
        if (!cacheEnabled() || startInclusive < 0L || endInclusive < startInclusive) return false
        val bs = blockSize.toLong()
        var position = startInclusive
        while (position <= endInclusive) {
            val blockIndex = position / bs
            val offsetInBlock = position % bs
            val blockStart = blockIndex * bs
            val neededEndInBlock = min(endInclusive - blockStart, bs - 1L)
            val file = manager.disk.readBlockFile(progressiveKey, blockIndex) ?: return false
            if (file.length() <= neededEndInBlock || offsetInBlock >= file.length()) return false
            position = blockStart + neededEndInBlock + 1L
        }
        return true
    }

    fun copyCachedRange(output: OutputStream, startInclusive: Long, endInclusive: Long): Boolean {
        if (!cacheEnabled() || startInclusive < 0L || endInclusive < startInclusive) return false
        val bs = blockSize.toLong()
        var position = startInclusive
        val buffer = ByteArray(256 * 1024)
        try {
            while (position <= endInclusive) {
                val blockIndex = position / bs
                val offsetInBlock = position % bs
                val file = manager.disk.readBlockFile(progressiveKey, blockIndex) ?: return false
                val fileLength = file.length()
                if (offsetInBlock >= fileLength) return false
                val blockStart = blockIndex * bs
                val available = min(fileLength - offsetInBlock, endInclusive - position + 1L)
                if (available <= 0L) return false
                FileInputStream(file).use { input ->
                    if (offsetInBlock > 0L) {
                        if (offsetInBlock >= input.channel.size()) return false
                        input.channel.position(offsetInBlock)
                    }
                    var remaining = available
                    while (remaining > 0L) {
                        val read = input.read(buffer, 0, min(remaining, buffer.size.toLong()).toInt())
                        if (read <= 0) return false
                        output.write(buffer, 0, read)
                        remaining -= read
                    }
                }
                position += available
            }
            return true
        } catch (_: IOException) {
            return false
        }
    }

    fun readProgressiveMeta(): ProgressiveCacheMeta? {
        if (!cacheEnabled()) return null
        if (metaLoaded) return cachedMeta
        val bytes = manager.disk.readObjectBytes(progressiveMetaKey()) ?: return null
        val text = runCatching { bytes.toString(Charsets.UTF_8) }.getOrNull() ?: return null
        val total = text.substringBefore('\n').trim().toLongOrNull()?.takeIf { it > 0L } ?: return null
        val contentType = text.substringAfter('\n', "").trim().ifBlank { "video/mp4" }
        val meta = ProgressiveCacheMeta(total, contentType)
        cachedMeta = meta
        metaLoaded = true
        return meta
    }

    fun writeProgressiveMetaIfNeeded(totalLength: Long, contentType: String) {
        if (totalLength <= 0L || !cacheEnabled()) return
        val cleanType = contentType.substringBefore(';').trim().ifBlank { "video/mp4" }
        val existing = if (metaLoaded) cachedMeta else readProgressiveMeta()
        if (existing != null && existing.totalLength == totalLength && existing.contentType == cleanType) {
            return
        }
        val meta = ProgressiveCacheMeta(totalLength, cleanType)
        val payload = "$totalLength\n$cleanType".toByteArray(Charsets.UTF_8)
        if (manager.disk.writeObject(progressiveMetaKey(), payload)) {
            cachedMeta = meta
            metaLoaded = true
        }
    }

    private fun progressiveMetaKey(): String = "$progressiveKey|meta"

    fun onPlayhead(positionBytes: Long) {
        val block = positionBytes.coerceAtLeast(0L) / blockSize.toLong()
        val previousBlock = lastNotifiedBlock
        if (block == previousBlock) return
        if (closed || !manager.enabled) return
        val isSeekJump = previousBlock >= 0L && (block < previousBlock || block > previousBlock + 1L)
        lastNotifiedBlock = block
        playheadBlock = block
        if (isSeekJump) {
            prefetchDeferUntilNanos = System.nanoTime() + SEEK_PREFETCH_COOLDOWN_NANOS
            cancelStaleBackgroundForSeek(block)
        }
        if (prefetchThroughputOk()) ensurePrefetch()
    }

    /**
     * Records the measured speed of a playback block fetched from the source.
     * Proactive prefetch only activates when playback has comfortable network
     * headroom, so it cannot slow down a 4K stream on a remote relay.
     */
    fun recordPlaybackBlockFetch(bytes: Long, elapsedNanos: Long) {
        if (closed || bytes <= 0L || elapsedNanos <= 0L) return
        val current = bytes * 1_000_000_000.0 / elapsedNanos.toDouble()
        val previous = playbackThroughputBytesPerSec
        playbackThroughputBytesPerSec = if (previous <= 0.0) {
            current
        } else {
            previous * 0.6 + current * 0.4
        }
        if (prefetchThroughputOk()) ensurePrefetch()
    }

    private fun prefetchThroughputOk(): Boolean =
        playbackThroughputBytesPerSec >= MIN_PREFETCH_THROUGHPUT_BYTES_PER_SEC

    private fun ensurePrefetch() {
        if (closed || !manager.enabled || !prefetchThroughputOk()) return
        val gen = manager.clearGeneration
        val existing = prefetchJob
        if (existing?.isActive == true && prefetchGeneration == gen) return
        existing?.cancel()
        prefetchGeneration = gen
        prefetchJob = scope.launch {
            runPrefetchLoop(gen)
        }
    }

    private suspend fun runPrefetchLoop(gen: Long) {
        while (isActiveScope(gen)) {
            val deferRemainingNs = prefetchDeferUntilNanos - System.nanoTime()
            if (deferRemainingNs > 0L) {
                delay((deferRemainingNs / 1_000_000L).coerceIn(25L, 250L))
                continue
            }
            if (!prefetchThroughputOk()) {
                delay(500)
                continue
            }
            val start = playheadBlock + 1L
            val limit = min(eofBlockIndex, start + LOOKAHEAD_BLOCKS)
            var target: Long? = null
            var cursor = start
            while (cursor < limit) {
                if (manager.disk.hasBlock(progressiveKey, cursor)) {
                    cursor++
                    continue
                }
                if (inFlightBlocks.add(cursor)) {
                    target = cursor
                    break
                }
                cursor++
            }
            if (target == null) {
                delay(250)
                continue
            }
            val index = target
            try {
                when (fetchBlock(index, gen)) {
                    FetchResult.EOF -> eofBlockIndex = min(eofBlockIndex, index)
                    FetchResult.RETRY -> delay(750)
                    FetchResult.OK, FetchResult.CANCELLED -> Unit
                }
            } finally {
                inFlightBlocks.remove(index)
            }
        }
    }

    private fun isActiveScope(gen: Long): Boolean =
        !closed && manager.enabled && manager.clearGeneration == gen

    @OptIn(UnstableApi::class)
    private fun fetchBlock(index: Long, gen: Long): FetchResult {
        if (!isActiveScope(gen)) return FetchResult.CANCELLED
        val blockStart = index * blockSize.toLong()
        val totalLength = progressiveTotalLength()
        if (totalLength > 0L && blockStart >= totalLength) return FetchResult.EOF
        val requestLength = progressiveCacheRangeLength(
            blockStart,
            blockSize.toLong(),
            totalLength,
            C.LENGTH_UNSET.toLong(),
        )
        if (requestLength <= 0L || requestLength > blockSize.toLong()) return FetchResult.EOF
        val spec = runCatching {
            blockSpecBuilder(null, primary.url, blockStart, requestLength)
        }.getOrNull() ?: return FetchResult.RETRY
        val flight = synchronized(lock) {
            if (!isActiveScope(gen) ||
                prefetchDeferUntilNanos > System.nanoTime() ||
                index < playheadBlock + 1L ||
                index > playheadBlock + LOOKAHEAD_BLOCKS ||
                prefetchInFlight != null ||
                activeInFlight?.isActiveFor(index, gen) == true
            ) {
                return FetchResult.CANCELLED
            }
            InFlightBlock(
                blockIndex = index,
                expectedLength = requestLength.toInt(),
                generation = gen,
                startOffsetInBlock = 0,
            ).also { prefetchInFlight = it }
        }
        var source: DataSource? = null
        var total = 0
        return try {
            val ds = upstreamFactory.createDataSource()
            source = ds
            if (!flight.bindSource(ds) || !isActiveScope(gen)) {
                flight.cancel()
                return FetchResult.CANCELLED
            }
            ds.open(spec)
            recordTotalLengthFromSource(ds, blockStart)
            val scratch = ByteArray(64 * 1024)
            while (total < flight.expectedLength) {
                if (!isActiveScope(gen) || flight.isCancelled()) {
                    flight.cancel()
                    return FetchResult.CANCELLED
                }
                val want = min(scratch.size, flight.expectedLength - total)
                val read = ds.read(scratch, 0, want)
                if (read == C.RESULT_END_OF_INPUT) break
                if (read > 0) {
                    flight.append(scratch, 0, read)
                    total += read
                }
            }
            val knownTotal = progressiveTotalLength()
            val hitEof = total < flight.expectedLength ||
                (knownTotal > 0L && blockStart + total >= knownTotal)
            if (total < flight.expectedLength && total > 0) {
                noteProgressiveTotalLength(blockStart + total)
            }
            val (completedBuf, completedLen) = flight.complete(eof = hitEof)
            runCatching { ds.close() }
            source = null
            if (completedLen > 0 && isActiveScope(gen)) {
                if (!writeBlock(index, completedBuf, completedLen, gen)) return FetchResult.CANCELLED
            }
            if (hitEof) FetchResult.EOF else FetchResult.OK
        } catch (cancelled: CancellationException) {
            flight.cancel()
            throw cancelled
        } catch (error: Throwable) {
            if (error is HttpDataSource.InvalidResponseCodeException && error.responseCode == 416) {
                flight.complete(eof = true)
                return FetchResult.EOF
            }
            if (!isActiveScope(gen) || flight.isCancelled()) {
                flight.cancel()
                FetchResult.CANCELLED
            } else {
                flight.fail(error)
                runCatching { Log.w(TAG, "progressive prefetch failed block=$index: ${error.message}") }
                FetchResult.RETRY
            }
        } finally {
            runCatching { source?.close() }
            synchronized(lock) {
                if (prefetchInFlight === flight) {
                    prefetchInFlight = null
                }
            }
        }
    }

    /** Stops a background prefetch of the block playback is about to fetch itself. */
    @OptIn(UnstableApi::class)
    fun cancelPrefetchForPlayback(blockIndex: Long) {
        if (closed) return
        val stale: InFlightBlock? = synchronized(lock) {
            val current = prefetchInFlight
            if (current != null && current.blockIndex == blockIndex) {
                prefetchInFlight = null
                current
            } else {
                null
            }
        }
        stale?.cancel()
    }

    /** Aborts stale prefetch and idle non-block-0 in-flight downloads when playback seeks. */
    @OptIn(UnstableApi::class)
    private fun cancelStaleBackgroundForSeek(targetBlock: Long) {
        val stalePrefetch: InFlightBlock?
        val staleFlight: InFlightBlock?
        synchronized(lock) {
            val prefetch = prefetchInFlight
            stalePrefetch = if (prefetch != null &&
                !prefetch.isDone() &&
                (prefetch.blockIndex < targetBlock || prefetch.blockIndex > targetBlock + LOOKAHEAD_BLOCKS)
            ) {
                prefetchInFlight = null
                prefetch
            } else {
                null
            }
            val existing = activeInFlight
            staleFlight = if (existing != null &&
                !existing.isDone() &&
                existing.blockIndex != targetBlock &&
                existing.blockIndex != 0L &&
                existing.activeReaders.get() == 0
            ) {
                activeInFlight = null
                existing
            } else {
                null
            }
        }
        stalePrefetch?.cancel()
        staleFlight?.cancel()
    }

    fun onCacheCleared() {
        synchronized(lock) {
            lastNotifiedBlock = -1L
            metaLoaded = false
            cachedMeta = null
            playbackThroughputBytesPerSec = 0.0
            cancelPrefetchLocked()
        }
    }

    fun onCacheDisabled() {
        synchronized(lock) {
            lastNotifiedBlock = -1L
            playbackThroughputBytesPerSec = 0.0
            cancelPrefetchLocked()
        }
    }

    @OptIn(UnstableApi::class)
    private fun cancelPrefetchLocked() {
        val flight = activeInFlight
        activeInFlight = null
        flight?.cancel()
        val prefetch = prefetchInFlight
        prefetchInFlight = null
        prefetch?.cancel()
        prefetchJob?.cancel()
        prefetchJob = null
        prefetchGeneration = -1L
        inFlightBlocks.clear()
    }

    override fun close() {
        if (closed) return
        closed = true
        manager.removeSession(this)
        synchronized(lock) {
            cancelPrefetchLocked()
        }
        scope.cancel()
    }

    private enum class FetchResult { OK, EOF, RETRY, CANCELLED }

    private companion object {
        const val TAG = "FntvPlaybackCache"
        const val LOOKAHEAD_BLOCKS = 2L
        const val SEEK_PREFETCH_COOLDOWN_NANOS = 3_000_000_000L
        const val MIN_PREFETCH_THROUGHPUT_BYTES_PER_SEC = 3.0 * 1024.0 * 1024.0
    }
}

/**
 * Sequentially tees relayed bytes into aligned cache blocks. Bytes before the
 * first block boundary are skipped so a partially cached block is always a
 * valid prefix starting at its block offset zero.
 */
internal class CacheBlockTee(
    private val session: PlaybackCacheSession,
    startPosition: Long,
    private val expectedGeneration: Long,
    initialBuffer: ByteArray? = null,
    private val asyncCommit: Boolean = false,
) {
    private val blockSize = session.blockSize
    private var nextPosition = startPosition.coerceAtLeast(0L)
    private var blockIndex = -1L
    private var buffer: ByteArray? = initialBuffer?.takeIf { it.size == blockSize }
    private var bufferLength = 0
    private var finished = false

    fun write(data: ByteArray, offset: Int, length: Int) {
        if (finished || length <= 0 || !session.isActiveGeneration(expectedGeneration)) return
        var cursor = offset
        var remaining = length
        val bs = blockSize.toLong()
        while (remaining > 0) {
            val offsetInBlock = nextPosition % bs
            if (bufferLength == 0 && blockIndex < 0L) {
                if (offsetInBlock != 0L) {
                    val skip = min(remaining.toLong(), bs - offsetInBlock).toInt()
                    cursor += skip
                    remaining -= skip
                    nextPosition += skip
                    continue
                }
                if (buffer == null) buffer = ByteArray(blockSize)
                blockIndex = nextPosition / bs
                bufferLength = 0
            }
            val buf = buffer ?: return
            val room = blockSize - bufferLength
            val take = min(remaining, room)
            System.arraycopy(data, cursor, buf, bufferLength, take)
            bufferLength += take
            cursor += take
            remaining -= take
            nextPosition += take
            if (bufferLength == blockSize) {
                commitCurrent()
                if (!session.isActiveGeneration(expectedGeneration)) {
                    bufferLength = 0
                    blockIndex = -1L
                    return
                }
            }
        }
    }

    fun finish() {
        if (finished) return
        finished = true
        commitCurrent()
    }

    fun hasFullBlockBuffered(): Boolean = !finished && bufferLength == blockSize

    fun cancel() {
        finished = true
        bufferLength = 0
        blockIndex = -1L
    }

    private fun commitCurrent() {
        val buf = buffer ?: return
        val len = bufferLength
        val index = blockIndex
        bufferLength = 0
        blockIndex = -1L
        if (asyncCommit) {
            buffer = null
        }
        if (len > 0 && session.isActiveGeneration(expectedGeneration) && index >= 0L) {
            if (asyncCommit) {
                session.writeBlockAsync(index, buf, len, expectedGeneration)
            } else {
                session.writeBlock(index, buf, len, expectedGeneration)
            }
        }
    }
}

/**
 * Shared in-memory streaming buffer for one aligned progressive cache block.
 * Allows [com.qiaokes.fntv.spatial.data.remote.PlaybackCacheDataSource] to read
 * incoming bytes with zero latency, survive container header/tail seek probes
 * without aborting the active HTTP stream, and commit the completed block to
 * disk off the ExoPlayer extractor thread.
 */
internal class InFlightBlock(
    val blockIndex: Long,
    val expectedLength: Int,
    val generation: Long,
    val startOffsetInBlock: Int = 0,
) {
    val activeReaders = AtomicInteger(0)
    private val buffer = ByteArray(expectedLength)
    private val monitor = Object()

    @Volatile
    private var downloaded = 0
    private var finished = false
    private var reachedEof = false

    @Volatile
    private var failure: Throwable? = null

    @Volatile
    private var cancelled = false

    @Volatile
    private var source: DataSource? = null

    fun isCancelled(): Boolean = cancelled

    fun isActiveFor(index: Long, expectedGeneration: Long): Boolean =
        !cancelled && blockIndex == index && generation == expectedGeneration

    fun isDone(): Boolean = synchronized(monitor) {
        finished || cancelled || failure != null
    }

    fun hasFailed(): Boolean = synchronized(monitor) {
        failure != null
    }

    fun bindSource(ds: DataSource): Boolean = synchronized(monitor) {
        if (cancelled) {
            false
        } else {
            source = ds
            true
        }
    }

    fun append(data: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        synchronized(monitor) {
            if (cancelled || finished) return
            val take = min(length, expectedLength - downloaded)
            if (take > 0) {
                System.arraycopy(data, offset, buffer, downloaded, take)
                downloaded += take
                monitor.notifyAll()
            }
        }
    }

    fun complete(eof: Boolean): Pair<ByteArray, Int> = synchronized(monitor) {
        reachedEof = eof
        finished = true
        source = null
        monitor.notifyAll()
        buffer to downloaded
    }

    fun fail(error: Throwable) {
        synchronized(monitor) {
            failure = error
            finished = true
            source = null
            monitor.notifyAll()
        }
    }

    @OptIn(UnstableApi::class)
    fun cancel() {
        val ds: DataSource?
        synchronized(monitor) {
            cancelled = true
            finished = true
            ds = source
            source = null
            monitor.notifyAll()
        }
        runCatching { ds?.close() }
    }

    @OptIn(UnstableApi::class)
    fun readAt(offsetInBlock: Int, target: ByteArray, targetOffset: Int, maxLength: Int): Int {
        if (maxLength <= 0) return 0
        if (offsetInBlock < 0 || offsetInBlock >= expectedLength) return BLOCK_BOUNDARY_REACHED
        if (!cancelled && failure == null) {
            val availableFast = downloaded - offsetInBlock
            if (availableFast > 0) {
                val count = min(maxLength, availableFast)
                System.arraycopy(buffer, offsetInBlock, target, targetOffset, count)
                return count
            }
        }
        activeReaders.incrementAndGet()
        try {
            synchronized(monitor) {
                while (downloaded <= offsetInBlock && !finished && !cancelled && failure == null) {
                    if (Thread.currentThread().isInterrupted) {
                        throw InterruptedIOException("Interrupted waiting for in-flight cache block")
                    }
                    try {
                        monitor.wait(250L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("Interrupted waiting for in-flight cache block")
                    }
                }
                failure?.let { err ->
                    when (err) {
                        is IOException -> throw err
                        is RuntimeException -> throw err
                        is Error -> throw err
                        else -> throw IOException(err)
                    }
                }
                val available = downloaded - offsetInBlock
                if (available <= 0) {
                    return when {
                        cancelled -> IN_FLIGHT_CANCELLED
                        reachedEof -> C.RESULT_END_OF_INPUT
                        else -> BLOCK_BOUNDARY_REACHED
                    }
                }
                val count = min(maxLength, available)
                System.arraycopy(buffer, offsetInBlock, target, targetOffset, count)
                return count
            }
        } finally {
            activeReaders.decrementAndGet()
        }
    }

    companion object {
        const val BLOCK_BOUNDARY_REACHED = 0
        const val IN_FLIGHT_CANCELLED = -2
    }
}
