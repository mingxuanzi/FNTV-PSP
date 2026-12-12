package com.qiaokes.fntv.spatial.ui.search

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.common.EmptyState
import com.qiaokes.fntv.spatial.ui.common.ErrorState
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.GlyphAction
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.common.LoadingState
import com.qiaokes.fntv.spatial.ui.common.MediaPosterCard
import com.qiaokes.fntv.spatial.ui.common.PageHorizontalPadding
import com.qiaokes.fntv.spatial.ui.common.ScreenTitle
import com.qiaokes.fntv.spatial.ui.theme.AppColors

@Composable
fun SearchRoute(onBack: () -> Unit, onOpenDetail: (String) -> Unit) {
    val viewModel: SearchViewModel = viewModel(
        key = "search-${AppGraph.posters?.namespace}",
        factory = SearchViewModel.Factory,
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    SearchScreen(
        state = state,
        offline = AppGraph.currentAccount() == null,
        onBack = onBack,
        onQueryChange = { viewModel.dispatch(SearchEvent.QueryChanged(it)) },
        onSubmit = { viewModel.dispatch(SearchEvent.Submit) },
        onClear = { viewModel.dispatch(SearchEvent.Clear) },
        onOpenDetail = onOpenDetail,
    )
}

@Composable
fun SearchScreen(
    state: SearchUiState,
    onBack: (() -> Unit)? = null,
    embedded: Boolean = false,
    offline: Boolean = false,
    onQueryChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onClear: () -> Unit,
    onOpenDetail: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize()) {
        if (!embedded) {
            ScreenTitle(
                title = "搜索",
                subtitle = "搜索电影、剧集、演员或文件名",
                onBack = onBack,
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = PageHorizontalPadding, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextField(
                value = state.query,
                onValueChange = onQueryChange,
                modifier = Modifier.weight(1f),
                placeholder = { Text(if (offline) "搜索样片名称、格式或文件名" else "搜索电影、剧集、演员或文件名") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
            )
            Spacer(Modifier.width(12.dp))
            Button(
                onClick = onSubmit,
                size = ButtonDefaults.Regular,
                enabled = !state.loading && state.query.isNotBlank(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AppColors.brandBlue,
                    contentColor = Color.White,
                ),
                leadingIcon = {
                    Glyph(Glyphs.Search, null, size = 18.dp, color = Color.White)
                },
            ) {
                Text("搜索", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
            if (state.searched || state.query.isNotBlank()) {
                Spacer(Modifier.width(8.dp))
                GlyphAction(Glyphs.Close, "清空搜索", onClear, size = 20)
            }
        }

        when {
            state.loading -> LoadingState("正在搜索媒体库…")
            state.error.isNotBlank() -> ErrorState(state.error, onRetry = onSubmit)
            state.searched && state.results.isEmpty() -> EmptyState(
                "没有找到相关内容",
                if (offline) "试试「星环」「暮色」或「VR」。" else "换一个关键词，或确认飞牛影视已完成媒体识别。",
            )
            state.results.isNotEmpty() -> {
                Text(
                    text = "找到 ${state.results.size} 条结果",
                    color = AppColors.textSecondary,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(horizontal = PageHorizontalPadding, vertical = 4.dp),
                )
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 182.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = PageHorizontalPadding,
                        end = PageHorizontalPadding,
                        top = 8.dp,
                        bottom = 32.dp,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    items(state.results, key = { it.guid }) { item ->
                        MediaPosterCard(
                            item = item,
                            onClick = { onOpenDetail(item.guid) },
                            modifier = Modifier.fillMaxWidth(),
                            posterHeight = null,
                        )
                    }
                }
            }
            offline -> EmptyState("搜索原创样片", "输入「星环」查找《星环漫游》，或输入「VR」查看两部全景短片。")
            else -> EmptyState("在私有影库中搜索", "输入标题、演员或文件名后点击搜索或按回车。")
        }
    }
}
