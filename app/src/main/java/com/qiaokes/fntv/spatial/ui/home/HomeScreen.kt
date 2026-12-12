package com.qiaokes.fntv.spatial.ui.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.foundation.vibrant.Vibrant
import com.pico.spatial.ui.foundation.vibrant.withVibrant
import com.pico.spatial.ui.graphics.Vibrant
import com.qiaokes.fntv.spatial.domain.model.MediaLibrary
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.domain.model.PlayListItem
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.common.BACKDROP_WIDTH
import com.qiaokes.fntv.spatial.ui.common.EmptyState
import com.qiaokes.fntv.spatial.ui.common.ErrorState
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.common.LoadingState
import com.qiaokes.fntv.spatial.ui.common.MediaPosterCard
import com.qiaokes.fntv.spatial.ui.common.PageHorizontalPadding
import com.qiaokes.fntv.spatial.ui.common.Pill
import com.qiaokes.fntv.spatial.ui.common.PosterImage
import com.qiaokes.fntv.spatial.ui.common.STILL_WIDTH
import com.qiaokes.fntv.spatial.ui.common.SectionHeader
import com.qiaokes.fntv.spatial.ui.common.formatDuration
import com.qiaokes.fntv.spatial.ui.common.progressFraction
import com.qiaokes.fntv.spatial.ui.home.components.HomeHeader
import com.qiaokes.fntv.spatial.ui.home.components.HomeShelf
import com.qiaokes.fntv.spatial.ui.library.LibraryEvent
import com.qiaokes.fntv.spatial.ui.library.LibraryScreen
import com.qiaokes.fntv.spatial.ui.library.LibraryViewModel
import com.qiaokes.fntv.spatial.ui.search.SearchEvent
import com.qiaokes.fntv.spatial.ui.search.SearchScreen
import com.qiaokes.fntv.spatial.ui.search.SearchViewModel
import com.qiaokes.fntv.spatial.ui.theme.AppColors

enum class HomeTab(val label: String) {
    RECOMMENDED("推荐"),
    LIBRARY("媒体库"),
    SEARCH("搜索"),
}

internal val PillContainerShape = RoundedCornerShape(50)
private val HeroShape = RoundedCornerShape(22.dp)
private val ContinueCardShape = RoundedCornerShape(16.dp)
private val ContinueImageShape = RoundedCornerShape(12.dp)
private val HeroPosterShape = RoundedCornerShape(14.dp)
private val HeroScrim = Brush.horizontalGradient(
    listOf(Color(0xE80B0F16), Color(0xB30B0F16), Color(0x400B0F16)),
)
private val ContinueScrim = Brush.verticalGradient(
    listOf(Color.Transparent, Color.Transparent, Color(0xE6070B12)),
)

@Composable
fun HomeRoute(
    selectedTab: HomeTab,
    onTabSelected: (HomeTab) -> Unit,
    selectedLibraryGuid: String,
    onSelectLibrary: (String) -> Unit,
    onOpenDetail: (String) -> Unit,
    onOpenDirectory: (String, String, String) -> Unit,
    onPlayContinue: (PlayListItem) -> Unit,
    onLogout: () -> Unit,
) {
    val viewModel: HomeViewModel = viewModel(
        key = "home-${AppGraph.posters?.namespace}",
        factory = HomeViewModel.Factory,
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    HomeScreen(
        state = state,
        selectedTab = selectedTab,
        onTabSelected = onTabSelected,
        selectedLibraryGuid = selectedLibraryGuid,
        onSelectLibrary = onSelectLibrary,
        onRefresh = { viewModel.dispatch(HomeEvent.Refresh) },
        onLogout = { viewModel.dispatch(HomeEvent.Logout); onLogout() },
        onOpenDetail = onOpenDetail,
        onOpenDirectory = onOpenDirectory,
        onPlayContinue = onPlayContinue,
    )
}

@Composable
fun HomeScreen(
    state: HomeUiState,
    selectedTab: HomeTab,
    onTabSelected: (HomeTab) -> Unit,
    selectedLibraryGuid: String,
    onSelectLibrary: (String) -> Unit,
    onRefresh: () -> Unit,
    onLogout: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onOpenDirectory: (String, String, String) -> Unit,
    onPlayContinue: (PlayListItem) -> Unit,
) {
    val recommendedListState = rememberLazyListState()
    Column(Modifier.fillMaxSize()) {
        HomeHeader(
            selectedTab = selectedTab,
            onTabSelected = onTabSelected,
            refreshing = state.refreshing,
            account = state.account,
            onRefresh = onRefresh,
            onLogout = onLogout,
        )

        AnimatedContent(
            targetState = selectedTab,
            transitionSpec = {
                val direction = if (targetState.ordinal > initialState.ordinal) 1 else -1
                (slideInHorizontally(tween(240)) { it / 12 * direction } + fadeIn(tween(200))) togetherWith
                    (slideOutHorizontally(tween(180)) { -it / 12 * direction } + fadeOut(tween(150)))
            },
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            label = "home-tab",
        ) { tab ->
            when (tab) {
                HomeTab.RECOMMENDED -> RecommendedTab(
                    state = state,
                    listState = recommendedListState,
                    onRefresh = onRefresh,
                    onOpenDetail = onOpenDetail,
                    onOpenDirectory = onOpenDirectory,
                    onPlayContinue = onPlayContinue,
                    onOpenLibrary = { guid, _ ->
                        onSelectLibrary(guid)
                        onTabSelected(HomeTab.LIBRARY)
                    },
                )
                HomeTab.LIBRARY -> LibrariesTab(
                    state = state,
                    selectedLibraryGuid = selectedLibraryGuid,
                    onSelectLibrary = onSelectLibrary,
                    onRefresh = onRefresh,
                    onOpenDetail = onOpenDetail,
                    onOpenDirectory = onOpenDirectory,
                )
                HomeTab.SEARCH -> SearchTab(onOpenDetail = onOpenDetail, offline = state.account.offline)
            }
        }
    }
}

@Composable
private fun RecommendedTab(
    state: HomeUiState,
    listState: LazyListState,
    onRefresh: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onOpenDirectory: (String, String, String) -> Unit,
    onPlayContinue: (PlayListItem) -> Unit,
    onOpenLibrary: (String, String) -> Unit,
) {
    when {
        state.loading && !state.hasFeed -> LoadingState(if (state.account.offline) "正在加载原创样片…" else "正在连接飞牛影视…")
        state.error.isNotBlank() && !state.hasFeed -> ErrorState(state.error, onRetry = onRefresh)
        !state.hasFeed -> EmptyState(
            "媒体库是空的",
            "请先在飞牛影视网页端添加媒体库并完成扫描。",
        )
        else -> LazyColumn(
            Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(bottom = 40.dp),
        ) {
            val history = state.continueWatching
            val hero = history.firstOrNull() ?: state.featured
            if (hero != null) {
                item(key = "hero", contentType = "hero") {
                    HeroBanner(
                        item = hero,
                        featured = history.isEmpty(),
                        onPlay = { onPlayContinue(hero) },
                        onOpenDetail = {
                            val detailGuid = if (hero.type == MediaType.EPISODE && hero.parentGuid.isNotBlank()) {
                                hero.parentGuid
                            } else {
                                hero.guid
                            }
                            onOpenDetail(detailGuid)
                        },
                    )
                }
            }
            if (history.size > 1) {
                item(key = "continue-header", contentType = "header") {
                    SectionHeader(
                        title = "继续观看",
                        subtitle = "从上次离开的地方继续",
                    )
                }
                item(key = "continue-row", contentType = "continue") {
                    HomeShelf(
                        count = history.size - 1,
                        key = { history[it + 1].guid },
                        imagePath = { history[it + 1].thumbnail },
                        widthPx = STILL_WIDTH,
                        spacing = 18.dp,
                    ) { index ->
                        val item = history[index + 1]
                        ContinueCard(item) { onPlayContinue(item) }
                    }
                }
            }

            state.libraries.forEachIndexed { index, row ->
                if (row.items.isNotEmpty()) {
                    val next = state.libraries.getOrNull(index + 1)
                    item(key = "header-${row.library.guid}", contentType = "header") {
                        SectionHeader(
                            title = row.library.title.ifBlank { "媒体库" },
                            subtitle = row.library.category,
                            onMore = { onOpenLibrary(row.library.guid, row.library.title) },
                        )
                    }
                    item(key = "row-${row.library.guid}", contentType = "posters") {
                        HomeShelf(
                            count = row.items.size,
                            key = { row.items[it].guid },
                            imagePath = { row.items[it].poster },
                            next = next,
                        ) { cardIndex ->
                            val item = row.items[cardIndex]
                            MediaPosterCard(
                                item = item,
                                onClick = {
                                    if (item.type == MediaType.DIRECTORY) {
                                        onOpenDirectory(item.guid, item.title, item.ancestorGuid)
                                    } else {
                                        onOpenDetail(item.guid)
                                    }
                                },
                            )
                        }
                    }
                } else if (row.error.isNotBlank()) {
                    item(key = "error-${row.library.guid}", contentType = "error") {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PageHorizontalPadding, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "${row.library.title}：${row.error}",
                                color = AppColors.danger,
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
            }

            item(key = "footer", contentType = "footer") {
                Spacer(Modifier.height(28.dp))
                Text(
                    text = androidx.compose.ui.res.stringResource(com.qiaokes.fntv.spatial.R.string.client_credit),
                    color = AppColors.textTertiary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = PageHorizontalPadding),
                )
            }
        }
    }
}

@Composable
private fun LibrariesTab(
    state: HomeUiState,
    selectedLibraryGuid: String,
    onSelectLibrary: (String) -> Unit,
    onRefresh: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onOpenDirectory: (String, String, String) -> Unit,
) {
    val libraries = remember(state.libraries) { state.libraries.map { it.library } }
    when {
        state.loading && libraries.isEmpty() -> LoadingState("正在加载媒体库…")
        state.error.isNotBlank() && libraries.isEmpty() -> ErrorState(state.error, onRetry = onRefresh)
        libraries.isEmpty() -> EmptyState("媒体库是空的", "请先在飞牛影视网页端添加媒体库并完成扫描。")
        else -> {
            val active = libraries.firstOrNull { it.guid == selectedLibraryGuid } ?: libraries.first()
            LaunchedEffect(active.guid) {
                if (selectedLibraryGuid != active.guid) onSelectLibrary(active.guid)
            }
            Column(Modifier.fillMaxSize()) {
                LibrarySelector(
                    libraries = libraries,
                    selectedGuid = active.guid,
                    onSelect = onSelectLibrary,
                )
                val libraryViewModel: LibraryViewModel = viewModel(
                    key = "home-library-${AppGraph.posters?.namespace}-${active.guid}",
                    factory = LibraryViewModel.factory(active.guid, active.title),
                )
                val libraryState by libraryViewModel.state.collectAsStateWithLifecycle()
                LibraryScreen(
                    state = libraryState,
                    embedded = true,
                    onRefresh = { libraryViewModel.dispatch(LibraryEvent.Refresh) },
                    onPrevious = { libraryViewModel.dispatch(LibraryEvent.PreviousPage) },
                    onNext = { libraryViewModel.dispatch(LibraryEvent.NextPage) },
                    onSort = { libraryViewModel.dispatch(LibraryEvent.SortBy(it)) },
                    onToggleOrder = { libraryViewModel.dispatch(LibraryEvent.ToggleOrder) },
                    onOpenItem = { item ->
                        if (item.type == MediaType.DIRECTORY) {
                            onOpenDirectory(item.guid, item.title, item.ancestorGuid)
                        } else {
                            onOpenDetail(item.guid)
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun LibrarySelector(
    libraries: List<MediaLibrary>,
    selectedGuid: String,
    onSelect: (String) -> Unit,
) {
    LazyRow(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = PageHorizontalPadding, end = PageHorizontalPadding, top = 6.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(libraries, key = { it.guid }) { library ->
            val selected = library.guid == selectedGuid
            val contentColor by animateColorAsState(
                if (selected) Color.White else AppColors.textPrimary,
                tween(180),
                label = "library-chip-fg",
            )
            Box(
                Modifier
                    .clip(PillContainerShape)
                    .background(
                        if (selected) AppColors.brandBlue else Color.Vibrant.withVibrant(Vibrant.Light),
                    )
                    .border(
                        1.dp,
                        if (selected) Color.Transparent else AppColors.border,
                        PillContainerShape,
                    )
                    .spatialHoverEffect()
                    .clickable { onSelect(library.guid) }
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            ) {
                Text(
                    text = library.title.ifBlank { "媒体库" },
                    color = contentColor,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                )
            }
        }
    }
}

@Composable
private fun SearchTab(onOpenDetail: (String) -> Unit, offline: Boolean) {
    val viewModel: SearchViewModel = viewModel(
        key = "search-${AppGraph.posters?.namespace}",
        factory = SearchViewModel.Factory,
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    SearchScreen(
        state = state,
        embedded = true,
        offline = offline,
        onQueryChange = { viewModel.dispatch(SearchEvent.QueryChanged(it)) },
        onSubmit = { viewModel.dispatch(SearchEvent.Submit) },
        onClear = { viewModel.dispatch(SearchEvent.Clear) },
        onOpenDetail = onOpenDetail,
    )
}

@Composable
private fun HeroBanner(
    item: PlayListItem,
    featured: Boolean,
    onPlay: () -> Unit,
    onOpenDetail: () -> Unit,
) {
    val backdrop = item.thumbnail
    val progress = progressFraction(item.tsSec * 1000L, item.durationSec * 1000L)
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = PageHorizontalPadding, vertical = 8.dp)
            .height(330.dp)
            .clip(HeroShape)
            .spatialHoverEffect()
            .clickable(onClick = onPlay),
    ) {
        PosterImage(
            path = backdrop,
            title = item.title,
            modifier = Modifier.fillMaxSize().drawWithContent {
                drawContent()
                drawRect(HeroScrim)
            },
            showTitleFallback = false,
            targetWidthPx = BACKDROP_WIDTH,
        )
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 32.dp, vertical = 26.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(26.dp),
        ) {
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.Bottom,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Pill(if (featured) "原创样片" else "继续观看", AppColors.brandCyan, solidDark = true)
                    if (item.durationSec > 0) {
                        Pill(formatDuration(item.durationSec), AppColors.brandBlueLight, solidDark = true)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    text = item.tvTitle.ifBlank { item.title },
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 34.sp,
                    lineHeight = 42.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (item.type == MediaType.EPISODE) {
                        listOf(
                            item.title,
                            item.seasonNumber.takeIf { it > 0 }?.let { "第 $it 季" }.orEmpty(),
                            item.episodeNumber.takeIf { it > 0 }?.let { "第 $it 集" }.orEmpty(),
                        ).filter { it.isNotBlank() }.joinToString(" · ")
                    } else {
                        item.ancestorName.ifBlank { "电影" }
                    },
                    color = Color.White.copy(alpha = 0.82f),
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.overview.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = item.overview,
                        color = Color.White.copy(alpha = 0.70f),
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = onPlay,
                        size = ButtonDefaults.Regular,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White,
                            contentColor = AppColors.brandBlue,
                        ),
                        leadingIcon = {
                            Glyph(Glyphs.Play, null, size = 17.dp, color = AppColors.brandBlue)
                        },
                    ) {
                        Text(if (featured) "播放" else "继续播放", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Button(
                        onClick = onOpenDetail,
                        size = ButtonDefaults.Regular,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White.copy(alpha = 0.22f),
                            contentColor = Color.White,
                        ),
                    ) {
                        Text("查看详情", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
            if (item.poster.isNotBlank() && item.stillPath.isNotBlank()) {
                PosterImage(
                    path = item.poster,
                    title = item.title,
                    modifier = Modifier
                        .width(156.dp)
                        .height(234.dp)
                        .clip(HeroPosterShape),
                )
            }
        }
        // Bottom progress indicator across the hero
        if (progress > 0f) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(4.dp)
                    .background(Color.White.copy(alpha = 0.20f)),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(progress)
                        .height(4.dp)
                        .background(AppColors.brandCyan),
                )
            }
        }
    }
}

@Composable
private fun ContinueCard(item: PlayListItem, onClick: () -> Unit) {
    val thumb = item.thumbnail
    Column(
        Modifier
            .width(340.dp)
            .clip(ContinueCardShape)
            .background(Color.Vibrant.withVibrant(Vibrant.Light))
            .border(1.dp, AppColors.border, ContinueCardShape)
            .spatialHoverEffect()
            .clickable(onClick = onClick)
            .padding(10.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(186.dp)
                .clip(ContinueImageShape),
        ) {
            PosterImage(
                path = thumb,
                title = item.title,
                modifier = Modifier.fillMaxSize().drawWithContent {
                    drawContent()
                    drawRect(ContinueScrim)
                },
                showTitleFallback = false,
                targetWidthPx = STILL_WIDTH,
            )
            Row(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (item.type == MediaType.EPISODE) {
                    Pill("剧集", AppColors.brandCyan, solidDark = true)
                }
                val duration = item.durationSec
                if (duration > 0) {
                    Pill(formatDuration(duration), AppColors.brandBlueLight, solidDark = true)
                }
            }
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(4.dp)
                    .background(Color.White.copy(alpha = 0.22f)),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(progressFraction(item.tsSec * 1000L, item.durationSec * 1000L))
                        .height(4.dp)
                        .background(AppColors.brandCyan),
                )
            }
            Box(
                Modifier
                    .align(Alignment.Center)
                    .size(54.dp)
                    .background(Color.Black.copy(alpha = 0.50f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Glyph(Glyphs.Play, "继续播放", size = 24.dp, color = Color.White)
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = item.tvTitle.ifBlank { item.title },
            color = AppColors.textPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = if (item.type == MediaType.EPISODE) {
                listOf(
                    item.title,
                    item.seasonNumber.takeIf { it > 0 }?.let { "第 $it 季" }.orEmpty(),
                    item.episodeNumber.takeIf { it > 0 }?.let { "第 $it 集" }.orEmpty(),
                ).filter { it.isNotBlank() }.joinToString(" · ")
            } else {
                "电影"
            },
            color = AppColors.textSecondary,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
