package com.qiaokes.fntv.spatial.data.repository

import com.qiaokes.fntv.spatial.domain.model.AccountConfig
import com.qiaokes.fntv.spatial.domain.model.LoginHistoryItem

interface AuthRepository {
    suspend fun restore(): AccountConfig?
    suspend fun login(
        server: String,
        username: String,
        password: String,
        accessCode: String,
        useHttps: Boolean,
        trustAll: Boolean,
    ): AccountConfig

    suspend fun logout()
    fun history(): List<LoginHistoryItem>
    fun deleteHistory(domain: String, account: String)
    fun clearHistory()
    fun trustHost(host: String)
}

class AuthException(message: String) : Exception(message)
