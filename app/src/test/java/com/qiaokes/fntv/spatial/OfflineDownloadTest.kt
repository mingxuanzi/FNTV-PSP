package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.data.download.FntvOfflineDownloadResolver
import com.qiaokes.fntv.spatial.data.download.OfflineDownloadManager
import com.qiaokes.fntv.spatial.data.download.OfflineDownloadReconciler
import com.qiaokes.fntv.spatial.data.download.OfflineDownloadSourceResolver
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadRequest
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadSource
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadStatus
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadTask
import com.qiaokes.fntv.spatial.ui.account.AccountViewModel
import java.io.Closeable
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineDownloadTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun reconcilerMarksDeletedOrDamagedDownloadsMissingAndRestoresThem() {
        val root = folder.root
        val file = File(root, "movie.mp4")
        file.writeBytes(ByteArray(100) { 7 })
        val downloaded = OfflineDownloadTask(
            id = "episode-1",
            guid = "episode-1",
            title = "第一集",
            savePath = file.absolutePath,
            status = OfflineDownloadStatus.DOWNLOADED,
            progress = 100,
            sizeBytes = 100,
            downloadedBytes = 100,
        )
        assertEquals(downloaded, OfflineDownloadReconciler.reconcile(downloaded, now = 10L))

        assertTrue(file.delete())
        val missing = OfflineDownloadReconciler.reconcile(downloaded, now = 20L)
        assertEquals(OfflineDownloadStatus.MISSING, missing.status)
        assertEquals(OfflineDownloadTask.ERROR_LOCAL_MISSING, missing.errorCode)
        assertTrue(missing.errorMessage.contains("本地文件不存在"))
        assertEquals(0, missing.progress)
        assertEquals(20L, missing.updateTime)

        // A truncated/replaced file stays missing and reports damage.
        file.writeBytes(ByteArray(50) { 1 })
        val stillMissing = OfflineDownloadReconciler.reconcile(missing, now = 30L)
        assertEquals(OfflineDownloadStatus.MISSING, stillMissing.status)
        assertEquals(OfflineDownloadTask.ERROR_LOCAL_DAMAGED, stillMissing.errorCode)
        assertTrue(stillMissing.errorMessage.contains("损坏"))

        // Restoring an intact file at the original path restores the downloaded status live.
        file.writeBytes(ByteArray(100) { 2 })
        val restored = OfflineDownloadReconciler.reconcile(stillMissing, now = 40L)
        assertEquals(OfflineDownloadStatus.DOWNLOADED, restored.status)
        assertEquals(100, restored.progress)
        assertEquals(0, restored.errorCode)
        assertEquals("", restored.errorMessage)
        assertEquals(100L, restored.sizeBytes)

        // A downloaded task whose on-disk size no longer matches becomes damaged.
        file.writeBytes(ByteArray(80) { 3 })
        assertEquals(80L, file.length())
        val damaged = OfflineDownloadReconciler.reconcile(restored, now = 50L)
        assertEquals(OfflineDownloadStatus.MISSING, damaged.status)
        assertEquals(OfflineDownloadTask.ERROR_LOCAL_DAMAGED, damaged.errorCode)
    }

    @Test
    fun transcodeResolutionTokensAndDisplayOptionsMatchServerValues() {
        assertEquals("1080", FntvOfflineDownloadResolver.normalizeQualityToken("1080p"))
        assertEquals("720", FntvOfflineDownloadResolver.normalizeQualityToken("720P"))
        assertEquals("4k", FntvOfflineDownloadResolver.normalizeQualityToken("4K"))
        assertEquals("", FntvOfflineDownloadResolver.normalizeQualityToken("Others"))
        assertEquals("", FntvOfflineDownloadResolver.normalizeQualityToken("original"))
        assertEquals(
            listOf("1080p", "720p", "480p"),
            FntvOfflineDownloadResolver.displayResolutions(listOf("1080p", "720p", "480p", "Others", "1080p")),
        )
    }

    @Test
    fun userFormValidationCoversCreateAndEditRules() {
        assertEquals("请输入用户名", AccountViewModel.validateUserForm("", " ", "123456", "123456"))
        assertEquals("请输入密码", AccountViewModel.validateUserForm("", "alice", "", ""))
        assertEquals("密码长度不得少于 6 位", AccountViewModel.validateUserForm("", "alice", "123", "123"))
        assertEquals("两次输入的密码不一致", AccountViewModel.validateUserForm("", "alice", "123456", "654321"))
        assertNull(AccountViewModel.validateUserForm("", "alice", "123456", "123456"))
        // Editing may keep the existing password empty.
        assertNull(AccountViewModel.validateUserForm("guid-1", "alice", "", ""))
        assertEquals("密码长度不得少于 6 位", AccountViewModel.validateUserForm("guid-1", "alice", "123", "123"))
    }

    @Test
    fun managerDownloadsToDiskReconcilesDeletionResumesAndDeletes() = runBlocking {
        val bytes = ByteArray(256 * 1024) { (it % 251).toByte() }
        val server = TinyFileServer(bytes)
        val root = File(folder.root, "downloads")
        val resolver = OfflineDownloadSourceResolver { request ->
            OfflineDownloadSource(
                url = "http://127.0.0.1:${server.port}/video.mp4",
                headers = emptyMap(),
                expectedSize = bytes.size.toLong(),
                fileName = "video.mp4",
                isOriginal = true,
                mediaGuid = request.itemGuid,
            )
        }
        val manager = OfflineDownloadManager(
            rootDir = root,
            resolver = resolver,
            clientProvider = { OkHttpClient() },
            ownerKeyProvider = { "test-owner" },
            nowProvider = System::currentTimeMillis,
        )
        try {
            manager.enqueue(
                listOf(
                    OfflineDownloadRequest(
                        itemGuid = "episode-1",
                        title = "第一集",
                        parentTitle = "测试剧集",
                        resolution = OfflineDownloadTask.RESOLUTION_ORIGINAL,
                        mediaType = "Episode",
                        ownerKey = "test-owner",
                    ),
                ),
            )
            val downloaded = waitForTask(manager, "episode-1") {
                it?.status == OfflineDownloadStatus.DOWNLOADED
            }
            assertEquals(100, downloaded.progress)
            assertEquals(bytes.size.toLong(), downloaded.sizeBytes)
            assertTrue(downloaded.savePath.isNotBlank())
            val file = File(downloaded.savePath)
            assertTrue(file.exists())
            assertEquals(bytes.size, file.readBytes().size)

            // Deleting the file externally flips the task to MISSING without restarting the app.
            assertTrue(file.delete())
            manager.refreshDiskStatus()
            val missing = waitForTask(manager, "episode-1") {
                it?.status == OfflineDownloadStatus.MISSING
            }
            assertEquals(OfflineDownloadTask.ERROR_LOCAL_MISSING, missing.errorCode)
            assertTrue(missing.errorMessage.contains("本地文件不存在"))

            // Retry downloads the file again and returns to DOWNLOADED.
            manager.resume("episode-1")
            val restored = waitForTask(manager, "episode-1") {
                it?.status == OfflineDownloadStatus.DOWNLOADED
            }
            assertTrue(File(restored.savePath).exists())

            // Deleting the task removes both state and local file.
            manager.delete("episode-1")
            withTimeout(5_000L) {
                while (manager.state.value.any { it.id == "episode-1" }) delay(20L)
            }
            assertFalse(file.exists())
        } finally {
            server.close()
        }
    }

    @Test
    fun managerPauseKeepsPartialTaskAndResumeCompletesIt() = runBlocking {
        val bytes = ByteArray(1024 * 1024) { (it % 241).toByte() }
        val server = TinyFileServer(bytes, chunkDelayMs = 10L)
        val root = File(folder.root, "pause-downloads")
        val resolver = OfflineDownloadSourceResolver { request ->
            OfflineDownloadSource(
                url = "http://127.0.0.1:${server.port}/episode.mp4",
                headers = emptyMap(),
                expectedSize = bytes.size.toLong(),
                fileName = "episode.mp4",
                isOriginal = true,
                mediaGuid = request.itemGuid,
            )
        }
        val manager = OfflineDownloadManager(
            rootDir = root,
            resolver = resolver,
            clientProvider = { OkHttpClient() },
            ownerKeyProvider = { "test-owner" },
        )
        try {
            manager.enqueue(
                listOf(
                    OfflineDownloadRequest(
                        itemGuid = "episode-pause",
                        title = "可暂停的一集",
                        resolution = OfflineDownloadTask.RESOLUTION_ORIGINAL,
                        ownerKey = "test-owner",
                    ),
                ),
            )
            waitForTask(manager, "episode-pause", "start") { it?.status == OfflineDownloadStatus.DOWNLOADING }
            delay(140L)
            manager.pause("episode-pause")
            val paused = waitForTask(manager, "episode-pause", "paused") { it?.status == OfflineDownloadStatus.PAUSED }
            assertTrue(paused.saveName.endsWith(".mp4"))
            assertTrue(paused.savePath.endsWith(".mp4"))
            manager.resume("episode-pause")
            val done = waitForTask(manager, "episode-pause", "resumed") { it?.status == OfflineDownloadStatus.DOWNLOADED }
            assertEquals(bytes.size.toLong(), done.sizeBytes)
            assertEquals(bytes.size, File(done.savePath).readBytes().size)
        } finally {
            server.close()
        }
    }

    private suspend fun waitForTask(
        manager: OfflineDownloadManager,
        id: String,
        label: String = "",
        predicate: (OfflineDownloadTask?) -> Boolean,
    ): OfflineDownloadTask {
        val found = withTimeoutOrNull(10_000L) {
            var task: OfflineDownloadTask? = null
            while (true) {
                task = manager.state.value.firstOrNull { it.id == id }
                if (predicate(task)) break
                delay(20L)
            }
            task
        }
        return found ?: error("Timed out waiting for task $id ($label); state=${manager.state.value}")
    }

    private class TinyFileServer(
        private val bytes: ByteArray,
        private val chunkDelayMs: Long = 0L,
    ) : Closeable {
        private val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort
        private val worker = thread(isDaemon = true, name = "tiny-file-server") {
            while (!serverSocket.isClosed) {
                try {
                    val socket = serverSocket.accept()
                    handle(socket)
                } catch (_: Throwable) {
                    if (serverSocket.isClosed) break
                    // Keep serving other test requests (e.g. client paused mid-response).
                }
            }
        }

        private fun handle(socket: Socket) {
            socket.use { client ->
                val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val requestLine = reader.readLine().orEmpty()
                var rangeStart = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        val value = line.substringAfter(":").trim()
                        val match = Regex("bytes=(\\d+)-").find(value)
                        if (match != null) rangeStart = match.groupValues[1].toIntOrNull() ?: 0
                    }
                }
                val range = if (requestLine.contains("GET") && rangeStart in 1 until bytes.size) rangeStart else 0
                val body = if (range > 0) bytes.copyOfRange(range, bytes.size) else bytes
                val header = buildString {
                    if (range > 0) {
                        append("HTTP/1.1 206 Partial Content\r\n")
                        append("Content-Range: bytes $range-${bytes.size - 1}/${bytes.size}\r\n")
                    } else {
                        append("HTTP/1.1 200 OK\r\n")
                    }
                    append("Content-Type: video/mp4\r\n")
                    append("Content-Length: ${body.size}\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Connection: close\r\n\r\n")
                }
                val out = client.getOutputStream()
                out.write(header.toByteArray(Charsets.ISO_8859_1))
                val chunkSize = 16 * 1024
                var offset = 0
                while (offset < body.size) {
                    val end = minOf(offset + chunkSize, body.size)
                    out.write(body, offset, end - offset)
                    out.flush()
                    offset = end
                    if (chunkDelayMs > 0L && offset < body.size) {
                        try {
                            Thread.sleep(chunkDelayMs)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
                out.flush()
            }
        }

        override fun close() {
            runCatching { serverSocket.close() }
            worker.join(1000L)
        }
    }
}
