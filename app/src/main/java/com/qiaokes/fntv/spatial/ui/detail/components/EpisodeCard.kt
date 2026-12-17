package com.qiaokes.fntv.spatial.ui.detail.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.foundation.vibrant.Vibrant
import com.pico.spatial.ui.foundation.vibrant.withVibrant
import com.pico.spatial.ui.graphics.Vibrant
import com.qiaokes.fntv.spatial.domain.model.Episode
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadStatus
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadTask
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.common.Pill
import com.qiaokes.fntv.spatial.ui.common.PosterImage
import com.qiaokes.fntv.spatial.ui.common.formatDuration
import com.qiaokes.fntv.spatial.ui.common.progressFraction
import com.qiaokes.fntv.spatial.ui.theme.AppColors

private val EpisodeScrim = Brush.verticalGradient(
    listOf(Color.Transparent, Color(0xAA070B12)),
)
private val EpisodeCardShape = RoundedCornerShape(14.dp)

private fun downloadStatusColor(task: OfflineDownloadTask): Color = when (task.status) {
    OfflineDownloadStatus.WAITING -> AppColors.textSecondary
    OfflineDownloadStatus.DOWNLOADING -> AppColors.brandBlueLight
    OfflineDownloadStatus.PAUSED -> AppColors.warning
    OfflineDownloadStatus.DOWNLOADED -> AppColors.success
    OfflineDownloadStatus.FAILED -> AppColors.danger
    OfflineDownloadStatus.MISSING -> AppColors.danger
}

@Composable
internal fun EpisodeCard(
    episode: Episode,
    modifier: Modifier = Modifier,
    downloadTask: OfflineDownloadTask? = null,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .clip(EpisodeCardShape)
            .background(AppColors.glassSurface)
            .border(1.dp, AppColors.border, EpisodeCardShape)
            .spatialHoverEffect()
            .clickable(onClick = onClick),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f),
        ) {
            PosterImage(
                path = episode.poster,
                title = episode.title,
                modifier = Modifier.fillMaxSize(),
                targetWidthPx = 480,
            )
            Box(
                Modifier
                    .fillMaxSize()
                    .background(EpisodeScrim),
            )
            Box(
                Modifier
                    .align(Alignment.Center)
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.50f)),
                contentAlignment = Alignment.Center,
            ) {
                Glyph(Glyphs.Play, "播放", size = 20.dp, color = Color.White)
            }
            if (downloadTask != null) {
                val statusColor = downloadStatusColor(downloadTask)
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp),
                ) {
                    Pill(downloadTask.progressLabel, statusColor, solidDark = true)
                }
                if (downloadTask.status == OfflineDownloadStatus.DOWNLOADING ||
                    downloadTask.status == OfflineDownloadStatus.PAUSED
                ) {
                    Box(
                        Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .height(3.dp)
                            .background(Color.White.copy(alpha = 0.22f)),
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(downloadTask.progress.coerceIn(0, 100) / 100f)
                                .height(3.dp)
                                .background(statusColor),
                        )
                    }
                }
            }
            if (episode.durationSec > 0) {
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp),
                ) {
                    Pill(formatDuration(episode.durationSec), AppColors.brandBlueLight, solidDark = true)
                }
            }
            val progress = progressFraction(episode.watchedTs * 1000L, episode.durationSec * 1000L)
            if (progress > 0f) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(4.dp)
                        .background(Color.White.copy(alpha = 0.22f)),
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
        Column(Modifier.padding(12.dp)) {
            Text(
                text = if (episode.episodeNumber > 0) "第 ${episode.episodeNumber} 集" else "剧集",
                color = AppColors.brandCyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = episode.title,
                color = AppColors.textPrimary,
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
