package com.qiaokes.fntv.spatial.data.remote

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.qiaokes.fntv.spatial.data.cache.CacheBlockTee
import com.qiaokes.fntv.spatial.data.cache.InFlightBlock
import com.qiaokes.fntv.spatial.data.cache.PlaybackCacheSession
import com.qiaokes.fntv.spatial.data.cache.progressiveCacheRangeLength
import java.io.BufferedInputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.min

/**
 * Media3 DataSource that reads progressive playback through the on-disk
 * playback cache and shared in-flight block buffer.
 *
 * Cache hits are served from disk blocks. Aligned cache misses stream through
 * [PlaybackCacheSession]'s [InFlightBlock] so header/tail container probes
 * (MKV Cues / MP4 moov) never abort the initial HTTP stream or write truncated
 * partial blocks to disk, and completed blocks are committed asynchronously off
 * the ExoPlayer extractor thread.
 */
@OptIn(UnstableApi::class)
internal class PlaybackCacheDataSource(
    private val upstreamFactory: DataSource.Factory,
    private val session: PlaybackCacheSession,
    private val trackPlayhead: Boolean = true,
) : BaseDataSource(/* isNetwork = */ true) {
    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val session: PlaybackCacheSession,
        private val trackPlayhead: Boolean = true,
    ) : DataSource.Factory {
        fun withoutPlayheadTracking(): Factory =
            if (!trackPlayhead) this else Factory(upstreamFactory, session, trackPlayhead = false)

        override fun createDataSource(): DataSource =
            PlaybackCacheDataSource(upstreamFactory, session, trackPlayhead)
    }

    private var dataSpec: DataSpec? = null
    private var opened = false
    private var position = 0L
    private var bytesRemaining = C.LENGTH_UNSET.toLong()

    private var cacheInput: InputStream? = null
    private var cacheInputAvailable = 0L
    private var currentInFlight: InFlightBlock? = null

    private var upstream: DataSource? = null
    private var upstreamRemainingInBlock = 0L
    private var upstreamEof = false
    private var tee: CacheBlockTee? = null
    private var teeBuffer: ByteArray? = null
    private var upstreamOpenedAtNanos = 0L
    private var upstreamBytesRead = 0L

    override fun open(dataSpec: DataSpec): Long {
        if (opened) close()
        transferInitializing(dataSpec)
        this.dataSpec = dataSpec
        position = dataSpec.position
        val knownTotal = session.progressiveTotalLength()
        val resolvedLength = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            knownTotal > 0L -> (knownTotal - position).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
        bytesRemaining = resolvedLength
        cacheInput = null
        cacheInputAvailable = 0L
        currentInFlight = null
        upstream = null
        upstreamRemainingInBlock = 0L
        upstreamEof = resolvedLength == 0L
        tee = null
        upstreamOpenedAtNanos = 0L
        upstreamBytesRead = 0L
        opened = true
        if (trackPlayhead) session.onPlayhead(position)
        transferStarted(dataSpec)
        return resolvedLength
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!opened) return C.RESULT_END_OF_INPUT
        if (bytesRemaining != C.LENGTH_UNSET.toLong() && bytesRemaining <= 0L) {
            return C.RESULT_END_OF_INPUT
        }
        var toRead = length
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            toRead = min(toRead.toLong(), bytesRemaining).toInt()
        }
        if (toRead <= 0) return C.RESULT_END_OF_INPUT

        while (true) {
            val input = cacheInput
            if (input != null) {
                val want = min(toRead.toLong(), cacheInputAvailable).toInt()
                if (want > 0) {
                    val read = try {
                        input.read(buffer, offset, want)
                    } catch (error: IOException) {
                        closeCacheInput()
                        throw error
                    }
                    if (read > 0) {
                        cacheInputAvailable -= read
                        position += read
                        if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= read
                        bytesTransferred(read)
                        if (trackPlayhead) session.onPlayhead(position)
                        if (cacheInputAvailable <= 0L) closeCacheInput()
                        return read
                    }
                }
                closeCacheInput()
            }

            val inFlight = currentInFlight
            if (inFlight != null) {
                val blockSize = session.blockSize.toLong()
                val blockIndex = position / blockSize
                val offsetInBlock = (position % blockSize).toInt()
                val relativeOffset = offsetInBlock - inFlight.startOffsetInBlock
                if (blockIndex != inFlight.blockIndex || relativeOffset < 0 || !session.cacheEnabled()) {
                    currentInFlight = null
                    continue
                }
                val read = inFlight.readAt(relativeOffset, buffer, offset, toRead)
                when {
                    read > 0 -> {
                        position += read
                        if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= read
                        bytesTransferred(read)
                        if (trackPlayhead) session.onPlayhead(position)
                        if (position / blockSize != inFlight.blockIndex) {
                            currentInFlight = null
                        }
                        return read
                    }
                    read == C.RESULT_END_OF_INPUT -> {
                        currentInFlight = null
                        upstreamEof = true
                        return C.RESULT_END_OF_INPUT
                    }
                    else -> {
                        // Either reached the end of this non-EOF block or the flight
                        // was cancelled; loop to advance cleanly to the next block/source.
                        currentInFlight = null
                        continue
                    }
                }
            }

            val source = upstream
            if (source != null) {
                val want = if (upstreamRemainingInBlock == C.LENGTH_UNSET.toLong()) {
                    toRead
                } else {
                    min(toRead.toLong(), upstreamRemainingInBlock).toInt()
                }
                if (want <= 0) {
                    closeUpstream(commitTee = true, recordThroughput = upstreamBytesRead > 0L)
                    continue
                }
                val read = try {
                    source.read(buffer, offset, want)
                } catch (error: IOException) {
                    closeUpstream(commitTee = false)
                    throw error
                }
                if (read == C.RESULT_END_OF_INPUT) {
                    closeUpstream(commitTee = true, recordThroughput = true)
                    upstreamEof = true
                    return C.RESULT_END_OF_INPUT
                }
                if (read > 0) {
                    position += read
                    if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= read
                    if (upstreamRemainingInBlock != C.LENGTH_UNSET.toLong()) {
                        upstreamRemainingInBlock -= read
                    }
                    upstreamBytesRead += read
                    tee?.write(buffer, offset, read)
                    bytesTransferred(read)
                    if (trackPlayhead) session.onPlayhead(position)
                    if (upstreamRemainingInBlock != C.LENGTH_UNSET.toLong() && upstreamRemainingInBlock <= 0L) {
                        closeUpstream(commitTee = true, recordThroughput = true)
                    }
                    return read
                }
                continue
            }

            if (upstreamEof) return C.RESULT_END_OF_INPUT

            val blockSize = session.blockSize.toLong()
            val blockIndex = position / blockSize
            val offsetInBlock = position % blockSize
            if (session.cacheEnabled()) {
                val file = session.readBlockFile(blockIndex)
                if (file != null) {
                    var openedFis: FileInputStream? = null
                    try {
                        val fis = FileInputStream(file)
                        openedFis = fis
                        val channel = fis.channel
                        val fileLength = channel.size()
                        val blockAvailable = min(
                            fileLength - offsetInBlock,
                            blockSize - offsetInBlock,
                        )
                        val allowed = if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                            min(blockAvailable, bytesRemaining)
                        } else {
                            blockAvailable
                        }
                        if (offsetInBlock < fileLength && allowed > 0L) {
                            if (offsetInBlock > 0L) {
                                channel.position(offsetInBlock)
                            }
                            val bufSize = min(allowed, DISK_READ_BUFFER_BYTES.toLong()).toInt().coerceAtLeast(1)
                            cacheInput = BufferedInputStream(fis, bufSize)
                            cacheInputAvailable = allowed
                            openedFis = null
                            continue
                        }
                    } catch (_: IOException) {
                        // Fall through to in-flight / upstream if cached block disappeared mid-open.
                    } finally {
                        runCatching { openedFis?.close() }
                    }
                }

                // Attach to an already-streaming block even when offsetInBlock > 0
                // (e.g. MKV/MP4 extractor seeking back into block 0 right after Cues/moov).
                val existingFlight = session.findInFlightBlock(blockIndex, offsetInBlock)
                if (existingFlight != null) {
                    currentInFlight = existingFlight
                    continue
                }

                if (trackPlayhead && offsetInBlock == 0L) {
                    val startedFlight = session.getOrStartInFlightBlock(
                        blockIndex = blockIndex,
                        uriHint = dataSpec?.uri,
                        startOffsetInBlock = 0,
                    )
                    if (startedFlight != null) {
                        currentInFlight = startedFlight
                        continue
                    }
                }
            }
            openUpstreamBlock()
        }
    }

    private fun openUpstreamBlock() {
        val spec = dataSpec ?: throw IOException("DataSource not opened")
        if (!session.cacheEnabled()) {
            val passthroughSpec = session.blockSpecBuilder(spec.uri, spec.uri?.toString().orEmpty(), position, bytesRemaining)
            val source = upstreamFactory.createDataSource()
            try {
                source.open(passthroughSpec)
            } catch (error: Throwable) {
                runCatching { source.close() }
                if (error is HttpDataSource.InvalidResponseCodeException && error.responseCode == 416) {
                    upstreamEof = true
                    return
                }
                throw error
            }
            session.recordTotalLengthFromSource(source, position)
            upstream = source
            upstreamRemainingInBlock = bytesRemaining
            upstreamOpenedAtNanos = System.nanoTime()
            upstreamBytesRead = 0L
            tee = null
            return
        }

        val blockSize = session.blockSize.toLong()
        val rangeLength = progressiveCacheRangeLength(
            position,
            blockSize,
            session.progressiveTotalLength(),
            bytesRemaining,
        )
        if (rangeLength <= 0L) {
            upstreamEof = true
            return
        }
        val blockSpec = session.blockSpecBuilder(spec.uri, spec.uri?.toString().orEmpty(), position, rangeLength)
        if (trackPlayhead) session.cancelPrefetchForPlayback(position / blockSize)
        val source = upstreamFactory.createDataSource()
        try {
            source.open(blockSpec)
        } catch (error: Throwable) {
            runCatching { source.close() }
            if (error is HttpDataSource.InvalidResponseCodeException && error.responseCode == 416) {
                upstreamEof = true
                return
            }
            throw error
        }
        session.recordTotalLengthFromSource(source, position)
        upstream = source
        upstreamRemainingInBlock = rangeLength
        upstreamOpenedAtNanos = System.nanoTime()
        upstreamBytesRead = 0L
        val gen = session.generation()
        if (session.cacheEnabled() && position % blockSize == 0L) {
            val reusableBuffer = teeBuffer ?: ByteArray(session.blockSize).also { teeBuffer = it }
            tee = CacheBlockTee(session, position, gen, reusableBuffer)
        } else {
            tee = null
        }
    }

    private fun closeCacheInput() {
        val input = cacheInput
        cacheInput = null
        cacheInputAvailable = 0L
        runCatching { input?.close() }
    }

    private fun closeUpstream(commitTee: Boolean, recordThroughput: Boolean = false) {
        val source = upstream
        upstream = null
        upstreamRemainingInBlock = 0L
        val activeTee = tee
        tee = null
        val bytes = upstreamBytesRead
        val openedAt = upstreamOpenedAtNanos
        upstreamBytesRead = 0L
        upstreamOpenedAtNanos = 0L
        if (activeTee != null) {
            // Never commit a truncated mid-block fragment when the extractor
            // closes early to seek elsewhere; only full blocks or true EOF commit.
            if (commitTee) activeTee.finish() else activeTee.cancel()
        }
        runCatching { source?.close() }
        if (trackPlayhead && recordThroughput && bytes > 0L && openedAt > 0L) {
            val elapsed = System.nanoTime() - openedAt
            if (elapsed > 0L) session.recordPlaybackBlockFetch(bytes, elapsed)
        }
    }

    override fun close() {
        if (!opened) return
        opened = false
        currentInFlight = null
        closeCacheInput()
        closeUpstream(commitTee = false)
        dataSpec = null
        transferEnded()
    }

    override fun getUri(): Uri? = upstream?.uri ?: dataSpec?.uri

    private companion object {
        const val DISK_READ_BUFFER_BYTES = 64 * 1024
    }
}
