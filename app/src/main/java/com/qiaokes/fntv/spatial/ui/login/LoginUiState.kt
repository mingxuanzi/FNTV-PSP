package com.qiaokes.fntv.spatial.ui.login

import com.qiaokes.fntv.spatial.domain.model.LoginHistoryItem

data class LoginUiState(
    val server: String = "",
    val username: String = "",
    val password: String = "",
    val accessCode: String = "",
    val useHttps: Boolean = false,
    val trustAll: Boolean = false,
    val showPassword: Boolean = false,
    val loading: Boolean = false,
    val error: String = "",
    val history: List<LoginHistoryItem> = emptyList(),
    val showHistory: Boolean = false,
)

sealed interface LoginEvent {
    data class ServerChanged(val value: String) : LoginEvent
    data class UsernameChanged(val value: String) : LoginEvent
    data class PasswordChanged(val value: String) : LoginEvent
    data class AccessCodeChanged(val value: String) : LoginEvent
    data class HttpsChanged(val value: Boolean) : LoginEvent
    data class TrustChanged(val value: Boolean) : LoginEvent
    data object TogglePasswordVisible : LoginEvent
    data object ToggleHistory : LoginEvent
    data class SelectHistory(val index: Int) : LoginEvent
    data class DeleteHistory(val index: Int) : LoginEvent
    data object ClearHistory : LoginEvent
    data object Submit : LoginEvent
}
