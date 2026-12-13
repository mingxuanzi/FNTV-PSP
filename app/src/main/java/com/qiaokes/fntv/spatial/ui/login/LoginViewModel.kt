package com.qiaokes.fntv.spatial.ui.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.qiaokes.fntv.spatial.data.repository.AuthException
import com.qiaokes.fntv.spatial.data.repository.AuthRepository
import com.qiaokes.fntv.spatial.data.repository.AuthRepositoryImpl
import com.qiaokes.fntv.spatial.platform.AppGraph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class LoginViewModel(
    private val authRepository: AuthRepository,
    private val configStore: com.qiaokes.fntv.spatial.data.local.ConfigStore,
    private val preview: Boolean = false,
) : ViewModel() {
    private val _state = MutableStateFlow(LoginUiState())
    val state: StateFlow<LoginUiState> = _state.asStateFlow()

    init {
        if (!preview) restoreHistory()
    }

    private fun restoreHistory() {
        val lastBase = configStore.getLastBaseUrl()
        val history = authRepository.history()
        val first = history.firstOrNull()
        _state.value = _state.value.copy(
            server = lastBase.ifBlank { first?.domain.orEmpty() },
            username = first?.account.orEmpty(),
            password = first?.password.orEmpty(),
            accessCode = first?.accessCode.orEmpty(),
            useHttps = first?.useHttps ?: false,
            history = history,
        )
    }

    fun dispatch(event: LoginEvent) {
        if (preview && (event == LoginEvent.Submit || event == LoginEvent.ClearHistory ||
                event is LoginEvent.DeleteHistory || event is LoginEvent.SelectHistory)) return
        when (event) {
            is LoginEvent.ServerChanged -> _state.value = _state.value.copy(server = event.value, error = "")
            is LoginEvent.UsernameChanged -> _state.value = _state.value.copy(username = event.value, error = "")
            is LoginEvent.PasswordChanged -> _state.value = _state.value.copy(password = event.value, error = "")
            is LoginEvent.AccessCodeChanged -> _state.value = _state.value.copy(accessCode = event.value, error = "")
            is LoginEvent.HttpsChanged -> _state.value = _state.value.copy(useHttps = event.value)
            is LoginEvent.TrustChanged -> _state.value = _state.value.copy(trustAll = event.value)
            LoginEvent.TogglePasswordVisible ->
                _state.value = _state.value.copy(showPassword = !_state.value.showPassword)
            LoginEvent.ToggleHistory ->
                _state.value = _state.value.copy(showHistory = !_state.value.showHistory)
            is LoginEvent.SelectHistory -> {
                val item = _state.value.history.getOrNull(event.index) ?: return
                _state.value = _state.value.copy(
                    server = item.domain,
                    username = item.account,
                    password = item.password,
                    accessCode = item.accessCode,
                    useHttps = if (AuthRepositoryImpl.isFnId(item.domain)) true else item.useHttps,
                    showHistory = false,
                    error = "",
                )
            }
            is LoginEvent.DeleteHistory -> {
                val item = _state.value.history.getOrNull(event.index) ?: return
                authRepository.deleteHistory(item.domain, item.account)
                _state.value = _state.value.copy(history = authRepository.history())
            }
            LoginEvent.ClearHistory -> {
                authRepository.clearHistory()
                _state.value = _state.value.copy(history = emptyList(), showHistory = false)
            }
            LoginEvent.Submit -> submit()
        }
    }

    private fun submit() {
        val current = _state.value
        if (current.loading) return
        if (current.server.isBlank()) {
            _state.value = current.copy(error = "请输入服务器地址、IP 或 FN ID")
            return
        }
        if (current.username.isBlank()) {
            _state.value = current.copy(error = "请输入用户名")
            return
        }
        if (current.password.isBlank()) {
            _state.value = current.copy(error = "请输入密码")
            return
        }
        _state.value = current.copy(loading = true, error = "", showHistory = false)
        viewModelScope.launch {
            try {
                if (AuthRepositoryImpl.isFnId(current.server)) {
                    _state.value = _state.value.copy(
                        loading = false,
                        error = "请使用 FN Connect 授权登录该 FN ID。",
                    )
                    return@launch
                }
                authRepository.login(
                    server = current.server,
                    username = current.username,
                    password = current.password,
                    accessCode = current.accessCode,
                    useHttps = current.useHttps,
                    trustAll = current.trustAll,
                )
                // The app root observes the account flow and swaps screens.
                _state.value = _state.value.copy(loading = false)
            } catch (error: AuthException) {
                _state.value = _state.value.copy(
                    loading = false,
                    error = error.message ?: "登录失败",
                )
            } catch (error: Throwable) {
                _state.value = _state.value.copy(
                    loading = false,
                    error = error.message ?: "无法连接到服务器，请检查地址和网络",
                )
            }
        }
    }

    companion object {
        fun factory(preview: Boolean): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return LoginViewModel(
                    authRepository = AppGraph.authRepository,
                    configStore = AppGraph.configStore,
                    preview = preview,
                ) as T
            }
        }
    }
}
