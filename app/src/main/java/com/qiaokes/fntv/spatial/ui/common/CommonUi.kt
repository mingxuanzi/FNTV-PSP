package com.qiaokes.fntv.spatial.ui.common

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.vibrant.Vibrant
import com.pico.spatial.ui.foundation.vibrant.withVibrant
import com.pico.spatial.ui.graphics.Vibrant
import com.qiaokes.fntv.spatial.R
import com.qiaokes.fntv.spatial.ui.theme.AppColors

/** Standard horizontal gutter aligned with PICO SpatialUI padding-large (32dp). */
val PageHorizontalPadding = 32.dp

private val PillShape = RoundedCornerShape(50)
private val MetricChipShape = RoundedCornerShape(14.dp)

@Composable
fun AppBackdrop(content: @Composable () -> Unit) {
    // Light mode keeps the WindowContainer frosted glass; dark appearance paints
    // this panel so the dynamic dark palette stays legible.
    Box(
        Modifier
            .fillMaxSize()
            .background(AppColors.backdrop),
    ) {
        content()
    }
}

@Composable
fun BrandMark(compact: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Image(
            painter = painterResource(R.drawable.fntv_logo),
            contentDescription = null,
            modifier = Modifier
                .size(if (compact) 40.dp else 58.dp)
                .clip(RoundedCornerShape(if (compact) 11.dp else 16.dp)),
            contentScale = ContentScale.Crop,
        )
        Spacer(Modifier.width(if (compact) 12.dp else 16.dp))
        Column {
            Text(
                text = stringResource(R.string.app_name),
                color = AppColors.textPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = if (compact) 21.sp else 28.sp,
            )
            if (!compact) {
                Text(
                    text = "FNTV · SPATIAL",
                    color = AppColors.brandBlue,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 2.sp,
                )
            }
        }
    }
}

@Composable
fun ScreenTitle(
    title: String,
    subtitle: String = "",
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = PageHorizontalPadding, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(
                    onClick = onBack,
                    size = IconButtonDefaults.Regular,
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = AppColors.surfaceElevated,
                        contentColor = AppColors.textPrimary,
                    ),
                ) {
                    Glyph(Glyphs.Back, "返回", size = 22.dp)
                }
                Spacer(Modifier.width(14.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = AppColors.textPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 24.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        color = AppColors.textSecondary,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                actions()
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(AppColors.divider),
        )
    }
}

@Composable
fun SectionHeader(title: String, subtitle: String = "", onMore: (() -> Unit)? = null) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = PageHorizontalPadding, end = PageHorizontalPadding, top = 16.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            color = AppColors.textPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 22.sp,
        )
        if (subtitle.isNotBlank()) {
            Spacer(Modifier.width(12.dp))
            Text(subtitle, color = AppColors.textTertiary, fontSize = 14.sp)
        }
        Spacer(Modifier.weight(1f))
        if (onMore != null) {
            Button(
                onClick = onMore,
                size = ButtonDefaults.Small,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.Transparent,
                    contentColor = AppColors.brandBlue,
                ),
            ) {
                Text("查看全部", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
fun Pill(
    text: String,
    color: Color = AppColors.brandBlue,
    solidDark: Boolean = false,
) {
    Box(
        Modifier
            .background(if (solidDark) Color.Black.copy(alpha = 0.62f) else color.copy(alpha = 0.14f), PillShape)
            .border(
                1.dp,
                if (solidDark) Color.White.copy(alpha = 0.22f) else color.copy(alpha = 0.28f),
                PillShape,
            )
            .padding(horizontal = 11.dp, vertical = 4.dp),
    ) {
        Text(
            text = text,
            color = if (solidDark) Color.White else color,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
fun MetricChip(label: String, value: String) {
    Column(
        Modifier
            .clip(MetricChipShape)
            .background(AppColors.glassSurface)
            .border(1.dp, AppColors.border, MetricChipShape)
            .padding(horizontal = 18.dp, vertical = 12.dp),
    ) {
        Text(value, color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Spacer(Modifier.height(2.dp))
        Text(label, color = AppColors.textTertiary, fontSize = 13.sp)
    }
}

@Composable
fun LoadingState(message: String = "正在加载…") {
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        Spacer(Modifier.height(16.dp))
        Text(message, color = AppColors.textSecondary, fontSize = 15.sp)
    }
}

@Composable
fun ErrorState(message: String, onRetry: (() -> Unit)? = null) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(40.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("连接失败", color = AppColors.danger, fontWeight = FontWeight.Bold, fontSize = 22.sp)
        Spacer(Modifier.height(10.dp))
        Text(message, color = AppColors.textSecondary, fontSize = 15.sp)
        if (onRetry != null) {
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = onRetry,
                size = ButtonDefaults.Regular,
                colors = ButtonDefaults.buttonColors(
                    containerColor = AppColors.brandBlue,
                    contentColor = Color.White,
                ),
            ) {
                Text("重试", fontSize = 15.sp)
            }
        }
    }
}

@Composable
fun EmptyState(message: String, hint: String = "") {
    Column(
        Modifier
            .fillMaxSize()
            .padding(40.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(message, color = AppColors.textSecondary, fontWeight = FontWeight.Medium, fontSize = 19.sp)
        if (hint.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(hint, color = AppColors.textTertiary, fontSize = 14.sp)
        }
    }
}

@Composable
fun GlyphAction(
    symbol: String,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    size: Int = 22,
    tint: Color = AppColors.textPrimary,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        size = IconButtonDefaults.Regular,
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = Color.Transparent,
            contentColor = tint,
        ),
    ) {
        Glyph(symbol, label, size = size.dp)
    }
}

@Composable
fun PrimaryAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
) {
    Button(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        size = ButtonDefaults.Regular,
        colors = ButtonDefaults.buttonColors(
            containerColor = AppColors.brandBlue,
            contentColor = Color.White,
        ),
        leadingIcon = leading,
    ) {
        Text(label)
    }
}

@Composable
fun SoftAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        size = ButtonDefaults.Regular,
        colors = ButtonDefaults.buttonColors(
            containerColor = AppColors.surfaceElevated,
            contentColor = AppColors.textPrimary,
        ),
    ) {
        Text(label)
    }
}

@Composable
fun IconFromPainter(painter: Painter, description: String?, modifier: Modifier = Modifier) {
    Icon(painter = painter, contentDescription = description, modifier = modifier)
}
