package com.qiaokes.fntv.spatial

import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.qiaokes.fntv.spatial.data.cache.PlaybackCacheManager
import com.qiaokes.fntv.spatial.data.remote.FntvHttp
import com.qiaokes.fntv.spatial.data.remote.LocalPlaybackProxy
import com.qiaokes.fntv.spatial.data.remote.StreamTarget
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalPlaybackProxyHlsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class MockHlsServer(
        private val onSegment: (name: String, socket: Socket) -> Unit,
    ) : AutoCloseable {
        private val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "mock-hls-server").apply { isDaemon = true }
        }
        val port: Int get() = server.localPort
        val segmentRequests = CopyOnWriteArrayList<String>()

        private val playlistBody = buildString {
            append("#EXTM3U\n")
            append("#EXT-X-VERSION:3\n")
            append("#EXT-X-TARGETDURATION:4\n")
            for (i in 0..8) {
                append("#EXTINF:4.0,\n")
                append("seg$i.ts\n")
            }
            append("#EXT-X-ENDLIST\n")
        }.toByteArray(Charsets.UTF_8)

        init {
            pool.execute {
                while (!server.isClosed) {
                    val client = try {
                        server.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    pool.execute {
                        client.use { socket ->
                            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
                            val line = reader.readLine() ?: return@use
                            while (true) {
                                val header = reader.readLine() ?: break
                                if (header.isBlank()) break
                            }
                            val path = line.split(' ').getOrNull(1).orEmpty()
                            if (path.endsWith(".m3u8")) {
                                val headers = "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: application/vnd.apple.mpegurl\r\n" +
                                    "Content-Length: ${playlistBody.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                socket.getOutputStream().write(headers.toByteArray(Charsets.ISO_8859_1))
                                socket.getOutputStream().write(playlistBody)
                                socket.getOutputStream().flush()
                            } else {
                                val name = path.substringAfterLast('/')
                                segmentRequests += name
                                onSegment(name, socket)
                            }
                        }
                    }
                }
            }
        }

        override fun close() {
            runCatching { server.close() }
            pool.shutdownNow()
        }
    }

    private fun writeBytesResponse(socket: Socket, body: ByteArray) {
        val headers = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: video/mp2t\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun httpGet(url: String): ByteArray {
        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        val req = okhttp3.Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            assertTrue("HTTP ${resp.code} for $url", resp.isSuccessful)
            return resp.body?.bytes() ?: ByteArray(0)
        }
    }

    private fun newCacheManager(name: String): PlaybackCacheManager {
        var enabled = true
        var capGb = 1
        return PlaybackCacheManager(
            readEnabled = { enabled },
            writeEnabled = { enabled = it },
            readCapacityGb = { capGb },
            writeCapacityGb = { capGb = it },
            rootDir = File(folder.root, name),
            blockSize = 1024,
        )
    }

    private fun dummyDataSourceFactory(): DataSource.Factory = DataSource.Factory {
        object : BaseDataSource(false) {
            override fun open(dataSpec: DataSpec): Long = 0L
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
            override fun getUri() = null
            override fun close() = Unit
        }
    }

    @Test
    fun onDemandTranscodeDoesNotPrefetchAndCancelsStaleUpstreamSegmentOnSeek() {
        val seg0Started = CountDownLatch(1)
        val seg0Disconnected = CountDownLatch(1)
        val seg5Payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        val seg0SocketRef = AtomicReference<Socket?>()

        MockHlsServer { name, socket ->
            when (name) {
                "seg0.ts" -> {
                    seg0SocketRef.set(socket)
                    seg0Started.countDown()
                    // Hold connection open (simulating a blocked FFmpeg transcode segment)
                    // until the proxy cancels the upstream Call on seek.
                    try {
                        socket.soTimeout = 5_000
                        socket.getInputStream().read()
                    } catch (_: Throwable) {
                        // Expected on disconnect/cancel.
                    } finally {
                        seg0Disconnected.countDown()
                    }
                }
                "seg5.ts" -> writeBytesResponse(socket, seg5Payload)
                else -> writeBytesResponse(socket, ByteArray(1024))
            }
        }.use { upstream ->
            val cache = newCacheManager("tx_hls_cache")
            val proxy = LocalPlaybackProxy(FntvHttp(), cache)
            val target = StreamTarget(
                url = "http://127.0.0.1:${upstream.port}/preset.m3u8",
                headers = emptyMap(),
                isCloudDirect = false,
                cloudType = 0,
                fileName = "3dsvr-1968.mp4",
                isHls = true,
            )
            val session = cache.createSession("tx1", target, null, dummyDataSourceFactory())
            val proxyUrl = proxy.register(target, null, session, isOnDemandTranscode = true)
            try {
                val rewritten = String(httpGet(proxyUrl), Charsets.UTF_8)
                val segUrls = rewritten.lineSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("http://") }
                    .toList()
                assertEquals(9, segUrls.size)

                // Start slow seg0 in background; it blocks on upstream.
                val seg0Thread = Thread {
                    runCatching { httpGet(segUrls[0]) }
                }.apply { start() }
                assertTrue("seg0 should reach upstream", seg0Started.await(3, TimeUnit.SECONDS))

                // Simulate user seeking straight to seg5 while seg0 is stalled.
                val gotSeg5 = httpGet(segUrls[5])
                assertArrayEquals(seg5Payload, gotSeg5)
                assertTrue(
                    "Stale upstream seg0 must be cancelled immediately when seeking to seg5",
                    seg0Disconnected.await(3, TimeUnit.SECONDS),
                )
                seg0Thread.join(2_000)

                // Give background loops plenty of time to misbehave if prefetch were active.
                Thread.sleep(500L)
                assertEquals(
                    "On-demand transcode must never prefetch extra segments",
                    listOf("seg0.ts", "seg5.ts"),
                    upstream.segmentRequests.toList(),
                )

                // Re-reading cached seg5 must hit disk cache with zero additional upstream fetches.
                val cachedSeg5 = httpGet(segUrls[5])
                assertArrayEquals(seg5Payload, cachedSeg5)
                assertEquals(
                    listOf("seg0.ts", "seg5.ts"),
                    upstream.segmentRequests.toList(),
                )
            } finally {
                runCatching { seg0SocketRef.get()?.close() }
                proxy.unregister(proxyUrl)
                proxy.stop()
                session.close()
            }
        }
    }

    @Test
    fun staticHlsSeekCancelsStalePrefetchAndDefersCooldown() {
        val seg1Started = CountDownLatch(1)
        val seg1Disconnected = CountDownLatch(1)
        val fastSegment = ByteArray(2 * 1024 * 1024) { ((it * 13) and 0xFF).toByte() }
        val seg1SocketRef = AtomicReference<Socket?>()
        val seg1Hits = AtomicInteger(0)

        MockHlsServer { name, socket ->
            when (name) {
                "seg0.ts", "seg6.ts", "seg7.ts", "seg8.ts" -> writeBytesResponse(socket, fastSegment)
                "seg1.ts" -> {
                    seg1Hits.incrementAndGet()
                    seg1SocketRef.set(socket)
                    seg1Started.countDown()
                    try {
                        socket.soTimeout = 5_000
                        socket.getInputStream().read()
                    } catch (_: Throwable) {
                        // Expected on cancel.
                    } finally {
                        seg1Disconnected.countDown()
                    }
                }
                else -> writeBytesResponse(socket, fastSegment)
            }
        }.use { upstream ->
            val cache = newCacheManager("static_hls_cache")
            val proxy = LocalPlaybackProxy(FntvHttp(), cache)
            val target = StreamTarget(
                url = "http://127.0.0.1:${upstream.port}/master.m3u8",
                headers = emptyMap(),
                isCloudDirect = false,
                cloudType = 0,
                fileName = "movie.m3u8",
                isHls = true,
            )
            val session = cache.createSession("hls1", target, null, dummyDataSourceFactory())
            val proxyUrl = proxy.register(target, null, session, isOnDemandTranscode = false)
            try {
                val rewritten = String(httpGet(proxyUrl), Charsets.UTF_8)
                val segUrls = rewritten.lineSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("http://") }
                    .toList()
                assertEquals(9, segUrls.size)

                // Fast seg0 completes and exceeds throughput threshold -> background prefetch starts seg1.
                assertArrayEquals(fastSegment, httpGet(segUrls[0]))
                assertTrue("Static HLS should start prefetching seg1", seg1Started.await(3, TimeUnit.SECONDS))

                // User seeks far ahead to seg6 -> stale seg1 upstream prefetch must be cancelled immediately.
                assertArrayEquals(fastSegment, httpGet(segUrls[6]))
                assertTrue(
                    "Seeking to seg6 must cancel stale seg1 prefetch upstream call",
                    seg1Disconnected.await(3, TimeUnit.SECONDS),
                )
                assertEquals(1, seg1Hits.get())
            } finally {
                runCatching { seg1SocketRef.get()?.close() }
                proxy.unregister(proxyUrl)
                proxy.stop()
                session.close()
            }
        }
    }
}
