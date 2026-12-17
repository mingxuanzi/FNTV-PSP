package com.qiaokes.fntv.spatial.ui.account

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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.qiaokes.fntv.spatial.domain.model.AdminMediaLibrary
import com.qiaokes.fntv.spatial.domain.model.GpuInfo
import com.qiaokes.fntv.spatial.domain.model.MediaServerInfo
import com.qiaokes.fntv.spatial.domain.model.MediaUserInfo
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadStatus
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadTask
import com.qiaokes.fntv.spatial.domain.model.TaskScheduleItem
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.common.Pill
import com.qiaokes.fntv.spatial.ui.common.PosterImage
import com.qiaokes.fntv.spatial.ui.common.formatFileSize
import com.qiaokes.fntv.spatial.ui.theme.AppColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

// ---- Shared helpers ---------------------------------------------------------

internal fun languageLabel(code: String): String = when (code.trim().lowercase()) {
    "zh-cn", "zh_cn", "zh-hans" -> "简体中文"
    "zh-tw", "zh_tw", "zh-hk", "zh-hant" -> "繁體中文"
    "en", "en-us", "en-gb" -> "English"
    "ja", "ja-jp" -> "日本語"
    "ko", "ko-kr" -> "한국어"
    "fr", "fr-fr" -> "Français"
    "de", "de-de" -> "Deutsch"
    "es", "es-es" -> "Español"
    "it", "it-it" -> "Italiano"
    "ru", "ru-ru" -> "Русский"
    else -> code.ifBlank { "默认" }
}

internal fun libraryCategoryLabel(category: String): String = when (category.lowercase()) {
    "movie" -> "电影"
    "tv" -> "剧集"
    "mix" -> "混合视频"
    "others" -> "其他视频"
    "iptv" -> "直播电视"
    else -> category.ifBlank { "未分类" }
}

internal fun mediaPermissionLabel(permission: Int, isAdmin: Boolean = false): String =
    if (isAdmin || permission == MediaUserInfo.PERMISSION_ALL) {
        "全部媒体库"
    } else when (permission) {
        MediaUserInfo.PERMISSION_PART -> "部分媒体库"
        MediaUserInfo.PERMISSION_NONE -> "无访问权限"
        else -> "未设置"
    }

internal fun formatTaskTime(ms: Long): String {
    if (ms <= 0L) return "从未执行"
    val epochMs = if (ms < 100_000_000_000L) ms * 1000L else ms
    return runCatching {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
    }.getOrDefault("--")
}

internal fun generateRandomPassword(length: Int = 12): String {
    val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
    return buildString {
        repeat(length.coerceIn(8, 32)) {
            append(alphabet[Random.nextInt(alphabet.length)])
        }
    }
}

@Composable
internal fun AdminTextField(
    label: String,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = AppColors.textSecondary, fontSize = 13.sp)
        TextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(placeholder, color = AppColors.textTertiary) },
            singleLine = singleLine,
            colors = accountFieldColors(),
        )
    }
}

@Composable
private fun AdminPrimaryButton(
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        size = ButtonDefaults.Regular,
        colors = ButtonDefaults.buttonColors(
            containerColor = AppColors.brandBlue,
            contentColor = Color.White,
        ),
        modifier = modifier,
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun AdminDangerButton(
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        size = ButtonDefaults.Regular,
        colors = ButtonDefaults.buttonColors(
            containerColor = AppColors.danger.copy(alpha = 0.18f),
            contentColor = AppColors.danger,
        ),
        modifier = modifier,
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun AdminFeedback(message: String, error: Boolean = false) {
    if (message.isBlank()) return
    Text(
        text = message,
        color = if (error) AppColors.danger else AppColors.success,
        fontSize = 13.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.Medium,
    )
}

// ---- Offline downloads page -------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OfflineDownloadsScreen(
    state: AccountUiState,
    onBack: () -> Unit,
    onOpenCache: () -> Unit,
    onRefresh: () -> Unit,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    val ownerKey = state.downloadOwnerKey
    val tasks = remember(state.offlineDownloadTasks, ownerKey) {
        state.offlineDownloadTasks.filter { task ->
            ownerKey.isBlank() || task.ownerKey.isBlank() || task.ownerKey == ownerKey
        }
    }
    val downloaded = tasks.filter { it.status == OfflineDownloadStatus.DOWNLOADED }
        .sortedByDescending { it.updateTime }
    val active = tasks.filter { it.status != OfflineDownloadStatus.DOWNLOADED }
        .sortedWith(compareByDescending<OfflineDownloadTask> { it.status.isActive }.thenByDescending { it.updateTime })
    var tab by rememberSaveable { mutableStateOf(0) }
    var pendingDelete by remember { mutableStateOf<OfflineDownloadTask?>(null) }

    LaunchedEffect(Unit) { onRefresh() }

    AccountSubpage(title = "我的下载", onBack = onBack) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    "已下载 ${downloaded.size} 项 · ${formatFileSize(downloaded.sumOf { it.sizeBytes })}",
                    color = AppColors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                )
                Text(
                    "下载中 / 异常 ${active.size} 项",
                    color = AppColors.textSecondary,
                    fontSize = 13.sp,
                )
            }
            AccountSmallButton("刷新状态", enabled = true, onClick = onRefresh)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AccountChip("已下载（${downloaded.size}）", selected = tab == 0) {
                tab = 0
                pendingDelete = null
            }
            AccountChip("下载中 / 异常（${active.size}）", selected = tab == 1) {
                tab = 1
                pendingDelete = null
            }
        }

        pendingDelete?.let { task ->
            val downloading = task.status == OfflineDownloadStatus.DOWNLOADING ||
                task.status == OfflineDownloadStatus.WAITING
            ConfirmCard(
                message = if (downloading) {
                    "该影片正在下载，是否要取消下载？取消后将删除已下载的部分文件。"
                } else {
                    "删除下载任务将同时删除本地已保存的文件，是否继续删除「${task.title}」？"
                },
                confirmLabel = if (downloading) "取消下载" else "删除",
                danger = true,
                onCancel = { pendingDelete = null },
                onConfirm = {
                    pendingDelete = null
                    onDelete(task.id)
                },
            )
        }

        val shown = if (tab == 0) downloaded else active
        if (shown.isEmpty()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(AppColors.surfaceControl)
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    if (tab == 0) "没有已下载的影片" else "没有下载中的影片",
                    color = AppColors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                )
                Text(
                    if (tab == 0) {
                        "打开影片详情页点击「下载」并选择剧集，即可离线保存到本机。已下载文件被删除后，列表和剧集卡片会自动更新状态。"
                    } else {
                        "在影片详情页添加下载后，进行的任务和异常任务会显示在这里。"
                    },
                    color = AppColors.textSecondary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
            }
        } else {
            AccountMenuGroup {
                shown.forEach { task ->
                    OfflineDownloadCard(
                        task = task,
                        onPause = { onPause(task.id) },
                        onResume = { onResume(task.id) },
                        onDeleteRequest = { pendingDelete = task },
                    )
                }
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(AppColors.surfaceControl)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("离线下载", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Text(
                "离线下载会把影片实际保存到本机存储，可暂停、继续、重试或删除；播放缓存则是播放时预取临时内容，二者互不影响。",
                color = AppColors.textSecondary,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
            AdminPrimaryButton(
                label = "管理播放缓存",
                onClick = onOpenCache,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun OfflineDownloadCard(
    task: OfflineDownloadTask,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onDeleteRequest: () -> Unit,
) {
    val statusColor = when (task.status) {
        OfflineDownloadStatus.WAITING -> AppColors.textSecondary
        OfflineDownloadStatus.DOWNLOADING -> AppColors.brandBlue
        OfflineDownloadStatus.PAUSED -> AppColors.warning
        OfflineDownloadStatus.DOWNLOADED -> AppColors.success
        OfflineDownloadStatus.FAILED -> AppColors.danger
        OfflineDownloadStatus.MISSING -> AppColors.danger
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier
                    .size(74.dp, 48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(AppColors.surfaceElevated),
                contentAlignment = Alignment.Center,
            ) {
                val cover = task.cover.ifBlank { task.parentCover }
                if (cover.isNotBlank()) {
                    PosterImage(
                        path = cover,
                        title = task.title,
                        modifier = Modifier.fillMaxWidth(),
                        targetWidthPx = 180,
                    )
                } else {
                    Glyph(Glyphs.Download, null, size = 22.dp, color = AppColors.textTertiary)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = task.title.ifBlank { "未命名影片" },
                    color = AppColors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val extra = buildList {
                    if (task.parentTitle.isNotBlank() && task.parentTitle != task.title) add(task.parentTitle)
                    if (task.seasonNumber > 0) add("第 ${task.seasonNumber} 季")
                    if (task.episodeNumber > 0) add("第 ${task.episodeNumber} 集")
                    add(task.qualityLabel)
                }.joinToString(" · ")
                Text(
                    text = extra,
                    color = AppColors.textTertiary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = when (task.status) {
                        OfflineDownloadStatus.DOWNLOADED ->
                            "已下载 · ${formatFileSize(task.sizeBytes)}"
                        OfflineDownloadStatus.DOWNLOADING -> {
                            val speed = if (task.speedBytesPerSec > 0L) " · ${formatFileSize(task.speedBytesPerSec)}/s" else ""
                            val size = if (task.sizeBytes > 0L) " · ${formatFileSize(task.downloadedBytes)} / ${formatFileSize(task.sizeBytes)}" else ""
                            "${task.progressLabel}$speed$size"
                        }
                        else -> task.progressLabel
                    },
                    color = statusColor,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                when (task.status) {
                    OfflineDownloadStatus.WAITING, OfflineDownloadStatus.DOWNLOADING -> {
                        AccountSmallButton("暂停", enabled = true, onClick = onPause)
                        AccountSmallButton("取消", enabled = true, onClick = onDeleteRequest)
                    }
                    OfflineDownloadStatus.PAUSED -> {
                        AccountSmallButton("继续下载", enabled = true, onClick = onResume)
                        AccountSmallButton("删除", enabled = true, onClick = onDeleteRequest)
                    }
                    OfflineDownloadStatus.FAILED, OfflineDownloadStatus.MISSING -> {
                        AccountSmallButton("重试", enabled = true, onClick = onResume)
                        AccountSmallButton("删除", enabled = true, onClick = onDeleteRequest)
                    }
                    OfflineDownloadStatus.DOWNLOADED -> {
                        AccountSmallButton("删除", enabled = true, onClick = onDeleteRequest)
                    }
                }
            }
        }
        if (task.status == OfflineDownloadStatus.DOWNLOADING || task.status == OfflineDownloadStatus.PAUSED) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(50))
                    .background(AppColors.surfaceElevated),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(task.progress.coerceIn(0, 100) / 100f)
                        .height(5.dp)
                        .background(statusColor),
                )
            }
        }
        if (task.status == OfflineDownloadStatus.DOWNLOADED && task.savePath.isNotBlank()) {
            Text(
                text = "本地文件：${task.savePath}",
                color = AppColors.textTertiary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ---- Server settings page ---------------------------------------------------

@Composable
internal fun ServerSettingsAdminScreen(
    state: AccountUiState,
    onBack: () -> Unit,
    onLoad: () -> Unit,
    onSave: (MediaServerInfo) -> Unit,
    onFnConnect: () -> Unit,
    onChangeAccount: () -> Unit,
) {
    val account = state.account
    var showHost by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { onLoad() }

    AccountSubpage(title = "服务器设置", onBack = onBack) {
        if (account != null) {
            Text("当前服务器连接", color = AppColors.textSecondary, fontSize = 13.sp)
            AccountMenuGroup {
                Column(
                    Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AccountInfoLine("服务器名称", account.serverName.ifBlank { "--" })
                    AccountInfoLine(
                        "服务器地址",
                        if (showHost) AccountViewModel.bareHost(account.domain) else "***********",
                    ) {
                        Button(
                            onClick = { showHost = !showHost },
                            size = ButtonDefaults.Small,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AppColors.surfaceElevated,
                                contentColor = AppColors.textPrimary,
                            ),
                        ) {
                            Text(if (showHost) "隐藏" else "显示", fontSize = 12.sp)
                        }
                    }
                    AccountInfoLine("连接方式", AccountViewModel.connectionTypeLabel(account))
                    val fnId = AccountViewModel.fnIdForAccount(account)
                    if (fnId.isNotBlank()) {
                        AccountInfoLine("FN ID", fnId)
                    }
                    AccountInfoLine("连接偏好", state.fnConnectPreference.label)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AccountSmallButton("FN Connect 连接偏好", enabled = true, onClick = onFnConnect)
                AccountSmallButton("切换或重新登录", enabled = true, onClick = onChangeAccount)
            }
        } else {
            Text("未登录", color = AppColors.textSecondary, fontSize = 14.sp)
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("媒体服务器设置", color = AppColors.textSecondary, fontSize = 13.sp)
            AccountSmallButton(
                if (state.serverInfoLoading) "刷新中…" else "刷新",
                enabled = !state.serverInfoLoading,
                onClick = onLoad,
            )
        }
        when {
            state.serverInfoLoading && state.serverInfo == null -> AccountLoadingRow("正在读取服务器设置…")
            state.serverInfoError.isNotBlank() && state.serverInfo == null ->
                AccountErrorBlock(state.serverInfoError, onLoad)
            state.serverInfo != null -> ServerSettingsForm(
                info = state.serverInfo,
                gpus = state.serverGpus,
                saving = state.serverInfoSaving,
                message = state.serverInfoMessage,
                error = if (state.serverInfoError.isNotBlank()) state.serverInfoError else "",
                onSave = onSave,
            )
            else -> Text("暂无服务器设置数据", color = AppColors.textTertiary, fontSize = 14.sp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServerSettingsForm(
    info: MediaServerInfo,
    gpus: List<GpuInfo>,
    saving: Boolean,
    message: String,
    error: String,
    onSave: (MediaServerInfo) -> Unit,
) {
    var name by remember(info) { mutableStateOf(info.name) }
    var language by remember(info) { mutableStateOf(info.language) }
    var gpuAcc by remember(info) { mutableStateOf(info.gpuAcc) }
    var gpuPrefer by remember(info) { mutableStateOf(info.gpuPrefer) }
    var cpuAllow by remember(info) { mutableStateOf(info.cpuAllowDecoding) }
    var directEnable by remember(info) { mutableStateOf(info.directLinkEnable) }
    var directLevel by remember(info) { mutableStateOf(info.directLinkAllowedLevel) }
    var fileMonitor by remember(info) { mutableStateOf(info.fileMonitor) }

    val draft = info.copy(
        name = name.trim(),
        language = language,
        gpuAcc = gpuAcc,
        gpuPrefer = gpuPrefer,
        cpuAllowDecoding = cpuAllow,
        directLinkEnable = directEnable,
        directLinkAllowedLevel = directLevel,
        fileMonitor = fileMonitor,
    )

    AccountMenuGroup {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("基础设置", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            AdminTextField(
                label = "服务器名称",
                value = name,
                placeholder = "请输入服务器名称",
                onValueChange = { name = it },
            )
            Text("首选语言", color = AppColors.textSecondary, fontSize = 13.sp)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                info.supportedLanguages.forEach { code ->
                    AccountChip(languageLabel(code), selected = language == code) {
                        language = code
                    }
                }
            }
            Text(
                "作为语言相关设置项的默认选项，如字幕语言。可在每个媒体库设置中单独修改。",
                color = AppColors.textTertiary,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
        }
    }

    AccountMenuGroup {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("硬件加速", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            AdminSwitchRow(
                title = "启用 GPU 加速转码",
                description = "当前视频转码播放时将使用所选 GPU / VPU 加速处理",
                checked = gpuAcc,
                onCheckedChange = { gpuAcc = it },
            )
            if (gpuAcc) {
                if (gpus.isNotEmpty()) {
                    Text("首选 GPU", color = AppColors.textSecondary, fontSize = 13.sp)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        gpus.forEach { gpu ->
                            AccountChip(
                                label = "GPU ${gpu.sequence} ${gpu.model}".trim(),
                                selected = gpuPrefer == gpu.sequence,
                            ) {
                                gpuPrefer = gpu.sequence
                            }
                        }
                    }
                } else {
                    Text("未检测到可用的 GPU 设备", color = AppColors.warning, fontSize = 12.sp)
                }
                AdminSwitchRow(
                    title = "GPU 不支持时允许 CPU 解码",
                    description = "关闭后，GPU 不支持的视频格式将无法通过 CPU 转码播放",
                    checked = cpuAllow,
                    onCheckedChange = { cpuAllow = it },
                )
            }
        }
    }

    AccountMenuGroup {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("直链播放与媒体监控", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            AdminSwitchRow(
                title = "启用直链播放",
                description = "允许在受信任网络中直接拉取云盘或 STRM 媒体直链",
                checked = directEnable,
                onCheckedChange = { directEnable = it },
            )
            if (directEnable) {
                Text("允许使用直链播放的用户", color = AppColors.textSecondary, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AccountChip("仅管理员", selected = directLevel == 0) { directLevel = 0 }
                    AccountChip("所有用户", selected = directLevel == 1) { directLevel = 1 }
                }
            }
            AdminSwitchRow(
                title = "监控媒体文件更新",
                description = "媒体文件发生变化时自动刷新媒体库信息与元数据",
                checked = fileMonitor,
                onCheckedChange = { fileMonitor = it },
            )
        }
    }

    AccountMenuGroup {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("存储位置", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            AccountInfoLine("元数据位置", info.metaDir.ifBlank { "默认位置" })
            AccountInfoLine("转码缓存位置", info.cacheDir.ifBlank { "默认位置" })
            Text(
                "指定刮削产生的媒体元数据和图像的存储位置，以及转码播放时临时文件的存储位置。如需迁往其他存储卷，请在 fnOS 系统设置或网页端调整。",
                color = AppColors.textTertiary,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
        }
    }

    AdminFeedback(message)
    AdminFeedback(error, error = true)
    AdminPrimaryButton(
        label = if (saving) "正在保存…" else "保存服务器设置",
        enabled = !saving,
        onClick = { onSave(draft) },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun AdminSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = AppColors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            if (description.isNotBlank()) {
                Text(description, color = AppColors.textTertiary, fontSize = 12.sp, lineHeight = 17.sp)
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
    }
}

// ---- User management --------------------------------------------------------

@Composable
internal fun UserManagementScreen(
    state: AccountUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (MediaUserInfo) -> Unit,
    onUnlock: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    var pendingDelete by remember { mutableStateOf<MediaUserInfo?>(null) }
    var pendingUnlock by remember { mutableStateOf<MediaUserInfo?>(null) }
    LaunchedEffect(Unit) {
        if (state.adminUsers.isEmpty() && !state.adminUsersLoading && state.adminUsersError.isBlank()) {
            onRefresh()
        }
    }
    AccountSubpage(title = "用户管理", onBack = onBack) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("影视账号（${state.adminUsers.size}）", color = AppColors.textSecondary, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AccountSmallButton(
                    if (state.adminUsersLoading) "刷新中…" else "刷新",
                    enabled = !state.adminUsersLoading,
                    onClick = onRefresh,
                )
                AccountSmallButton("＋ 新增用户", enabled = !state.adminUserActionBusy, onClick = onAdd)
            }
        }
        AdminFeedback(state.adminUsersMessage)
        AdminFeedback(state.adminUsersError, error = true)

        pendingDelete?.let { user ->
            ConfirmCard(
                message = "确认删除用户「${user.username}」？删除后该用户将无法登录影视服务。",
                confirmLabel = if (state.adminUserActionBusy) "正在删除…" else "删除",
                danger = true,
                confirmEnabled = !state.adminUserActionBusy,
                onCancel = { pendingDelete = null },
                onConfirm = {
                    pendingDelete = null
                    onDelete(user.guid)
                },
            )
        }
        pendingUnlock?.let { user ->
            ConfirmCard(
                message = "确认解除该用户的封禁？",
                confirmLabel = if (state.adminUserActionBusy) "处理中…" else "解除封禁",
                confirmEnabled = !state.adminUserActionBusy,
                onCancel = { pendingUnlock = null },
                onConfirm = {
                    pendingUnlock = null
                    onUnlock(user.guid)
                },
            )
        }

        when {
            state.adminUsersLoading && state.adminUsers.isEmpty() -> AccountLoadingRow("正在读取用户列表…")
            state.adminUsersError.isNotBlank() && state.adminUsers.isEmpty() ->
                AccountErrorBlock(state.adminUsersError, onRefresh)
            state.adminUsers.isEmpty() -> Text("暂无用户数据", color = AppColors.textTertiary, fontSize = 14.sp)
            else -> AccountMenuGroup {
                state.adminUsers.forEach { user ->
                    UserAdminRow(
                        user = user,
                        busy = state.adminUserActionBusy,
                        onEdit = { onEdit(user) },
                        onDelete = { pendingDelete = user },
                        onUnlock = { pendingUnlock = user },
                    )
                }
            }
        }
    }
}

@Composable
private fun UserAdminRow(
    user: MediaUserInfo,
    busy: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onUnlock: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AccountAvatar(user.displayName.ifBlank { user.username }, 38.dp, 17.sp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = user.username.ifBlank { user.displayName },
                        color = AppColors.textPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (user.isAdmin) Pill("管理员", AppColors.brandBlue)
                    if (user.isBanned) Pill("已封禁", AppColors.danger)
                    if (user.isBanned && user.bannedUntil > 0L) {
                        Text(
                            "至 ${formatTaskTime(user.bannedUntil)}",
                            color = AppColors.danger,
                            fontSize = 11.sp,
                        )
                    }
                }
                Text(
                    text = "NAS 账号：${user.sourceName.ifBlank { "--" }}",
                    color = AppColors.textSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (user.isBanned) {
                    AccountSmallButton("解除封禁", enabled = !busy, onClick = onUnlock)
                }
                AccountSmallButton("编辑", enabled = !busy, onClick = onEdit)
                if (!user.isAdmin) {
                    AccountSmallButton("删除", enabled = !busy, onClick = onDelete)
                }
            }
        }
        val librarySummary = if (user.isAdmin || user.mediaPermission == MediaUserInfo.PERMISSION_ALL) {
            "全部媒体库"
        } else if (user.mediaPermission == MediaUserInfo.PERMISSION_PART) {
            user.mediaDbTitles.joinToString("、").ifBlank { "未选择媒体库" }
        } else {
            "无访问权限"
        }
        val login = if (user.lastLoginTimeSec > 0L) {
            formatTaskTime(user.lastLoginTimeSec)
        } else {
            "暂无登录记录"
        }
        Text(
            text = "可访问媒体库：$librarySummary · 最近登录：$login",
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UserFormScreen(
    state: AccountUiState,
    editingUser: MediaUserInfo?,
    onLoadDefaults: () -> Unit,
    onClearFeedback: () -> Unit,
    onCreate: (String, String, Int, List<String>) -> Unit,
    onUpdate: (String, String, String, Int, List<String>) -> Unit,
    onBack: () -> Unit,
) {
    val isCreate = editingUser == null
    val editingGuid = editingUser?.guid.orEmpty()
    val defaultPermission = state.defaultPermission
    val initialPermission = editingUser?.mediaPermission
        ?: defaultPermission?.mediaPermission
        ?: MediaUserInfo.PERMISSION_PART
    val initialGuids = editingUser?.mediaDbGuids
        ?: defaultPermission?.mediaDbGuids
        ?: state.adminLibraries.map { it.guid }

    var username by remember(editingGuid) { mutableStateOf(editingUser?.username.orEmpty()) }
    var password by remember(editingGuid) { mutableStateOf("") }
    var confirmPassword by remember(editingGuid) { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var showConfirm by remember { mutableStateOf(false) }
    var mediaPermission by remember(editingGuid) { mutableStateOf(initialPermission) }
    var selectedGuids by remember(editingGuid) { mutableStateOf(initialGuids.toSet()) }
    var localError by remember(editingGuid) { mutableStateOf("") }
    var seeded by remember(editingGuid) { mutableStateOf(!isCreate || defaultPermission != null) }

    LaunchedEffect(Unit) {
        onClearFeedback()
        if (isCreate) onLoadDefaults()
    }
    LaunchedEffect(defaultPermission) {
        if (!seeded && defaultPermission != null) {
            mediaPermission = defaultPermission.mediaPermission
            selectedGuids = defaultPermission.mediaDbGuids.toSet()
            seeded = true
        }
    }

    val adminEdit = editingUser?.isAdmin == true
    val permissionOptions = listOf(
        MediaUserInfo.PERMISSION_NONE to "无访问权限",
        MediaUserInfo.PERMISSION_ALL to "全部媒体库",
        MediaUserInfo.PERMISSION_PART to "部分媒体库",
    )

    AccountSubpage(title = if (isCreate) "新增用户" else "编辑用户", onBack = onBack) {
        if (isCreate) {
            Text(
                "创建新的影视账号，并设置可访问的媒体库范围。新用户默认不是影视管理员。",
                color = AppColors.textSecondary,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
        }
        AccountMenuGroup {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AdminTextField(
                    label = "用户名",
                    value = username,
                    placeholder = "请输入用户名",
                    onValueChange = {
                        username = it
                        localError = ""
                    },
                )
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        if (isCreate) "密码" else "新密码（不修改请留空）",
                        color = AppColors.textSecondary,
                        fontSize = 13.sp,
                    )
                    AccountSmallButton("随机密码", enabled = true) {
                        val random = generateRandomPassword()
                        password = random
                        confirmPassword = random
                        showPassword = true
                        showConfirm = true
                        localError = ""
                    }
                }
                AccountPasswordField(
                    label = if (isCreate) "密码" else "新密码",
                    value = password,
                    visible = showPassword,
                    imeAction = ImeAction.Next,
                    onToggleVisible = { showPassword = !showPassword },
                    onValueChange = {
                        password = it
                        localError = ""
                    },
                )
                AccountPasswordField(
                    label = "确认密码",
                    value = confirmPassword,
                    visible = showConfirm,
                    imeAction = ImeAction.Done,
                    onToggleVisible = { showConfirm = !showConfirm },
                    onValueChange = {
                        confirmPassword = it
                        localError = ""
                    },
                )
                Text(
                    if (isCreate) "密码长度不得少于 6 位" else "如不需要修改密码，保持新密码输入框为空即可",
                    color = AppColors.textTertiary,
                    fontSize = 12.sp,
                )
            }
        }

        if (!adminEdit) {
            Text("媒体库访问权限", color = AppColors.textSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            AccountMenuGroup {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        permissionOptions.forEach { (value, label) ->
                            AccountChip(label, selected = mediaPermission == value) {
                                mediaPermission = value
                                localError = ""
                            }
                        }
                    }
                    if (mediaPermission == MediaUserInfo.PERMISSION_PART) {
                        Text(
                            "至少选择 1 个可访问的媒体库：",
                            color = AppColors.textSecondary,
                            fontSize = 13.sp,
                        )
                        if (state.adminLibraries.isEmpty()) {
                            Text(
                                "暂无可选媒体库，请先刷新媒体库列表。",
                                color = AppColors.textTertiary,
                                fontSize = 12.sp,
                            )
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                state.adminLibraries.forEach { library ->
                                    val selected = library.guid in selectedGuids
                                    AccountChip(
                                        label = library.name.ifBlank { libraryCategoryLabel(library.category) },
                                        selected = selected,
                                    ) {
                                        selectedGuids = if (selected) {
                                            selectedGuids - library.guid
                                        } else {
                                            selectedGuids + library.guid
                                        }
                                        localError = ""
                                    }
                                }
                            }
                        }
                    }
                    if (mediaPermission == MediaUserInfo.PERMISSION_NONE) {
                        Text("该用户登录影视后将无法访问任何媒体库。", color = AppColors.textTertiary, fontSize = 12.sp)
                    } else if (mediaPermission == MediaUserInfo.PERMISSION_ALL) {
                        Text("该用户可以访问服务器上的全部媒体库。", color = AppColors.textTertiary, fontSize = 12.sp)
                    }
                }
            }
        } else {
            Text(
                "管理员默认可访问全部媒体库，无需单独配置媒体库权限。",
                color = AppColors.textTertiary,
                fontSize = 12.sp,
                lineHeight = 18.sp,
            )
        }

        AdminFeedback(state.adminUsersMessage)
        AdminFeedback(state.adminUsersError, error = true)
        AdminFeedback(localError, error = true)

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = onBack,
                enabled = !state.adminUserActionBusy,
                size = ButtonDefaults.Regular,
                colors = ButtonDefaults.buttonColors(
                    containerColor = AppColors.surfaceControl,
                    contentColor = AppColors.textPrimary,
                ),
            ) {
                Text("取消", fontSize = 15.sp)
            }
            AdminPrimaryButton(
                label = when {
                    state.adminUserActionBusy -> "正在保存…"
                    isCreate -> "创建用户"
                    else -> "保存修改"
                },
                enabled = !state.adminUserActionBusy,
                onClick = {
                    val validation = AccountViewModel.validateUserForm(
                        editingGuid = editingGuid,
                        username = username,
                        password = password,
                        confirmPassword = confirmPassword,
                    )
                    val permissionError = if (!adminEdit && mediaPermission == MediaUserInfo.PERMISSION_PART && selectedGuids.isEmpty()) {
                        "至少选择 1 个可访问的媒体库"
                    } else {
                        null
                    }
                    val error = validation ?: permissionError
                    if (error != null) {
                        localError = error
                        return@AdminPrimaryButton
                    }
                    localError = ""
                    val guids = if (mediaPermission == MediaUserInfo.PERMISSION_PART) {
                        selectedGuids.toList()
                    } else {
                        emptyList()
                    }
                    if (isCreate) {
                        onCreate(username.trim(), password, mediaPermission, guids)
                    } else {
                        onUpdate(editingGuid, username.trim(), password, mediaPermission, guids)
                    }
                },
            )
        }
    }
}

// ---- Media library management ----------------------------------------------

@Composable
internal fun LibraryManagementScreen(
    state: AccountUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onAdd: () -> Unit,
    onOpen: (String) -> Unit,
) {
    LaunchedEffect(Unit) {
        if (state.adminLibraries.isEmpty() && !state.adminLibrariesLoading && state.adminLibrariesError.isBlank()) {
            onRefresh()
        }
    }
    AccountSubpage(title = "媒体库管理", onBack = onBack) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("已挂载的媒体库（${state.adminLibraries.size}）", color = AppColors.textSecondary, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AccountSmallButton(
                    if (state.adminLibrariesLoading) "刷新中…" else "刷新",
                    enabled = !state.adminLibrariesLoading,
                    onClick = onRefresh,
                )
                AccountSmallButton("＋ 添加媒体库", enabled = true, onClick = onAdd)
            }
        }
        AdminFeedback(state.libraryMessage)
        AdminFeedback(state.libraryError, error = true)
        when {
            state.adminLibrariesLoading && state.adminLibraries.isEmpty() ->
                AccountLoadingRow("正在读取媒体库…")
            state.adminLibrariesError.isNotBlank() && state.adminLibraries.isEmpty() ->
                AccountErrorBlock(state.adminLibrariesError, onRefresh)
            state.adminLibraries.isEmpty() -> Text("暂无媒体库", color = AppColors.textTertiary, fontSize = 14.sp)
            else -> AccountMenuGroup {
                state.adminLibraries.forEach { library ->
                    LibraryAdminRow(library) { onOpen(library.guid) }
                }
            }
        }
        if (state.adminLibrariesError.isNotBlank() && state.adminLibraries.isNotEmpty()) {
            Text(state.adminLibrariesError, color = AppColors.danger, fontSize = 12.sp)
        }
        Text(
            "点击媒体库可进入管理页面，执行扫描、刷新元数据、编辑设置或删除媒体库。",
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            lineHeight = 18.sp,
        )
    }
}

@Composable
private fun LibraryAdminRow(
    library: AdminMediaLibrary,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .spatialHoverEffect()
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(AppColors.surfaceElevated),
            contentAlignment = Alignment.Center,
        ) {
            Glyph(Glyphs.Server, null, size = 22.dp, color = AppColors.brandBlue)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = library.name.ifBlank { "未命名媒体库" },
                    color = AppColors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Pill(libraryCategoryLabel(library.category), AppColors.brandBlue)
                if (library.refreshDisabled) {
                    Pill("刷新受限", AppColors.warning)
                }
            }
            Text(
                text = listOfNotNull(
                    "${library.dirList.size} 个目录",
                    languageLabel(library.language),
                    if (library.dirList.isNotEmpty()) library.dirList.first() else null,
                ).joinToString(" · "),
                color = AppColors.textTertiary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Glyph(Glyphs.Right, null, size = 18.dp, color = AppColors.textTertiary)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LibraryDetailScreen(
    state: AccountUiState,
    onBack: () -> Unit,
    onLoad: (String) -> Unit,
    onEdit: (AdminMediaLibrary) -> Unit,
    onScan: (String) -> Unit,
    onRefreshMeta: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    val guid = state.libraryDetailGuid
    val detail = state.libraryDetail
    var confirmDelete by remember(guid) { mutableStateOf(false) }

    LaunchedEffect(guid) {
        if (guid.isNotBlank() && detail == null && !state.libraryDetailLoading) {
            onLoad(guid)
        }
    }

    AccountSubpage(title = "媒体库详情", onBack = onBack) {
        when {
            detail == null && state.libraryDetailLoading -> AccountLoadingRow("正在读取媒体库详情…")
            detail == null -> AccountErrorBlock(
                state.libraryDetailError.ifBlank { "无法读取媒体库详情" },
            ) { if (guid.isNotBlank()) onLoad(guid) }
            else -> {
                AccountMenuGroup {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = detail.name.ifBlank { "未命名媒体库" },
                                    color = AppColors.textPrimary,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 20.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Pill(libraryCategoryLabel(detail.category), AppColors.brandBlue)
                                    if (detail.refreshDisabled) Pill("刷新受限", AppColors.warning)
                                }
                            }
                            AccountSmallButton(
                                if (state.libraryDetailLoading) "刷新中…" else "重新读取",
                                enabled = !state.libraryDetailLoading,
                                onClick = { if (guid.isNotBlank()) onLoad(guid) },
                            )
                        }
                        AccountInfoLine("分类", libraryCategoryLabel(detail.category))
                        AccountInfoLine("刮削语言", languageLabel(detail.language))
                        AccountInfoLine("字幕下载语言", languageLabel(detail.subtitleLanguage))
                        AccountInfoLine("自动下载字幕", if (detail.autoScrapSubtitle) "已开启" else "已关闭")
                        AccountInfoLine("包含成人内容", if (detail.includeAdult) "允许" else "不允许")
                        AccountInfoLine("优先本地 NFO", if (detail.preferLocalNfo) "已开启" else "已关闭")
                        AccountInfoLine("自动生成预览图", if (detail.autoProgressThumb) "已开启" else "已关闭")
                        AccountInfoLine(
                            "跳过小文件",
                            if (detail.skipFileSize > 0) "小于 ${detail.skipFileSize} 分钟" else "不跳过",
                        )
                        AccountInfoLine(
                            "显示方式",
                            if (detail.viewType == 1) "平铺显示" else "按文件夹显示",
                        )
                    }
                }

                AccountMenuGroup {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "媒体库目录（${detail.dirList.size}）",
                            color = AppColors.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                        )
                        if (detail.dirList.isEmpty()) {
                            Text("未配置目录", color = AppColors.textTertiary, fontSize = 13.sp)
                        } else {
                            detail.dirList.forEach { path ->
                                Text(
                                    text = path,
                                    color = AppColors.textSecondary,
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace,
                                    lineHeight = 19.sp,
                                )
                            }
                        }
                    }
                }

                AdminFeedback(state.libraryMessage)
                AdminFeedback(state.libraryError, error = true)
                AdminFeedback(state.libraryDetailError, error = true)

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AdminPrimaryButton(
                        label = if (state.libraryActionBusy) "处理中…" else "扫描媒体库",
                        enabled = !state.libraryActionBusy,
                        onClick = { onScan(detail.guid) },
                    )
                    Button(
                        onClick = { onRefreshMeta(detail.guid) },
                        enabled = !state.libraryActionBusy,
                        size = ButtonDefaults.Regular,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AppColors.surfaceElevated,
                            contentColor = AppColors.textPrimary,
                        ),
                    ) {
                        Text("刷新元数据", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Button(
                        onClick = { onEdit(detail) },
                        enabled = !state.libraryActionBusy,
                        size = ButtonDefaults.Regular,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AppColors.surfaceElevated,
                            contentColor = AppColors.textPrimary,
                        ),
                    ) {
                        Text("编辑媒体库", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    AdminDangerButton(
                        label = "删除媒体库",
                        enabled = !state.libraryActionBusy,
                        onClick = { confirmDelete = !confirmDelete },
                    )
                }

                if (confirmDelete) {
                    ConfirmCard(
                        message = "删除媒体库将无法撤销，确认删除？此操作仅将媒体库从影视服务器中移除，媒体文件将不会受到影响。",
                        confirmLabel = if (state.libraryActionBusy) "正在删除…" else "删除媒体库",
                        danger = true,
                        confirmEnabled = !state.libraryActionBusy,
                        onCancel = { confirmDelete = false },
                        onConfirm = {
                            confirmDelete = false
                            onDelete(detail.guid)
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LibraryFormScreen(
    state: AccountUiState,
    editingLibrary: AdminMediaLibrary?,
    onLoadDirs: () -> Unit,
    onCreate: (AdminMediaLibrary) -> Unit,
    onUpdate: (AdminMediaLibrary) -> Unit,
    onBack: () -> Unit,
) {
    val isCreate = editingLibrary == null
    val editingGuid = editingLibrary?.guid.orEmpty()
    val languages = remember(state.serverInfo?.supportedLanguages) {
        (state.serverInfo?.supportedLanguages ?: listOf("zh-CN", "en"))
            .ifEmpty { listOf("zh-CN", "en") }
    }
    var name by remember(editingGuid) { mutableStateOf(editingLibrary?.name.orEmpty()) }
    var category by remember(editingGuid) { mutableStateOf(editingLibrary?.category ?: "Movie") }
    var dirs by remember(editingGuid) { mutableStateOf(editingLibrary?.dirList.orEmpty()) }
    var language by remember(editingGuid) { mutableStateOf(editingLibrary?.language ?: "zh-CN") }
    var subtitleLanguage by remember(editingGuid) {
        mutableStateOf(editingLibrary?.subtitleLanguage ?: editingLibrary?.language ?: "zh-CN")
    }
    var includeAdult by remember(editingGuid) { mutableStateOf(editingLibrary?.includeAdult ?: false) }
    var autoScrapSubtitle by remember(editingGuid) { mutableStateOf(editingLibrary?.autoScrapSubtitle ?: true) }
    var preferLocalNfo by remember(editingGuid) { mutableStateOf(editingLibrary?.preferLocalNfo ?: true) }
    var autoProgressThumb by remember(editingGuid) { mutableStateOf(editingLibrary?.autoProgressThumb ?: true) }
    var viewType by remember(editingGuid) { mutableStateOf(editingLibrary?.viewType ?: 0) }
    var customDir by remember { mutableStateOf("") }
    var localError by remember(editingGuid) { mutableStateOf("") }

    LaunchedEffect(Unit) {
        onLoadDirs()
    }

    val categories = remember(editingLibrary?.category) {
        buildList {
            add("Movie" to "电影")
            add("TV" to "剧集")
            add("Mix" to "混合视频")
            add("Others" to "其他视频")
            val current = editingLibrary?.category.orEmpty()
            if (current.isNotBlank() && none { it.first == current }) {
                add(current to libraryCategoryLabel(current))
            }
        }
    }
    val languageOptions = remember(languages, language, subtitleLanguage) {
        (languages + listOf(language, subtitleLanguage)).filter { it.isNotBlank() }.distinct()
    }
    val availableDirs = remember(state.authorizedDirs, dirs, customDir) {
        buildList {
            addAll(state.authorizedDirs.map { it.path })
            addAll(dirs)
        }.filter { it.isNotBlank() }.distinct()
    }

    AccountSubpage(title = if (isCreate) "添加媒体库" else "编辑媒体库", onBack = onBack) {
        AccountMenuGroup {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("基本信息", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                AdminTextField(
                    label = "媒体库名称",
                    value = name,
                    placeholder = "请输入媒体库名称",
                    onValueChange = {
                        name = it
                        localError = ""
                    },
                )
                Text("媒体库分类", color = AppColors.textSecondary, fontSize = 13.sp)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    categories.forEach { (value, label) ->
                        AccountChip(label, selected = category == value) {
                            category = value
                            localError = ""
                        }
                    }
                }
                if (category == "Others") {
                    Text("显示方式", color = AppColors.textSecondary, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AccountChip("按文件夹显示", selected = viewType == 0) { viewType = 0 }
                        AccountChip("平铺显示", selected = viewType == 1) { viewType = 1 }
                    }
                }
            }
        }

        Text("媒体库目录", color = AppColors.textSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        AccountMenuGroup {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "选择 NAS 上允许影视访问的文件夹，或手动输入目录路径。",
                    color = AppColors.textTertiary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
                if (state.authorizedDirsError.isNotBlank()) {
                    Text(state.authorizedDirsError, color = AppColors.warning, fontSize = 12.sp)
                }
                if (availableDirs.isEmpty()) {
                    Text("暂未获取到可访问目录，可在下方手动输入。", color = AppColors.textTertiary, fontSize = 12.sp)
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        availableDirs.forEach { path ->
                            val selected = path in dirs
                            AccountChip(path, selected = selected) {
                                dirs = if (selected) dirs - path else (dirs + path).distinct()
                                localError = ""
                            }
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AdminTextField(
                        label = "添加目录路径",
                        value = customDir,
                        placeholder = "/vol1/1000/影视",
                        onValueChange = { customDir = it },
                        modifier = Modifier.weight(1f),
                    )
                    AccountSmallButton("添加", enabled = customDir.isNotBlank()) {
                        val path = customDir.trim().trimEnd('/')
                        if (path.isNotBlank()) {
                            dirs = (dirs + path).distinct()
                            customDir = ""
                            localError = ""
                        }
                    }
                }
                Text(
                    "已选目录（${dirs.size}）：" + dirs.joinToString("、").ifBlank { "无" },
                    color = AppColors.textSecondary,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
            }
        }

        AccountMenuGroup {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("语言与刮削", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text("元数据语言", color = AppColors.textSecondary, fontSize = 13.sp)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    languageOptions.forEach { code ->
                        AccountChip(languageLabel(code), selected = language == code) { language = code }
                    }
                }
                Text("字幕下载语言", color = AppColors.textSecondary, fontSize = 13.sp)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    languageOptions.forEach { code ->
                        AccountChip(languageLabel(code), selected = subtitleLanguage == code) {
                            subtitleLanguage = code
                        }
                    }
                }
                AdminSwitchRow(
                    title = "包含成人内容",
                    description = "允许从第三方公开数据库匹配成人内容",
                    checked = includeAdult,
                    onCheckedChange = { includeAdult = it },
                )
                AdminSwitchRow(
                    title = "自动下载字幕",
                    description = "对未内嵌字幕的媒体文件自动从互联网下载字幕",
                    checked = autoScrapSubtitle,
                    onCheckedChange = { autoScrapSubtitle = it },
                )
                AdminSwitchRow(
                    title = "优先使用本地 NFO",
                    description = "媒体目录存在 NFO 文件时优先读取本地元数据",
                    checked = preferLocalNfo,
                    onCheckedChange = { preferLocalNfo = it },
                )
                AdminSwitchRow(
                    title = "自动生成预览图",
                    description = "播放进度预览缩略图，关闭可减少资源占用",
                    checked = autoProgressThumb,
                    onCheckedChange = { autoProgressThumb = it },
                )
            }
        }

        AdminFeedback(state.libraryFormError, error = true)
        AdminFeedback(localError, error = true)

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = onBack,
                enabled = !state.libraryFormBusy,
                size = ButtonDefaults.Regular,
                colors = ButtonDefaults.buttonColors(
                    containerColor = AppColors.surfaceControl,
                    contentColor = AppColors.textPrimary,
                ),
            ) {
                Text("取消", fontSize = 15.sp)
            }
            AdminPrimaryButton(
                label = when {
                    state.libraryFormBusy -> "正在保存…"
                    isCreate -> "创建媒体库"
                    else -> "保存修改"
                },
                enabled = !state.libraryFormBusy,
                onClick = {
                    val trimmed = name.trim()
                    if (trimmed.isBlank()) {
                        localError = "请输入媒体库名称"
                        return@AdminPrimaryButton
                    }
                    if (dirs.isEmpty()) {
                        localError = "请至少选择一个媒体库目录"
                        return@AdminPrimaryButton
                    }
                    localError = ""
                    val base = editingLibrary
                    val library = AdminMediaLibrary(
                        guid = base?.guid.orEmpty(),
                        name = trimmed,
                        category = category,
                        dirList = dirs,
                        language = language,
                        includeAdult = includeAdult,
                        autoScrapSubtitle = autoScrapSubtitle,
                        subtitleLanguage = subtitleLanguage,
                        preferLocalNfo = preferLocalNfo,
                        skipFileSize = base?.skipFileSize ?: 0,
                        autoProgressThumb = autoProgressThumb,
                        viewType = if (category == "Others") viewType else base?.viewType ?: 0,
                        poster = base?.poster.orEmpty(),
                        posters = base?.posters.orEmpty(),
                        posterType = base?.posterType ?: 0,
                        refreshDisabled = base?.refreshDisabled ?: false,
                        rawJson = base?.rawJson ?: "{}",
                    )
                    if (isCreate) onCreate(library) else onUpdate(library)
                },
            )
        }
    }
}

// ---- Task plans -------------------------------------------------------------

@Composable
internal fun SchedulePlanScreen(
    state: AccountUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onSwitch: (Boolean) -> Unit,
) {
    LaunchedEffect(Unit) {
        if (!state.scheduleLoaded && !state.scheduleLoading) onRefresh()
    }
    AccountSubpage(title = "任务计划", onBack = onBack) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("媒体服务计划任务", color = AppColors.textSecondary, fontSize = 13.sp)
            AccountSmallButton(
                if (state.scheduleLoading) "刷新中…" else "刷新",
                enabled = !state.scheduleLoading,
                onClick = onRefresh,
            )
        }

        when {
            state.scheduleLoading && state.scheduleItems.isEmpty() && state.scheduleSwitchEnabled == null ->
                AccountLoadingRow("正在读取任务计划…")
            state.scheduleError.isNotBlank() && state.scheduleItems.isEmpty() && state.scheduleSwitchEnabled == null ->
                AccountErrorBlock(state.scheduleError, onRefresh)
            else -> {
                AccountMenuGroup {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    "每日自动执行任务",
                                    color = AppColors.textPrimary,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 15.sp,
                                )
                                Text(
                                    "每天凌晨自动执行任务，以提升日常使用影视的体验。",
                                    color = AppColors.textTertiary,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                )
                            }
                            if (state.scheduleSaving) {
                                CircularProgressIndicator(Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                            }
                            Switch(
                                checked = state.scheduleSwitchEnabled == true,
                                enabled = state.scheduleSwitchEnabled != null && !state.scheduleSaving,
                                onCheckedChange = onSwitch,
                            )
                        }
                        if (state.scheduleSwitchEnabled == null) {
                            Text(
                                "当前服务器未返回任务计划开关状态。",
                                color = AppColors.textTertiary,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
                AdminFeedback(state.scheduleMessage)
                AdminFeedback(state.scheduleError, error = true)

                if (state.scheduleItems.isEmpty()) {
                    Text("暂无任务计划", color = AppColors.textTertiary, fontSize = 14.sp)
                } else {
                    AccountMenuGroup {
                        state.scheduleItems.forEach { item -> ScheduleAdminRow(item) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScheduleAdminRow(item: TaskScheduleItem) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = item.title,
                color = AppColors.textPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            item.enabled?.let { enabled ->
                Pill(if (enabled) "正常" else "已停用", if (enabled) AppColors.success else AppColors.danger)
            }
        }
        if (item.description.isNotBlank()) {
            Text(item.description, color = AppColors.textSecondary, fontSize = 13.sp, lineHeight = 18.sp)
        }
        val lastEnd = item.lastRunEndTimeMs.takeIf { it > 0L } ?: item.lastRunStartTimeMs
        val total = if (item.totalCount > 0) item.finishedCount.coerceAtMost(item.totalCount) else 0
        val progressText = if (item.totalCount > 0) {
            " · 进度 ${item.finishedCount}/${item.totalCount}"
        } else {
            ""
        }
        val scheduleText = item.schedule.takeIf { it.isNotBlank() }?.let { " · 计划 $it" }.orEmpty()
        Text(
            text = "上次执行：${formatTaskTime(lastEnd)}$progressText$scheduleText",
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
        if (total in 1 until (item.totalCount.coerceAtLeast(1) + 1) && item.totalCount > 0) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(50))
                    .background(AppColors.surfaceElevated),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(item.finishedCount.coerceIn(0, item.totalCount) / item.totalCount.toFloat())
                        .height(4.dp)
                        .background(AppColors.brandBlue),
                )
            }
        }
    }
}
