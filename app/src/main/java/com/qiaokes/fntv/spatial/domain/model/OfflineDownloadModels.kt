package com.qiaokes.fntv.spatial.domain.model

/** Status of a local offline download task (mirrors the native MediaDownloads.status field). */
enum class OfflineDownloadStatus(val code: Int) {
    WAITING(0),
    DOWNLOADING(1),
    PAUSED(2),
    DOWNLOADED(3),
    FAILED(4),
    MISSING(5),
    ;

    val isActive: Boolean get() = this == WAITING || this == DOWNLOADING
    val isCompleted: Boolean get() = this == DOWNLOADED
    val canResume: Boolean get() = this == PAUSED || this == FAILED || this == MISSING

    companion object {
        fun fromCode(code: Int): OfflineDownloadStatus =
            entries.firstOrNull { it.code == code } ?: WAITING
    }
}

/**
 * One offline download task. Field names stay aligned with the native
 * `MediaDownloads` table so behaviour (savePath, resolution, taskGuid,
 * parent metadata, retry counters) is easy to compare with the Flutter app.
 */
data class OfflineDownloadTask(
    val id: String,
    val guid: String = "",
    val title: String = "",
    val mediaGuid: String = "",
    val videoGuid: String = "",
    val taskGuid: String = "",
    val cover: String = "",
    val savePath: String = "",
    val resolution: String = RESOLUTION_ORIGINAL,
    val saveName: String = "",
    val status: OfflineDownloadStatus = OfflineDownloadStatus.WAITING,
    val progress: Int = 0,
    val retryNumber: Int = 0,
    val updateTime: Long = 0L,
    val retryTime: Long = 0L,
    val tsSec: Int = 0,
    val isWatched: Boolean = false,
    val durationSec: Int = 0,
    val errorCode: Int = 0,
    val errorMessage: String = "",
    val sizeBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val parentGuid: String = "",
    val parentTitle: String = "",
    val parentCover: String = "",
    val isTranscode: Boolean = false,
    val isOriginal: Boolean = true,
    val seasonNumber: Int = 0,
    val episodeNumber: Int = 0,
    val mediaType: String = "",
    val ownerKey: String = "",
    val speedBytesPerSec: Long = 0L,
) {
    val taskGuidKey: String get() = id
    val qualityLabel: String
        get() = if (isOriginal || resolution == RESOLUTION_ORIGINAL || resolution.isBlank()) "原画" else resolution

    val progressLabel: String
        get() = when (status) {
            OfflineDownloadStatus.WAITING -> "等待下载"
            OfflineDownloadStatus.DOWNLOADING -> "下载中 $progress%"
            OfflineDownloadStatus.PAUSED -> "已暂停 $progress%"
            OfflineDownloadStatus.DOWNLOADED -> "已下载"
            OfflineDownloadStatus.FAILED -> errorMessage.ifBlank { "下载失败" }
            OfflineDownloadStatus.MISSING -> errorMessage.ifBlank { "本地文件不存在" }
        }

    companion object {
        const val RESOLUTION_ORIGINAL = "original"
        const val ERROR_LOCAL_MISSING = 5
        const val ERROR_LOCAL_DAMAGED = 6
    }
}

/** Request created from the detail page selection sheet. */
data class OfflineDownloadRequest(
    val itemGuid: String,
    val mediaGuid: String = "",
    val videoGuid: String = "",
    val title: String,
    val parentGuid: String = "",
    val parentTitle: String = "",
    val cover: String = "",
    val parentCover: String = "",
    val seasonNumber: Int = 0,
    val episodeNumber: Int = 0,
    val durationSec: Int = 0,
    val mediaType: String = "",
    val resolution: String = OfflineDownloadTask.RESOLUTION_ORIGINAL,
    val ownerKey: String = "",
)

/** Resolved network source for one task. */
data class OfflineDownloadSource(
    val url: String,
    val headers: Map<String, String>,
    val isHls: Boolean = false,
    val expectedSize: Long = 0L,
    val isTranscode: Boolean = false,
    val isOriginal: Boolean = true,
    val resolutionLabel: String = "原画",
    val mediaGuid: String = "",
    val videoGuid: String = "",
    val fileName: String = "",
    val playLink: String = "",
)

/** Result of reconciling a task with the local filesystem. */
enum class OfflineDiskAction {
    NONE,
    MARK_MISSING,
    MARK_DAMAGED,
    RESTORE_DOWNLOADED,
}
