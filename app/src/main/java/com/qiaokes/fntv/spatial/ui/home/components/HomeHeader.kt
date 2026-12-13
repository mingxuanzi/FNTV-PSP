package com.qiaokes.fntv.spatial.ui.home.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.windows.SpatialPopup
import com.pico.spatial.ui.design.windows.popup.HorizontalPlacement
import com.pico.spatial.ui.design.windows.popup.VerticalPlacement
import com.pico.spatial.ui.design.windows.rememberSpatialPopupPositionProvider
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.foundation.vibrant.Vibrant
import com.pico.spatial.ui.foundation.vibrant.withVibrant
import com.pico.spatial.ui.graphics.Vibrant
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.common.BrandMark
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.GlyphAction
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.common.PageHorizontalPadding
import com.qiaokes.fntv.spatial.ui.home.HomeAccount
import com.qiaokes.fntv.spatial.ui.home.HomeTab
import com.qiaokes.fntv.spatial.ui.home.PillContainerShape
import com.qiaokes.fntv.spatial.ui.theme.AppColors

/** Shelf updates do not need to recompose the tabs or account popup. */
@Composable
internal fun HomeHeader(
    selectedTab: HomeTab,
    onTabSelected: (HomeTab) -> Unit,
    refreshing: Boolean,
    account: HomeAccount,
    onBrowseDemos: (() -> Unit)?,
    onRefresh: () -> Unit,
    onLogout: () -> Unit,
) {
    // Unified single-row top header: Brand (left) | Segmented Tabs (center) | Actions (right)
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = PageHorizontalPadding, vertical = 18.dp),
    ) {
        Box(Modifier.align(Alignment.CenterStart)) {
            BrandMark(compact = true)
        }

        Row(
            Modifier
                .align(Alignment.Center)
                .clip(PillContainerShape)
                .background(Color.Vibrant.withVibrant(Vibrant.Light))
                .border(1.dp, AppColors.border, PillContainerShape)
                .padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            HomeTab.entries.forEach { tab ->
                HeaderTab(
                    label = tab.label,
                    selected = selectedTab == tab,
                    onClick = { onTabSelected(tab) },
                )
            }
        }

        Row(
            Modifier.align(Alignment.CenterEnd),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (refreshing) {
                Text("刷新中…", color = AppColors.brandBlue, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.width(4.dp))
            }
            if (onBrowseDemos != null) {
                Button(
                    onClick = onBrowseDemos,
                    size = ButtonDefaults.Regular,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AppColors.brandBlue.copy(alpha = 0.12f),
                        contentColor = AppColors.brandBlue,
                    ),
                ) {
                    Glyph(Glyphs.Play, size = 18.dp)
                    Spacer(Modifier.width(6.dp))
                    Text("原创样片", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            GlyphAction(Glyphs.Refresh, "刷新", onRefresh, size = 21)
            if (!AppGraph.demoLibraryEnabled) AccountMenu(account, onLogout)
        }
    }
}

@Composable
private fun AccountMenu(account: HomeAccount, onLogout: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Button(
            onClick = { open = !open },
            size = ButtonDefaults.Regular,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (open) AppColors.surfaceControl else Color.Transparent,
                contentColor = AppColors.textPrimary,
            ),
        ) {
            Glyph(Glyphs.User, "账号", size = 20.dp)
            Spacer(Modifier.width(6.dp))
            Text(
                text = "账号",
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
        if (open) {
            SpatialPopup(
                onDismissRequest = { open = false },
                cornerRadius = 22.dp,
                defaultMinWidth = 320.dp,
                defaultMinHeight = 0.dp,
                popupPositionProvider = rememberSpatialPopupPositionProvider(
                    horizontalPlacement = HorizontalPlacement.alignEnd(),
                    verticalPlacement = VerticalPlacement.below(offset = 10.dp),
                ),
            ) {
                AccountPanel(account) {
                    open = false
                    onLogout()
                }
            }
        }
    }
}

@Composable
private fun AccountPanel(account: HomeAccount, onLogout: () -> Unit) {
    val host = account.serverHost
    val bareHost = host
        .removePrefix("https://")
        .removePrefix("http://")
        .substringBefore('/')
    val fnId = when {
        host.contains("5ddd.com") -> host.substringAfter("5ddd.com/").substringBefore('/')
        bareHost.endsWith(".fnos.net", ignoreCase = true) -> bareHost.substringBefore(".fnos.net")
        else -> ""
    }
    Column(
        Modifier
            .width(360.dp)
            .padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Glyph(Glyphs.User, null, size = 24.dp, color = AppColors.brandBlue)
            Spacer(Modifier.width(8.dp))
            Text(
                text = "账号信息",
                color = AppColors.textPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
            )
        }
        Text(
            text = account.accountName.ifBlank { "未登录" },
            color = AppColors.textPrimary,
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
        )
        if (account.serverName.isNotBlank()) {
            Text(
                text = "服务器：${account.serverName}",
                color = AppColors.textSecondary,
                fontSize = 14.sp,
            )
        }
        if (fnId.isNotBlank()) {
            Text(
                text = "FNID：$fnId",
                color = AppColors.textSecondary,
                fontSize = 14.sp,
            )
        }
        Text(
            text = "地址：${bareHost.ifBlank { "未知" }}",
            color = AppColors.textSecondary,
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(6.dp))
        Button(
            onClick = onLogout,
            size = ButtonDefaults.Regular,
            colors = ButtonDefaults.buttonColors(
                containerColor = AppColors.danger,
                contentColor = Color.White,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("退出登录", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun HeaderTab(label: String, selected: Boolean, onClick: () -> Unit) {
    val background by animateColorAsState(
        if (selected) AppColors.brandBlue else Color.Transparent,
        tween(200),
        label = "header-tab-bg",
    )
    val contentColor by animateColorAsState(
        if (selected) Color.White else AppColors.textSecondary,
        tween(200),
        label = "header-tab-fg",
    )
    Box(
        Modifier
            .clip(PillContainerShape)
            .background(background)
            .spatialHoverEffect()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 10.dp),
    ) {
        Text(
            text = label,
            color = contentColor,
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
        )
    }
}
