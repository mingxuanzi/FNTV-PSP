package com.qiaokes.fntv.spatial.ui.detail.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.qiaokes.fntv.spatial.domain.model.Episode
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadStatus
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadTask
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.common.Pill
import com.qiaokes.fntv.spatial.ui.theme.AppColors

private fun taskSelectable(task: OfflineDownloadTask?): Boolean =
    task == null || task.status == OfflineDownloadStatus.PAUSED ||
        task.status == OfflineDownloadStatus.FAILED ||
        task.status == OfflineDownloadStatus.MISSING

private fun taskStatusColor(task: OfflineDownloadTask): Color = when (task.status) {
    OfflineDownloadStatus.WAITING -> AppColors.textSecondary
    OfflineDownloadStatus.DOWNLOADING -> AppColors.brandBlue
    OfflineDownloadStatus.PAUSED -> AppColors.warning
    OfflineDownloadStatus.DOWNLOADED -> AppColors.success
    OfflineDownloadStatus.FAILED -> AppColors.danger
    OfflineDownloadStatus.MISSING -> AppColors.danger
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DownloadSheet(
    item: MediaItem,
    episodes: List<Episode>,
    tasksByGuid: Map<String, OfflineDownloadTask>,
    resolutions: List<String>,
    resolutionsLoading: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>, String) -> Unit,
) {
    val multiMode = item.type == MediaType.TV || item.type == MediaType.SEASON
    val selectableEpisodeGuids = remember(episodes, tasksByGuid) {
        episodes.filter { taskSelectable(tasksByGuid[it.guid]) }.map { it.guid }.toSet()
    }
    var selected by remember {
        mutableStateOf(
            if (!multiMode && taskSelectable(tasksByGuid[item.guid])) setOf(item.guid) else emptySet(),
        )
    }
    var resolution by remember { mutableStateOf(OfflineDownloadTask.RESOLUTION_ORIGINAL) }
    val singleTask = tasksByGuid[item.guid]
    val canConfirm = if (multiMode) {
        selected.isNotEmpty()
    } else {
        selected.isNotEmpty() && taskSelectable(singleTask)
    }

    fun toggle(guid: String) {
        selected = if (guid in selected) selected - guid else selected + guid
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.48f))
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .padding(36.dp)
                .fillMaxWidth()
                .widthIn(max = 1180.dp)
                .heightIn(max = 820.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(AppColors.surfaceElevated)
                .border(1.dp, AppColors.border, RoundedCornerShape(22.dp))
                .clickable(onClick = {})
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = if (multiMode) "选择下载剧集" else "添加下载",
                        color = AppColors.textPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 22.sp,
                    )
                    Text(
                        text = item.title.ifBlank { "下载影片" },
                        color = AppColors.textSecondary,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    size = IconButtonDefaults.Regular,
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = AppColors.surfaceControl,
                        contentColor = AppColors.textPrimary,
                    ),
                    modifier = Modifier.semantics { contentDescription = "关闭下载弹窗" },
                ) {
                    Glyph(Glyphs.Close, "关闭", size = 20.dp)
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "选择下载影片画质",
                    color = AppColors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val originalSelected = resolution == OfflineDownloadTask.RESOLUTION_ORIGINAL
                    DownloadChoiceChip("原画", originalSelected) {
                        resolution = OfflineDownloadTask.RESOLUTION_ORIGINAL
                    }
                    resolutions.forEach { quality ->
                        DownloadChoiceChip(quality, resolution == quality) { resolution = quality }
                    }
                }
                if (resolutionsLoading) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(16.dp))
                        Text("正在读取可用画质…", color = AppColors.textSecondary, fontSize = 12.sp)
                    }
                } else {
                    Text(
                        "如果影片没有该画质版本，将默认向下选取并且下载画质最高的版本。",
                        color = AppColors.textTertiary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                }
            }

            if (multiMode) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "剧集（${episodes.size} 集）",
                        color = AppColors.textPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "已选择: ${selected.size}",
                        color = AppColors.brandBlue,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Button(
                        onClick = { selected = selectableEpisodeGuids },
                        enabled = selectableEpisodeGuids.isNotEmpty() && selected.size < selectableEpisodeGuids.size,
                        size = ButtonDefaults.Small,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AppColors.surfaceControl,
                            contentColor = AppColors.textPrimary,
                        ),
                    ) {
                        Text("全选", fontSize = 13.sp)
                    }
                    Button(
                        onClick = { selected = emptySet() },
                        enabled = selected.isNotEmpty(),
                        size = ButtonDefaults.Small,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AppColors.surfaceControl,
                            contentColor = AppColors.textPrimary,
                        ),
                    ) {
                        Text("取消全选", fontSize = 13.sp)
                    }
                }
                if (episodes.isEmpty()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 160.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (episodes.isEmpty()) {
                            Text(
                                "暂无剧集数据，请等待剧集加载完成后再试",
                                color = AppColors.textSecondary,
                                fontSize = 14.sp,
                            )
                        }
                    }
                } else {
                    val rows = remember(episodes) { episodes.chunked(3) }
                    Column(
                        Modifier
                            .heightIn(max = 430.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        rows.forEach { row ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                row.forEach { episode ->
                                    val task = tasksByGuid[episode.guid]
                                    val enabled = taskSelectable(task)
                                    val isSelected = episode.guid in selected
                                    DownloadEpisodeCell(
                                        episode = episode,
                                        task = task,
                                        selected = isSelected,
                                        enabled = enabled,
                                        modifier = Modifier.weight(1f),
                                        onToggle = { if (enabled) toggle(episode.guid) },
                                    )
                                }
                                repeat(3 - row.size) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            } else {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(AppColors.surfaceControl)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = item.title.ifBlank { "未命名影片" },
                            color = AppColors.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (singleTask != null) {
                            Text(
                                text = singleTask.progressLabel,
                                color = taskStatusColor(singleTask),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        } else {
                            Text(
                                text = "将下载到本机离线存储",
                                color = AppColors.textTertiary,
                                fontSize = 12.sp,
                            )
                        }
                    }
                    if (selected.contains(item.guid)) {
                        Glyph(Glyphs.Check, "已选择", size = 22.dp, color = AppColors.brandBlue)
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onDismiss,
                    size = ButtonDefaults.Regular,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AppColors.surfaceControl,
                        contentColor = AppColors.textPrimary,
                    ),
                ) {
                    Text("取消", fontSize = 15.sp)
                }
                Spacer(Modifier.width(10.dp))
                Button(
                    onClick = { onConfirm(selected, resolution) },
                    enabled = canConfirm,
                    size = ButtonDefaults.Regular,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AppColors.brandBlue,
                        contentColor = Color.White,
                    ),
                ) {
                    Text("添加下载", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun DownloadChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) AppColors.brandBlue else AppColors.surfaceControl)
            .border(
                1.dp,
                if (selected) AppColors.brandBlue else AppColors.divider,
                RoundedCornerShape(12.dp),
            )
            .spatialHoverEffect()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 9.dp),
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else AppColors.textPrimary,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            fontSize = 14.sp,
        )
    }
}

@Composable
private fun DownloadEpisodeCell(
    episode: Episode,
    task: OfflineDownloadTask?,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onToggle: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val borderColor = when {
        selected -> AppColors.brandBlue
        task != null && !enabled -> taskStatusColor(task).copy(alpha = 0.5f)
        else -> AppColors.divider
    }
    Row(
        modifier
            .clip(shape)
            .background(
                when {
                    selected -> AppColors.brandBlue.copy(alpha = 0.16f)
                    else -> AppColors.surfaceControl
                },
            )
            .border(1.dp, borderColor, shape)
            .clickable(enabled = enabled, onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .size(20.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (selected) AppColors.brandBlue else AppColors.surfaceElevated)
                .border(1.dp, if (selected) AppColors.brandBlue else AppColors.textTertiary, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Glyph(Glyphs.Check, "已选择", size = 14.dp, color = Color.White)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = if (episode.episodeNumber > 0) "第 ${episode.episodeNumber} 集" else "剧集",
                color = AppColors.textPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
            )
            Text(
                text = episode.title.ifBlank { "未命名剧集" },
                color = AppColors.textTertiary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (task != null) {
                Pill(task.progressLabel, taskStatusColor(task))
            }
        }
    }
}
