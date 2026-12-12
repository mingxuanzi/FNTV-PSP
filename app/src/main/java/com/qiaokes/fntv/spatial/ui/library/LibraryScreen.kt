package com.qiaokes.fntv.spatial.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.vibrant.Vibrant
import com.pico.spatial.ui.foundation.vibrant.withVibrant
import com.pico.spatial.ui.graphics.Vibrant
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.common.EmptyState
import com.qiaokes.fntv.spatial.ui.common.ErrorState
import com.qiaokes.fntv.spatial.ui.common.LoadingState
import com.qiaokes.fntv.spatial.ui.common.MediaPosterCard
import com.qiaokes.fntv.spatial.ui.common.PageHorizontalPadding
import com.qiaokes.fntv.spatial.ui.common.ScreenTitle
import com.qiaokes.fntv.spatial.ui.library.components.SortControlsRow
import com.qiaokes.fntv.spatial.ui.theme.AppColors

@Composable
fun LibraryRoute(
    guid: String,
    title: String,
    ancestorGuid: String = "",
    isFolder: Boolean = false,
    onBack: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onOpenLibrary: (String, String, String) -> Unit,
) {
    val viewModel: LibraryViewModel = viewModel(
        key = "library-${AppGraph.posters?.namespace}-$guid",
        factory = LibraryViewModel.factory(guid, title, ancestorGuid, isFolder),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    LibraryScreen(
        state = state,
        onBack = onBack,
        onRefresh = { viewModel.dispatch(LibraryEvent.Refresh) },
        onPrevious = { viewModel.dispatch(LibraryEvent.PreviousPage) },
        onNext = { viewModel.dispatch(LibraryEvent.NextPage) },
        onSort = { viewModel.dispatch(LibraryEvent.SortBy(it)) },
        onToggleOrder = { viewModel.dispatch(LibraryEvent.ToggleOrder) },
        onOpenItem = { item ->
            if (item.type == MediaType.DIRECTORY) {
                onOpenLibrary(
                    item.guid,
                    item.title,
                    item.ancestorGuid.ifBlank { ancestorGuid.ifBlank { guid } },
                )
            } else {
                onOpenDetail(item.guid)
            }
        },
    )
}

@Composable
fun LibraryScreen(
    state: LibraryUiState,
    onBack: (() -> Unit)? = null,
    embedded: Boolean = false,
    onRefresh: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSort: (String) -> Unit,
    onToggleOrder: () -> Unit,
    onOpenItem: (MediaItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize()) {
        if (embedded) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PageHorizontalPadding, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = if (state.total > 0) {
                        "共 ${state.total} 项 · 第 ${state.page}/${state.pageCount} 页"
                    } else {
                        "媒体库内容"
                    },
                    color = AppColors.textSecondary,
                    fontSize = 14.sp,
                    modifier = Modifier.weight(1f),
                )
                SortControlsRow(state.sortColumn, state.sortType, onSort, onToggleOrder, onRefresh, state.guid.startsWith("demo:"))
            }
        } else {
            ScreenTitle(
                title = state.title.ifBlank { "媒体库" },
                subtitle = if (state.total > 0) "共 ${state.total} 项 · 第 ${state.page}/${state.pageCount} 页" else "",
                onBack = onBack,
            ) {
                SortControlsRow(state.sortColumn, state.sortType, onSort, onToggleOrder, onRefresh, state.guid.startsWith("demo:"))
            }
        }

        when {
            state.loading -> LoadingState()
            state.error.isNotBlank() -> ErrorState(state.error, onRetry = onRefresh)
            state.items.isEmpty() && state.guid == "demo:favorites" ->
                EmptyState("还没有收藏的样片", "打开样片详情，点「收藏」即可添加。")
            state.items.isEmpty() -> EmptyState("这里还没有内容", "请在飞牛影视网页端扫描或添加媒体。")
            else -> {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 182.dp),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(
                        start = PageHorizontalPadding,
                        end = PageHorizontalPadding,
                        top = 8.dp,
                        bottom = 16.dp,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    items(state.items, key = { it.guid }) { item ->
                        MediaPosterCard(
                            item = item,
                            onClick = { onOpenItem(item) },
                            modifier = Modifier.fillMaxWidth(),
                            posterHeight = null,
                        )
                    }
                }
                if (state.pageCount > 1) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PageHorizontalPadding, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Button(
                            onClick = onPrevious,
                            enabled = state.hasPrevious,
                            size = ButtonDefaults.Regular,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AppColors.surfaceElevated,
                                contentColor = AppColors.textPrimary,
                            ),
                        ) { Text("上一页", fontSize = 14.sp) }
                        Spacer(Modifier.width(14.dp))
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.Vibrant.withVibrant(Vibrant.Light))
                                .border(1.dp, AppColors.border, RoundedCornerShape(14.dp))
                                .padding(horizontal = 20.dp, vertical = 11.dp),
                        ) {
                            Text(
                                text = "${state.page} / ${state.pageCount}",
                                color = AppColors.textPrimary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 15.sp,
                            )
                        }
                        Spacer(Modifier.width(14.dp))
                        Button(
                            onClick = onNext,
                            enabled = state.hasNext,
                            size = ButtonDefaults.Regular,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AppColors.surfaceElevated,
                                contentColor = AppColors.textPrimary,
                            ),
                        ) { Text("下一页", fontSize = 14.sp) }
                    }
                }
            }
        }
    }
}
