package com.qiaokes.fntv.spatial.ui.home.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.account.AccountAvatar
import com.qiaokes.fntv.spatial.ui.common.BrandMark
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.GlyphAction
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.common.PageHorizontalPadding
import com.qiaokes.fntv.spatial.ui.home.HomeAccount
import com.qiaokes.fntv.spatial.ui.home.HomeTab
import com.qiaokes.fntv.spatial.ui.home.PillContainerShape
import com.qiaokes.fntv.spatial.ui.theme.AppColors

/** Shelf updates do not need to recompose the tabs or account entry. */
@Composable
internal fun HomeHeader(
    selectedTab: HomeTab,
    onTabSelected: (HomeTab) -> Unit,
    refreshing: Boolean,
    account: HomeAccount,
    onBrowseDemos: (() -> Unit)?,
    onRefresh: () -> Unit,
    onOpenAccount: () -> Unit,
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
                .background(AppColors.glassSurface)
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
            if (!AppGraph.demoLibraryEnabled) AccountEntry(account, onOpenAccount)
        }
    }
}

@Composable
private fun AccountEntry(account: HomeAccount, onOpenAccount: () -> Unit) {
    Button(
        onClick = onOpenAccount,
        size = ButtonDefaults.Regular,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.Transparent,
            contentColor = AppColors.textPrimary,
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .spatialHoverEffect()
            .semantics { contentDescription = "账户" },
    ) {
        AccountAvatar(
            name = account.accountName.ifBlank { "我" },
            size = 30.dp,
            fontSize = 13.sp,
        )
        Spacer(Modifier.width(7.dp))
        Text(
            text = "账户",
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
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
