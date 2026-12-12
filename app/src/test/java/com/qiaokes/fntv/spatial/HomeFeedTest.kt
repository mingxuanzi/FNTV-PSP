package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.data.repository.PosterRequest
import com.qiaokes.fntv.spatial.domain.model.LibraryRow
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaLibrary
import com.qiaokes.fntv.spatial.domain.model.PlayListItem
import com.qiaokes.fntv.spatial.domain.usecase.loadPreviews
import com.qiaokes.fntv.spatial.domain.usecase.retainRows
import com.qiaokes.fntv.spatial.ui.common.BACKDROP_WIDTH
import com.qiaokes.fntv.spatial.ui.common.POSTER_WIDTH
import com.qiaokes.fntv.spatial.ui.common.STILL_WIDTH
import com.qiaokes.fntv.spatial.ui.home.HomeUiState
import com.qiaokes.fntv.spatial.ui.home.firstImages
import com.qiaokes.fntv.spatial.ui.home.firstPosters
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class HomeFeedTest {
    private val libraries = List(10) { MediaLibrary("$it", "Library $it") }

    @Test
    fun prefetchIsLimitedToVisibleCardsAndUsesMatchingSizes() {
        val hero = PlayListItem("a", "Hero", poster = "cover", stillPath = "backdrop")
        val history = listOf(hero) + List(15) { PlayListItem("$it", "Film", poster = "p$it") }
        assertEquals(
            listOf(PosterRequest("backdrop", BACKDROP_WIDTH), PosterRequest("cover", POSTER_WIDTH)) +
                List(5) { PosterRequest("p$it", STILL_WIDTH) },
            history.firstImages(),
        )
        assertEquals(
            listOf(PosterRequest("cover", BACKDROP_WIDTH)),
            listOf(hero.copy(stillPath = "")).firstImages(),
        )
        val row = LibraryRow(libraries.first(), List(16) { MediaItem("$it", "", poster = "$it") })
        assertEquals(List(9) { PosterRequest("$it", POSTER_WIDTH) }, row.firstPosters())
        assertFalse(HomeUiState(libraries = libraries.retainRows(emptyList())).hasFeed)
        assertTrue(HomeUiState(continueWatching = history).hasFeed)
    }

    @Test
    fun slowSecondLibraryDoesNotDelayFirstOrReorderRows() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val first = CompletableDeferred<List<LibraryRow>>()
        val calls = mutableSetOf<String>()
        var latest = emptyList<LibraryRow>()
        val job = launch {
            loadPreviews(libraries.retainRows(emptyList()), fetch = {
                calls += it.guid
                if (it.guid == "1") release.await()
                listOf(MediaItem(it.guid, it.title))
            }) {
                latest = it
                first.complete(it)
            }
        }
        val initial = withTimeout(2000) { first.await() }
        assertEquals("0", initial.first().items.single().guid)
        assertTrue(initial.drop(1).all { it.items.isEmpty() })
        release.complete(Unit)
        job.join()
        assertEquals(libraries, latest.map { it.library })
        assertEquals(libraries.take(8).map { it.guid }.toSet(), calls)
        assertTrue(latest.take(8).all { it.items.single().guid == it.library.guid })
        assertTrue(initial[1].items.isEmpty())
    }

    @Test
    fun refreshKeepsMatchingRowsAndReplacesThemOnSuccess() = runBlocking {
        val existing = LibraryRow(libraries[1], listOf(MediaItem("old", "Old")))
        val rows = libraries.take(2).retainRows(listOf(existing))
        assertSame(existing.items, rows[1].items)
        var latest = rows
        loadPreviews(rows, fetch = { error("offline") }) { latest = it }
        assertEquals("offline", latest.first().error)
        assertSame(existing.items, latest[1].items)
        loadPreviews(latest, fetch = { emptyList() }) { latest = it }
        assertTrue(latest.all { it.items.isEmpty() && it.error.isEmpty() })
    }
}
