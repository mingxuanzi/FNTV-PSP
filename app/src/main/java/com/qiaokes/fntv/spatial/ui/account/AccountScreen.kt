package com.qiaokes.fntv.spatial.ui.account

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import com.pico.spatial.ui.design.TextFieldDefaults
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.qiaokes.fntv.spatial.domain.model.AccountConfig
import com.qiaokes.fntv.spatial.domain.model.AppThemeMode
import com.qiaokes.fntv.spatial.domain.model.DecoderMode
import com.qiaokes.fntv.spatial.domain.model.FnConnectPreference
import com.qiaokes.fntv.spatial.domain.model.LoginHistoryItem
import com.qiaokes.fntv.spatial.domain.model.MediaLibrary
import com.qiaokes.fntv.spatial.domain.model.MediaUserInfo
import com.qiaokes.fntv.spatial.domain.model.TaskScheduleItem
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.common.PageHorizontalPadding
import com.qiaokes.fntv.spatial.ui.common.Pill
import com.qiaokes.fntv.spatial.ui.common.ScreenTitle
import com.qiaokes.fntv.spatial.ui.common.formatFileSize
import com.qiaokes.fntv.spatial.ui.player.PlaybackCacheSection
import com.qiaokes.fntv.spatial.ui.theme.AppColors

private enum class AccountPage {
    MAIN,
    SWITCH_ACCOUNT,
    PLAYBACK_PREFERENCES,
    PLAYBACK_CACHE,
    CHANGE_PASSWORD,
    APPEARANCE,
    DOWNLOADS,
    SERVER_SETTINGS,
    USERS,
    USER_FORM,
    LIBRARIES,
    LIBRARY_DETAIL,
    LIBRARY_FORM,
    SCHEDULES,
    SETTINGS,
    FN_CONNECT,
    LOG_REPORT,
}

@Composable
internal fun AccountRoute(
    onBack: () -> Unit,
    onAccountSwitched: () -> Unit,
) {
    val viewModel: AccountViewModel = viewModel(factory = AccountViewModel.Factory)
    val state by viewModel.state.collectAsStateWithLifecycle()
    var pageStack by remember { mutableStateOf(listOf(AccountPage.MAIN)) }
    var editingUserGuid by remember { mutableStateOf("") }
    var editingLibraryGuid by remember { mutableStateOf("") }
    val page = pageStack.lastOrNull() ?: AccountPage.MAIN

    fun open(target: AccountPage) {
        if (pageStack.lastOrNull() != target) pageStack = pageStack + target
    }

    fun back() {
        if (pageStack.size > 1) pageStack = pageStack.dropLast(1)
    }

    when (page) {
        AccountPage.MAIN -> AccountMainScreen(
            state = state,
            onBack = onBack,
            onSettings = { open(AccountPage.SETTINGS) },
            onOpen = ::open,
        )
        AccountPage.SWITCH_ACCOUNT -> SwitchAccountScreen(
            state = state,
            onBack = {
                viewModel.clearSwitchError()
                back()
            },
            onSwitch = { item -> viewModel.switchAccount(item, onAccountSwitched) },
            onUseOtherAccount = viewModel::useOtherAccount,
        )
        AccountPage.PLAYBACK_PREFERENCES -> PlaybackPreferencesScreen(
            onBack = { back() },
        )
        AccountPage.PLAYBACK_CACHE -> PlaybackCacheScreen(onBack = { back() })
        AccountPage.CHANGE_PASSWORD -> ChangePasswordScreen(
            state = state,
            onChange = viewModel::changePassword,
            onClearFeedback = viewModel::clearPasswordFeedback,
            onBack = {
                viewModel.clearPasswordFeedback()
                back()
            },
        )
        AccountPage.APPEARANCE -> AppearanceScreen(
            state = state,
            onSelect = viewModel::setAppearanceMode,
            onBack = { back() },
        )
        AccountPage.DOWNLOADS -> OfflineDownloadsScreen(
            state = state,
            onBack = { back() },
            onOpenCache = { open(AccountPage.PLAYBACK_CACHE) },
            onRefresh = viewModel::refreshDownloadDiskStatus,
            onPause = viewModel::pauseDownload,
            onResume = viewModel::resumeDownload,
            onDelete = viewModel::deleteDownload,
        )
        AccountPage.SERVER_SETTINGS -> ServerSettingsAdminScreen(
            state = state,
            onBack = { back() },
            onLoad = viewModel::refreshServerInfo,
            onSave = viewModel::saveServerInfo,
            onFnConnect = { open(AccountPage.FN_CONNECT) },
            onChangeAccount = { open(AccountPage.SWITCH_ACCOUNT) },
        )
        AccountPage.USERS -> UserManagementScreen(
            state = state,
            onBack = { back() },
            onRefresh = viewModel::refreshUsers,
            onAdd = {
                editingUserGuid = ""
                viewModel.clearUserFeedback()
                viewModel.refreshDefaultPermission()
                if (state.adminLibraries.isEmpty()) viewModel.refreshLibraries()
                open(AccountPage.USER_FORM)
            },
            onEdit = { user ->
                editingUserGuid = user.guid
                viewModel.clearUserFeedback()
                if (state.adminLibraries.isEmpty()) viewModel.refreshLibraries()
                open(AccountPage.USER_FORM)
            },
            onUnlock = viewModel::unlockUser,
            onDelete = viewModel::deleteUser,
        )
        AccountPage.USER_FORM -> UserFormScreen(
            state = state,
            editingUser = state.adminUsers.firstOrNull { it.guid == editingUserGuid },
            onLoadDefaults = viewModel::refreshDefaultPermission,
            onClearFeedback = viewModel::clearUserFeedback,
            onCreate = { username, password, permission, guids ->
                viewModel.createUser(username, password, permission, guids) { back() }
            },
            onUpdate = { guid, username, password, permission, guids ->
                viewModel.updateUser(guid, username, password, permission, guids) { back() }
            },
            onBack = { back() },
        )
        AccountPage.LIBRARIES -> LibraryManagementScreen(
            state = state,
            onBack = { back() },
            onRefresh = viewModel::refreshLibraries,
            onAdd = {
                editingLibraryGuid = ""
                viewModel.loadAuthorizedDirs(true)
                open(AccountPage.LIBRARY_FORM)
            },
            onOpen = { guid ->
                viewModel.openLibraryDetail(guid)
                open(AccountPage.LIBRARY_DETAIL)
            },
        )
        AccountPage.LIBRARY_DETAIL -> LibraryDetailScreen(
            state = state,
            onBack = { back() },
            onLoad = { guid -> viewModel.openLibraryDetail(guid) },
            onEdit = { library ->
                editingLibraryGuid = library.guid
                viewModel.loadAuthorizedDirs(true)
                open(AccountPage.LIBRARY_FORM)
            },
            onScan = viewModel::scanLibrary,
            onRefreshMeta = viewModel::refreshLibraryMetadata,
            onDelete = { guid ->
                viewModel.deleteLibrary(guid) { back() }
            },
        )
        AccountPage.LIBRARY_FORM -> {
            val editing = if (editingLibraryGuid.isBlank()) {
                null
            } else {
                state.libraryDetail?.takeIf { it.guid == editingLibraryGuid }
                    ?: state.adminLibraries.firstOrNull { it.guid == editingLibraryGuid }
            }
            LibraryFormScreen(
                state = state,
                editingLibrary = editing,
                onLoadDirs = viewModel::loadAuthorizedDirs,
                onCreate = { library ->
                    viewModel.createLibrary(library) { back() }
                },
                onUpdate = { library ->
                    viewModel.updateLibrary(library) { back() }
                },
                onBack = { back() },
            )
        }
        AccountPage.SCHEDULES -> SchedulePlanScreen(
            state = state,
            onBack = { back() },
            onRefresh = viewModel::refreshSchedules,
            onSwitch = viewModel::setScheduleSwitch,
        )
        AccountPage.SETTINGS -> SettingsScreen(
            state = state,
            onBack = { back() },
            onFnConnect = { open(AccountPage.FN_CONNECT) },
            onLogReport = { open(AccountPage.LOG_REPORT) },
            onClearCache = viewModel::clearAppCache,
            onLogout = viewModel::logout,
        )
        AccountPage.FN_CONNECT -> FnConnectScreen(
            state = state,
            onSelect = viewModel::setFnConnectPreference,
            onProbe = viewModel::probeFnConnect,
            onBack = { back() },
        )
        AccountPage.LOG_REPORT -> LogReportScreen(
            state = state,
            buildDiagnosticInfo = viewModel::buildDiagnosticInfo,
            onBack = { back() },
        )
    }
}

@Composable
internal fun AccountAvatar(
    name: String,
    size: Dp = 36.dp,
    fontSize: TextUnit = 16.sp,
) {
    val initial = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "飞"
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(0xFFDD6D8E)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = fontSize,
        )
    }
}

@Composable
private fun AccountMainScreen(
    state: AccountUiState,
    onBack: () -> Unit,
    onSettings: () -> Unit,
    onOpen: (AccountPage) -> Unit,
) {
    val account = state.account
    var showHost by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = PageHorizontalPadding, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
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
            Spacer(Modifier.width(12.dp))
            Text(
                text = "账户",
                color = AppColors.textPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 24.sp,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = onSettings,
                size = IconButtonDefaults.Regular,
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = AppColors.surfaceElevated,
                    contentColor = AppColors.textPrimary,
                ),
                modifier = Modifier.semantics { contentDescription = "设置" },
            ) {
                Glyph(Glyphs.Settings, "设置", size = 22.dp)
            }
        }
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PageHorizontalPadding)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (account == null) {
                Text("未登录", color = AppColors.textSecondary, fontSize = 16.sp)
            } else {
                AccountProfileHeader(
                    account = account,
                    displayName = state.displayName,
                    showHost = showHost,
                    onToggleHost = { showHost = !showHost },
                )
            }

            AccountMenuGroup {
                AccountMenuRow("切换账号", "⇄") { onOpen(AccountPage.SWITCH_ACCOUNT) }
                AccountMenuRow("播放偏好", Glyphs.Play) { onOpen(AccountPage.PLAYBACK_PREFERENCES) }
                AccountMenuRow("播放缓存", Glyphs.Window) { onOpen(AccountPage.PLAYBACK_CACHE) }
                AccountMenuRow("修改密码", Glyphs.Lock) { onOpen(AccountPage.CHANGE_PASSWORD) }
                AccountMenuRow("外观", Glyphs.Brightness) { onOpen(AccountPage.APPEARANCE) }
            }
            AccountMenuGroup {
                AccountMenuRow("我的下载", Glyphs.SortDesc) { onOpen(AccountPage.DOWNLOADS) }
            }
            AccountMenuGroup {
                AccountMenuRow("服务器设置", Glyphs.Server) { onOpen(AccountPage.SERVER_SETTINGS) }
                AccountMenuRow("用户管理", Glyphs.User) { onOpen(AccountPage.USERS) }
                AccountMenuRow("媒体库管理", Glyphs.Episodes) { onOpen(AccountPage.LIBRARIES) }
                AccountMenuRow("任务计划", "☰") { onOpen(AccountPage.SCHEDULES) }
            }
        }
    }
}

@Composable
private fun AccountProfileHeader(
    account: AccountConfig,
    displayName: String,
    showHost: Boolean,
    onToggleHost: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        AccountAvatar(
            name = displayName.ifBlank { account.account },
            size = 84.dp,
            fontSize = 36.sp,
        )
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = displayName.ifBlank { account.account },
                    color = AppColors.textPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 26.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (account.isAdmin) {
                    Pill(text = "管理员", color = AppColors.brandBlue)
                }
            }
            Text(
                text = account.account,
                color = AppColors.textSecondary,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Glyph(Glyphs.Server, null, size = 16.dp, color = AppColors.warning)
                Text(
                    text = buildString {
                        append(AccountViewModel.connectionTypeLabel(account))
                        append(" | ")
                        append(if (showHost) AccountViewModel.bareHost(account.domain) else "***********")
                    },
                    color = AppColors.textSecondary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                IconButton(
                    onClick = onToggleHost,
                    size = IconButtonDefaults.Small,
                    colors = IconButtonDefaults.iconButtonColors(
                        Color.Transparent,
                        AppColors.textTertiary,
                    ),
                    modifier = Modifier.semantics {
                        contentDescription = if (showHost) "隐藏服务器地址" else "显示服务器地址"
                    },
                ) {
                    Glyph(if (showHost) Glyphs.Eye else Glyphs.EyeOff, null, size = 17.dp)
                }
            }
            if (account.serverName.isNotBlank()) {
                Text(
                    text = "服务器：${account.serverName}",
                    color = AppColors.textTertiary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun AccountMenuGroup(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(AppColors.surfaceControl)
            .border(1.dp, AppColors.divider, RoundedCornerShape(20.dp)),
    ) {
        content()
    }
}

@Composable
internal fun AccountMenuRow(
    title: String,
    symbol: String,
    trailing: String = "",
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .spatialHoverEffect()
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier.size(26.dp),
            contentAlignment = Alignment.Center,
        ) {
            Glyph(
                symbol = symbol,
                contentDescription = null,
                size = 22.dp,
                color = if (danger) AppColors.danger else AppColors.textPrimary,
            )
        }
        Text(
            text = title,
            color = if (danger) AppColors.danger else AppColors.textPrimary,
            fontWeight = FontWeight.SemiBold,
            fontSize = 17.sp,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (trailing.isNotBlank()) {
            Text(
                text = trailing,
                color = AppColors.textSecondary,
                fontSize = 14.sp,
                maxLines = 1,
            )
        }
        Glyph(Glyphs.Right, null, size = 18.dp, color = AppColors.textTertiary)
    }
}

@Composable
internal fun AccountSubpage(
    title: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        ScreenTitle(title = title, onBack = onBack)
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PageHorizontalPadding)
                .padding(top = 6.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            content()
        }
    }
}

@Composable
private fun SwitchAccountScreen(
    state: AccountUiState,
    onBack: () -> Unit,
    onSwitch: (LoginHistoryItem) -> Unit,
    onUseOtherAccount: () -> Unit,
) {
    AccountSubpage(title = "切换账号", onBack = onBack) {
        state.account?.let { current ->
            Text("当前账号", color = AppColors.textSecondary, fontSize = 13.sp)
            AccountMenuGroup {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    AccountAvatar(current.account, 44.dp, 19.sp)
                    Column(Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = state.displayName.ifBlank { current.account },
                                color = AppColors.textPrimary,
                                fontWeight = FontWeight.Bold,
                                fontSize = 17.sp,
                            )
                            if (current.isAdmin) {
                                Pill("管理员", color = AppColors.brandBlue)
                            }
                        }
                        Text(
                            text = "${current.account} · ${AccountViewModel.connectionTypeLabel(current)}",
                            color = AppColors.textTertiary,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Glyph(Glyphs.Check, "当前账号", size = 20.dp, color = AppColors.brandBlue)
                }
            }
        }
        Text("已保存的账号", color = AppColors.textSecondary, fontSize = 13.sp)
        if (state.history.isEmpty()) {
            Text(
                text = "暂无可切换的已保存账号",
                color = AppColors.textTertiary,
                fontSize = 14.sp,
            )
        } else {
            AccountMenuGroup {
                state.history.forEach { item ->
                    val isCurrent = state.account?.let { current ->
                        current.account == item.account &&
                            AccountViewModel.normalizeHost(current.domain) ==
                            AccountViewModel.normalizeHost(item.domain)
                    } == true
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !state.switchingAccount) { onSwitch(item) }
                            .spatialHoverEffect()
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        AccountAvatar(item.account, 40.dp, 17.sp)
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = item.account.ifBlank { "未命名账号" },
                                color = AppColors.textPrimary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 16.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${AccountViewModel.bareHost(item.domain)} · ${
                                    if (item.password.isBlank()) "需重新登录" else "已保存登录信息"
                                }",
                                color = AppColors.textTertiary,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isCurrent) {
                            Pill("当前", color = AppColors.brandBlue)
                        } else if (state.switchingAccount) {
                            Glyph(Glyphs.Refresh, null, size = 18.dp, color = AppColors.textTertiary)
                        } else {
                            Glyph(Glyphs.Right, null, size = 18.dp, color = AppColors.textTertiary)
                        }
                    }
                }
            }
        }
        if (state.switchingAccount) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(Modifier.size(18.dp))
                Text("正在切换账号…", color = AppColors.textSecondary, fontSize = 13.sp)
            }
        }
        if (state.switchError.isNotBlank()) {
            Text(state.switchError, color = AppColors.danger, fontSize = 13.sp, lineHeight = 18.sp)
        }
        Button(
            onClick = onUseOtherAccount,
            size = ButtonDefaults.Regular,
            colors = ButtonDefaults.buttonColors(
                containerColor = AppColors.surfaceElevated,
                contentColor = AppColors.textPrimary,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("使用其他账号登录", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
        Text(
            "选择已保存密码的账号将直接切换；没有保存密码的账号会回到登录页重新验证。",
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            lineHeight = 18.sp,
        )
    }
}

@Composable
private fun PlaybackPreferencesScreen(onBack: () -> Unit) {
    val controller = AppGraph.playerController
    val playerState by controller.state.collectAsStateWithLifecycle()
    AccountSubpage(title = "播放偏好", onBack = onBack) {
        AccountMenuGroup {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
                AccountSwitchRow(
                    title = "自动跳过片头",
                    description = "片源提供章节信息时自动跳过片头与片尾",
                    checked = playerState.autoSkip,
                    onCheckedChange = { controller.setAutoSkip(it) },
                )
            }
        }
        Text("解码方式", color = AppColors.textSecondary, fontSize = 13.sp)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AccountChip("硬解码", playerState.decoderMode == DecoderMode.HARDWARE) {
                controller.setDecoderMode(DecoderMode.HARDWARE)
            }
            AccountChip("软解码", playerState.decoderMode == DecoderMode.SOFTWARE) {
                controller.setDecoderMode(DecoderMode.SOFTWARE)
            }
        }
        Text(
            "软解码兼容 SDR H.264；HDR / 杜比视界片源会自动改用硬件直通。",
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            lineHeight = 18.sp,
        )
        AccountMenuGroup {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
                AccountSwitchRow(
                    title = "杜比视界直通",
                    description = "使用系统杜比解码器，根据实际解码结果匹配色域",
                    checked = playerState.dolbyVision,
                    onCheckedChange = { controller.setDolbyVision(it) },
                )
                Spacer(Modifier.height(8.dp))
                AccountSwitchRow(
                    title = "HDR / 广色域输出",
                    description = "自动匹配 HDR 或 P3。关闭后使用 SDR，仍优先使用 10 位输出",
                    checked = playerState.wideOutput,
                    onCheckedChange = { controller.setWideOutput(it) },
                )
                Spacer(Modifier.height(8.dp))
                AccountSwitchRow(
                    title = "HDR 暗场细节",
                    description = "按亮度提亮 HDR 暗部，黑位与高光保持不变",
                    checked = playerState.hdrDarkDetail,
                    onCheckedChange = { controller.setHdrDarkDetail(it) },
                )
                Spacer(Modifier.height(8.dp))
                AccountSwitchRow(
                    title = "空间音频（PICO 空间声场）",
                    description = "开启后 5.1 / 7.1 音轨通过 PICO 空间声场输出",
                    checked = playerState.spatialAudio,
                    onCheckedChange = { controller.setSpatialAudio(it) },
                )
            }
        }
        Text(
            "以上偏好会保存到本机，并用于之后的播放。",
            color = AppColors.textTertiary,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun PlaybackCacheScreen(onBack: () -> Unit) {
    AccountSubpage(title = "播放缓存", onBack = onBack) {
        PlaybackCacheSection(AppGraph.playerController, showTitle = false)
    }
}

@Composable
private fun ChangePasswordScreen(
    state: AccountUiState,
    onChange: (String, String) -> Unit,
    onClearFeedback: () -> Unit,
    onBack: () -> Unit,
) {
    var newPassword by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var showNew by remember { mutableStateOf(false) }
    var showConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(state.passwordMessage) {
        if (state.passwordMessage.isNotBlank()) {
            newPassword = ""
            confirmPassword = ""
        }
    }
    AccountSubpage(title = "修改密码", onBack = onBack) {
        Text(
            "设置新的影视账号密码，修改成功后当前设备会自动使用新登录态。",
            color = AppColors.textSecondary,
            fontSize = 14.sp,
            lineHeight = 20.sp,
        )
        AccountPasswordField(
            label = "新密码",
            value = newPassword,
            visible = showNew,
            imeAction = ImeAction.Next,
            onToggleVisible = { showNew = !showNew },
            onValueChange = {
                newPassword = it
                onClearFeedback()
            },
        )
        AccountPasswordField(
            label = "确认新密码",
            value = confirmPassword,
            visible = showConfirm,
            imeAction = ImeAction.Done,
            onToggleVisible = { showConfirm = !showConfirm },
            onValueChange = {
                confirmPassword = it
                onClearFeedback()
            },
        )
        if (state.passwordError.isNotBlank()) {
            Text(state.passwordError, color = AppColors.danger, fontSize = 13.sp, lineHeight = 19.sp)
        }
        if (state.passwordMessage.isNotBlank()) {
            Text(
                state.passwordMessage,
                color = AppColors.success,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Button(
            onClick = { onChange(newPassword, confirmPassword) },
            enabled = !state.passwordBusy,
            size = ButtonDefaults.Regular,
            colors = ButtonDefaults.buttonColors(
                containerColor = AppColors.brandBlue,
                contentColor = Color.White,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (state.passwordBusy) {
                CircularProgressIndicator(Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("正在修改…", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            } else {
                Text("确认修改", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(AppColors.surfaceControl)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("无法修改密码？", color = AppColors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(
                "如果提示权限不足，请登录飞牛 App / fnOS 后在「设置 - 修改密码」中重置，或联系影视管理员处理。",
                color = AppColors.textSecondary,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
        }
    }
}

@Composable
internal fun AccountPasswordField(
    label: String,
    value: String,
    visible: Boolean,
    imeAction: ImeAction,
    onToggleVisible: () -> Unit,
    onValueChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = AppColors.textSecondary, fontSize = 13.sp)
        TextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("请输入$label") },
            singleLine = true,
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = imeAction,
            ),
            trailingContent = {
                IconButton(
                    onClick = onToggleVisible,
                    size = IconButtonDefaults.Small,
                    colors = IconButtonDefaults.iconButtonColors(
                        Color.Transparent,
                        AppColors.textSecondary,
                    ),
                ) {
                    Glyph(
                        if (visible) Glyphs.Eye else Glyphs.EyeOff,
                        "显示或隐藏$label",
                        size = 19.dp,
                    )
                }
            },
            colors = accountFieldColors(),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppearanceScreen(
    state: AccountUiState,
    onSelect: (AppThemeMode) -> Unit,
    onBack: () -> Unit,
) {
    AccountSubpage(title = "外观", onBack = onBack) {
        Text("主题外观", color = AppColors.textSecondary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        AccountMenuGroup {
            AppThemeMode.entries.forEach { mode ->
                val selected = state.themeMode == mode
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(mode) }
                        .spatialHoverEffect()
                        .padding(horizontal = 18.dp, vertical = 15.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            mode.label,
                            color = if (selected) AppColors.brandBlue else AppColors.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 16.sp,
                        )
                        Text(
                            when (mode) {
                                AppThemeMode.SYSTEM -> "选择后，将跟随设备的系统设置切换外观"
                                AppThemeMode.LIGHT -> "明亮清透的浅色玻璃外观"
                                AppThemeMode.DARK -> "低亮度的深色影院外观，适合暗光环境"
                            },
                            color = AppColors.textTertiary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                    if (selected) {
                        Glyph(Glyphs.Check, "已选择", size = 20.dp, color = AppColors.brandBlue)
                    }
                }
            }
        }
        Text(
            "当前主题：${state.themeMode.label}。外观设置会立即应用并保存到本机。",
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            lineHeight = 18.sp,
        )
    }
}

@Composable
private fun SettingsScreen(
    state: AccountUiState,
    onBack: () -> Unit,
    onFnConnect: () -> Unit,
    onLogReport: () -> Unit,
    onClearCache: () -> Unit,
    onLogout: () -> Unit,
) {
    var confirmClearCache by rememberSaveable { mutableStateOf(false) }
    var confirmLogout by rememberSaveable { mutableStateOf(false) }
    val cacheSizeLabel = if (state.appCacheBytes > 0L) formatFileSize(state.appCacheBytes) else "0 B"
    AccountSubpage(title = "设置", onBack = onBack) {
        AccountMenuGroup {
            AccountMenuRow(
                title = "FN Connect 连接偏好",
                symbol = "⇄",
                trailing = state.fnConnectPreference.label,
                onClick = onFnConnect,
            )
        }
        AccountMenuGroup {
            AccountMenuRow(
                title = "清除 App 缓存",
                symbol = Glyphs.Sparkle,
                trailing = cacheSizeLabel,
                onClick = {
                    confirmLogout = false
                    confirmClearCache = !confirmClearCache
                },
            )
            AccountMenuRow(
                title = "App 日志上报",
                symbol = "☰",
                onClick = onLogReport,
            )
        }
        if (confirmClearCache) {
            ConfirmCard(
                message = "清除 App 缓存会删除手机本地中的缩略图、索引等缓存数据，是否确认清除？",
                confirmLabel = if (state.appCacheBusy) "正在清除…" else "确定清除",
                confirmEnabled = !state.appCacheBusy,
                onCancel = { confirmClearCache = false },
                onConfirm = {
                    confirmClearCache = false
                    onClearCache()
                },
            )
        }
        if (state.appCacheMessage.isNotBlank()) {
            Text(
                state.appCacheMessage,
                color = if (state.appCacheMessage.contains("未能")) AppColors.danger else AppColors.success,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
        }
        AccountMenuGroup {
            AccountMenuRow(
                title = "退出登录",
                symbol = Glyphs.Close,
                danger = true,
                onClick = {
                    confirmClearCache = false
                    confirmLogout = !confirmLogout
                },
            )
        }
        if (confirmLogout) {
            ConfirmCard(
                message = "确认退出当前账号？退出后需要重新登录才能继续使用影视服务。",
                confirmLabel = "退出登录",
                danger = true,
                onCancel = { confirmLogout = false },
                onConfirm = {
                    confirmLogout = false
                    onLogout()
                },
            )
        }
    }
}

@Composable
private fun FnConnectScreen(
    state: AccountUiState,
    onSelect: (FnConnectPreference) -> Unit,
    onProbe: () -> Unit,
    onBack: () -> Unit,
) {
    val account = state.account
    AccountSubpage(title = "FN Connect 连接偏好", onBack = onBack) {
        Text(
            "关闭 HTTPS 使用 FN Connect 远程访问功能会探测公网 IP 连接到 NAS。若发现当前网络连接的带宽受限，可调整连接偏好。",
            color = AppColors.textSecondary,
            fontSize = 14.sp,
            lineHeight = 21.sp,
        )
        if (account != null) {
            AccountMenuGroup {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    AccountInfoLine("当前连接", AccountViewModel.connectionTypeLabel(account))
                    AccountInfoLine("服务器地址", AccountViewModel.bareHost(account.domain))
                    val fnId = AccountViewModel.fnIdForAccount(account)
                    if (fnId.isNotBlank()) {
                        AccountInfoLine("FN ID", fnId)
                    }
                }
            }
        }
        Text("连接偏好", color = AppColors.textSecondary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        AccountMenuGroup {
            FnConnectPreference.entries.forEach { preference ->
                val selected = state.fnConnectPreference == preference
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(preference) }
                        .spatialHoverEffect()
                        .padding(horizontal = 18.dp, vertical = 15.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            preference.label,
                            color = if (selected) AppColors.brandBlue else AppColors.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 16.sp,
                        )
                        Text(
                            preference.description,
                            color = AppColors.textTertiary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                    if (selected) {
                        Glyph(Glyphs.Check, "已选择", size = 20.dp, color = AppColors.brandBlue)
                    }
                }
            }
        }
        Button(
            onClick = onProbe,
            enabled = !state.fnConnectProbing,
            size = ButtonDefaults.Regular,
            colors = ButtonDefaults.buttonColors(
                containerColor = AppColors.surfaceElevated,
                contentColor = AppColors.textPrimary,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (state.fnConnectProbing) {
                CircularProgressIndicator(Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("正在探测连接线路…", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            } else {
                Text("测试连接线路", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        if (state.fnConnectProbeMessage.isNotBlank()) {
            Text(state.fnConnectProbeMessage, color = AppColors.textSecondary, fontSize = 13.sp, lineHeight = 19.sp)
        }
        if (state.fnConnectRoutes.isNotEmpty()) {
            AccountMenuGroup {
                state.fnConnectRoutes.forEachIndexed { index, route ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            "线路 ${index + 1}",
                            color = AppColors.textTertiary,
                            fontSize = 12.sp,
                            modifier = Modifier.width(48.dp),
                        )
                        Text(
                            route,
                            color = AppColors.textPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }
        Text(
            "连接偏好会保存在本机，并在下一次登录或切换账号时生效。",
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            lineHeight = 18.sp,
        )
    }
}

@Composable
private fun LogReportScreen(
    state: AccountUiState,
    buildDiagnosticInfo: () -> String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var copiedLabel by remember { mutableStateOf("") }

    fun copy(label: String, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        runCatching {
            clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
        }
        copiedLabel = label
    }

    AccountSubpage(title = "App 日志上报", onBack = onBack) {
        Text(
            "你正在主动上报 App 日志，以改进我们 App 的用户体验。请发送你的设备 ID 给开发团队，感谢你的反馈！",
            color = AppColors.textSecondary,
            fontSize = 14.sp,
            lineHeight = 21.sp,
        )
        Text(
            "上报内容包括错误信息和崩溃日志、设备型号、系统版本、网络状态和连接信息，不含有你的个人文件和隐私数据。",
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            lineHeight = 19.sp,
        )
        AccountMenuGroup {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("设备 ID", color = AppColors.textSecondary, fontSize = 13.sp)
                Text(
                    state.diagnosticDeviceId,
                    color = AppColors.textPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Button(
                    onClick = { copy("设备 ID", state.diagnosticDeviceId) },
                    size = ButtonDefaults.Regular,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AppColors.brandBlue,
                        contentColor = Color.White,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("复制设备 ID", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
                Button(
                    onClick = { copy("诊断信息", buildDiagnosticInfo()) },
                    size = ButtonDefaults.Regular,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AppColors.surfaceElevated,
                        contentColor = AppColors.textPrimary,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("复制诊断信息", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
                if (copiedLabel.isNotBlank()) {
                    Text(
                        "已将${copiedLabel}复制到剪贴板",
                        color = AppColors.success,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
        Text(
            "诊断信息只包含应用版本、设备型号、系统版本、账号名称和连接方式，不包含密码、Token 或访问码。",
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            lineHeight = 18.sp,
        )
    }
}

@Composable
internal fun ConfirmCard(
    message: String,
    confirmLabel: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    confirmEnabled: Boolean = true,
    danger: Boolean = false,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(AppColors.surfaceControl)
            .border(1.dp, AppColors.divider, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(message, color = AppColors.textSecondary, fontSize = 13.sp, lineHeight = 19.sp)
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AccountChip("取消", selected = false, onClick = onCancel)
            AccountChip(
                label = confirmLabel,
                selected = true,
                enabled = confirmEnabled,
                color = if (danger) AppColors.danger else AppColors.brandBlue,
                onClick = onConfirm,
            )
        }
    }
}

@Composable
internal fun AccountSwitchRow(
    title: String,
    description: String = "",
    checked: Boolean,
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
            onCheckedChange = onCheckedChange,
            modifier = Modifier.semantics { contentDescription = title },
        )
    }
}

@Composable
internal fun AccountInfoLine(
    label: String,
    value: String,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, color = AppColors.textSecondary, fontSize = 14.sp, modifier = Modifier.width(84.dp))
        Text(
            value,
            color = AppColors.textPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (trailing != null) trailing()
    }
}

@Composable
internal fun AccountLoadingRow(message: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator(Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(message, color = AppColors.textSecondary, fontSize = 14.sp)
    }
}

@Composable
internal fun AccountErrorBlock(message: String, onRetry: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(AppColors.surfaceControl)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(message, color = AppColors.danger, fontSize = 13.sp, lineHeight = 19.sp)
        AccountSmallButton("重试", enabled = true, onClick = onRetry)
    }
}

@Composable
internal fun AccountSmallButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        size = ButtonDefaults.Small,
        colors = ButtonDefaults.buttonColors(
            containerColor = AppColors.surfaceElevated,
            contentColor = AppColors.textPrimary,
        ),
    ) {
        Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun AccountChip(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    color: Color = AppColors.brandBlue,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        size = ButtonDefaults.Regular,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) color else AppColors.surfaceElevated,
            contentColor = if (selected) Color.White else AppColors.textPrimary,
        ),
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
internal fun accountFieldColors() = TextFieldDefaults.textFieldColors(
    backgroundColor = AppColors.surfaceControl,
    focusedColor = AppColors.surfaceElevated,
    textColor = AppColors.textPrimary,
    placeholderColor = AppColors.textTertiary,
    errorColor = AppColors.danger,
)
