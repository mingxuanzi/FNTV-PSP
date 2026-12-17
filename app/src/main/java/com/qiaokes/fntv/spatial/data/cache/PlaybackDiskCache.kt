package com.qiaokes.fntv.spatial.data.cache

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class PlaybackCacheStats(
    val usedBytes: Long = 0L,
    val maxBytes: Long = 0L,
    val fileCount: Int = 0,
)

/**
 * Bounded on-disk playback cache.
 *
 * - Progressive media is stored as fixed-size aligned block files so any byte
 *   offset can be checked, served, prefetched and evicted independently.
 * - HLS segments (and small metadata objects) are stored as whole objects.
 * - Every stored file participates in one LRU ordered by file access, so the
 *   configured capacity is shared across all playback sessions and survives
 *   app restarts.
 */
internal class PlaybackDiskCache(
    val rootDir: File,
    maxBytes: Long,
    val blockSize: Int = DEFAULT_BLOCK_SIZE,
) {
    private data class Entry(
        val path: String,
        val size: Long,
        var lastTouchedMs: Long,
    )

    private val lock = Any()
    private val keyHashCache = ConcurrentHashMap<String, String>()
    private val objectsDir = File(rootDir, "objects")
    private val blocksDir = File(rootDir, "blocks")
    private val tmpDir = File(rootDir, "tmp")
    private val usedBytes = AtomicLong(0L)
    private val fileCount = AtomicInteger(0)

    @Volatile
    private var maxBytesValue = maxBytes.coerceAtLeast(0L)

    /** accessOrder = true turns `entries[path]` reads into LRU touches. */
    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {}

    @Volatile
    var onChanged: (() -> Unit)? = null

    val maxBytes: Long
        get() = maxBytesValue

    init {
        rootDir.mkdirs()
        objectsDir.mkdirs()
        blocksDir.mkdirs()
        tmpDir.mkdirs()
        loadIndex()
    }

    fun usedBytes(): Long = usedBytes.get()

    fun fileCount(): Int = fileCount.get()

    fun snapshot(): PlaybackCacheStats = PlaybackCacheStats(
        usedBytes = usedBytes.get(),
        maxBytes = maxBytesValue,
        fileCount = fileCount.get(),
    )

    fun setMaxBytes(newMaxBytes: Long) {
        synchronized(lock) {
            maxBytesValue = newMaxBytes.coerceAtLeast(0L)
            trimLocked()
        }
        notifyChanged()
    }

    fun hasBlock(key: String, blockIndex: Long): Boolean =
        File(rootDir, blockRelativePath(key, blockIndex)).isFile

    fun readBlockFile(key: String, blockIndex: Long): File? {
        val file = File(rootDir, blockRelativePath(key, blockIndex))
        if (!file.isFile) return null
        touch(file)
        return file
    }

    fun writeBlock(key: String, blockIndex: Long, data: ByteArray, length: Int): Boolean {
        if (length <= 0 || length > data.size) return false
        if (length > maxBytesValue) return false
        val tmp = File(tmpDir, "block-${UUID.randomUUID()}.part")
        return try {
            FileOutputStream(tmp).use { out ->
                out.write(data, 0, length)
            }
            commitFile(blockRelativePath(key, blockIndex), tmp)
        } catch (_: Throwable) {
            runCatching { tmp.delete() }
            false
        }
    }

    fun hasObject(key: String): Boolean = File(rootDir, objectRelativePath(key)).isFile

    fun readObjectFile(key: String): File? {
        val file = File(rootDir, objectRelativePath(key))
        if (!file.isFile) return null
        touch(file)
        return file
    }

    fun readObjectBytes(key: String, maxLength: Int = 256 * 1024): ByteArray? {
        val file = readObjectFile(key) ?: return null
        if (file.length() > maxLength) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    fun writeObject(key: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > maxBytesValue) return false
        val tmp = File(tmpDir, "object-${UUID.randomUUID()}.part")
        return try {
            FileOutputStream(tmp).use { it.write(bytes) }
            commitFile(objectRelativePath(key), tmp)
        } catch (_: Throwable) {
            runCatching { tmp.delete() }
            false
        }
    }

    fun openObjectWriter(key: String): ObjectWriter? {
        if (maxBytesValue <= 0L) return null
        return try {
            tmpDir.mkdirs()
            val tmp = File(tmpDir, "stream-${UUID.randomUUID()}.part")
            ObjectWriter(key, tmp, BufferedOutputStream(FileOutputStream(tmp), 64 * 1024))
        } catch (_: Throwable) {
            null
        }
    }

    fun removeObject(key: String) {
        val file = File(rootDir, objectRelativePath(key))
        var removed = false
        synchronized(lock) {
            val entry = entries.remove(file.absolutePath)
            if (entry != null) {
                usedBytes.addAndGet(-entry.size)
                fileCount.decrementAndGet()
                removed = true
            }
            if (file.exists() && file.delete()) removed = true
        }
        if (removed) notifyChanged()
    }

    fun clearAll() {
        synchronized(lock) {
            for (path in entries.keys.toList()) {
                runCatching { File(path).delete() }
            }
            entries.clear()
            keyHashCache.clear()
            usedBytes.set(0L)
            fileCount.set(0)
            runCatching { tmpDir.listFiles()?.forEach { it.deleteRecursively() } }
            runCatching { objectsDir.listFiles()?.forEach { it.deleteRecursively() } }
            runCatching { blocksDir.listFiles()?.forEach { it.deleteRecursively() } }
            objectsDir.mkdirs()
            blocksDir.mkdirs()
            tmpDir.mkdirs()
        }
        notifyChanged()
    }

    private fun commitFile(relativePath: String, tmpFile: File): Boolean {
        var committed = false
        var changed = false
        synchronized(lock) {
            if (maxBytesValue <= 0L) {
                runCatching { tmpFile.delete() }
                return false
            }
            val size = tmpFile.length()
            if (size <= 0L || size > maxBytesValue) {
                runCatching { tmpFile.delete() }
                return false
            }
            val dest = File(rootDir, relativePath)
            dest.parentFile?.mkdirs()
            try {
                Files.move(
                    tmpFile.toPath(),
                    dest.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Throwable) {
                runCatching { tmpFile.delete() }
                return false
            }
            val now = System.currentTimeMillis()
            val old = entries.remove(dest.absolutePath)
            val oldSize = old?.size ?: 0L
            if (old == null) fileCount.incrementAndGet()
            usedBytes.addAndGet(size - oldSize)
            entries[dest.absolutePath] = Entry(dest.absolutePath, size, now)
            runCatching { dest.setLastModified(now) }
            trimLocked()
            committed = true
            changed = true
        }
        if (changed) notifyChanged()
        return committed
    }

    private fun touch(file: File) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val entry = entries[file.absolutePath] ?: return
            if (now - entry.lastTouchedMs >= TOUCH_INTERVAL_MS) {
                entry.lastTouchedMs = now
                runCatching { file.setLastModified(now) }
            }
        }
    }

    private fun trimLocked() {
        val iterator = entries.entries.iterator()
        while (usedBytes.get() > maxBytesValue && iterator.hasNext()) {
            val entry = iterator.next()
            val file = File(entry.key)
            if (file.exists() && !file.delete()) {
                // An open file on some filesystems cannot be unlinked yet.
                // Stop trimming this round instead of spinning forever.
                break
            }
            iterator.remove()
            usedBytes.addAndGet(-entry.value.size)
            fileCount.decrementAndGet()
        }
    }

    private fun loadIndex() {
        runCatching { tmpDir.listFiles()?.forEach { it.deleteRecursively() } }
        val files = mutableListOf<File>()
        listFilesRecursively(objectsDir, files)
        listFilesRecursively(blocksDir, files)
        val sorted = files
            .filter { it.isFile && it.length() > 0L }
            .sortedBy { it.lastModified() }
        synchronized(lock) {
            entries.clear()
            keyHashCache.clear()
            usedBytes.set(0L)
            fileCount.set(0)
            for (file in sorted) {
                val size = file.length()
                entries[file.absolutePath] = Entry(file.absolutePath, size, file.lastModified())
                usedBytes.addAndGet(size)
                fileCount.incrementAndGet()
            }
            trimLocked()
        }
    }

    private fun listFilesRecursively(dir: File, out: MutableList<File>) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) listFilesRecursively(child, out) else out += child
        }
    }

    private fun blockRelativePath(key: String, blockIndex: Long): String {
        val hash = cachedSha256(key)
        val indexText = blockIndex.toString().padStart(10, '0')
        return "blocks/${hash.substring(0, 2)}/$hash-$indexText.blk"
    }

    private fun objectRelativePath(key: String): String {
        val hash = cachedSha256(key)
        return "objects/${hash.substring(0, 2)}/$hash"
    }

    private fun cachedSha256(key: String): String {
        keyHashCache[key]?.let { return it }
        if (keyHashCache.size >= MAX_KEY_HASH_CACHE_ENTRIES) {
            keyHashCache.clear()
        }
        val hash = sha256(key)
        keyHashCache[key] = hash
        return hash
    }

    private fun notifyChanged() {
        runCatching { onChanged?.invoke() }
    }

    inner class ObjectWriter internal constructor(
        private val key: String,
        private val tmpFile: File,
        private val out: BufferedOutputStream,
    ) : Closeable {
        private var written = 0L
        private var finished = false

        fun write(buffer: ByteArray, offset: Int, length: Int) {
            check(!finished) { "ObjectWriter already finished" }
            if (length <= 0) return
            out.write(buffer, offset, length)
            written += length
        }

        fun commit(): Boolean {
            if (finished) return false
            finished = true
            runCatching { out.close() }
            if (written <= 0L) {
                runCatching { tmpFile.delete() }
                return false
            }
            return commitFile(objectRelativePath(key), tmpFile)
        }

        override fun close() {
            if (finished) return
            finished = true
            runCatching { out.close() }
            runCatching { tmpFile.delete() }
        }
    }

    companion object {
        const val DEFAULT_BLOCK_SIZE = 10 * 1024 * 1024
        private const val TOUCH_INTERVAL_MS = 1_000L
        private const val MAX_KEY_HASH_CACHE_ENTRIES = 1024
        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
        )

        private fun sha256(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
            val out = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val b = digest[i].toInt() and 0xFF
                out[i * 2] = HEX_CHARS[b ushr 4]
                out[i * 2 + 1] = HEX_CHARS[b and 0x0F]
            }
            return String(out)
        }
    }
}
