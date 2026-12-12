package com.qiaokes.fntv.spatial.ui.home

import com.qiaokes.fntv.spatial.data.repository.PosterRequest
import com.qiaokes.fntv.spatial.domain.model.LibraryRow
import com.qiaokes.fntv.spatial.domain.model.PlayListItem
import com.qiaokes.fntv.spatial.ui.common.BACKDROP_WIDTH
import com.qiaokes.fntv.spatial.ui.common.POSTER_WIDTH
import com.qiaokes.fntv.spatial.ui.common.STILL_WIDTH

internal val PlayListItem.thumbnail get() = stillPath.ifBlank { poster }

// Match the actual 1584dp home viewport. The rest of each shelf stays demand-loaded.
internal fun List<PlayListItem>.firstImages(): List<PosterRequest> {
    val hero = firstOrNull() ?: return emptyList()
    val visible = subList(1, minOf(size, 6))
    return buildList {
        add(PosterRequest(hero.thumbnail, BACKDROP_WIDTH))
        if (hero.stillPath.isNotBlank()) add(PosterRequest(hero.poster, POSTER_WIDTH))
        for (item in visible) {
            add(PosterRequest(item.thumbnail, STILL_WIDTH))
        }
    }.filter { it.path.isNotBlank() }.distinct()
}

internal fun LibraryRow.firstPosters(): List<PosterRequest> =
    items.take(9).map { PosterRequest(it.poster, POSTER_WIDTH) }.filter { it.path.isNotBlank() }.distinct()
