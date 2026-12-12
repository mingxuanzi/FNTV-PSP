package com.qiaokes.fntv.spatial.ui.common

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.ui.theme.AppColors

private val CardShape = RoundedCornerShape(14.dp)
private val PosterShape = RoundedCornerShape(12.dp)
private val PosterScrimBrush = Brush.verticalGradient(
    listOf(Color(0x28000000), Color.Transparent, Color(0x99000000)),
)

@Composable
fun MediaPosterCard(
    item: MediaItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier.width(172.dp),
    posterHeight: Int? = 256,
    showTitle: Boolean = true,
) {
    val rating = remember(item.voteAverage) { formatRating(item.voteAverage) }
    val subtitle = remember(item.releaseDate, item.ancestorName) {
        listOf(formatYear(item.releaseDate), item.ancestorName)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
    }
    Column(
        modifier
            .clip(CardShape)
            .spatialHoverEffect()
            .clickable(onClick = onClick)
            .padding(6.dp),
    ) {
        val posterModifier = if (posterHeight != null) {
            Modifier
                .fillMaxWidth()
                .height(posterHeight.dp)
        } else {
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
        }
        Box(posterModifier.clip(PosterShape)) {
            PosterImage(
                path = item.poster,
                title = item.title,
                modifier = Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        drawContent()
                        drawRect(PosterScrimBrush)
                    },
            )
            if (rating.isNotBlank()) {
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp),
                ) {
                    Pill("★ $rating", AppColors.warning, solidDark = true)
                }
            }
            if (item.watched) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(26.dp)
                        .background(AppColors.success, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Glyph(Glyphs.Check, "已观看", size = 14.dp, color = Color.White)
                }
            }
            if (item.type == MediaType.TV && item.localNumberOfEpisodes > 0) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(8.dp),
                ) {
                    Pill("${item.localNumberOfEpisodes} 集", AppColors.brandBlueLight, solidDark = true)
                }
            }
            if (item.type == MediaType.DIRECTORY) {
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp),
                ) {
                    Pill("文件夹", AppColors.brandCyan, solidDark = true)
                }
            }
        }
        if (showTitle) {
            Spacer(Modifier.height(9.dp))
            Text(
                text = item.title,
                color = AppColors.textPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    color = AppColors.textTertiary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
