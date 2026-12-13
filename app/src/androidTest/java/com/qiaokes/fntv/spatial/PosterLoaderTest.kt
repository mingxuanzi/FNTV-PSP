package com.qiaokes.fntv.spatial

import android.graphics.Bitmap
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qiaokes.fntv.spatial.data.local.PosterDiskCache
import com.qiaokes.fntv.spatial.data.repository.PosterLoader
import com.qiaokes.fntv.spatial.data.repository.PosterRequest
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PosterLoaderTest {
    @get:Rule val folder = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    private fun cover(): ByteArray {
        val original = Bitmap.createBitmap(1000, 1500, Bitmap.Config.ARGB_8888)
        original.eraseColor(0xff496891.toInt())
        val out = ByteArrayOutputStream()
        assertTrue(original.compress(Bitmap.CompressFormat.JPEG, 90, out))
        original.recycle()
        return out.toByteArray()
    }

    @Test
    fun prefetchAndVisibleRequestsShareWorkAndUseDiskAfterRestart() = runBlocking {
        val bytes = cover()
        val downloads = AtomicInteger()
        fun loader() = PosterLoader(PosterDiskCache(folder.root), "test") {
            downloads.incrementAndGet()
            Thread.sleep(60) // Fixed simulated network delay, independent of the user's NAS.
            bytes
        }
        val cold = loader()
        val requests = List(9) { PosterRequest("cover-$it", 400) }
        val coldMs = measureTimeMillis {
            val prefetch = async { cold.prefetch(requests, firstScreen = true) }
            requests.map { async { cold.load(it) } }.awaitAll()
            prefetch.await()
        }
        assertEquals(9, downloads.get())
        val warm = loader()
        val warmMs = measureTimeMillis { warm.prefetch(requests, firstScreen = true) }
        for (request in requests) {
            val bitmap = requireNotNull(warm.cached(request))
            assertEquals(400, bitmap.width)
            assertEquals(600, bitmap.height)
            assertSame(bitmap, warm.load(request))
        }
        assertEquals(200, warm.load(PosterRequest("cover-0", 200))?.width)
        assertEquals(9, downloads.get())
        Log.i("PosterLoaderTest", "9 covers / simulated 60ms fetch: cold=${coldMs}ms disk=${warmMs}ms")
        Unit
    }

    @Test
    fun corruptFileAndTransientFailureCanRecover() = runBlocking {
        val disk = PosterDiskCache(folder.root)
        val file = disk.fileFor("test", "cover")
        disk.write(file, byteArrayOf(0, 1, 2))
        val bytes = cover()
        var attempt = 0
        val loader = PosterLoader(disk, "test") { if (++attempt == 1) null else bytes }
        val request = PosterRequest("cover", 400)
        assertNull(loader.load(request))
        assertNotNull(loader.load(request))
        assertArrayEquals(bytes, file.readBytes())
    }
}
