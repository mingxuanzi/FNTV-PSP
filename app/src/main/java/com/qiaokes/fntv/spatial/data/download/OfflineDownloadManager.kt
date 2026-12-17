package com.qiaokes.fntv.spatial.data.download

import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadRequest
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadSource
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadStatus
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadTask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

private class DownloadHttpException(
    val statusCode: Int,
    override val message: String,
) : IOException(message)

/**
 * Local offline downloads manager. Mirrors the native Flutter app's
 * `MediaDownloads` workflow:
 * - range-resumable downloads via the native HTTP downloader behaviour
 *   (original quality), and HLS concat for server-transcoded qualities;
 * - persistent task metadata (`downloads_index.json`);
 * - live StateFlow progress for detail episodes / download list;
 * - periodic filesystem reconciliation so deleting or damaging a downloaded
 *   file immediately flips the task/episode status to "本地文件不存在".
 */
class OfflineDownloadManager(
    private val rootDir: File,
    private val resolver: OfflineDownloadSourceResolver,
    private val clientProvider: () -> OkHttpClient,
    private val ownerKeyProvider: () -> String,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val store: OfflineDownloadStore = OfflineDownloadStore(rootDir),
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val queueMutex = Mutex()
    private val tasks = LinkedHashMap<String, OfflineDownloadTask>()
    private val jobs = mutableMapOf<String, Job>()
    private val _state = MutableStateFlow<List<OfflineDownloadTask>>(emptyList())
    val state: StateFlow<List<OfflineDownloadTask>> = _state.asStateFlow()

    private val downloadClient: OkHttpClient by lazy {
        clientProvider().newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    init {
        runCatching {
            store.ensureRoot()
            val now = nowProvider()
            val loaded = store.load()
            var changed = loaded.any { it.status == OfflineDownloadStatus.DOWNLOADING }
            for (raw in loaded) {
                val normalized = if (raw.status == OfflineDownloadStatus.DOWNLOADING) {
                    raw.copy(status = OfflineDownloadStatus.WAITING, speedBytesPerSec = 0L)
                } else {
                    raw
                }
                val reconciled = OfflineDownloadReconciler.reconcile(normalized, now)
                if (reconciled != raw) changed = true
                tasks[reconciled.id] = reconciled
            }
            _state.value = tasks.values.toList()
            if (changed) {
                scope.launch {
                    mutex.withLock { persistLocked() }
                }
            }
        }
        scope.launch { ensureQueue() }
        scope.launch {
            while (isActive) {
                delay(1500L)
                syncWithDisk()
            }
        }
    }

    fun currentOwnerKey(): String = runCatching { ownerKeyProvider() }.getOrDefault("")

    fun refreshDiskStatus() {
        scope.launch { syncWithDisk() }
    }

    fun enqueue(requests: List<OfflineDownloadRequest>) {
        if (requests.isEmpty()) return
        scope.launch {
            mutex.withLock {
                val now = nowProvider()
                for (request in requests) {
                    if (request.itemGuid.isBlank()) continue
                    val existing = tasks[request.itemGuid]
                    if (existing != null && existing.status in setOf(
                            OfflineDownloadStatus.DOWNLOADED,
                            OfflineDownloadStatus.WAITING,
                            OfflineDownloadStatus.DOWNLOADING,
                        )
                    ) {
                        continue
                    }
                    if (existing != null) {
                        jobs.remove(existing.id)?.cancel()
                        deleteTaskFiles(existing)
                    }
                    val resolution = request.resolution.trim().ifBlank { OfflineDownloadTask.RESOLUTION_ORIGINAL }
                    val isOriginal = resolution.equals(OfflineDownloadTask.RESOLUTION_ORIGINAL, ignoreCase = true) ||
                        resolution == "原画"
                    val task = OfflineDownloadTask(
                        id = request.itemGuid,
                        guid = request.itemGuid,
                        title = request.title,
                        mediaGuid = request.mediaGuid,
                        videoGuid = request.videoGuid,
                        cover = request.cover,
                        resolution = resolution,
                        status = OfflineDownloadStatus.WAITING,
                        progress = 0,
                        updateTime = now,
                        retryTime = 0L,
                        durationSec = request.durationSec,
                        parentGuid = request.parentGuid,
                        parentTitle = request.parentTitle,
                        parentCover = request.parentCover,
                        isTranscode = !isOriginal,
                        isOriginal = isOriginal,
                        seasonNumber = request.seasonNumber,
                        episodeNumber = request.episodeNumber,
                        mediaType = request.mediaType,
                        ownerKey = request.ownerKey.ifBlank { currentOwnerKey() },
                    )
                    tasks[task.id] = task
                }
                publishLocked()
                persistLocked()
            }
            ensureQueue()
        }
    }

    fun pause(taskId: String) {
        scope.launch {
            mutex.withLock {
                val task = tasks[taskId] ?: return@withLock
                if (task.status != OfflineDownloadStatus.WAITING &&
                    task.status != OfflineDownloadStatus.DOWNLOADING
                ) {
                    return@withLock
                }
                tasks[taskId] = task.copy(
                    status = OfflineDownloadStatus.PAUSED,
                    speedBytesPerSec = 0L,
                    updateTime = nowProvider(),
                )
                if (task.isTranscode) {
                    runCatching { File(rootDir, "${taskId}.part").delete() }
                    if (task.saveName.isNotBlank()) {
                        runCatching { File(rootDir, "${task.saveName}.part").delete() }
                    }
                }
                jobs[taskId]?.cancel()
                publishLocked()
                persistLocked()
            }
        }
    }

    fun resume(taskId: String) {
        scope.launch {
            mutex.withLock {
                val task = tasks[taskId] ?: return@withLock
                if (!task.status.canResume) return@withLock
                if (task.status == OfflineDownloadStatus.MISSING) {
                    deleteTaskFiles(task)
                }
                tasks[taskId] = task.copy(
                    status = OfflineDownloadStatus.WAITING,
                    errorCode = 0,
                    errorMessage = "",
                    speedBytesPerSec = 0L,
                    updateTime = nowProvider(),
                )
                publishLocked()
                persistLocked()
            }
            ensureQueue()
        }
    }

    fun delete(taskId: String) {
        scope.launch {
            mutex.withLock {
                val task = tasks.remove(taskId)
                jobs.remove(taskId)?.cancel()
                if (task != null) {
                    deleteTaskFiles(task)
                    publishLocked()
                    persistLocked()
                }
            }
            ensureQueue()
        }
    }

    private suspend fun syncWithDisk() {
        mutex.withLock {
            val now = nowProvider()
            var changed = false
            for ((id, original) in tasks.toList()) {
                val reconciled = OfflineDownloadReconciler.reconcile(original, now)
                if (reconciled != original) {
                    tasks[id] = reconciled
                    changed = true
                }
            }
            if (changed) {
                publishLocked()
                persistLocked()
            }
        }
    }

    private fun publishLocked() {
        _state.value = tasks.values.toList()
    }

    private fun persistLocked() {
        runCatching { store.save(tasks.values.toList()) }
    }

    private fun deleteTaskFiles(task: OfflineDownloadTask) {
        runCatching {
            if (task.savePath.isNotBlank()) File(task.savePath).delete()
        }
        runCatching {
            if (task.saveName.isNotBlank()) File(rootDir, "${task.saveName}.part").delete()
        }
        runCatching { File(rootDir, "${task.id}.part").delete() }
    }

    private suspend fun ensureQueue() {
        queueMutex.withLock {
            val toStart = mutex.withLock {
                val active = jobs.values.count { it.isActive }
                val freeSlots = MAX_CONCURRENT_DOWNLOADS - active
                if (freeSlots <= 0) return@withLock emptyList()
                tasks.values
                    .filter { it.status == OfflineDownloadStatus.WAITING && jobs[it.id]?.isActive != true }
                    .sortedBy { it.updateTime }
                    .take(freeSlots)
                    .map { it.id }
            }
            for (taskId in toStart) {
                var start = false
                val job = scope.launch(start = CoroutineStart.LAZY) { processTask(taskId) }
                mutex.withLock {
                    val stillWaiting = tasks[taskId]?.status == OfflineDownloadStatus.WAITING
                    if (stillWaiting && jobs[taskId]?.isActive != true) {
                        jobs[taskId] = job
                        start = true
                    }
                }
                if (!start) {
                    job.cancel()
                    continue
                }
                job.invokeOnCompletion { cause ->
                    if (cause is CancellationException) {
                        // Expected on pause/cancel.
                    }
                    scope.launch {
                        mutex.withLock {
                            if (jobs[taskId] === job) jobs.remove(taskId)
                        }
                        ensureQueue()
                    }
                }
                job.start()
            }
        }
    }

    private suspend fun processTask(taskId: String) {
        val snapshot = mutex.withLock {
            val task = tasks[taskId] ?: return@withLock null
            if (task.status != OfflineDownloadStatus.WAITING) return@withLock null
            val updated = task.copy(
                status = OfflineDownloadStatus.DOWNLOADING,
                errorCode = 0,
                errorMessage = "",
                speedBytesPerSec = 0L,
                updateTime = nowProvider(),
            )
            tasks[taskId] = updated
            publishLocked()
            persistLocked()
            updated
        } ?: return

        try {
            val source = resolver.resolve(snapshot.toRequest())
                ?: throw IllegalStateException("无法解析下载地址")
            val stillDownloading = mutex.withLock {
                val current = tasks[taskId] ?: return@withLock false
                if (current.status != OfflineDownloadStatus.DOWNLOADING) return@withLock false
                val actualOriginal = source.isOriginal || !source.isTranscode
                tasks[taskId] = current.copy(
                    mediaGuid = source.mediaGuid.ifBlank { current.mediaGuid },
                    videoGuid = source.videoGuid.ifBlank { current.videoGuid },
                    isTranscode = source.isTranscode,
                    isOriginal = actualOriginal,
                    resolution = if (actualOriginal) OfflineDownloadTask.RESOLUTION_ORIGINAL else current.resolution,
                    taskGuid = source.playLink,
                    sizeBytes = if (source.expectedSize > 0L) source.expectedSize else current.sizeBytes,
                )
                publishLocked()
                true
            }
            if (!stillDownloading) return
            if (source.isHls) {
                downloadHls(taskId, source)
            } else {
                downloadProgressive(taskId, source)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            val statusCode = (error as? DownloadHttpException)?.statusCode ?: -1
            val message = friendlyError(error)
            mutex.withLock {
                val current = tasks[taskId] ?: return@withLock
                if (current.status != OfflineDownloadStatus.DOWNLOADING) return@withLock
                val now = nowProvider()
                tasks[taskId] = current.copy(
                    status = OfflineDownloadStatus.FAILED,
                    errorCode = statusCode,
                    errorMessage = message,
                    retryNumber = current.retryNumber + 1,
                    retryTime = now,
                    speedBytesPerSec = 0L,
                    updateTime = now,
                )
                publishLocked()
                persistLocked()
            }
        }
    }

    private suspend fun downloadProgressive(taskId: String, source: OfflineDownloadSource) {
        val task = mutex.withLock { tasks[taskId] } ?: return
        val extension = resolveExtension(if (source.isHls) "" else source.fileName, fallback = ".mp4")
        val saveName = buildSaveName(task, source, extension)
        val finalFile = File(rootDir, saveName)
        val partFile = File(rootDir, "$saveName.part")
        rootDir.mkdirs()
        mutex.withLock {
            val current = tasks[taskId] ?: return@withLock
            if (current.status != OfflineDownloadStatus.DOWNLOADING) return@withLock
            tasks[taskId] = current.copy(
                saveName = saveName,
                savePath = finalFile.absolutePath,
                isTranscode = false,
                isOriginal = true,
                resolution = OfflineDownloadTask.RESOLUTION_ORIGINAL,
            )
            publishLocked()
            persistLocked()
        }
        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        if (source.expectedSize > 0L && existingBytes > source.expectedSize) {
            partFile.delete()
            existingBytes = 0L
        }
        if (finalFile.exists()) finalFile.delete()

        val requestBuilder = Request.Builder().url(source.url).get()
        source.headers.forEach { (key, value) -> requestBuilder.header(key, value) }
        requestBuilder.header("Accept-Encoding", "identity")
        if (existingBytes > 0L) {
            requestBuilder.header("Range", "bytes=$existingBytes-")
        }

        val activeCall = AtomicReference<Call?>(null)
        val currentJob = currentCoroutineContext()[Job]
        val cancelWatcher = currentJob?.let { job ->
            scope.launch {
                while (job.isActive) delay(100L)
                activeCall.get()?.cancel()
            }
        }
        try {
            val call = downloadClient.newCall(requestBuilder.build())
            activeCall.set(call)
            call.execute().use { response ->
                if (response.code == 416 && existingBytes > 0L) {
                    val total = parseContentTotal(response.header("Content-Range"))
                    if ((source.expectedSize > 0L && existingBytes == source.expectedSize) ||
                        (total > 0L && existingBytes == total)
                    ) {
                        if (finalFile.exists()) finalFile.delete()
                        if (!partFile.renameTo(finalFile)) {
                            partFile.copyTo(finalFile, overwrite = true)
                            partFile.delete()
                        }
                        markDownloaded(taskId, finalFile, saveName)
                        return
                    }
                    partFile.delete()
                    throw DownloadHttpException(416, "下载失败（HTTP 416）")
                }
                if (response.code != 200 && response.code != 206) {
                    throw DownloadHttpException(response.code, "下载失败（HTTP ${response.code}）")
                }
                val append = existingBytes > 0L && response.code == 206
                if (!append) {
                    partFile.delete()
                    existingBytes = 0L
                }
                val contentLength = response.body?.contentLength()?.takeIf { it > 0L }
                val total = when {
                    response.code == 206 -> parseContentTotal(response.header("Content-Range"))
                        ?: contentLength?.let { existingBytes + it }
                        ?: source.expectedSize
                    else -> contentLength ?: source.expectedSize
                }
                val body = response.body ?: throw IOException("下载响应为空")
                RandomAccessFile(partFile, "rw").use { raf ->
                    raf.seek(if (append) existingBytes else 0L)
                    var downloaded = if (append) existingBytes else 0L
                    var lastEmit = 0L
                    var lastPersist = 0L
                    var lastBytes = downloaded
                    var lastTime = nowProvider()
                    var speed = 0L
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            raf.write(buffer, 0, read)
                            downloaded += read
                            val nowMs = nowProvider()
                            if (nowMs - lastEmit >= 250L) {
                                val elapsed = max(1L, nowMs - lastTime)
                                val delta = max(0L, downloaded - lastBytes)
                                speed = if (delta > 0L) delta * 1000L / elapsed else 0L
                                lastTime = nowMs
                                lastBytes = downloaded
                                lastEmit = nowMs
                                val progress = if (total > 0L) {
                                    ((downloaded * 100L) / total).toInt().coerceIn(0, 99)
                                } else {
                                    0
                                }
                                val shouldPersist = nowMs - lastPersist >= 1500L
                                if (shouldPersist) lastPersist = nowMs
                                updateDownloadingProgress(
                                    taskId = taskId,
                                    progress = progress,
                                    downloaded = downloaded,
                                    total = total,
                                    speed = speed,
                                    persist = shouldPersist,
                                )
                            }
                        }
                    }
                    raf.fd.sync()
                    if (total > 0L && downloaded < total) {
                        throw IOException("下载文件不完整")
                    }
                    val finalProgress = if (total > 0L) {
                        ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                    } else {
                        100
                    }
                    updateDownloadingProgress(
                        taskId = taskId,
                        progress = finalProgress,
                        downloaded = downloaded,
                        total = if (total > 0L) total else downloaded,
                        speed = 0L,
                        persist = true,
                    )
                }
            }
            val taskStillActive = mutex.withLock {
                tasks[taskId]?.status == OfflineDownloadStatus.DOWNLOADING
            }
            if (!taskStillActive) {
                runCatching { partFile.delete() }
                return
            }
            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            markDownloaded(taskId, finalFile, saveName)
        } finally {
            cancelWatcher?.cancel()
            activeCall.set(null)
        }
    }

    private suspend fun downloadHls(taskId: String, source: OfflineDownloadSource) {
        val initialTask = mutex.withLock { tasks[taskId] } ?: return
        val activeCall = AtomicReference<Call?>(null)
        val currentJob = currentCoroutineContext()[Job]
        val cancelWatcher = currentJob?.let { job ->
            scope.launch {
                while (job.isActive) delay(100L)
                activeCall.get()?.cancel()
            }
        }
        val partFile = File(rootDir, "${taskId}.part")
        rootDir.mkdirs()
        if (partFile.exists()) partFile.delete()
        try {
            val playlistCall = downloadClient.newCall(
                Request.Builder()
                    .url(source.url)
                    .get()
                    .apply { source.headers.forEach { (k, v) -> header(k, v) } }
                    .header("Accept-Encoding", "identity")
                    .build(),
            )
            activeCall.set(playlistCall)
            val playlistText: String
            val playlistUrl: String
            playlistCall.execute().use { response ->
                if (response.code != 200) {
                    throw DownloadHttpException(response.code, "转码流请求失败（HTTP ${response.code}）")
                }
                playlistUrl = response.request.url.toString()
                playlistText = response.body?.string().orEmpty()
            }
            currentCoroutineContext().ensureActive()
            if (!playlistText.trimStart().startsWith("#EXTM3U")) {
                downloadProgressive(taskId, source.copy(isHls = false, url = playlistUrl))
                return
            }
            if (playlistText.contains("#EXT-X-KEY", ignoreCase = true) &&
                playlistText.contains("AES-128", ignoreCase = true)
            ) {
                throw IllegalStateException("暂不支持加密的转码下载流")
            }
            var initUrl: String? = null
            val segmentUrls = mutableListOf<String>()
            for (rawLine in playlistText.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#EXT-X-MAP:", ignoreCase = true)) {
                    val uri = extractHlsUri(line)
                    if (uri != null) {
                        initUrl = resolveHlsUrl(playlistUrl, uri)
                    }
                } else if (!line.startsWith("#")) {
                    segmentUrls.add(resolveHlsUrl(playlistUrl, line))
                }
            }
            if (segmentUrls.isEmpty()) throw IllegalStateException("转码流列表为空")
            val isFmp4 = initUrl != null ||
                segmentUrls.firstOrNull()?.let { url ->
                    val clean = url.substringBefore('?').lowercase()
                    clean.endsWith(".m4s") || clean.endsWith(".mp4") || clean.endsWith(".m4a")
                } == true
            val extension = if (isFmp4) ".mp4" else ".ts"
            val saveName = buildSaveName(initialTask, source, extension)
            val finalFile = File(rootDir, saveName)
            mutex.withLock {
                val current = tasks[taskId] ?: return@withLock
                if (current.status != OfflineDownloadStatus.DOWNLOADING) return@withLock
                tasks[taskId] = current.copy(
                    saveName = saveName,
                    savePath = finalFile.absolutePath,
                    isTranscode = true,
                    isOriginal = false,
                )
                publishLocked()
                persistLocked()
            }
            if (finalFile.exists()) finalFile.delete()

            var downloaded = 0L
            var lastEmit = 0L
            var lastPersist = 0L
            var lastBytes = 0L
            var lastTime = nowProvider()
            val totalSteps = segmentUrls.size + (if (initUrl != null) 1 else 0)
            val allUrls = buildList {
                initUrl?.let { add(it) }
                addAll(segmentUrls)
            }
            File(rootDir, "$saveName.part").also { if (it.exists()) it.delete() }

            java.io.FileOutputStream(File(rootDir, "$saveName.part"), false).use { output ->
                for ((index, segmentUrl) in allUrls.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val segmentCall = downloadClient.newCall(
                        Request.Builder()
                            .url(segmentUrl)
                            .get()
                            .apply { source.headers.forEach { (k, v) -> header(k, v) } }
                            .header("Accept-Encoding", "identity")
                            .build(),
                    )
                    activeCall.set(segmentCall)
                    segmentCall.execute().use { response ->
                        if (response.code != 200 && response.code != 206) {
                            throw DownloadHttpException(response.code, "下载分片失败（HTTP ${response.code}）")
                        }
                        val body = response.body ?: throw IOException("分片响应为空")
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                val nowMs = nowProvider()
                                if (nowMs - lastEmit >= 300L) {
                                    val elapsed = max(1L, nowMs - lastTime)
                                    val delta = max(0L, downloaded - lastBytes)
                                    val speed = if (delta > 0L) delta * 1000L / elapsed else 0L
                                    lastTime = nowMs
                                    lastBytes = downloaded
                                    lastEmit = nowMs
                                    val progress = (((index.toFloat() + 0.45f) / totalSteps) * 100f)
                                        .toInt().coerceIn(0, 99)
                                    val shouldPersist = nowMs - lastPersist >= 1500L
                                    if (shouldPersist) lastPersist = nowMs
                                    updateDownloadingProgress(
                                        taskId = taskId,
                                        progress = progress,
                                        downloaded = downloaded,
                                        total = 0L,
                                        speed = speed,
                                        persist = shouldPersist,
                                    )
                                }
                            }
                        }
                    }
                    val progress = (((index + 1).toFloat() / totalSteps) * 100f)
                        .toInt().coerceIn(0, 99)
                    updateDownloadingProgress(
                        taskId = taskId,
                        progress = progress,
                        downloaded = downloaded,
                        total = 0L,
                        speed = 0L,
                        persist = false,
                    )
                }
                output.flush()
            }
            val taskStillActive = mutex.withLock {
                tasks[taskId]?.status == OfflineDownloadStatus.DOWNLOADING
            }
            val tempFinal = File(rootDir, "$saveName.part")
            if (!taskStillActive) {
                runCatching { tempFinal.delete() }
                return
            }
            if (finalFile.exists()) finalFile.delete()
            if (!tempFinal.renameTo(finalFile)) {
                tempFinal.copyTo(finalFile, overwrite = true)
                tempFinal.delete()
            }
            markDownloaded(taskId, finalFile, saveName)
        } finally {
            cancelWatcher?.cancel()
            activeCall.set(null)
        }
    }

    private suspend fun updateDownloadingProgress(
        taskId: String,
        progress: Int,
        downloaded: Long,
        total: Long,
        speed: Long,
        persist: Boolean,
    ) {
        mutex.withLock {
            val current = tasks[taskId] ?: return@withLock
            if (current.status != OfflineDownloadStatus.DOWNLOADING) return@withLock
            tasks[taskId] = current.copy(
                progress = progress.coerceIn(0, 100),
                downloadedBytes = downloaded,
                sizeBytes = if (total > 0L) total else current.sizeBytes,
                speedBytesPerSec = speed,
                updateTime = nowProvider(),
            )
            publishLocked()
            if (persist) persistLocked()
        }
    }

    private suspend fun markDownloaded(taskId: String, finalFile: File, saveName: String) {
        mutex.withLock {
            val current = tasks[taskId]
            if (current == null) {
                // The task was deleted while the response body was finishing.
                runCatching { finalFile.delete() }
                return@withLock
            }
            if (current.status != OfflineDownloadStatus.DOWNLOADING) return@withLock
            val length = finalFile.length()
            tasks[taskId] = current.copy(
                status = OfflineDownloadStatus.DOWNLOADED,
                progress = 100,
                sizeBytes = length,
                downloadedBytes = length,
                savePath = finalFile.absolutePath,
                saveName = saveName,
                errorCode = 0,
                errorMessage = "",
                speedBytesPerSec = 0L,
                updateTime = nowProvider(),
            )
            publishLocked()
            persistLocked()
        }
    }

    private fun friendlyError(error: Throwable): String {
        val status = (error as? DownloadHttpException)?.statusCode
        return when {
            status == 404 -> "文件不存在，添加下载失败"
            status == 403 -> "无权下载该文件"
            status == 416 -> "下载文件不完整，请重试"
            status != null && status > 0 -> "下载失败（HTTP $status）"
            error.message?.contains("空间", ignoreCase = true) == true -> "存储空间不足，下载失败"
            error.message?.contains("不完整", ignoreCase = true) == true -> "下载文件不完整，请重试"
            else -> "下载失败，请稍后重试"
        }
    }

    private fun buildSaveName(
        task: OfflineDownloadTask,
        source: OfflineDownloadSource,
        extension: String,
    ): String {
        val rawTitle = listOf(task.parentTitle, task.title)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" - ")
            .ifBlank { task.title.ifBlank { task.id } }
        val safeTitle = rawTitle
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(72)
            .ifBlank { "video" }
        return "${task.id.take(8)}_$safeTitle$extension"
    }

    private fun resolveExtension(fileName: String, fallback: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return if (ext in setOf("mp4", "mkv", "mov", "ts", "m2ts", "avi", "wmv", "flv", "webm", "m4v")) {
            ".$ext"
        } else {
            fallback
        }
    }

    private fun resolveHlsUrl(base: String, reference: String): String {
        return base.toHttpUrlOrNull()?.resolve(reference)?.toString() ?: reference
    }

    private fun extractHlsUri(line: String): String? {
        val start = line.indexOf("URI=\"")
        if (start < 0) return null
        val valueStart = start + 5
        val end = line.indexOf('"', valueStart)
        if (end <= valueStart) return null
        return line.substring(valueStart, end)
    }

    private fun parseContentTotal(contentRange: String?): Long {
        if (contentRange.isNullOrBlank()) return 0L
        val slash = contentRange.substringAfter('/', "")
        return slash.trim().toLongOrNull() ?: 0L
    }

    private fun OfflineDownloadTask.toRequest(): OfflineDownloadRequest = OfflineDownloadRequest(
        itemGuid = guid.ifBlank { id },
        mediaGuid = mediaGuid,
        videoGuid = videoGuid,
        title = title,
        parentGuid = parentGuid,
        parentTitle = parentTitle,
        cover = cover,
        parentCover = parentCover,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        durationSec = durationSec,
        mediaType = mediaType,
        resolution = resolution,
        ownerKey = ownerKey,
    )

    companion object {
        private const val MAX_CONCURRENT_DOWNLOADS = 2
    }
}
