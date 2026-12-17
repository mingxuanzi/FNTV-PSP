package com.qiaokes.fntv.spatial.ui.account

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.qiaokes.fntv.spatial.data.remote.ApiActionResult
import com.qiaokes.fntv.spatial.data.remote.FntvApi
import com.qiaokes.fntv.spatial.data.repository.AuthException
import com.qiaokes.fntv.spatial.data.repository.AuthRepositoryImpl
import com.qiaokes.fntv.spatial.domain.model.AccountConfig
import com.qiaokes.fntv.spatial.domain.model.AdminMediaLibrary
import com.qiaokes.fntv.spatial.domain.model.AppThemeMode
import com.qiaokes.fntv.spatial.domain.model.AuthorizedDir
import com.qiaokes.fntv.spatial.domain.model.DefaultMediaPermission
import com.qiaokes.fntv.spatial.domain.model.FnConnectPreference
import com.qiaokes.fntv.spatial.domain.model.GpuInfo
import com.qiaokes.fntv.spatial.domain.model.LoginHistoryItem
import com.qiaokes.fntv.spatial.domain.model.MediaLibrary
import com.qiaokes.fntv.spatial.domain.model.MediaServerInfo
import com.qiaokes.fntv.spatial.domain.model.MediaUserInfo
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadTask
import com.qiaokes.fntv.spatial.domain.model.TaskScheduleItem
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.theme.AppThemeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class AccountUiState(
    val account: AccountConfig? = null,
    val appCacheBytes: Long = 0L,
    val appCacheBusy: Boolean = false,
    val appCacheMessage: String = "",
    val history: List<LoginHistoryItem> = emptyList(),
    val switchingAccount: Boolean = false,
    val switchError: String = "",
    val passwordBusy: Boolean = false,
    val passwordMessage: String = "",
    val passwordError: String = "",
    val fnConnectPreference: FnConnectPreference = FnConnectPreference.AUTO,
    val fnConnectProbing: Boolean = false,
    val fnConnectProbeMessage: String = "",
    val fnConnectRoutes: List<String> = emptyList(),
    val themeMode: AppThemeMode = AppThemeMode.LIGHT,
    val diagnosticDeviceId: String = "",
    val logReportCopied: Boolean = false,
    // ---- Admin: media server settings -----------------------------------
    val serverInfo: MediaServerInfo? = null,
    val serverGpus: List<GpuInfo> = emptyList(),
    val serverInfoLoading: Boolean = false,
    val serverInfoSaving: Boolean = false,
    val serverInfoMessage: String = "",
    val serverInfoError: String = "",
    // ---- Admin: user management -----------------------------------------
    val adminUsers: List<MediaUserInfo> = emptyList(),
    val adminUsersLoading: Boolean = false,
    val adminUsersError: String = "",
    val adminUsersMessage: String = "",
    val adminUserActionBusy: Boolean = false,
    val defaultPermission: DefaultMediaPermission? = null,
    // ---- Admin: media library management --------------------------------
    val adminLibraries: List<AdminMediaLibrary> = emptyList(),
    val adminLibrariesLoading: Boolean = false,
    val adminLibrariesError: String = "",
    val libraryDetail: AdminMediaLibrary? = null,
    val libraryDetailGuid: String = "",
    val libraryDetailLoading: Boolean = false,
    val libraryDetailError: String = "",
    val libraryActionBusy: Boolean = false,
    val libraryMessage: String = "",
    val libraryError: String = "",
    val libraryFormBusy: Boolean = false,
    val libraryFormError: String = "",
    val authorizedDirs: List<AuthorizedDir> = emptyList(),
    val authorizedDirsError: String = "",
    // ---- Admin: scheduled task plan -------------------------------------
    val scheduleItems: List<TaskScheduleItem> = emptyList(),
    val scheduleSwitchEnabled: Boolean? = null,
    val scheduleLoading: Boolean = false,
    val scheduleLoaded: Boolean = false,
    val scheduleError: String = "",
    val scheduleMessage: String = "",
    val scheduleSaving: Boolean = false,
    // ---- Offline downloads ----------------------------------------------
    val offlineDownloadTasks: List<OfflineDownloadTask> = emptyList(),
    val downloadOwnerKey: String = "",
) {
    val displayName: String
        get() = account?.let { acc ->
            acc.displayName.ifBlank { acc.account }
        }.orEmpty()

    val accountName: String
        get() = account?.account.orEmpty()

    val isAdmin: Boolean
        get() = account?.isAdmin == true

    val isCurrentAccountFnConnect: Boolean
        get() = account?.let { AccountViewModel.isFnConnectConnection(it) } == true
}

internal class AccountViewModel(
    private val auth: AuthRepositoryImpl = AppGraph.authRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(
        AccountUiState(
            account = AppGraph.currentAccount(),
            history = auth.history(),
            fnConnectPreference = auth.currentFnConnectPreference(),
            themeMode = AppThemeMode.fromStored(AppGraph.configStore.getAppearanceMode()),
            diagnosticDeviceId = AppGraph.configStore.getDiagnosticDeviceId(),
            offlineDownloadTasks = AppGraph.offlineDownloads.state.value,
            downloadOwnerKey = AppGraph.offlineDownloads.currentOwnerKey(),
        ),
    )
    val state: StateFlow<AccountUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            auth.account.collect { account ->
                _state.update { current ->
                    current.copy(
                        account = account,
                        downloadOwnerKey = AppGraph.offlineDownloads.currentOwnerKey(),
                    )
                }
            }
        }
        viewModelScope.launch {
            AppGraph.offlineDownloads.state.collect { tasks ->
                _state.update { current -> current.copy(offlineDownloadTasks = tasks) }
            }
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { auth.fetchProfile() } }
        }
        refreshAppCacheSize()
        refreshHistory()
    }

    private fun refreshHistory() {
        _state.update { it.copy(history = auth.history()) }
    }

    fun refreshAppCacheSize() {
        viewModelScope.launch {
            val bytes = withContext(Dispatchers.IO) { runCatching { AppGraph.appCacheStore.sizeBytes() }.getOrDefault(0L) }
            _state.update { it.copy(appCacheBytes = bytes) }
        }
    }

    fun refreshProfile() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { auth.fetchProfile() } }
            refreshHistory()
        }
    }

    fun clearAppCache() {
        if (_state.value.appCacheBusy) return
        _state.update { it.copy(appCacheBusy = true, appCacheMessage = "") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val ok = AppGraph.appCacheStore.clear()
                    ok to AppGraph.appCacheStore.sizeBytes()
                }.getOrElse { false to _state.value.appCacheBytes }
            }
            _state.update {
                it.copy(
                    appCacheBusy = false,
                    appCacheBytes = result.second,
                    appCacheMessage = if (result.first) "App 缓存已清除" else "部分缓存文件未能清除，请稍后重试",
                )
            }
        }
    }

    fun setFnConnectPreference(preference: FnConnectPreference) {
        AppGraph.configStore.setFnConnectPreference(preference.name)
        _state.update { it.copy(fnConnectPreference = preference, fnConnectProbeMessage = "", fnConnectRoutes = emptyList()) }
    }

    fun probeFnConnect() {
        if (_state.value.fnConnectProbing) return
        _state.update { it.copy(fnConnectProbing = true, fnConnectProbeMessage = "", fnConnectRoutes = emptyList()) }
        viewModelScope.launch {
            val routes = withContext(Dispatchers.IO) {
                runCatching { auth.probeFnConnectCandidates() }.getOrDefault(emptyList())
            }
            val formatted = routes.map { url ->
                val kind = when (AuthRepositoryImpl.fnConnectRouteKind(url)) {
                    0 -> "局域网"
                    1 -> "公网"
                    else -> "中继转发"
                }
                val host = runCatching { java.net.URI(url).host }.getOrNull().orEmpty()
                "$kind${if (host.isNotBlank()) " · $host" else ""}"
            }
            _state.update {
                it.copy(
                    fnConnectProbing = false,
                    fnConnectRoutes = formatted,
                    fnConnectProbeMessage = if (formatted.isEmpty()) {
                        "未探测到可用的 FN Connect 路由；当前可能是直连服务器地址。"
                    } else {
                        "将按以下顺序尝试连接："
                    },
                )
            }
        }
    }

    fun changePassword(newPassword: String, confirmPassword: String) {
        if (_state.value.passwordBusy) return
        val validation = validateNewPassword(newPassword, confirmPassword)
        if (validation != null) {
            _state.update { it.copy(passwordError = validation, passwordMessage = "") }
            return
        }
        _state.update { it.copy(passwordBusy = true, passwordError = "", passwordMessage = "") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { auth.changePassword(newPassword) }
                    .getOrElse { error ->
                        com.qiaokes.fntv.spatial.domain.model.PasswordChangeResult(
                            success = false,
                            message = error.message ?: "修改密码失败",
                        )
                    }
            }
            _state.update {
                it.copy(
                    passwordBusy = false,
                    passwordMessage = if (result.success) "修改密码成功" else "",
                    passwordError = if (result.success) "" else result.message.ifBlank { "修改密码失败" },
                )
            }
        }
    }

    fun clearPasswordFeedback() {
        _state.update { it.copy(passwordError = "", passwordMessage = "") }
    }

    fun switchAccount(item: LoginHistoryItem, onSuccess: () -> Unit) {
        if (_state.value.switchingAccount) return
        val current = _state.value.account
        if (current != null &&
            current.account == item.account &&
            normalizeHost(current.domain) == normalizeHost(item.domain)
        ) {
            _state.update { it.copy(switchError = "当前账号已登录", switchingAccount = false) }
            return
        }
        _state.update { it.copy(switchingAccount = true, switchError = "") }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { auth.switchAccountFromHistory(item) }
                refreshHistory()
                _state.update { it.copy(switchingAccount = false, switchError = "") }
                onSuccess()
            } catch (error: AuthException) {
                _state.update {
                    it.copy(
                        switchingAccount = false,
                        switchError = error.message ?: "切换账号失败",
                    )
                }
            } catch (error: Throwable) {
                _state.update {
                    it.copy(
                        switchingAccount = false,
                        switchError = error.message ?: "无法连接到服务器",
                    )
                }
            }
        }
    }

    fun useOtherAccount() {
        logoutInternal()
    }

    fun logout() {
        logoutInternal()
    }

    private fun logoutInternal() {
        runCatching { AppGraph.playerController.stop() }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { auth.logout() } }
            _state.update { it.copy(account = null, history = auth.history()) }
        }
    }

    fun setAppearanceMode(mode: AppThemeMode) {
        AppGraph.configStore.setAppearanceMode(mode.name)
        AppThemeState.setMode(mode)
        _state.update { it.copy(themeMode = mode) }
    }

    // ---- Admin helper ---------------------------------------------------

    private suspend fun <T : Any> withApi(block: suspend (FntvApi) -> T): T? =
        withContext(Dispatchers.IO) {
            val api = AppGraph.authRepository.currentApi() ?: return@withContext null
            runCatching { block(api) }.getOrNull()
        }

    private fun sortedUsers(users: List<MediaUserInfo>): List<MediaUserInfo> =
        users.sortedWith(
            compareByDescending<MediaUserInfo> { it.isAdmin }
                .thenBy { it.username.lowercase() },
        )

    // ---- Admin: server settings -----------------------------------------

    fun refreshServerInfo() {
        if (_state.value.serverInfoLoading) return
        _state.update { it.copy(serverInfoLoading = true, serverInfoError = "", serverInfoMessage = "") }
        viewModelScope.launch {
            val outcome = withApi { it.getServerInfoOutcome() }
            _state.update { current ->
                when {
                    outcome == null -> current.copy(
                        serverInfoLoading = false,
                        serverInfoError = "无法读取服务器设置（请检查连接）",
                    )
                    !outcome.success -> current.copy(
                        serverInfoLoading = false,
                        serverInfoError = outcome.message.ifBlank { "无法读取服务器设置" },
                    )
                    else -> current.copy(
                        serverInfoLoading = false,
                        serverInfo = outcome.info,
                        serverGpus = outcome.gpus,
                        serverInfoError = "",
                    )
                }
            }
        }
    }

    fun saveServerInfo(info: MediaServerInfo) {
        if (_state.value.serverInfoSaving) return
        _state.update { it.copy(serverInfoSaving = true, serverInfoMessage = "", serverInfoError = "") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val api = AppGraph.authRepository.currentApi() ?: return@withContext ApiActionResult(false, "当前账号未登录")
                runCatching { api.updateServerInfo(info) }
                    .getOrElse { ApiActionResult(false, it.message ?: "保存服务器设置失败") }
            }
            val refreshed = if (result.success) withApi { it.getServerInfoOutcome() } else null
            _state.update { current ->
                val saved = refreshed?.takeIf { it.success }?.info ?: info
                current.copy(
                    serverInfoSaving = false,
                    serverInfo = if (result.success) saved else current.serverInfo,
                    serverGpus = refreshed?.takeIf { it.success }?.gpus ?: current.serverGpus,
                    serverInfoMessage = if (result.success) "服务器设置已保存" else "",
                    serverInfoError = if (result.success) "" else result.message.ifBlank { "保存服务器设置失败" },
                )
            }
        }
    }

    // ---- Admin: user management -----------------------------------------

    fun refreshUsers() {
        if (_state.value.adminUsersLoading) return
        _state.update { it.copy(adminUsersLoading = true, adminUsersError = "", adminUsersMessage = "") }
        viewModelScope.launch {
            val pair = withContext(Dispatchers.IO) {
                val api = AppGraph.authRepository.currentApi() ?: return@withContext null
                val outcome = runCatching { api.getMediaUsersOutcome() }.getOrNull()
                val permission = runCatching { api.getDefaultUserPermissionOutcome() }.getOrNull()
                outcome to permission
            }
            _state.update { current ->
                val outcome = pair?.first
                val permission = pair?.second
                when {
                    outcome == null -> current.copy(
                        adminUsersLoading = false,
                        adminUsersError = "无法读取用户列表（需要管理员权限或服务器不支持）",
                    )
                    !outcome.success -> current.copy(
                        adminUsersLoading = false,
                        adminUsersError = outcome.message.ifBlank { "无法读取用户列表" },
                    )
                    else -> current.copy(
                        adminUsersLoading = false,
                        adminUsers = sortedUsers(outcome.users),
                        adminUsersError = "",
                        defaultPermission = permission?.takeIf { it.success }?.permission ?: current.defaultPermission,
                    )
                }
            }
        }
    }

    fun refreshDefaultPermission() {
        if (_state.value.defaultPermission != null) return
        viewModelScope.launch {
            val outcome = withApi { it.getDefaultUserPermissionOutcome() }
            if (outcome?.success == true && outcome.permission != null) {
                _state.update { it.copy(defaultPermission = outcome.permission) }
            }
        }
    }

    fun clearUserFeedback() {
        _state.update { it.copy(adminUsersError = "", adminUsersMessage = "") }
    }

    fun createUser(
        username: String,
        password: String,
        mediaPermission: Int,
        mediaDbGuids: List<String>,
        onSuccess: () -> Unit,
    ) {
        if (_state.value.adminUserActionBusy) return
        _state.update { it.copy(adminUserActionBusy = true, adminUsersError = "", adminUsersMessage = "") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val api = AppGraph.authRepository.currentApi()
                    ?: return@withContext ApiActionResult(false, "当前账号未登录")
                runCatching { api.createMediaUser(username, password, mediaPermission, mediaDbGuids) }
                    .getOrElse { ApiActionResult(false, it.message ?: "新增用户失败") }
            }
            val reloaded = if (result.success) withApi { it.getMediaUsersOutcome() } else null
            _state.update { current ->
                current.copy(
                    adminUserActionBusy = false,
                    adminUsers = reloaded?.takeIf { it.success }?.let { sortedUsers(it.users) } ?: current.adminUsers,
                    adminUsersMessage = if (result.success) "新增用户成功" else "",
                    adminUsersError = if (result.success) "" else result.message.ifBlank { "新增用户失败" },
                )
            }
            if (result.success) onSuccess()
        }
    }

    fun updateUser(
        guid: String,
        username: String,
        password: String,
        mediaPermission: Int,
        mediaDbGuids: List<String>,
        onSuccess: () -> Unit,
    ) {
        if (_state.value.adminUserActionBusy) return
        _state.update { it.copy(adminUserActionBusy = true, adminUsersError = "", adminUsersMessage = "") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val api = AppGraph.authRepository.currentApi()
                    ?: return@withContext ApiActionResult(false, "当前账号未登录")
                runCatching { api.updateMediaUser(guid, username, password, mediaPermission, mediaDbGuids) }
                    .getOrElse { ApiActionResult(false, it.message ?: "更新用户失败") }
            }
            val reloaded = if (result.success) withApi { it.getMediaUsersOutcome() } else null
            _state.update { current ->
                current.copy(
                    adminUserActionBusy = false,
                    adminUsers = reloaded?.takeIf { it.success }?.let { sortedUsers(it.users) } ?: current.adminUsers,
                    adminUsersMessage = if (result.success) "用户信息已更新" else "",
                    adminUsersError = if (result.success) "" else result.message.ifBlank { "更新用户失败" },
                )
            }
            if (result.success) onSuccess()
        }
    }

    fun deleteUser(guid: String) {
        if (_state.value.adminUserActionBusy) return
        _state.update { it.copy(adminUserActionBusy = true, adminUsersError = "", adminUsersMessage = "") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val api = AppGraph.authRepository.currentApi()
                    ?: return@withContext ApiActionResult(false, "当前账号未登录")
                runCatching { api.deleteMediaUser(guid) }
                    .getOrElse { ApiActionResult(false, it.message ?: "删除用户失败") }
            }
            val reloaded = if (result.success) withApi { it.getMediaUsersOutcome() } else null
            _state.update { current ->
                current.copy(
                    adminUserActionBusy = false,
                    adminUsers = reloaded?.takeIf { it.success }?.let { sortedUsers(it.users) } ?: current.adminUsers,
                    adminUsersMessage = if (result.success) "删除用户成功" else "",
                    adminUsersError = if (result.success) "" else result.message.ifBlank { "删除用户失败" },
                )
            }
        }
    }

    fun unlockUser(guid: String) {
        if (_state.value.adminUserActionBusy) return
        _state.update { it.copy(adminUserActionBusy = true, adminUsersError = "", adminUsersMessage = "") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val api = AppGraph.authRepository.currentApi()
                    ?: return@withContext ApiActionResult(false, "当前账号未登录")
                runCatching { api.unlockMediaUser(guid) }
                    .getOrElse { ApiActionResult(false, it.message ?: "解除封禁失败") }
            }
            val reloaded = if (result.success) withApi { it.getMediaUsersOutcome() } else null
            _state.update { current ->
                current.copy(
                    adminUserActionBusy = false,
                    adminUsers = reloaded?.takeIf { it.success }?.let { sortedUsers(it.users) } ?: current.adminUsers,
                    adminUsersMessage = if (result.success) "已解除封禁" else "",
                    adminUsersError = if (result.success) "" else result.message.ifBlank { "解除封禁失败" },
                )
            }
        }
    }

    // ---- Admin: media libraries -----------------------------------------

    fun refreshLibraries() {
        if (_state.value.adminLibrariesLoading) return
        _state.update { it.copy(adminLibrariesLoading = true, adminLibrariesError = "") }
        viewModelScope.launch {
            val outcome = withApi { it.getAdminMediaLibrariesOutcome() }
            _state.update { current ->
                when {
                    outcome == null -> current.copy(
                        adminLibrariesLoading = false,
                        adminLibrariesError = "无法读取媒体库列表",
                    )
                    !outcome.success -> current.copy(
                        adminLibrariesLoading = false,
                        adminLibrariesError = outcome.message.ifBlank { "无法读取媒体库列表" },
                    )
                    else -> current.copy(
                        adminLibrariesLoading = false,
                        adminLibraries = outcome.libraries,
                        adminLibrariesError = "",
                    )
                }
            }
        }
    }

    fun openLibraryDetail(guid: String) {
        val cached = _state.value.adminLibraries.firstOrNull { it.guid == guid }
        _state.update {
            it.copy(
                libraryDetailGuid = guid,
                libraryDetail = cached,
                libraryDetailLoading = true,
                libraryDetailError = "",
                libraryMessage = "",
                libraryError = "",
            )
        }
        viewModelScope.launch {
            val outcome = withApi { it.getAdminMediaLibraryOutcome(guid) }
            _state.update { current ->
                if (current.libraryDetailGuid != guid) return@update current
                if (outcome?.success == true && outcome.library != null) {
                    current.copy(
                        libraryDetailLoading = false,
                        libraryDetail = outcome.library,
                        libraryDetailError = "",
                    )
                } else {
                    val message = outcome?.message?.ifBlank { "无法读取媒体库详情" } ?: "无法读取媒体库详情"
                    current.copy(
                        libraryDetailLoading = false,
                        libraryDetail = current.libraryDetail ?: cached,
                        libraryDetailError = message,
                    )
                }
            }
        }
    }

    private fun runLibraryAction(
        successMessage: String,
        onSuccess: (() -> Unit)? = null,
        block: suspend (FntvApi) -> ApiActionResult,
    ) {
        if (_state.value.libraryActionBusy) return
        _state.update { it.copy(libraryActionBusy = true, libraryMessage = "", libraryError = "") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val api = AppGraph.authRepository.currentApi()
                    ?: return@withContext ApiActionResult(false, "当前账号未登录")
                runCatching { block(api) }.getOrElse { ApiActionResult(false, it.message ?: "操作失败") }
            }
            _state.update {
                it.copy(
                    libraryActionBusy = false,
                    libraryMessage = if (result.success) successMessage else "",
                    libraryError = if (result.success) "" else result.message.ifBlank { "操作失败" },
                )
            }
            if (result.success) onSuccess?.invoke()
        }
    }

    fun scanLibrary(guid: String) {
        val dirs = _state.value.libraryDetail?.takeIf { it.guid == guid }?.dirList.orEmpty()
        runLibraryAction("已开始扫描媒体库") { api -> api.scanMediaLibrary(guid, dirs) }
    }

    fun refreshLibraryMetadata(guid: String) {
        runLibraryAction("已提交刷新元数据任务") { api -> api.refreshMediaLibrary(guid) }
    }

    fun deleteLibrary(guid: String, onSuccess: () -> Unit) {
        if (_state.value.libraryActionBusy) return
        _state.update { it.copy(libraryActionBusy = true, libraryMessage = "", libraryError = "") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val api = AppGraph.authRepository.currentApi()
                    ?: return@withContext ApiActionResult(false, "当前账号未登录")
                runCatching { api.deleteMediaLibrary(guid) }
                    .getOrElse { ApiActionResult(false, it.message ?: "删除媒体库失败") }
            }
            if (result.success) {
                val outcome = withApi { it.getAdminMediaLibrariesOutcome() }
                _state.update { current ->
                    current.copy(
                        libraryActionBusy = false,
                        libraryMessage = "媒体库已删除",
                        libraryError = "",
                        adminLibraries = outcome?.takeIf { it.success }?.libraries
                            ?: current.adminLibraries.filterNot { it.guid == guid },
                        libraryDetail = null,
                        libraryDetailGuid = "",
                    )
                }
                onSuccess()
            } else {
                _state.update {
                    it.copy(
                        libraryActionBusy = false,
                        libraryMessage = "",
                        libraryError = result.message.ifBlank { "删除媒体库失败" },
                    )
                }
            }
        }
    }

    fun loadAuthorizedDirs(force: Boolean = false) {
        if (!force && _state.value.authorizedDirs.isNotEmpty()) return
        _state.update { it.copy(authorizedDirsError = "") }
        viewModelScope.launch {
            val outcome = withApi { it.getAuthorizedDirsOutcome() }
            _state.update { current ->
                if (outcome?.success == true) {
                    current.copy(authorizedDirs = outcome.dirs, authorizedDirsError = "")
                } else {
                    current.copy(
                        authorizedDirsError = outcome?.message?.ifBlank { "无法读取可访问目录" } ?: "无法读取可访问目录",
                    )
                }
            }
        }
    }

    fun createLibrary(library: AdminMediaLibrary, onSuccess: () -> Unit) {
        if (_state.value.libraryFormBusy) return
        _state.update { it.copy(libraryFormBusy = true, libraryFormError = "") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val api = AppGraph.authRepository.currentApi()
                    ?: return@withContext ApiActionResult(false, "当前账号未登录")
                runCatching { api.createMediaLibrary(library) }
                    .getOrElse { ApiActionResult(false, it.message ?: "创建媒体库失败") }
            }
            if (result.success) {
                val outcome = withApi { it.getAdminMediaLibrariesOutcome() }
                _state.update { current ->
                    current.copy(
                        libraryFormBusy = false,
                        libraryFormError = "",
                        adminLibraries = outcome?.takeIf { it.success }?.libraries ?: current.adminLibraries,
                        libraryMessage = "创建媒体库成功",
                    )
                }
                onSuccess()
            } else {
                _state.update {
                    it.copy(
                        libraryFormBusy = false,
                        libraryFormError = result.message.ifBlank { "创建媒体库失败" },
                    )
                }
            }
        }
    }

    fun updateLibrary(library: AdminMediaLibrary, onSuccess: () -> Unit) {
        if (_state.value.libraryFormBusy) return
        _state.update { it.copy(libraryFormBusy = true, libraryFormError = "") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val api = AppGraph.authRepository.currentApi()
                    ?: return@withContext ApiActionResult(false, "当前账号未登录")
                runCatching { api.updateMediaLibrary(library) }
                    .getOrElse { ApiActionResult(false, it.message ?: "更新媒体库失败") }
            }
            if (result.success) {
                val outcome = withApi { it.getAdminMediaLibrariesOutcome() }
                _state.update { current ->
                    current.copy(
                        libraryFormBusy = false,
                        libraryFormError = "",
                        adminLibraries = outcome?.takeIf { it.success }?.libraries ?: current.adminLibraries,
                        libraryDetail = library,
                        libraryMessage = "媒体库已更新",
                    )
                }
                onSuccess()
            } else {
                _state.update {
                    it.copy(
                        libraryFormBusy = false,
                        libraryFormError = result.message.ifBlank { "更新媒体库失败" },
                    )
                }
            }
        }
    }

    // ---- Admin: task schedules ------------------------------------------

    fun refreshSchedules() {
        if (_state.value.scheduleLoading) return
        _state.update { it.copy(scheduleLoading = true, scheduleError = "", scheduleMessage = "") }
        viewModelScope.launch {
            val pair = withContext(Dispatchers.IO) {
                val api = AppGraph.authRepository.currentApi() ?: return@withContext null
                val schedules = runCatching { api.getTaskSchedules() }.getOrNull()
                val setting = runCatching { api.getTaskScheduleSettingOutcome() }.getOrNull()
                schedules to setting
            }
            val outcome = pair?.first
            val setting = pair?.second
            _state.update { current ->
                when {
                    outcome == null -> current.copy(
                        scheduleLoading = false,
                        scheduleLoaded = true,
                        scheduleError = "无法读取任务计划",
                    )
                    !outcome.success -> current.copy(
                        scheduleLoading = false,
                        scheduleLoaded = true,
                        scheduleError = outcome.message.ifBlank { "无法读取任务计划" },
                    )
                    else -> current.copy(
                        scheduleLoading = false,
                        scheduleLoaded = true,
                        scheduleItems = outcome.items,
                        scheduleSwitchEnabled = setting?.takeIf { it.success }?.enabled ?: current.scheduleSwitchEnabled,
                        scheduleError = if (setting != null && !setting.success) {
                            setting.message.ifBlank { "无法读取任务计划开关" }
                        } else {
                            ""
                        },
                    )
                }
            }
        }
    }

    fun setScheduleSwitch(enabled: Boolean) {
        if (_state.value.scheduleSaving) return
        _state.update { it.copy(scheduleSaving = true, scheduleMessage = "", scheduleError = "") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val api = AppGraph.authRepository.currentApi()
                    ?: return@withContext ApiActionResult(false, "当前账号未登录")
                runCatching { api.setTaskScheduleSetting(enabled) }
                    .getOrElse { ApiActionResult(false, it.message ?: "保存任务计划开关失败") }
            }
            _state.update { current ->
                current.copy(
                    scheduleSaving = false,
                    scheduleSwitchEnabled = if (result.success) enabled else current.scheduleSwitchEnabled,
                    scheduleMessage = if (result.success) {
                        if (enabled) "已开启每日任务计划" else "已关闭每日任务计划"
                    } else {
                        ""
                    },
                    scheduleError = if (result.success) "" else result.message.ifBlank { "保存任务计划开关失败" },
                )
            }
        }
    }

    // ---- Offline downloads ----------------------------------------------

    fun pauseDownload(id: String) = AppGraph.offlineDownloads.pause(id)

    fun resumeDownload(id: String) = AppGraph.offlineDownloads.resume(id)

    fun deleteDownload(id: String) = AppGraph.offlineDownloads.delete(id)

    fun refreshDownloadDiskStatus() = AppGraph.offlineDownloads.refreshDiskStatus()

    fun buildDiagnosticInfo(): String {
        val state = _state.value
        val context = AppGraph.appContext
        val versionName = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            info.versionName.orEmpty()
        }.getOrDefault("")
        val account = state.account
        return buildString {
            appendLine("飞牛影视空间版诊断信息")
            appendLine("设备 ID: ${state.diagnosticDeviceId}")
            appendLine("应用版本: $versionName")
            appendLine("设备型号: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("系统版本: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            if (account != null) {
                appendLine("账号: ${account.account}")
                appendLine("服务器: ${account.serverName}")
                appendLine("连接方式: ${AccountViewModel.connectionTypeLabel(account)}")
            }
        }.trim()
    }

    fun markLogReportCopied() {
        _state.update { it.copy(logReportCopied = true) }
    }

    fun clearLogReportCopied() {
        _state.update { it.copy(logReportCopied = false) }
    }

    fun clearSwitchError() {
        _state.update { it.copy(switchError = "") }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                AccountViewModel() as T
        }

        fun validateNewPassword(newPassword: String, confirmPassword: String): String? = when {
            newPassword.length < 6 -> "新密码至少需要 6 位"
            newPassword != confirmPassword -> "两次输入的新密码不一致"
            else -> null
        }

        fun validateUserForm(
            editingGuid: String,
            username: String,
            password: String,
            confirmPassword: String,
        ): String? = when {
            username.trim().isBlank() -> "请输入用户名"
            editingGuid.isBlank() && password.isBlank() -> "请输入密码"
            password.isNotBlank() && password.length < 6 -> "密码长度不得少于 6 位"
            password != confirmPassword -> "两次输入的密码不一致"
            else -> null
        }

        fun normalizeHost(domain: String): String {
            val lower = domain.trim().trimEnd('/').lowercase()
            return lower.removePrefix("https://").removePrefix("http://")
        }

        fun bareHost(domain: String): String {
            val normalized = normalizeHost(domain)
            return normalized.substringBefore('/')
        }

        fun connectionTypeLabel(account: AccountConfig): String {
            val host = runCatching { java.net.URI(account.domain).host }.getOrNull()
                ?.lowercase()
                ?: bareHost(account.domain).substringBefore(':')
            return when {
                host.isBlank() -> "本地连接"
                host == "localhost" || host == "::1" || host.startsWith("127.") ||
                    host.startsWith("192.168.") || host.startsWith("10.") ||
                    (host.startsWith("172.") && host.split('.').getOrNull(1)?.toIntOrNull() in 16..31) ||
                    host.endsWith(".local") || (host.isNotBlank() && !host.contains('.')) -> "局域网连接"
                host.contains("5ddd.com") || host.endsWith(".fnos.net") -> "中继转发"
                else -> "公网连接"
            }
        }

        fun isFnConnectConnection(account: AccountConfig): Boolean {
            val host = runCatching { java.net.URI(account.domain).host }.getOrNull()
                ?.lowercase()
                .orEmpty()
            return host.contains("5ddd.com") || host.endsWith(".fnos.net")
        }

        fun fnIdForAccount(account: AccountConfig): String {
            val host = runCatching { java.net.URI(account.domain).host }.getOrNull().orEmpty()
            if (host.endsWith(".fnos.net", ignoreCase = true)) {
                return host.substringBefore(".fnos.net")
            }
            return AuthRepositoryImpl.extractFnId(account.domain).orEmpty()
        }

        fun maskAddress(account: AccountConfig): String {
            val host = bareHost(account.domain)
            if (host.isBlank()) return "***********"
            return "*".repeat(host.length.coerceIn(6, 16))
        }
    }
}
