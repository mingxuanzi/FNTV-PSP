package com.qiaokes.fntv.spatial.ui.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.Text
import com.qiaokes.fntv.spatial.domain.model.MediaSourceOption
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.ui.common.BACKDROP_WIDTH
import com.qiaokes.fntv.spatial.ui.common.ErrorState
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.common.LoadingState
import com.qiaokes.fntv.spatial.ui.common.MetricChip
import com.qiaokes.fntv.spatial.ui.common.PageHorizontalPadding
import com.qiaokes.fntv.spatial.ui.common.Pill
import com.qiaokes.fntv.spatial.ui.common.PosterImage
import com.qiaokes.fntv.spatial.ui.common.ScreenTitle
import com.qiaokes.fntv.spatial.ui.common.formatBitrate
import com.qiaokes.fntv.spatial.ui.common.formatDurationLong
import com.qiaokes.fntv.spatial.ui.common.formatFileSize
import com.qiaokes.fntv.spatial.ui.common.formatRating
import com.qiaokes.fntv.spatial.ui.common.formatYear
import com.qiaokes.fntv.spatial.ui.detail.components.EpisodeCard
import com.qiaokes.fntv.spatial.ui.theme.AppColors

private val DetailHeroScrim = Brush.verticalGradient(
    listOf(
        Color(0x550B0F16),
        Color(0xB30B0F16),
        Color(0xF00B0F16),
    ),
)

@Composable
fun DetailRoute(
    guid: String,
    onBack: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onPlay: (String, Int) -> Unit,
) {
    val viewModel: DetailViewModel = viewModel(
        key = "detail-$guid",
        factory = DetailViewModel.factory(guid),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    DetailScreen(
        state = state,
        onBack = onBack,
        onRetry = { viewModel.dispatch(DetailEvent.Refresh) },
        onSelectSeason = { viewModel.dispatch(DetailEvent.SelectSeason(it)) },
        onSelectSource = { viewModel.dispatch(DetailEvent.SelectSource(it)) },
        onToggleFavorite = { viewModel.dispatch(DetailEvent.ToggleFavorite) },
        onToggleWatched = { viewModel.dispatch(DetailEvent.ToggleWatched) },
        onOpenEpisode = onOpenDetail,
        onPlayFirst = {
            viewModel.firstPlayableGuid()?.let { targetGuid ->
                onPlay(targetGuid, viewModel.firstPlayableSourceIndex(targetGuid))
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DetailScreen(
    state: DetailUiState,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onSelectSeason: (Int) -> Unit,
    onSelectSource: (Int) -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleWatched: () -> Unit,
    onOpenEpisode: (String) -> Unit,
    onPlayFirst: () -> Unit,
) {
    val item = state.item
    Column(Modifier.fillMaxSize()) {
        ScreenTitle(
            title = item?.title.orEmpty().ifBlank { "详情" },
            subtitle = item?.ancestorName.orEmpty(),
            onBack = onBack,
        )
        when {
            state.loading && item == null -> LoadingState()
            state.error.isNotBlank() && item == null -> ErrorState(state.error, onRetry)
            item == null -> ErrorState("找不到该媒体", onRetry)
            else -> BoxWithConstraints(Modifier.fillMaxSize()) {
                val episodeColumns = remember(maxWidth) {
                    val contentWidth = (maxWidth - PageHorizontalPadding * 2).value
                    (contentWidth / 248f).toInt().coerceIn(2, 6)
                }
                val episodeRows = remember(state.episodes, episodeColumns) {
                    state.episodes.chunked(episodeColumns)
                }
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 44.dp),
                ) {
                    item(key = "hero") {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 340.dp),
                        ) {
                            PosterImage(
                                path = item.stillPath.ifBlank { item.poster },
                                title = item.title,
                                modifier = Modifier.matchParentSize(),
                                contentScale = ContentScale.Crop,
                                showTitleFallback = false,
                                targetWidthPx = BACKDROP_WIDTH,
                            )
                            Box(
                                Modifier
                                    .matchParentSize()
                                    .background(DetailHeroScrim),
                            )
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PageHorizontalPadding, vertical = 28.dp),
                                verticalAlignment = Alignment.Bottom,
                            ) {
                                PosterImage(
                                    path = item.poster,
                                    title = item.title,
                                    modifier = Modifier
                                        .width(188.dp)
                                        .height(280.dp)
                                        .clip(RoundedCornerShape(16.dp)),
                                )
                                Spacer(Modifier.width(28.dp))
                                Column(Modifier.weight(1f)) {
                                    if (item.type == MediaType.EPISODE) {
                                        val episodeMeta = listOfNotNull(
                                            item.tvTitle.takeIf { it.isNotBlank() },
                                            item.seasonNumber.takeIf { it > 0 }?.let { "第 $it 季" },
                                            item.episodeNumber.takeIf { it > 0 }?.let { "第 $it 集" },
                                        ).joinToString(" · ")
                                        if (episodeMeta.isNotBlank()) {
                                            Text(
                                                text = episodeMeta,
                                                color = Color.White.copy(alpha = 0.82f),
                                                fontSize = 15.sp,
                                                fontWeight = FontWeight.Medium,
                                            )
                                            Spacer(Modifier.height(4.dp))
                                        }
                                    }
                                    Text(
                                        text = item.title,
                                        color = Color.White,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 34.sp,
                                        lineHeight = 42.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (item.type != MediaType.EPISODE &&
                                        item.tvTitle.isNotBlank() &&
                                        item.tvTitle != item.title
                                    ) {
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            text = item.tvTitle,
                                            color = Color.White.copy(alpha = 0.78f),
                                            fontSize = 16.sp,
                                        )
                                    }
                                    Spacer(Modifier.height(12.dp))
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        formatRating(item.voteAverage).takeIf { it.isNotBlank() }?.let {
                                            Pill("★ $it", AppColors.warning, solidDark = true)
                                        }
                                        formatYear(item.releaseDate).takeIf { it.isNotBlank() }?.let {
                                            Pill(it, AppColors.brandCyan, solidDark = true)
                                        }
                                        if (item.durationSec > 0) {
                                            Pill(formatDurationLong(item.durationSec), AppColors.brandBlueLight, solidDark = true)
                                        }
                                        if (item.localNumberOfEpisodes > 0) {
                                            Pill("${item.localNumberOfEpisodes} 集", AppColors.success, solidDark = true)
                                        }
                                        when (item.type) {
                                            MediaType.MOVIE -> Pill("电影", AppColors.brandBlue, solidDark = true)
                                            MediaType.TV -> Pill("剧集", AppColors.brandBlue, solidDark = true)
                                            MediaType.EPISODE -> Pill("单集", AppColors.brandBlue, solidDark = true)
                                            else -> Unit
                                        }
                                    }
                                    Spacer(Modifier.height(14.dp))
                                    Text(
                                        text = item.overview.ifBlank { "暂无简介" },
                                        color = Color.White.copy(alpha = 0.84f),
                                        fontSize = 15.sp,
                                        lineHeight = 23.sp,
                                        maxLines = 4,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.height(20.dp))
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Button(
                                            onClick = onPlayFirst,
                                            size = ButtonDefaults.Regular,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = AppColors.brandBlue,
                                                contentColor = Color.White,
                                            ),
                                            leadingIcon = {
                                                Glyph(Glyphs.Play, null, size = 17.dp, color = Color.White)
                                            },
                                        ) {
                                            Text("播放", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                        Button(
                                            onClick = onToggleFavorite,
                                            size = ButtonDefaults.Regular,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = if (state.isFavorite) {
                                                    AppColors.warning.copy(alpha = 0.25f)
                                                } else {
                                                    Color.White.copy(alpha = 0.20f)
                                                },
                                                contentColor = Color.White,
                                            ),
                                        ) {
                                            Text(if (state.isFavorite) "已收藏" else "收藏", fontSize = 15.sp)
                                        }
                                        Button(
                                            onClick = onToggleWatched,
                                            size = ButtonDefaults.Regular,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = if (state.isWatched) {
                                                    AppColors.success.copy(alpha = 0.28f)
                                                } else {
                                                    Color.White.copy(alpha = 0.20f)
                                                },
                                                contentColor = Color.White,
                                            ),
                                        ) {
                                            Text(if (state.isWatched) "已看过" else "标记看过", fontSize = 15.sp)
                                        }
                                    }
                                    if (state.actionMessage.isNotBlank()) {
                                        Spacer(Modifier.height(10.dp))
                                        Text(state.actionMessage, color = Color(0xFF9DF2BD), fontSize = 13.sp)
                                    }
                                    val showVersionSelector = state.sources.size > 1 &&
                                        item.type != MediaType.TV &&
                                        item.type != MediaType.SEASON
                                    if (showVersionSelector) {
                                        Spacer(Modifier.height(16.dp))
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            state.sources.forEachIndexed { index, source ->
                                                val selected = index == state.selectedSourceIndex
                                                Button(
                                                    onClick = { onSelectSource(index) },
                                                    size = ButtonDefaults.Regular,
                                                    colors = ButtonDefaults.buttonColors(
                                                        containerColor = if (selected) {
                                                            AppColors.brandBlue.copy(alpha = 0.36f)
                                                        } else {
                                                            Color.White.copy(alpha = 0.14f)
                                                        },
                                                        contentColor = Color.White,
                                                    ),
                                                ) {
                                                    Text(
                                                        text = source.label,
                                                        fontSize = 14.sp,
                                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                        maxLines = 1,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val selectedSource = state.selectedSource
                    if (selectedSource != null &&
                        item.type != MediaType.TV &&
                        item.type != MediaType.SEASON
                    ) {
                        item(key = "file-info") {
                            DetailFileInfoCard(
                                source = selectedSource,
                                totalSources = state.sources.size,
                            )
                        }
                    }

                    if (state.seasons.isNotEmpty()) {
                        item(key = "seasons") {
                            LazyRow(
                                modifier = Modifier.fillMaxWidth(),
                                contentPadding = PaddingValues(
                                    horizontal = PageHorizontalPadding,
                                    vertical = 18.dp,
                                ),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                itemsIndexed(state.seasons, key = { _, s -> s.guid }) { index, season ->
                                    val selected = index == state.selectedSeasonIndex
                                    Button(
                                        onClick = { onSelectSeason(index) },
                                        size = ButtonDefaults.Regular,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = if (selected) {
                                                AppColors.brandBlue
                                            } else {
                                                AppColors.surfaceElevated
                                            },
                                            contentColor = if (selected) Color.White else AppColors.textPrimary,
                                        ),
                                    ) {
                                        Text(
                                            text = season.title.ifBlank { "第 ${season.seasonNumber} 季" },
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (state.episodesLoading) {
                        item(key = "episodes-loading") {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PageHorizontalPadding, vertical = 24.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                CircularProgressIndicator()
                                Text("正在加载剧集列表…", color = AppColors.textSecondary, fontSize = 14.sp)
                            }
                        }
                    } else if (episodeRows.isNotEmpty()) {
                        item(key = "episodes-title") {
                            Text(
                                text = "剧集（共 ${state.episodes.size} 集）",
                                color = AppColors.textPrimary,
                                fontWeight = FontWeight.Bold,
                                fontSize = 21.sp,
                                modifier = Modifier.padding(
                                    start = PageHorizontalPadding,
                                    end = PageHorizontalPadding,
                                    top = 12.dp,
                                    bottom = 12.dp,
                                ),
                            )
                        }
                        items(
                            items = episodeRows,
                            key = { row -> row.first().guid },
                        ) { row ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        start = PageHorizontalPadding,
                                        end = PageHorizontalPadding,
                                        bottom = 16.dp,
                                    ),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                row.forEach { episode ->
                                    EpisodeCard(
                                        episode = episode,
                                        modifier = Modifier.weight(1f),
                                    ) { onOpenEpisode(episode.guid) }
                                }
                                repeat(episodeColumns - row.size) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }

                    if (item.type == MediaType.MOVIE || item.type == MediaType.VIDEO) {
                        item(key = "metrics") {
                            FlowRow(
                                modifier = Modifier.padding(horizontal = PageHorizontalPadding, vertical = 20.dp),
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                MetricChip("清晰度", item.resolutions.joinToString(" / ").ifBlank { "自动" })
                                MetricChip("音频", item.audioTypes.joinToString(" / ").ifBlank { "原声" })
                                MetricChip("类型", item.ancestorCategory.ifBlank { "影视" })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailFileInfoCard(
    source: MediaSourceOption,
    totalSources: Int,
) {
    val fileShape = RoundedCornerShape(16.dp)
    val specText = listOfNotNull(
        if (source.width > 0 && source.height > 0) "${source.width}×${source.height}" else null,
        source.codecName.uppercase().takeIf { it.isNotBlank() },
        source.dvProfile.takeIf { it > 0 }?.let { "杜比视界 P$it" },
        source.colorRangeType.takeIf { it.isNotBlank() && source.dvProfile == 0 },
        formatBitrate(source.bitrate).takeIf { it.isNotBlank() },
    ).joinToString(" · ")

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PageHorizontalPadding, vertical = 16.dp)
            .clip(fileShape)
            .background(AppColors.surfaceElevated)
            .border(1.dp, AppColors.border, fileShape)
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "文件信息",
                color = AppColors.textPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
            )
            if (totalSources > 1) {
                Text(
                    text = "当前第 ${source.index + 1} / $totalSources 个版本",
                    color = AppColors.brandBlue,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        val location = source.filePath.ifBlank { source.fileName }
        if (location.isNotBlank()) {
            Text(
                text = "文件位置：$location",
                color = AppColors.textSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val sizeText = formatFileSize(source.fileSize)
            if (sizeText.isNotBlank()) {
                Text(
                    text = "文件大小：$sizeText",
                    color = AppColors.textSecondary,
                    fontSize = 14.sp,
                )
            }
            if (specText.isNotBlank()) {
                Text(
                    text = "视频规格：$specText",
                    color = AppColors.textSecondary,
                    fontSize = 14.sp,
                )
            }
        }
        if (!source.canPlay && source.playError.isNotBlank()) {
            Text(
                text = "提示：${source.playError}",
                color = AppColors.danger,
                fontSize = 13.sp,
            )
        }
    }
}
