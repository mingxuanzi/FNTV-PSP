package com.qiaokes.fntv.spatial.data.download

import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadStatus
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadTask
import java.io.File

/**
 * Keeps downloaded task state honest when users delete or damage local files:
 * a completed task whose savePath disappeared becomes MISSING (shown as
 * "本地文件不存在" on the episode card / download list), and becomes DOWNLOADED
 * again if the file re-appears intact.
 */
object OfflineDownloadReconciler {
    fun reconcile(
        task: OfflineDownloadTask,
        now: Long = System.currentTimeMillis(),
        fileFor: (String) -> File = ::File,
    ): OfflineDownloadTask {
        return when (task.status) {
            OfflineDownloadStatus.DOWNLOADED -> {
                val file = task.savePath.takeIf { it.isNotBlank() }?.let(fileFor)
                if (file == null || !file.exists() || !file.isFile || file.length() <= 0L) {
                    task.copy(
                        status = OfflineDownloadStatus.MISSING,
                        progress = 0,
                        downloadedBytes = 0L,
                        speedBytesPerSec = 0L,
                        errorCode = OfflineDownloadTask.ERROR_LOCAL_MISSING,
                        errorMessage = "本地文件不存在",
                        updateTime = now,
                    )
                } else {
                    val length = file.length()
                    if (task.sizeBytes > 0L && length != task.sizeBytes) {
                        task.copy(
                            status = OfflineDownloadStatus.MISSING,
                            progress = 0,
                            downloadedBytes = 0L,
                            speedBytesPerSec = 0L,
                            errorCode = OfflineDownloadTask.ERROR_LOCAL_DAMAGED,
                            errorMessage = "本地文件不完整或已损坏",
                            updateTime = now,
                        )
                    } else if (task.sizeBytes == 0L || task.downloadedBytes != length || task.progress != 100) {
                        task.copy(
                            sizeBytes = length,
                            downloadedBytes = length,
                            progress = 100,
                            speedBytesPerSec = 0L,
                        )
                    } else {
                        task
                    }
                }
            }

            OfflineDownloadStatus.MISSING -> {
                val file = task.savePath.takeIf { it.isNotBlank() }?.let(fileFor)
                if (file != null && file.exists() && file.isFile && file.length() > 0L) {
                    val length = file.length()
                    val sizeMatches = task.sizeBytes <= 0L || task.sizeBytes == length
                    if (sizeMatches) {
                        task.copy(
                            status = OfflineDownloadStatus.DOWNLOADED,
                            progress = 100,
                            downloadedBytes = length,
                            sizeBytes = length,
                            errorCode = 0,
                            errorMessage = "",
                            speedBytesPerSec = 0L,
                            updateTime = now,
                        )
                    } else if (task.errorCode != OfflineDownloadTask.ERROR_LOCAL_DAMAGED) {
                        task.copy(
                            errorCode = OfflineDownloadTask.ERROR_LOCAL_DAMAGED,
                            errorMessage = "本地文件不完整或已损坏",
                            updateTime = now,
                        )
                    } else {
                        task
                    }
                } else {
                    task
                }
            }

            else -> task
        }
    }

    fun reconcileAll(
        tasks: List<OfflineDownloadTask>,
        now: Long = System.currentTimeMillis(),
        fileFor: (String) -> File = ::File,
    ): List<OfflineDownloadTask> = tasks.map { reconcile(it, now, fileFor) }
}
