package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.data.repository.DemoCatalog
import com.qiaokes.fntv.spatial.data.repository.DemoLibrary
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoCatalogTest {
    @Test
    fun everyHomepageAndLibraryImageIsBundled() {
        val catalog = DemoCatalog()
        val history = catalog.continueWatching()
        assertEquals(DemoLibrary.films.map { it.id }, history.map { it.guid })
        assertTrue(history.all { it.tsSec == 0 })
        assertEquals(listOf(4, 2, 2), catalog.libraries.map { it.count })
        for (library in catalog.libraries) {
            val page = catalog.page(library.guid, 1, 42, "create_time", "DESC")
            assertEquals(library.count, page.total)
            assertEquals(library.count, page.list.size)
            for (item in page.list) {
                assertEquals(item, catalog.detail(item.guid))
                assertTrue(File("src/debug/assets", item.poster).isFile)
                assertTrue(File("src/debug/assets", item.stillPath).isFile)
            }
        }
    }

    @Test
    fun resultsAreRestrictedToKnownSampleIds() {
        val catalog = DemoCatalog()
        assertEquals(3, catalog.search("星").size)
        assertEquals(2, catalog.search("vr").size)
        assertEquals("星环漫游", catalog.search("SBS").single().title)
        assertTrue(catalog.search("   ").isEmpty())
        assertTrue(catalog.page("demo:all", 3, 2, "sort_title", "ASC").list.isEmpty())
        assertTrue(catalog.page("unknown", 1, 2, "sort_title", "ASC").list.isEmpty())
        assertNull(catalog.detail("unknown"))
        assertFalse(catalog.setFavorite("unknown", true))
        assertFalse(catalog.recordPosition("unknown", 7))
    }

    @Test
    fun progressAndMarksStayInThisCatalog() {
        val id = DemoLibrary.films.first().id
        val catalog = DemoCatalog()
        assertTrue(catalog.recordPosition(id, 7))
        assertTrue(catalog.setFavorite(id, true))
        assertTrue(catalog.setWatched(id, true))
        assertEquals(7, catalog.continueWatching().first().tsSec)
        assertTrue(catalog.detail(id)!!.isFavorite)
        assertTrue(catalog.detail(id)!!.watched)
        assertFalse(DemoCatalog().detail(id)!!.isFavorite)
        assertEquals(0, DemoCatalog().continueWatching().first().tsSec)
        catalog.recordPosition(id, 24)
        assertEquals(0, catalog.continueWatching().first().tsSec)
    }
}
