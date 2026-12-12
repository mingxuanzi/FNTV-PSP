package com.qiaokes.fntv.spatial.data.repository

import com.qiaokes.fntv.spatial.data.remote.JellyfinHttpException
import com.qiaokes.fntv.spatial.data.remote.ServerAddress
import java.util.UUID
import kotlinx.coroutines.CancellationException
import com.qiaokes.fntv.spatial.data.local.ConfigStore
import com.qiaokes.fntv.spatial.data.local.PosterDiskCache
import com.qiaokes.fntv.spatial.data.remote.JellyfinClient
import com.qiaokes.fntv.spatial.data.remote.FntvHttp
import com.qiaokes.fntv.spatial.domain.model.AccountConfig
import com.qiaokes.fntv.spatial.domain.model.LoginHistoryItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okio.ByteString.Companion.encodeUtf8

class AuthRepositoryImpl internal constructor(
    private val configStore: ConfigStore,
    private val http: FntvHttp,
    private val posterCache: PosterDiskCache,
) : AuthRepository {
    private val _account = MutableStateFlow<AccountConfig?>(null)
    val account: StateFlow<AccountConfig?> = _account.asStateFlow()

    @Volatile
    private var cachedApi: JellyfinClient? = null

    @Volatile
    internal var posters: PosterLoader? = null
        private set

    fun currentAccount(): AccountConfig? = _account.value
    internal fun currentApi(): JellyfinClient? = cachedApi

    override suspend fun restore(): AccountConfig? {
        val stored = configStore.loadAccount() ?: return null
        if (stored.token.isBlank() || stored.userId.isBlank() || stored.deviceId.isBlank()) return null
        val client = runCatching { buildApi(stored) }.getOrNull() ?: return null
        try {
            client.get("Users/Me")
        } catch (error: JellyfinHttpException) {
            if (error.code == 401 || error.code == 403) {
                configStore.clearAccount()
                return null
            }
            // Some compatible servers do not implement the current-user endpoint.
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Retain the last account when its NAS is temporarily unavailable.
            return null
        }
        setAccount(stored, client)
        return stored
    }

    override suspend fun login(
        server: String,
        username: String,
        password: String,
        useHttps: Boolean,
    ): AccountConfig {
        val base = ServerAddress.parse(server, useHttps)?.nativeBase
            ?: throw AuthException("请检查服务器地址，FN ID 请前往网页登录")
        if (username.isBlank() || password.isEmpty()) throw AuthException("请输入用户名和密码")
        val account = try {
            JellyfinClient.authenticate(http.client, base, username.trim(), password, UUID.randomUUID().toString())
        } catch (error: CancellationException) {
            throw error
        } catch (error: JellyfinHttpException) {
            throw AuthException(when (error.code) {
                401, 403 -> "登录被拒绝，请检查账号、密码和影视访问权限"
                429 -> "登录过于频繁，请稍后重试"
                else -> "无法连接兼容服务，请确认端口或选择网页版"
            })
        } catch (_: javax.net.ssl.SSLException) {
            throw AuthException("HTTPS 连接失败，请检查服务器证书和端口")
        } catch (_: Exception) {
            throw AuthException("请检查网络、地址和影视服务端口，或选择网页版")
        }
        val client = buildApi(account)
        configStore.saveAccount(account)
        configStore.addHistory(LoginHistoryItem(server.trim(), account.account, account.useHttps))
        setAccount(account, client)
        return account
    }

    override suspend fun logout() {
        val old = cachedApi
        posters = null
        cachedApi = null
        configStore.clearAccount()
        _account.value = null
        runCatching { old?.post("/Sessions/Logout") }
    }

    override fun history(): List<LoginHistoryItem> = configStore.loadHistory()
    override fun deleteHistory(domain: String, account: String) = configStore.deleteHistory(domain, account)
    override fun clearHistory() = configStore.clearHistory()

    private fun buildApi(account: AccountConfig) = JellyfinClient(
        http.client, account.domain, account.userId, account.token, account.deviceId,
    )

    private fun setAccount(account: AccountConfig, api: JellyfinClient) {
        val namespace = listOf(account.domain, account.account, account.token)
            .joinToString("\u0000").encodeUtf8().sha256().hex()
        posters = PosterLoader(posterCache, namespace, api::fetchPoster)
        cachedApi = api
        _account.value = account
    }

    companion object {
        private val FN_ID_REGEX = Regex("^[A-Za-z0-9_-]{6,30}$")
        private val FN_CONNECT_URL_REGEX =
            Regex("^(?:https?://)?(?:www\\.)?5ddd\\.com/([A-Za-z0-9_-]{6,30})(?:/.*)?$", RegexOption.IGNORE_CASE)

        /**
         * Extracts the canonical FN ID from either a bare FN ID (`myfnid`) or a
         * full/schemeless FN Connect URL (`https://5ddd.com/myfnid`, `5ddd.com/myfnid/v`).
         */
        fun extractFnId(value: String): String? {
            val trimmed = value.trim()
            if (trimmed.isEmpty() || trimmed.equals("localhost", ignoreCase = true)) return null
            FN_CONNECT_URL_REGEX.matchEntire(trimmed)?.let { match ->
                val candidate = match.groupValues[1]
                if (!candidate.equals("signin", true) && !candidate.equals("login", true)) {
                    return candidate
                }
            }
            if (FN_ID_REGEX.matches(trimmed)) return trimmed
            return null
        }

        fun isFnId(value: String): Boolean = extractFnId(value) != null
    }
}
