package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.data.remote.ServiceAuthorization
import com.qiaokes.fntv.spatial.data.repository.DemoCatalog
import com.qiaokes.fntv.spatial.data.repository.DemoLibrary
import com.qiaokes.fntv.spatial.ui.common.formatDurationLong
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

class DemoCatalogTest {
    @Test
    fun noProviderMeansNoAuthorization() {
        assumeFalse(ServiceAuthorization.configured)
        assertNull(ServiceAuthorization.header("/example", emptyMap(), null))
    }

    @Test
    fun featuredFilmIsSeparateFromActualViewingHistory() = runBlocking {
        val catalog = DemoCatalog()
        val id = catalog.featured.guid
        assertEquals(DemoLibrary.films.first().id, id)
        assertTrue(catalog.continueWatching().isEmpty())
        assertTrue(catalog.recordPosition(id, 7))
        assertEquals(7, catalog.continueWatching().single().tsSec)
        assertEquals(7, catalog.detail(id)!!.watchedTs)
        assertTrue(catalog.recordPosition(id, 24))
        assertTrue(catalog.continueWatching().isEmpty())
    }

    @Test
    fun everyLibraryImageAndDetailIsAvailableLocally() = runBlocking {
        val catalog = DemoCatalog()
        assertEquals(listOf(4, 2, 2, 0), catalog.libraries().map { it.count })
        for (library in catalog.libraries()) {
            val page = catalog.library(library.guid, page = 1)
            assertEquals(library.count, page.total)
            assertEquals(library.count, page.list.size)
            for (item in page.list) {
                assertEquals(item, catalog.detail(item.guid))
                assertEquals("24 秒", formatDurationLong(item.durationSec))
                assertTrue(File("src/main/assets", item.poster).isFile)
                assertTrue(File("src/main/assets", item.stillPath).isFile)
            }
        }
    }

    @Test
    fun searchPagingAndFavoritesStayWithinTheSampleCatalog() = runBlocking {
        val catalog = DemoCatalog()
        assertEquals(3, catalog.search("星").size)
        assertEquals(2, catalog.search("vr").size)
        assertEquals(listOf("星环漫游", "群星环绕"), catalog.search("星环").map { it.title })
        assertEquals("星环漫游", catalog.search("星环漫游").single().title)
        assertEquals("暮色航线", catalog.search("暮色").single().title)
        assertTrue(catalog.search("   ").isEmpty())
        assertTrue(catalog.library("demo:all", 3, 2, "sort_title", "ASC").list.isEmpty())
        assertTrue(catalog.library("unknown", 1).list.isEmpty())
        assertNull(catalog.detail("unknown"))
        assertFalse(catalog.setFavorite("unknown", true))
        assertFalse(catalog.recordPosition("unknown", 7))
        val id = catalog.search("SBS").single().guid
        assertTrue(catalog.setFavorite(id, true))
        assertTrue(catalog.setWatched(id, true))
        val selected = catalog.library("demo:favorites", 1).list.single()
        assertTrue(selected.isFavorite && selected.watched)
        assertEquals(id, selected.guid)
        assertTrue(catalog.setFavorite(id, false))
        assertTrue(catalog.library("demo:favorites", 1).list.isEmpty())
    }
}
