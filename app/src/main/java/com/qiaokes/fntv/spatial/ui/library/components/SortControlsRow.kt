package com.qiaokes.fntv.spatial.ui.library.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Text
import com.qiaokes.fntv.spatial.ui.common.GlyphAction
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.theme.AppColors

@Composable
internal fun SortControlsRow(
    sortColumn: String,
    sortType: String,
    onSort: (String) -> Unit,
    onToggleOrder: () -> Unit,
    onRefresh: () -> Unit,
    offline: Boolean = false,
) {
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SortChip(if (offline) "默认顺序" else "添加日期", sortColumn == "create_time") { onSort("create_time") }
        SortChip("标题", sortColumn == "sort_title") { onSort("sort_title") }
        if (!offline) {
            SortChip("评分", sortColumn == "vote_average") { onSort("vote_average") }
            SortChip("年份", sortColumn == "release_date") { onSort("release_date") }
        }
        GlyphAction(
            symbol = if (sortType == "DESC") Glyphs.SortDesc else Glyphs.SortAsc,
            label = if (sortType == "DESC") "降序" else "升序",
            onClick = onToggleOrder,
            size = 20,
        )
        GlyphAction(Glyphs.Refresh, "刷新", onRefresh, size = 20)
    }
}

@Composable
private fun SortChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        size = ButtonDefaults.Small,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) AppColors.brandBlue else AppColors.surfaceControl,
            contentColor = if (selected) Color.White else AppColors.textPrimary,
        ),
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}
