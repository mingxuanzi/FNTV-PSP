package com.qiaokes.fntv.spatial.data.local

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import okio.ByteString.Companion.encodeUtf8

/** Original encoded images, shared by all display sizes. Only used on IO workers. */
internal class PosterDiskCache(
    private val directory: File,
    private val maxBytes: Long = 128L * 1024 * 1024,
    private val maxAgeMs: Long = TimeUnit.DAYS.toMillis(3),
) {
    private var bytes = 0L
    private val entries by lazy {
        // Index once, oldest writes first. Reading must not extend an image's lifetime.
        val index = linkedMapOf<File, Long>()
        directory.listFiles()?.sortedBy { it.lastModified() }?.forEach { file ->
            if (file.extension == "tmp" || expired(file)) {
                file.delete()
            } else if (file.extension == "img") {
                val size = file.length()
                index[file] = size
                bytes += size
            }
        }
        index
    }

    fun fileFor(namespace: String, path: String): File {
        val key = "$namespace\u0000$path".encodeUtf8().sha256().hex()
        return File(directory, "$key.img")
    }

    fun available(file: File): Boolean = file.isFile && !expired(file)

    private fun expired(file: File): Boolean = System.currentTimeMillis() - file.lastModified() > maxAgeMs

    @Synchronized
    fun write(file: File, data: ByteArray) {
        if (data.isEmpty() || data.size > maxBytes) return
        directory.mkdirs()
        val index = entries
        val temp = File.createTempFile("poster", ".tmp", directory)
        try {
            temp.writeBytes(data)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            bytes -= index.remove(file) ?: 0L
            index[file] = data.size.toLong()
            bytes += data.size
            val iterator = index.iterator()
            while (bytes > maxBytes && iterator.hasNext()) {
                val (old, size) = iterator.next()
                if (old.delete() || !old.exists()) {
                    bytes -= size
                    iterator.remove()
                }
            }
        } finally {
            temp.delete()
        }
    }
}
