package com.qiaokes.fntv.spatial

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.qiaokes.fntv.spatial.data.cache.CacheByteRange
import com.qiaokes.fntv.spatial.data.cache.ContentRangeInfo
import com.qiaokes.fntv.spatial.data.cache.PlaybackCacheManager
import com.qiaokes.fntv.spatial.data.cache.PlaybackDiskCache
import com.qiaokes.fntv.spatial.data.cache.boundedRangeEnd
import com.qiaokes.fntv.spatial.data.cache.canonicalCacheResource
import com.qiaokes.fntv.spatial.data.cache.guessCachedContentType
import com.qiaokes.fntv.spatial.data.cache.parseCacheByteRange
import com.qiaokes.fntv.spatial.data.cache.parseContentRangeInfo
import com.qiaokes.fntv.spatial.data.cache.progressiveCacheRangeLength
import com.qiaokes.fntv.spatial.data.remote.PlaybackCacheDataSource
import com.qiaokes.fntv.spatial.data.remote.StreamTarget
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.FastStartMatroskaExtractor
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaybackCacheTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun newCache(maxBytes: Long = 1024 * 1024): PlaybackDiskCache =
        PlaybackDiskCache(File(folder.root, "playback_cache"), maxBytes = maxBytes, blockSize = 40)

    @Test
    fun blockCacheSurvivesRestartEvictsByLruAndRespectsCapacity() {
        val cache = newCache(maxBytes = 100)
        val key = "movie|progressive"
        assertTrue(cache.writeBlock(key, 0, ByteArray(40) { 1 }, 40))
        assertTrue(cache.writeBlock(key, 1, ByteArray(40) { 2 }, 40))
        assertEquals(80L, cache.usedBytes())
        assertEquals(2, cache.fileCount())

        // Touch block 0 so block 1 becomes the least recently used entry.
        assertNotNull(cache.readBlockFile(key, 0))
        assertTrue(cache.writeBlock(key, 2, ByteArray(40) { 3 }, 40))
        assertEquals(80L, cache.usedBytes())
        assertTrue(cache.hasBlock(key, 0))
        assertFalse(cache.hasBlock(key, 1))
        assertTrue(cache.hasBlock(key, 2))

        val reloaded = PlaybackDiskCache(File(folder.root, "playback_cache"), 100, blockSize = 40)
        assertTrue(reloaded.hasBlock(key, 0))
        assertTrue(reloaded.hasBlock(key, 2))
        assertEquals(80L, reloaded.usedBytes())

        // Replacing an existing block must not double-count its bytes.
        assertTrue(reloaded.writeBlock(key, 0, ByteArray(10) { 4 }, 10))
        assertEquals(50L, reloaded.usedBytes())
        assertEquals(10L, reloaded.readBlockFile(key, 0)!!.length())

        reloaded.setMaxBytes(20)
        assertTrue(reloaded.usedBytes() <= 20L)
        assertTrue(reloaded.hasBlock(key, 0))
        assertFalse(reloaded.hasBlock(key, 2))
        assertEquals(10L, reloaded.usedBytes())

        reloaded.clearAll()
        assertEquals(0L, reloaded.usedBytes())
        assertEquals(0, reloaded.fileCount())
        assertFalse(reloaded.hasBlock(key, 0))
        assertTrue(folder.root.walkTopDown().filter { it.isFile }.none())
    }

    @Test
    fun objectWriterCommitsAtomicallyAndDiscardsAbortedStreams() {
        val cache = newCache()
        val writer = cache.openObjectWriter("hls/segment-0")
        assertNotNull(writer)
        writer!!.write(byteArrayOf(1, 2, 3), 0, 3)
        assertTrue(writer.commit())
        assertArrayEquals(byteArrayOf(1, 2, 3), cache.readObjectBytes("hls/segment-0"))
        assertEquals(3L, cache.usedBytes())

        val aborted = cache.openObjectWriter("hls/segment-1")
        assertNotNull(aborted)
        aborted!!.write(ByteArray(10), 0, 10)
        aborted.close()
        assertFalse(cache.hasObject("hls/segment-1"))
        assertEquals(3L, cache.usedBytes())

        assertTrue(cache.writeObject("meta", ByteArray(2) { 9 }))
        assertEquals(5L, cache.usedBytes())
        cache.removeObject("meta")
        assertEquals(3L, cache.usedBytes())

        cache.setMaxBytes(2)
        assertFalse(cache.hasObject("hls/segment-0"))
        assertEquals(0L, cache.usedBytes())
    }

    @Test
    fun tailBlockRangesClampToKnownTotalLength() {
        // A bounded cache block request near EOF must never run past the file:
        // fnOS answers HTTP 416 for such ranges instead of clamping them.
        assertEquals(4L, progressiveCacheRangeLength(91L, 10L, 95L, -1L))
        assertEquals(9L, progressiveCacheRangeLength(91L, 10L, -1L, -1L))
        assertEquals(0L, progressiveCacheRangeLength(95L, 10L, 95L, -1L))
        assertEquals(3L, progressiveCacheRangeLength(0L, 10L, 100L, 3L))
        assertEquals(0L, progressiveCacheRangeLength(0L, 10L, 100L, 0L))
        assertEquals(10L, progressiveCacheRangeLength(0L, 10L, 0L, -1L))
        assertEquals(0L, progressiveCacheRangeLength(100L, 0L, 100L, -1L))
    }

    @Test
    fun rangeAndCanonicalHelpersHandleEdgeCases() {
        assertEquals(CacheByteRange(0L, 99L, partial = false), parseCacheByteRange(null, 100L))
        assertEquals(CacheByteRange(10L, 19L, partial = true), parseCacheByteRange("bytes=10-19", 100L))
        assertEquals(CacheByteRange(90L, 99L, partial = true), parseCacheByteRange("bytes=-10", 100L))
        assertNull(parseCacheByteRange("bytes=200-300", 100L))
        assertNull(parseCacheByteRange("bytes=0-1,5-6", 100L))
        assertNull(parseCacheByteRange("bytes=19-10", 100L))
        assertEquals(19L, boundedRangeEnd("bytes=10-19", 100L))
        assertNull(boundedRangeEnd("bytes=10-", 100L))
        assertNull(boundedRangeEnd(null, 100L))
        assertEquals(ContentRangeInfo(10L, 19L, 100L), parseContentRangeInfo("bytes 10-19/100"))
        assertNull(parseContentRangeInfo("bytes */100"))
        assertEquals(
            "nas.local/v/api/v1/media/range/abc",
            canonicalCacheResource("https://nas.local:5666/v/api/v1/media/range/abc?token=expired"),
        )
        assertEquals("video/mp2t", guessCachedContentType("https://cdn/00001.ts?sign=x"))
        assertEquals("video/mp4", guessCachedContentType("https://cdn/init.mp4"))
    }

    private fun testDataSpec(position: Long, length: Long): DataSpec {
        val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply {
            isAccessible = true
        }
        val unsafe = field.get(null)
        val unsafeClass = unsafe.javaClass
        val spec = unsafeClass
            .getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, DataSpec::class.java) as DataSpec
        val offsetMethod = unsafeClass.getMethod("objectFieldOffset", java.lang.reflect.Field::class.java)
        val putLong = unsafeClass.getMethod("putLong", Any::class.java, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
        val posOffset = offsetMethod.invoke(unsafe, DataSpec::class.java.getDeclaredField("position")) as Long
        val lenOffset = offsetMethod.invoke(unsafe, DataSpec::class.java.getDeclaredField("length")) as Long
        putLong.invoke(unsafe, spec, posOffset, position)
        putLong.invoke(unsafe, spec, lenOffset, length)
        return spec
    }

    @Test
    fun inFlightBlockSurvivesHeaderTailProbeAndReportsKnownLength() {
        val content = ByteArray(100) { (it % 127).toByte() }
        val openedRanges = CopyOnWriteArrayList<Pair<Long, Long>>()
        val upstreamFactory = DataSource.Factory {
            object : BaseDataSource(/* isNetwork = */ false) {
                private var pos = 0
                private var end = 0

                override fun open(dataSpec: DataSpec): Long {
                    openedRanges += dataSpec.position to dataSpec.length
                    pos = dataSpec.position.toInt()
                    val len = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                        content.size - pos
                    } else {
                        min(dataSpec.length.toInt(), content.size - pos)
                    }
                    end = pos + len.coerceAtLeast(0)
                    return len.toLong()
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (pos >= end) return C.RESULT_END_OF_INPUT
                    // Trickle in small chunks so block 0 stays in-flight across early close.
                    Thread.sleep(4L)
                    val take = min(length, min(8, end - pos))
                    System.arraycopy(content, pos, buffer, offset, take)
                    pos += take
                    return take
                }

                override fun getUri(): Uri? = null
                override fun close() = Unit
            }
        }
        var cacheEnabled = true
        var capGb = 1
        val manager = PlaybackCacheManager(
            readEnabled = { cacheEnabled },
            writeEnabled = { cacheEnabled = it },
            readCapacityGb = { capGb },
            writeCapacityGb = { capGb = it },
            rootDir = File(folder.root, "session_cache"),
            blockSize = 40,
        )
        val target = StreamTarget(
            url = "http://192.168.0.40:5666/v/api/v1/media/range/test",
            headers = emptyMap(),
            isCloudDirect = false,
            cloudType = 0,
            fileName = "episode.mkv",
        )
        val session = manager.createSession("ep1", target, null, upstreamFactory)
        session.blockSpecBuilder = { _, _, pos, len -> testDataSpec(pos, len) }
        try {
            session.noteProgressiveTotalLength(content.size.toLong())
            session.warmStartInitialBlock()
            val ds = PlaybackCacheDataSource(upstreamFactory, session)

            // 1. Extractor opens at 0, receives exact known length, reads 6-byte header, then closes to seek Cues.
            val spec0 = testDataSpec(0L, C.LENGTH_UNSET.toLong())
            assertEquals(100L, ds.open(spec0))
            val header = ByteArray(6)
            var got = 0
            while (got < header.size) {
                got += ds.read(header, got, header.size - got)
            }
            assertArrayEquals(content.copyOfRange(0, 6), header)
            ds.close()

            // 2. Extractor probes tail Cues near EOF (offset 92..99, clamped to 8 bytes).
            val specTail = testDataSpec(92L, C.LENGTH_UNSET.toLong())
            assertEquals(8L, ds.open(specTail))
            val tail = ByteArray(8)
            got = 0
            while (got < tail.size) {
                got += ds.read(tail, got, tail.size - got)
            }
            assertArrayEquals(content.copyOfRange(92, 100), tail)
            ds.close()

            // 3. Extractor seeks back to byte 6 inside block 0 — must hit the single in-flight/cached block 0!
            val specResume = testDataSpec(6L, 34L)
            assertEquals(34L, ds.open(specResume))
            val restOfBlock0 = ByteArray(34)
            got = 0
            while (got < restOfBlock0.size) {
                got += ds.read(restOfBlock0, got, restOfBlock0.size - got)
            }
            assertArrayEquals(content.copyOfRange(6, 40), restOfBlock0)
            ds.close()

            // Wait briefly for async block 0 disk commit to finish.
            val deadline = System.currentTimeMillis() + 1_000L
            while (!session.hasBlock(0L) && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            assertTrue("Full 40-byte block 0 must be committed to disk", session.hasBlock(0L))
            assertEquals(40L, session.readBlockFile(0L)!!.length())
            // Block 0 (position 0) was opened ONLY ONCE despite early close + seek back!
            assertEquals(1, openedRanges.count { it.first < 40L })
        } finally {
            session.close()
        }
    }

    @Test
    fun fastStartMatroskaExtractorSeeksPastLargeFontAttachmentsInsteadOfDownloading() {
        assertEquals(
            8_012L + 41_943_040L,
            FastStartMatroskaExtractor.resolveLargeAttachmentSkipTarget(
                id = FastStartMatroskaExtractor.ID_ATTACHMENTS,
                contentPosition = 8_012L,
                contentSize = 41_943_040L,
            ),
        )
        // Small attachments (< 128 KiB), unknown lengths, and non-attachment elements are not seek-skipped.
        assertEquals(
            -1L,
            FastStartMatroskaExtractor.resolveLargeAttachmentSkipTarget(
                id = FastStartMatroskaExtractor.ID_ATTACHMENTS,
                contentPosition = 8_012L,
                contentSize = 16_384L,
            ),
        )
        assertEquals(
            -1L,
            FastStartMatroskaExtractor.resolveLargeAttachmentSkipTarget(
                id = FastStartMatroskaExtractor.ID_ATTACHMENTS,
                contentPosition = 8_012L,
                contentSize = C.LENGTH_UNSET.toLong(),
            ),
        )
        assertEquals(
            -1L,
            FastStartMatroskaExtractor.resolveLargeAttachmentSkipTarget(
                id = FastStartMatroskaExtractor.ID_SEGMENT,
                contentPosition = 40L,
                contentSize = 500_000_000L,
            ),
        )

        // Verify binary Matroska Cues parser produces exact keyframe Cluster offsets & timestamps.
        // CuePoint 1: CueTime=0 (0xB3, size 1, 0x00), CueTrackPositions (0xB7, size 4): CueClusterPosition=500 (0xF1, size 2, 0x01F4)
        // CuePoint 2: CueTime=5000ms (0xB3, size 2, 0x1388), CueTrackPositions (0xB7, size 5): CueClusterPosition=2_000_000 (0xF1, size 3, 0x1E8480)
        val cp1 = byteArrayOf(
            0xBB.toByte(), 0x89.toByte(),
            0xB3.toByte(), 0x81.toByte(), 0x00,
            0xB7.toByte(), 0x84.toByte(), 0xF1.toByte(), 0x82.toByte(), 0x01, 0xF4.toByte(),
        )
        val cp2 = byteArrayOf(
            0xBB.toByte(), 0x8B.toByte(),
            0xB3.toByte(), 0x82.toByte(), 0x13, 0x88.toByte(),
            0xB7.toByte(), 0x85.toByte(), 0xF1.toByte(), 0x83.toByte(), 0x1E, 0x84.toByte(), 0x80.toByte(),
        )
        val cuesBody = cp1 + cp2
        val cuesElement = byteArrayOf(
            0x1C, 0x53, 0xBB.toByte(), 0x6B,
            (0x80 or cuesBody.size).toByte(),
        ) + cuesBody
        assertEquals(cuesElement.size, FastStartMatroskaExtractor.peekCuesElementTotalBytes(cuesElement))
        val chunkIndex = FastStartMatroskaExtractor.parseMkvCuesSeekMap(
            data = cuesElement,
            segmentContentPosition = 52L,
            timecodeScaleNs = 1_000_000L,
            durationUs = 10_000_000L,
        )
        assertNotNull(chunkIndex)
        assertEquals(2, chunkIndex!!.length)
        assertEquals(0L, chunkIndex.timesUs[0])
        assertEquals(5_000_000L, chunkIndex.timesUs[1])
        assertEquals(52L + 500L, chunkIndex.offsets[0])
        assertEquals(52L + 2_000_000L, chunkIndex.offsets[1])
        assertEquals(5_000_000L, chunkIndex.getSeekPoints(6_000_000L).first.timeUs)
        assertEquals(52L + 2_000_000L, chunkIndex.getSeekPoints(6_000_000L).first.position)
    }

    @Test
    fun hotReadsDoNotRequeryPersistedEnabledFlagAndBufferDiskBlocks() {
        val content = ByteArray(10_000) { ((it * 31 + 7) and 0xFF).toByte() }
        val upstreamFactory = DataSource.Factory {
            object : BaseDataSource(/* isNetwork = */ false) {
                private var pos = 0
                private var end = 0

                override fun open(dataSpec: DataSpec): Long {
                    pos = dataSpec.position.toInt()
                    val len = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                        content.size - pos
                    } else {
                        min(dataSpec.length.toInt(), content.size - pos)
                    }
                    end = pos + len.coerceAtLeast(0)
                    return len.toLong()
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (pos >= end) return C.RESULT_END_OF_INPUT
                    val take = min(length, end - pos)
                    System.arraycopy(content, pos, buffer, offset, take)
                    pos += take
                    return take
                }

                override fun getUri(): Uri? = null
                override fun close() = Unit
            }
        }
        var cacheEnabled = true
        var capGb = 5
        val readEnabledCalls = AtomicInteger(0)
        val readCapacityCalls = AtomicInteger(0)
        val manager = PlaybackCacheManager(
            readEnabled = {
                readEnabledCalls.incrementAndGet()
                cacheEnabled
            },
            writeEnabled = { cacheEnabled = it },
            readCapacityGb = {
                readCapacityCalls.incrementAndGet()
                capGb
            },
            writeCapacityGb = { capGb = it },
            rootDir = File(folder.root, "hot_read_cache"),
            blockSize = 4096,
        )
        val target = StreamTarget(
            url = "http://192.168.0.40:5666/v/api/v1/media/range/hot",
            headers = emptyMap(),
            isCloudDirect = false,
            cloudType = 0,
            fileName = "episode.mkv",
        )
        val session = manager.createSession("ep_hot", target, null, upstreamFactory)
        session.blockSpecBuilder = { _, _, pos, len -> testDataSpec(pos, len) }
        try {
            session.noteProgressiveTotalLength(content.size.toLong())
            val ds = PlaybackCacheDataSource(upstreamFactory, session)

            // 1. Read entire stream 1 byte at a time (simulates MatroskaExtractor VarintReader on Cues).
            val firstPass = ByteArray(content.size)
            assertEquals(content.size.toLong(), ds.open(testDataSpec(0L, C.LENGTH_UNSET.toLong())))
            val single = ByteArray(1)
            for (i in content.indices) {
                assertEquals(1, ds.read(single, 0, 1))
                firstPass[i] = single[0]
            }
            assertEquals(C.RESULT_END_OF_INPUT, ds.read(single, 0, 1))
            ds.close()
            assertArrayEquals(content, firstPass)

            // Wait briefly for async disk commit of block 0.
            val deadline = System.currentTimeMillis() + 1_500L
            while (!session.hasBlock(0L) && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            assertTrue("Block 0 should be committed to disk", session.hasBlock(0L))

            // 2. Re-open mid-block from disk cache (BufferedInputStream + FileChannel.position path).
            val offset = 513
            val sliceLen = 3_000
            val diskPass = ByteArray(sliceLen)
            assertEquals(sliceLen.toLong(), ds.open(testDataSpec(offset.toLong(), sliceLen.toLong())))
            for (i in 0 until sliceLen) {
                assertEquals(1, ds.read(single, 0, 1))
                diskPass[i] = single[0]
            }
            assertEquals(C.RESULT_END_OF_INPUT, ds.read(single, 0, 1))
            ds.close()
            assertArrayEquals(content.copyOfRange(offset, offset + sliceLen), diskPass)

            // Persisted settings must only be read once on initialization, never inside read() loops.
            assertEquals(1, readEnabledCalls.get())
            assertEquals(1, readCapacityCalls.get())
        } finally {
            session.close()
        }
    }

    @Test
    fun setEnabledFalseDisablesSessionsEvenWhenBackingStoreAlreadyUpdated() {
        var cacheEnabled = true
        var capGb = 5
        val manager = PlaybackCacheManager(
            readEnabled = { cacheEnabled },
            writeEnabled = { cacheEnabled = it },
            readCapacityGb = { capGb },
            writeCapacityGb = { capGb = it },
            rootDir = File(folder.root, "toggle_cache"),
            blockSize = 1024,
        )
        val dummyFactory = DataSource.Factory {
            object : BaseDataSource(false) {
                override fun open(dataSpec: DataSpec): Long = 0L
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int = C.RESULT_END_OF_INPUT
                override fun getUri(): Uri? = null
                override fun close() = Unit
            }
        }
        val target = StreamTarget(
            url = "http://192.168.0.40:5666/v/api/v1/media/range/toggle",
            headers = emptyMap(),
            isCloudDirect = false,
            cloudType = 0,
            fileName = "episode.mkv",
        )
        val session = manager.createSession("ep_toggle", target, null, dummyFactory)
        try {
            assertTrue(manager.enabled)
            assertTrue(session.cacheEnabled())
            assertEquals(0L, manager.clearGeneration)

            // Even if backing storage already reflects false, setEnabled(false) must still update state
            // and bump clearGeneration to stop active sessions.
            cacheEnabled = false
            manager.setEnabled(false)
            assertFalse(manager.enabled)
            assertFalse(session.cacheEnabled())
            assertEquals(1L, manager.clearGeneration)

            manager.setEnabled(true)
            assertTrue(manager.enabled)
            assertTrue(session.cacheEnabled())
            assertTrue(cacheEnabled)
        } finally {
            session.close()
        }
    }

    @Test
    fun seekJumpCancelsStalePrefetchAndIdleNonBlock0InFlight() {
        val content = ByteArray(400) { (it % 127).toByte() }
        val block1Started = CountDownLatch(1)
        val block1Closed = CountDownLatch(1)
        val block3Started = CountDownLatch(1)
        val block3Closed = CountDownLatch(1)
        val releaseBlock1 = CountDownLatch(1)
        val releaseBlock3 = CountDownLatch(1)
        val upstreamFactory = DataSource.Factory {
            object : BaseDataSource(/* isNetwork = */ false) {
                private var startPos = 0
                private var pos = 0
                private var end = 0
                private var closed = false

                override fun open(dataSpec: DataSpec): Long {
                    startPos = dataSpec.position.toInt()
                    pos = startPos
                    val len = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                        content.size - pos
                    } else {
                        min(dataSpec.length.toInt(), content.size - pos)
                    }
                    end = pos + len.coerceAtLeast(0)
                    closed = false
                    return len.toLong()
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (closed) return C.RESULT_END_OF_INPUT
                    if (startPos == 40 && pos == 40) {
                        block1Started.countDown()
                        releaseBlock1.await(2, TimeUnit.SECONDS)
                        if (closed) return C.RESULT_END_OF_INPUT
                    } else if (startPos == 120 && pos == 120) {
                        block3Started.countDown()
                        releaseBlock3.await(2, TimeUnit.SECONDS)
                        if (closed) return C.RESULT_END_OF_INPUT
                    }
                    if (pos >= end) return C.RESULT_END_OF_INPUT
                    val take = min(length, end - pos)
                    System.arraycopy(content, pos, buffer, offset, take)
                    pos += take
                    return take
                }

                override fun getUri(): Uri? = null
                override fun close() {
                    closed = true
                    if (startPos == 40) block1Closed.countDown()
                    if (startPos == 120) block3Closed.countDown()
                }
            }
        }
        var cacheEnabled = true
        var capGb = 1
        val manager = PlaybackCacheManager(
            readEnabled = { cacheEnabled },
            writeEnabled = { cacheEnabled = it },
            readCapacityGb = { capGb },
            writeCapacityGb = { capGb = it },
            rootDir = File(folder.root, "seek_cancel_cache"),
            blockSize = 40,
        )
        val target = StreamTarget(
            url = "http://192.168.0.40:5666/v/api/v1/media/range/seek_cancel",
            headers = emptyMap(),
            isCloudDirect = false,
            cloudType = 0,
            fileName = "episode.mkv",
        )
        val session = manager.createSession("ep_seek", target, null, upstreamFactory)
        session.blockSpecBuilder = { _, _, pos, len -> testDataSpec(pos, len) }
        try {
            session.noteProgressiveTotalLength(content.size.toLong())
            session.recordPlaybackBlockFetch(bytes = 40L, elapsedNanos = 1_000L)
            session.onPlayhead(0L)
            assertTrue("Block 1 prefetch should start", block1Started.await(2, TimeUnit.SECONDS))

            // Non-sequential seek to block 9 via PlaybackCacheDataSource must cancel stale block 1 prefetch.
            val ds = PlaybackCacheDataSource(upstreamFactory, session)
            assertEquals(10L, ds.open(testDataSpec(360L, 10L)))
            val buf = ByteArray(10)
            assertEquals(10, ds.read(buf, 0, 10))
            ds.close()
            assertArrayEquals(content.copyOfRange(360, 370), buf)
            assertTrue("Stale block 1 prefetch must be closed on seek jump", block1Closed.await(2, TimeUnit.SECONDS))

            // Idle non-block-0 InFlightBlock must also be cancelled on seek jump.
            val flight3 = session.getOrStartInFlightBlock(blockIndex = 3L, startOffsetInBlock = 0)
            assertNotNull(flight3)
            assertTrue("Block 3 in-flight should start", block3Started.await(2, TimeUnit.SECONDS))
            session.onPlayhead(120L)
            session.onPlayhead(360L)
            assertTrue("Idle stale non-block-0 in-flight must be cancelled on seek jump", flight3!!.isCancelled())
            assertTrue("Block 3 upstream must close on cancellation", block3Closed.await(2, TimeUnit.SECONDS))
        } finally {
            releaseBlock1.countDown()
            releaseBlock3.countDown()
            session.close()
        }
    }

    @Test
    fun midBlockSeekStreamsDirectlyWithoutInFlightAllocation() {
        val content = ByteArray(120) { ((it * 17 + 3) and 0xFF).toByte() }
        val upstreamFactory = DataSource.Factory {
            object : BaseDataSource(/* isNetwork = */ false) {
                private var pos = 0
                private var end = 0

                override fun open(dataSpec: DataSpec): Long {
                    pos = dataSpec.position.toInt()
                    val len = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                        content.size - pos
                    } else {
                        min(dataSpec.length.toInt(), content.size - pos)
                    }
                    end = pos + len.coerceAtLeast(0)
                    return len.toLong()
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (pos >= end) return C.RESULT_END_OF_INPUT
                    val take = min(length, min(4, end - pos))
                    System.arraycopy(content, pos, buffer, offset, take)
                    pos += take
                    return take
                }

                override fun getUri(): Uri? = null
                override fun close() = Unit
            }
        }
        var cacheEnabled = true
        var capGb = 1
        val manager = PlaybackCacheManager(
            readEnabled = { cacheEnabled },
            writeEnabled = { cacheEnabled = it },
            readCapacityGb = { capGb },
            writeCapacityGb = { capGb = it },
            rootDir = File(folder.root, "mid_block_cache"),
            blockSize = 40,
        )
        val target = StreamTarget(
            url = "http://192.168.0.40:5666/v/api/v1/media/range/mid_block",
            headers = emptyMap(),
            isCloudDirect = false,
            cloudType = 0,
            fileName = "episode.mkv",
        )
        val session = manager.createSession("ep_mid", target, null, upstreamFactory)
        session.blockSpecBuilder = { _, _, pos, len -> testDataSpec(pos, len) }
        try {
            session.noteProgressiveTotalLength(content.size.toLong())
            val ds = PlaybackCacheDataSource(upstreamFactory, session)
            assertEquals(12L, ds.open(testDataSpec(50L, 12L)))
            val firstChunk = ByteArray(4)
            assertEquals(4, ds.read(firstChunk, 0, 4))
            assertNull("Mid-block seek must stream directly without creating InFlightBlock", session.findInFlightBlock(1L, 10L))
            val rest = ByteArray(8)
            var got = 0
            while (got < rest.size) {
                val n = ds.read(rest, got, rest.size - got)
                assertTrue(n > 0)
                got += n
            }
            ds.close()
            assertArrayEquals(content.copyOfRange(50, 62), firstChunk + rest)
            assertFalse("Mid-block partial read must not write block 1 to disk", session.hasBlock(1L))
        } finally {
            session.close()
        }
    }

    @Test
    fun withoutPlayheadTrackingDoesNotCancelBlock1PrefetchOnEofCuesProbe() {
        val content = ByteArray(400) { (it % 127).toByte() }
        val block1Started = CountDownLatch(1)
        val releaseBlock1 = CountDownLatch(1)
        val block1ClosedBeforeRelease = AtomicBoolean(false)
        val upstreamFactory = DataSource.Factory {
            object : BaseDataSource(/* isNetwork = */ false) {
                private var startPos = 0
                private var pos = 0
                private var end = 0

                override fun open(dataSpec: DataSpec): Long {
                    startPos = dataSpec.position.toInt()
                    pos = startPos
                    val len = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                        content.size - pos
                    } else {
                        min(dataSpec.length.toInt(), content.size - pos)
                    }
                    end = pos + len.coerceAtLeast(0)
                    return len.toLong()
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (startPos == 40 && pos == 40) {
                        block1Started.countDown()
                        releaseBlock1.await(2, TimeUnit.SECONDS)
                    }
                    if (pos >= end) return C.RESULT_END_OF_INPUT
                    val take = min(length, end - pos)
                    System.arraycopy(content, pos, buffer, offset, take)
                    pos += take
                    return take
                }

                override fun getUri(): Uri? = null
                override fun close() {
                    if (startPos == 40 && releaseBlock1.count > 0L) {
                        block1ClosedBeforeRelease.set(true)
                    }
                }
            }
        }
        var cacheEnabled = true
        var capGb = 1
        val manager = PlaybackCacheManager(
            readEnabled = { cacheEnabled },
            writeEnabled = { cacheEnabled = it },
            readCapacityGb = { capGb },
            writeCapacityGb = { capGb = it },
            rootDir = File(folder.root, "cues_track_cache"),
            blockSize = 40,
        )
        val target = StreamTarget(
            url = "http://192.168.0.40:5666/v/api/v1/media/range/cues_track",
            headers = emptyMap(),
            isCloudDirect = false,
            cloudType = 0,
            fileName = "episode.mkv",
        )
        val session = manager.createSession("ep_cues", target, null, upstreamFactory)
        session.blockSpecBuilder = { _, _, pos, len -> testDataSpec(pos, len) }
        try {
            session.noteProgressiveTotalLength(content.size.toLong())
            session.recordPlaybackBlockFetch(bytes = 40L, elapsedNanos = 1_000L)
            session.onPlayhead(0L)
            assertTrue("Block 1 prefetch should start", block1Started.await(2, TimeUnit.SECONDS))

            val cuesDs = PlaybackCacheDataSource.Factory(upstreamFactory, session)
                .withoutPlayheadTracking()
                .createDataSource()
            assertEquals(16L, cuesDs.open(testDataSpec(360L, 16L)))
            val cuesBytes = ByteArray(16)
            assertEquals(16, cuesDs.read(cuesBytes, 0, 16))
            cuesDs.close()
            assertArrayEquals(content.copyOfRange(360, 376), cuesBytes)
            Thread.sleep(50L)
            assertFalse(
                "Async EOF Cues probe must not cancel block 1 prefetch",
                block1ClosedBeforeRelease.get(),
            )
            releaseBlock1.countDown()
            val deadline = System.currentTimeMillis() + 1_500L
            while (!session.hasBlock(1L) && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            assertTrue("Block 1 prefetch should complete and commit to disk", session.hasBlock(1L))
        } finally {
            releaseBlock1.countDown()
            session.close()
        }
    }

    @Test
    fun playbackAttachesToInFlightPrefetchInsteadOfCancellingAndRedownloading() {
        val content = ByteArray(200) { ((it * 29 + 5) and 0xFF).toByte() }
        val block1Started = CountDownLatch(1)
        val releaseBlock1 = CountDownLatch(1)
        val block1OpenCount = AtomicInteger(0)
        val block1ClosedEarly = AtomicBoolean(false)
        val upstreamFactory = DataSource.Factory {
            object : BaseDataSource(/* isNetwork = */ false) {
                private var startPos = 0
                private var pos = 0
                private var end = 0

                override fun open(dataSpec: DataSpec): Long {
                    startPos = dataSpec.position.toInt()
                    pos = startPos
                    if (startPos == 40) block1OpenCount.incrementAndGet()
                    val len = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                        content.size - pos
                    } else {
                        min(dataSpec.length.toInt(), content.size - pos)
                    }
                    end = pos + len.coerceAtLeast(0)
                    return len.toLong()
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (startPos == 40 && pos == 40) {
                        val firstHalf = min(length, 20)
                        System.arraycopy(content, pos, buffer, offset, firstHalf)
                        pos += firstHalf
                        block1Started.countDown()
                        releaseBlock1.await(2, TimeUnit.SECONDS)
                        return firstHalf
                    }
                    if (pos >= end) return C.RESULT_END_OF_INPUT
                    val take = min(length, end - pos)
                    System.arraycopy(content, pos, buffer, offset, take)
                    pos += take
                    return take
                }

                override fun getUri(): Uri? = null
                override fun close() {
                    if (startPos == 40 && pos < end) {
                        block1ClosedEarly.set(true)
                    }
                }
            }
        }
        var cacheEnabled = true
        var capGb = 1
        val manager = PlaybackCacheManager(
            readEnabled = { cacheEnabled },
            writeEnabled = { cacheEnabled = it },
            readCapacityGb = { capGb },
            writeCapacityGb = { capGb = it },
            rootDir = File(folder.root, "shared_prefetch_cache"),
            blockSize = 40,
        )
        val target = StreamTarget(
            url = "http://192.168.0.40:5666/v/api/v1/media/range/shared_prefetch",
            headers = emptyMap(),
            isCloudDirect = false,
            cloudType = 0,
            fileName = "episode.mkv",
        )
        val session = manager.createSession("ep_shared", target, null, upstreamFactory)
        session.blockSpecBuilder = { _, _, pos, len -> testDataSpec(pos, len) }
        try {
            session.noteProgressiveTotalLength(content.size.toLong())
            session.recordPlaybackBlockFetch(bytes = 40L, elapsedNanos = 1_000L)
            session.onPlayhead(0L)
            assertTrue("Block 1 prefetch should start", block1Started.await(2, TimeUnit.SECONDS))
            // Wait briefly for the first 20 bytes to be appended to the shared InFlightBlock.
            val waitStart = System.currentTimeMillis() + 500L
            while (session.findInFlightBlock(1L, 0L) == null && System.currentTimeMillis() < waitStart) {
                Thread.sleep(5L)
            }
            assertNotNull("Prefetch block 1 must be visible via findInFlightBlock", session.findInFlightBlock(1L, 0L))

            // Open PlaybackCacheDataSource directly at block 1 offset 0 and read the full 40 bytes.
            val ds = PlaybackCacheDataSource(upstreamFactory, session)
            assertEquals(40L, ds.open(testDataSpec(40L, 40L)))
            val head = ByteArray(20)
            var got = 0
            while (got < head.size) {
                val n = ds.read(head, got, head.size - got)
                assertTrue(n > 0)
                got += n
            }
            assertArrayEquals(content.copyOfRange(40, 60), head)

            // Also verify mid-block lookup hits the same shared prefetch flight.
            assertNotNull("Mid-block lookup should also attach to prefetch", session.findInFlightBlock(1L, 24L))

            releaseBlock1.countDown()
            val tail = ByteArray(20)
            got = 0
            while (got < tail.size) {
                val n = ds.read(tail, got, tail.size - got)
                assertTrue(n > 0)
                got += n
            }
            ds.close()
            assertArrayEquals(content.copyOfRange(60, 80), tail)
            assertEquals("Block 1 must be downloaded only once", 1, block1OpenCount.get())
            assertFalse("Prefetch block 1 must not be aborted early", block1ClosedEarly.get())

            val deadline = System.currentTimeMillis() + 1_500L
            while (!session.hasBlock(1L) && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            assertTrue("Block 1 must commit to disk after shared prefetch finishes", session.hasBlock(1L))
        } finally {
            releaseBlock1.countDown()
            session.close()
        }
    }

    @Test
    fun seekCooldownSkipsInFlightAllocationAndDiskWriteForNonBlock0Misses() {
        val content = ByteArray(200) { ((it * 13 + 11) and 0xFF).toByte() }
        val upstreamFactory = DataSource.Factory {
            object : BaseDataSource(/* isNetwork = */ false) {
                private var pos = 0
                private var end = 0

                override fun open(dataSpec: DataSpec): Long {
                    pos = dataSpec.position.toInt()
                    val len = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                        content.size - pos
                    } else {
                        min(dataSpec.length.toInt(), content.size - pos)
                    }
                    end = pos + len.coerceAtLeast(0)
                    return len.toLong()
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (pos >= end) return C.RESULT_END_OF_INPUT
                    val take = min(length, min(8, end - pos))
                    System.arraycopy(content, pos, buffer, offset, take)
                    pos += take
                    return take
                }

                override fun getUri(): Uri? = null
                override fun close() = Unit
            }
        }
        var cacheEnabled = true
        var capGb = 1
        val manager = PlaybackCacheManager(
            readEnabled = { cacheEnabled },
            writeEnabled = { cacheEnabled = it },
            readCapacityGb = { capGb },
            writeCapacityGb = { capGb = it },
            rootDir = File(folder.root, "seek_cooldown_cache"),
            blockSize = 40,
        )
        val target = StreamTarget(
            url = "http://192.168.0.40:5666/v/api/v1/media/range/seek_cooldown",
            headers = emptyMap(),
            isCloudDirect = false,
            cloudType = 0,
            fileName = "episode.mp4",
        )
        val session = manager.createSession("ep_cooldown", target, null, upstreamFactory)
        session.blockSpecBuilder = { _, _, pos, len -> testDataSpec(pos, len) }
        try {
            session.noteProgressiveTotalLength(content.size.toLong())
            // Simulate seek jump from block 0 to block 3.
            session.onPlayhead(0L)
            session.onPlayhead(120L)
            assertTrue("Seek jump must activate cooldown", session.isInSeekCooldown())

            // Aligned cache miss on block 3 (>0) during cooldown must stream directly with no InFlightBlock or disk write.
            val ds = PlaybackCacheDataSource(upstreamFactory, session)
            assertEquals(40L, ds.open(testDataSpec(120L, 40L)))
            val head = ByteArray(8)
            assertEquals(8, ds.read(head, 0, 8))
            assertNull("Non-block-0 aligned miss must not allocate InFlightBlock during seek cooldown", session.findInFlightBlock(3L, 0L))
            val out = ByteArray(32)
            var got = 0
            while (got < out.size) {
                val n = ds.read(out, got, out.size - got)
                assertTrue(n > 0)
                got += n
            }
            ds.close()
            assertArrayEquals(content.copyOfRange(120, 160), head + out)
            Thread.sleep(80L)
            assertFalse("Non-block-0 miss during seek cooldown must not commit block 3 to disk", session.hasBlock(3L))

            // Block 0 aligned miss still works through InFlightBlock / disk cache even during cooldown.
            assertEquals(40L, ds.open(testDataSpec(0L, 40L)))
            val b0 = ByteArray(40)
            got = 0
            while (got < b0.size) {
                val n = ds.read(b0, got, b0.size - got)
                assertTrue(n > 0)
                got += n
            }
            ds.close()
            assertArrayEquals(content.copyOfRange(0, 40), b0)
            val deadline = System.currentTimeMillis() + 1_500L
            while (!session.hasBlock(0L) && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            assertTrue("Block 0 must still cache during seek cooldown", session.hasBlock(0L))

            // Pre-existing cached blocks remain readable during seek cooldown.
            assertEquals(40L, ds.open(testDataSpec(0L, 40L)))
            val b0Cached = ByteArray(40)
            got = 0
            while (got < b0Cached.size) {
                val n = ds.read(b0Cached, got, b0Cached.size - got)
                assertTrue(n > 0)
                got += n
            }
            ds.close()
            assertArrayEquals(content.copyOfRange(0, 40), b0Cached)
        } finally {
            session.close()
        }
    }
}
