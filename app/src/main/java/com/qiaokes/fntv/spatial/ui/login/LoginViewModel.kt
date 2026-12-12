package com.qiaokes.fntv.spatial.ui.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.qiaokes.fntv.spatial.data.remote.ServerAddress
import com.qiaokes.fntv.spatial.data.repository.AuthException
import com.qiaokes.fntv.spatial.data.repository.AuthRepository
import com.qiaokes.fntv.spatial.platform.AppGraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LoginViewModel(private val authRepository: AuthRepository) : ViewModel() {
    private val _state = MutableStateFlow(historyState())
    val state: StateFlow<LoginUiState> = _state.asStateFlow()

    private fun historyState(): LoginUiState {
        val history = authRepository.history()
        val first = history.firstOrNull()
        return LoginUiState(
            server = first?.domain.orEmpty(),
            username = first?.account.orEmpty(),
            useHttps = first?.useHttps ?: false,
            history = history,
        )
    }

    fun dispatch(event: LoginEvent) {
        val current = _state.value
        if (current.loading) return
        _state.value = when (event) {
            is LoginEvent.ServerChanged -> current.withoutPassword().copy(server = event.value)
            is LoginEvent.HttpsChanged -> current.withoutPassword().copy(useHttps = event.value)
            is LoginEvent.UsernameChanged -> current.withoutPassword().copy(username = event.value)
            is LoginEvent.PasswordChanged -> current.copy(password = event.value, error = "")
            LoginEvent.TogglePasswordVisible -> current.copy(showPassword = !current.showPassword)
            LoginEvent.ToggleHistory -> current.copy(showHistory = !current.showHistory, showPassword = false)
            LoginEvent.HideCredentials -> current.withoutPassword()
            is LoginEvent.SelectHistory -> {
                val item = current.history.getOrNull(event.index) ?: return
                current.withoutPassword().copy(server = item.domain, username = item.account, useHttps = item.useHttps)
            }
            is LoginEvent.DeleteHistory -> {
                val item = current.history.getOrNull(event.index) ?: return
                authRepository.deleteHistory(item.domain, item.account)
                val remaining = authRepository.history()
                if (current.server == item.domain && current.username == item.account) {
                    LoginUiState(history = remaining, showHistory = remaining.isNotEmpty())
                } else {
                    current.copy(history = remaining, showHistory = remaining.isNotEmpty())
                }
            }
            LoginEvent.ClearHistory -> {
                authRepository.clearHistory()
                LoginUiState()
            }
            LoginEvent.Submit -> return submit(current)
        }
    }

    private fun LoginUiState.withoutPassword() =
        copy(password = "", showPassword = false, showHistory = false, error = "")

    private fun submit(current: LoginUiState) {
        val address = ServerAddress.parse(current.server, current.useHttps)
        val problem = when {
            address == null -> "请输入有效的 IP、域名或 FN ID"
            address.nativeBase == null -> "请在飞牛影视网页中登录"
            current.username.isBlank() -> "请输入账号"
            current.password.isEmpty() -> "请输入密码"
            else -> null
        }
        if (problem != null) {
            _state.value = current.copy(error = problem)
            return
        }
        _state.value = current.copy(loading = true, error = "", showPassword = false, showHistory = false)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    authRepository.login(
                        server = current.server.trim(),
                        username = current.username.trim(),
                        password = current.password,
                        useHttps = current.useHttps,
                    )
                }
                _state.value = historyState()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: AuthException) {
                _state.value = _state.value.copy(loading = false, error = error.message ?: "登录失败")
            } catch (_: Exception) {
                _state.value = _state.value.copy(loading = false, error = "连接失败，请检查网络和服务端口，或使用网页版")
            }
        }
    }

    companion object {
        val Factory = viewModelFactory {
            initializer { LoginViewModel(AppGraph.authRepository) }
        }
    }
}
