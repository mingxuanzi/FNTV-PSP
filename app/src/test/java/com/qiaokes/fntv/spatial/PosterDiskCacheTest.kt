package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.data.local.PosterDiskCache
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PosterDiskCacheTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun survivesRestartButIsolatesSessionsAndExpires() {
        val cache = PosterDiskCache(folder.root)
        val a = cache.fileFor("a", "/server/cover.jpg")
        val b = cache.fileFor("b", "/server/cover.jpg")
        assertNotEquals(a, b)
        assertFalse(a.name.contains("cover"))
        cache.write(a, byteArrayOf(42))
        val next = PosterDiskCache(folder.root)
        assertTrue(next.available(next.fileFor("a", "/server/cover.jpg")))
        assertFalse(next.available(b))
        assertTrue(a.setLastModified(1000L))
        assertFalse(next.available(a))
    }

    @Test
    fun replacementAndEvictionRespectSizeLimit() {
        val cache = PosterDiskCache(folder.root, maxBytes = 5)
        val a = cache.fileFor("a", "1")
        val b = cache.fileFor("a", "2")
        val c = cache.fileFor("a", "3")
        cache.write(a, ByteArray(4))
        cache.write(a, ByteArray(2))
        cache.write(b, ByteArray(3))
        assertEquals(2L, a.length())
        cache.write(c, ByteArray(6))
        assertFalse(c.exists())
        cache.write(c, ByteArray(2))
        assertFalse(a.exists())
        assertEquals(3L, b.length())
        assertEquals(2L, c.length())
        assertTrue(folder.root.listFiles()!!.all { it.extension == "img" })
    }
}
