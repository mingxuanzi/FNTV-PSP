package com.qiaokes.fntv.spatial.data.local

import android.content.Context
import java.io.File

/**
 * Manages the disposable app cache (poster thumbnails, WebView/temp files)
 * shown in 账户 > 设置 > 清除 App 缓存. The playback cache has its own retention
 * controls under 播放缓存 and is intentionally kept out of this sweep.
 */
class AppCacheStore(context: Context) {
    private val roots: List<File> = listOfNotNull(
        context.cacheDir,
        context.externalCacheDir,
    ).distinctBy { it.absolutePath }

    private val protectedNames = setOf("playback_cache")

    fun sizeBytes(): Long {
        var total = 0L
        for (root in roots) {
            total += cacheEntries(root).sumOf { entry ->
                if (entry.isFile) entry.length() else directorySize(entry)
            }
        }
        return total
    }

    fun clear(): Boolean {
        var allDeleted = true
        for (root in roots) {
            for (entry in cacheEntries(root)) {
                val deleted = if (entry.isDirectory) entry.deleteRecursively() else entry.delete()
                if (!deleted && entry.exists()) allDeleted = false
            }
        }
        return allDeleted
    }

    private fun cacheEntries(root: File): List<File> {
        val children = root.listFiles() ?: return emptyList()
        return children.filterNot { it.name in protectedNames }
    }

    private fun directorySize(dir: File): Long {
        var total = 0L
        dir.walkTopDown().forEach { file ->
            if (file.isFile) total += file.length()
        }
        return total
    }
}
