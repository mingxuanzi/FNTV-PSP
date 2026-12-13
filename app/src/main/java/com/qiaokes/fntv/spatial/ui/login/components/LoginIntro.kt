package com.qiaokes.fntv.spatial.ui.login.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Text
import com.qiaokes.fntv.spatial.ui.common.BrandMark
import com.qiaokes.fntv.spatial.ui.common.Pill
import com.qiaokes.fntv.spatial.ui.theme.AppColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LoginIntro(compact: Boolean, modifier: Modifier = Modifier) {
    var showLicense by remember { mutableStateOf(false) }
    if (showLicense) {
        val context = LocalContext.current
        val license = remember(context) {
            context.assets.open("licenses/GPL-3.0.txt").bufferedReader().use { it.readText() }
        }
        Column(modifier.fillMaxHeight()) {
            Text(
                text = "‹  返回登录介绍",
                modifier = Modifier.clickable { showLicense = false },
                color = AppColors.brandBlueLight, fontSize = 18.sp,
            )
            Spacer(Modifier.height(16.dp))
            Text(
                text = "上游 QiaoKes/fntv-electron\nCopyright (c) 2025 Tag mig hånden\n" +
                    "明玄子借助 AI 移植至 PICO Space Pro，2026-12-12\n" +
                    "本程序按 GPLv3 提供，可按许可条款修改和再分发，不提供担保。\n" +
                    "https://github.com/mingxuanzi/FNTV-PSP\n\n" + license,
                modifier = Modifier.verticalScroll(rememberScrollState()),
                color = AppColors.textPrimary, fontSize = 15.sp, lineHeight = 22.sp,
            )
        }
        return
    }
    Column(
        modifier
            .fillMaxHeight()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
    ) {
        BrandMark()
        Spacer(Modifier.height(28.dp))
        Text(
            text = "把私人影库\n搬进空间影院",
            color = AppColors.textPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = if (compact) 38.sp else 48.sp,
            lineHeight = if (compact) 46.sp else 58.sp,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = "连接你的飞牛 NAS，在 PICO 中浏览海报墙、继续观看，并以 2D、3D、180° 与 360° 的方式沉浸观影。",
            color = AppColors.textSecondary,
            fontSize = 16.sp,
            lineHeight = 25.sp,
        )
        Spacer(Modifier.height(24.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Pill("H.264 / HEVC / AV1", AppColors.brandCyan)
            Pill("SBS / OU / MV-HEVC", AppColors.brandBlueLight)
            Pill("180° / 360° 沉浸影院", AppColors.success)
        }
        Spacer(Modifier.height(34.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(26.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Feature("多账户", "保存常用服务器与账号")
            Feature("进度同步", "与飞牛网页端实时互通")
            Feature("智能跳过", "片头片尾一键跳过")
            Feature("字幕支持", "自动匹配 NAS 字幕轨道")
            Feature("巨幕影院", "平面窗口与全空间自由切换")
            Feature("局域网直连", "支持 HTTP / HTTPS / FN Connect")
        }
        Spacer(Modifier.height(20.dp))
        Text(
            text = "免费开源  ·  基于 QiaoKes/fntv-electron 移植  ·  查看 GPLv3 许可",
            modifier = Modifier.clickable { showLicense = true },
            color = AppColors.brandBlueLight, fontSize = 14.sp,
        )
    }
}

@Composable
private fun Feature(title: String, subtitle: String) {
    Column(Modifier.widthIn(min = 140.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(AppColors.brandCyan),
            )
            Spacer(Modifier.width(8.dp))
            Text(title, color = AppColors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        }
        Spacer(Modifier.height(4.dp))
        Text(subtitle, color = AppColors.textSecondary, fontSize = 13.sp)
    }
}
