package com.qiaokes.fntv.spatial.ui.home.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.qiaokes.fntv.spatial.data.repository.PosterRequest
import com.qiaokes.fntv.spatial.domain.model.LibraryRow
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.common.POSTER_WIDTH
import com.qiaokes.fntv.spatial.ui.common.PageHorizontalPadding
import com.qiaokes.fntv.spatial.ui.home.firstPosters
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull

@Composable
internal fun HomeShelf(
    count: Int,
    key: (Int) -> String,
    imagePath: (Int) -> String,
    widthPx: Int = POSTER_WIDTH,
    spacing: Dp = 16.dp,
    next: LibraryRow? = null,
    card: @Composable (Int) -> Unit,
) {
    val state = rememberLazyListState()
    val loader = AppGraph.posters
    if (loader != null) {
        if (next != null && next.items.isNotEmpty()) {
            LaunchedEffect(loader, next) { loader.prefetch(next.firstPosters()) }
        }
        // Read scroll position outside composition. Only a new edge card changes the work.
        LaunchedEffect(loader, state, count, widthPx, imagePath) {
            snapshotFlow {
                if (state.isScrollInProgress) state.layoutInfo.visibleItemsInfo.lastOrNull()?.index else null
            }.filterNotNull().collectLatest { last ->
                val ahead = (last + 1 until minOf(count, last + 3)).map { PosterRequest(imagePath(it), widthPx) }
                loader.prefetch(ahead)
            }
        }
    }
    LazyRow(
        state = state,
        contentPadding = PaddingValues(horizontal = PageHorizontalPadding),
        horizontalArrangement = Arrangement.spacedBy(spacing),
    ) {
        items(count, key = key) { card(it) }
    }
}
