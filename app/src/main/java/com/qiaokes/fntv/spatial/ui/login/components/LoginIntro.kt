package com.qiaokes.fntv.spatial.ui.login.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Text
import com.qiaokes.fntv.spatial.ui.theme.AppColors

@Composable
internal fun LoginLicense(modifier: Modifier = Modifier, onBack: () -> Unit) {
    val context = LocalContext.current
    val license = remember(context) {
        context.assets.open("licenses/GPL-3.0.txt").bufferedReader().use { it.readText() }
    }
    Column(modifier.fillMaxHeight()) {
        Text(
            text = "‹  返回原创样片",
            modifier = Modifier.clickable { onBack() },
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
}
