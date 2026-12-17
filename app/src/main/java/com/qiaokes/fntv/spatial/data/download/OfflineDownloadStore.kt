package com.qiaokes.fntv.spatial.data.download

import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadStatus
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadTask
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persists the local offline download index. The on-disk fields mirror the
 * native Flutter app's `MediaDownloads` table (mediaDownloaded.db).
 */
class OfflineDownloadStore(
    private val rootDir: File,
    private val indexFile: File = File(rootDir, "downloads_index.json"),
) {
    fun ensureRoot() {
        if (!rootDir.exists()) rootDir.mkdirs()
    }

    fun load(): List<OfflineDownloadTask> {
        if (!indexFile.exists()) return emptyList()
        return runCatching {
            val text = indexFile.readText(Charsets.UTF_8)
            if (text.isBlank()) return emptyList()
            val array = JSONArray(text)
            buildList {
                for (index in 0 until array.length()) {
                    val json = array.optJSONObject(index) ?: continue
                    add(json.toTask())
                }
            }
        }.getOrDefault(emptyList())
    }

    fun save(tasks: List<OfflineDownloadTask>) {
        ensureRoot()
        val array = JSONArray()
        tasks.forEach { array.put(it.toJson()) }
        val temp = File(indexFile.parentFile, "${indexFile.name}.tmp")
        runCatching {
            temp.writeText(array.toString(), Charsets.UTF_8)
            if (indexFile.exists()) indexFile.delete()
            if (!temp.renameTo(indexFile)) {
                indexFile.writeText(array.toString(), Charsets.UTF_8)
                temp.delete()
            }
        }.onFailure {
            runCatching { temp.delete() }
        }
    }

    private fun JSONObject.toTask(): OfflineDownloadTask {
        val id = optString("id").ifBlank { optString("guid") }
        return OfflineDownloadTask(
            id = id,
            guid = optString("guid").ifBlank { id },
            title = optString("title"),
            mediaGuid = optString("mediaGuid"),
            videoGuid = optString("videoGuid"),
            taskGuid = optString("taskGuid"),
            cover = optString("cover"),
            savePath = optString("savePath"),
            resolution = optString("resolution").ifBlank { OfflineDownloadTask.RESOLUTION_ORIGINAL },
            saveName = optString("saveName"),
            status = OfflineDownloadStatus.fromCode(optInt("status", OfflineDownloadStatus.WAITING.code)),
            progress = optInt("progress", 0).coerceIn(0, 100),
            retryNumber = optInt("retryNumber", 0),
            updateTime = optLong("updateTime", 0L),
            retryTime = optLong("retryTime", 0L),
            tsSec = optInt("ts", 0),
            isWatched = optInt("isWatched", 0) != 0,
            durationSec = optInt("duration", 0),
            errorCode = optInt("errorCode", 0),
            errorMessage = optString("errorMessage"),
            sizeBytes = optLong("size", 0L),
            downloadedBytes = optLong("downloadedBytes", 0L),
            parentGuid = optString("parentGuid"),
            parentTitle = optString("parentTitle"),
            parentCover = optString("parentCover"),
            isTranscode = optInt("isTranscode", 0) != 0,
            isOriginal = optInt("isOriginal", 1) != 0,
            seasonNumber = optInt("sNum", 0),
            episodeNumber = optInt("eNum", 0),
            mediaType = optString("mediaType"),
            ownerKey = optString("ownerKey"),
            speedBytesPerSec = 0L,
        )
    }

    private fun OfflineDownloadTask.toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("guid", guid.ifBlank { id })
        .put("title", title)
        .put("mediaGuid", mediaGuid)
        .put("videoGuid", videoGuid)
        .put("taskGuid", taskGuid)
        .put("cover", cover)
        .put("savePath", savePath)
        .put("resolution", resolution)
        .put("saveName", saveName)
        .put("status", status.code)
        .put("progress", progress)
        .put("retryNumber", retryNumber)
        .put("updateTime", updateTime)
        .put("retryTime", retryTime)
        .put("ts", tsSec)
        .put("isWatched", if (isWatched) 1 else 0)
        .put("duration", durationSec)
        .put("errorCode", errorCode)
        .put("errorMessage", errorMessage)
        .put("size", sizeBytes)
        .put("downloadedBytes", downloadedBytes)
        .put("parentGuid", parentGuid)
        .put("parentTitle", parentTitle)
        .put("parentCover", parentCover)
        .put("isTranscode", if (isTranscode) 1 else 0)
        .put("isOriginal", if (isOriginal) 1 else 0)
        .put("sNum", seasonNumber)
        .put("eNum", episodeNumber)
        .put("mediaType", mediaType)
        .put("ownerKey", ownerKey)
}
