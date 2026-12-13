package com.qiaokes.fntv.spatial.data.repository

import android.util.Log
import com.qiaokes.fntv.spatial.data.local.ConfigStore
import com.qiaokes.fntv.spatial.data.local.PosterDiskCache
import com.qiaokes.fntv.spatial.data.remote.FntvApi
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
    private var cachedApi: FntvApi? = null

    @Volatile
    internal var posters: PosterLoader? = null
        private set

    fun currentAccount(): AccountConfig? = _account.value
    fun currentApi(): FntvApi? = cachedApi
    fun isCurrentHostTrusted(): Boolean {
        val domain = _account.value?.domain ?: return false
        return domain in configStore.getTrustedHosts()
    }

    override suspend fun restore(): AccountConfig? {
        val stored = configStore.loadAccount() ?: return null
        if (stored.token.isBlank()) return null
        val api = buildApi(stored)
        val response = try {
            api.getUserInfo()
        } catch (error: Throwable) {
            Log.w(TAG, "restore user info failed", error)
            // Keep the user signed in when the NAS is temporarily unreachable;
            // individual feeds will surface their own retry state.
            setAccount(stored, api)
            return stored
        }
        if (response.tokenInvalid) {
            configStore.saveAccount(stored.copy(token = ""))
            posters = null
            _account.value = null
            cachedApi = null
            return null
        }
        if (!response.success) {
            setAccount(stored, api)
            return stored
        }
        val sysConfig = runCatching { api.getSysConfig() }.getOrNull()
        val serverName = sysConfig?.optString("server_name").orEmpty()
        val enriched = stored.copy(serverName = serverName.ifBlank { stored.serverName })
        configStore.saveAccount(enriched)
        setAccount(enriched, api)
        return enriched
    }

    override suspend fun login(
        server: String,
        username: String,
        password: String,
        accessCode: String,
        useHttps: Boolean,
        trustAll: Boolean,
    ): AccountConfig {
        val rawServer = server.trim()
        if (rawServer.isBlank()) throw AuthException("请输入服务器地址或 FN ID")
        if (username.isBlank()) throw AuthException("请输入用户名")
        if (password.isBlank()) throw AuthException("请输入密码")

        val fnId = extractFnId(rawServer)
        val candidates = if (fnId != null) {
            http.resolveFnConnectUrls(fnId, trustAll)
                .ifEmpty { listOf("https://$fnId.fnos.net") }
        } else {
            listOf(normalizeServer(rawServer, useHttps))
        }

        var lastError = "登录失败，请检查服务器地址和账号密码"
        for ((index, candidateUrl) in candidates.withIndex()) {
            val isLast = index == candidates.lastIndex
            val isRelayHost = isFnConnectHost(candidateUrl)
            var baseUrl = candidateUrl
            var accessCookie = ""
            if (accessCode.isNotBlank()) {
                val verification = http.verifyAccessCode(candidateUrl, accessCode, trustAll)
                if (!verification.success) {
                    lastError = verification.error ?: "访问码验证失败"
                    if (!isLast && !isRelayHost) continue
                    throw AuthException(lastError)
                }
                baseUrl = verification.baseUrl
                accessCookie = verification.cookie
            }

            val anonymousApi = FntvApi(
                http = http,
                baseUrl = baseUrl,
                token = "",
                accessCookie = accessCookie,
                isFnConnect = fnId != null || isRelayHost,
                trustAll = trustAll,
            )
            val result = anonymousApi.login(username, password)
            if (!result.success) {
                lastError = result.error.ifBlank { "登录失败，请检查服务器地址和账号密码" }
                // If a LAN candidate had an IP collision on another network, fall through
                // to the authoritative FN Connect relay candidate before giving up.
                if (!isLast && fnId != null && !isRelayHost) continue
                throw AuthException(lastError)
            }

            val resolvedBase = result.baseUrl.ifBlank { baseUrl }.trimEnd('/')
            val effectiveFnConnect = fnId != null || isFnConnectHost(resolvedBase)
            val authenticatedApi = FntvApi(
                http = http,
                baseUrl = resolvedBase,
                token = result.token,
                accessCookie = accessCookie,
                isFnConnect = effectiveFnConnect,
                trustAll = trustAll,
            )
            val sysConfig = runCatching { authenticatedApi.getSysConfig() }.getOrNull()
            val serverName = sysConfig?.optString("server_name").orEmpty()
            val account = AccountConfig(
                account = username,
                domain = resolvedBase,
                token = result.token,
                accessCode = accessCode,
                accessCookie = accessCookie,
                useHttps = resolvedBase.startsWith("https://"),
                isFnConnect = effectiveFnConnect,
                displayName = username,
                serverName = serverName.ifBlank { result.serverName },
            )
            if (trustAll) {
                configStore.trustHost(resolvedBase)
            }
            val historyDomain = fnId ?: rawServer
            configStore.saveAccount(account)
            configStore.addHistory(
                LoginHistoryItem(
                    domain = historyDomain,
                    account = username,
                    password = password,
                    accessCode = accessCode,
                    useHttps = if (fnId != null) true else useHttps,
                ),
            )
            configStore.setLastBaseUrl(historyDomain)
            setAccount(account, authenticatedApi)
            return account
        }
        throw AuthException(lastError)
    }

    override suspend fun logout() {
        runCatching { cachedApi?.logout() }
        posters = null
        _account.value = null
        cachedApi = null
        configStore.clearAccount()
    }

    override fun history(): List<LoginHistoryItem> = configStore.loadHistory()

    override fun deleteHistory(domain: String, account: String) = configStore.deleteHistory(domain, account)

    override fun clearHistory() = configStore.clearHistory()

    override fun trustHost(host: String) = configStore.trustHost(host)

    /**
     * Adopts a session completed by the FN Connect WebView activity. The
     * activity runs in the same process, so updating the flow here makes the
     * spatial window switch to the library as soon as it resumes.
     */
    fun adoptExternalAccount(
        account: AccountConfig,
        password: String = "",
        trustHost: Boolean = false,
        preferredHistoryDomain: String = "",
    ) {
        if (trustHost) configStore.trustHost(account.domain)
        configStore.saveAccount(account)
        val historyDomain = preferredHistoryDomain.trim().ifBlank {
            if (account.isFnConnect) {
                extractFnId(account.domain) ?: extractFnIdFromRelayHost(account.domain) ?: account.domain
            } else {
                account.domain
            }
        }
        configStore.addHistory(
            LoginHistoryItem(
                domain = historyDomain,
                account = account.account,
                password = password,
                accessCode = account.accessCode,
                useHttps = account.useHttps,
            ),
        )
        configStore.setLastBaseUrl(historyDomain)
        setAccount(account, buildApi(account))
    }

    private fun buildApi(account: AccountConfig): FntvApi {
        return FntvApi(
            http = http,
            baseUrl = account.domain,
            token = account.token,
            accessCookie = account.accessCookie,
            isFnConnect = account.isFnConnect,
            trustAll = account.domain in configStore.getTrustedHosts(),
        )
    }

    private fun setAccount(account: AccountConfig, api: FntvApi) {
        val namespace = listOf(account.domain, account.account, account.token)
            .joinToString("\u0000").encodeUtf8().sha256().hex()
        posters = PosterLoader(posterCache, namespace, api::fetchPoster)
        cachedApi = api
        _account.value = account
    }

    companion object {
        private const val TAG = "AuthRepository"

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

        fun isFnConnectHost(url: String): Boolean {
            val host = runCatching { java.net.URI(url).host }.getOrNull().orEmpty().lowercase()
            return host == "5ddd.com" || host.endsWith(".5ddd.com") || host.endsWith(".fnos.net")
        }

        fun extractFnIdFromRelayHost(url: String): String? {
            val host = runCatching { java.net.URI(url).host }.getOrNull().orEmpty()
            if (host.endsWith(".fnos.net", ignoreCase = true)) {
                val sub = host.substringBefore(".fnos.net").trim()
                if (FN_ID_REGEX.matches(sub)) return sub
            }
            return extractFnId(url)
        }

        /**
         * Resolves the effective API base URL after FN Connect navigation:
         * - When still on `5ddd.com` (relay mode), preserves `https://5ddd.com/<fnId>`.
         * - When redirected directly to the NAS origin (P2P/LAN/DDNS), uses that origin.
         */
        fun resolveFnConnectBaseUrl(pageUrl: String, fnConnectUrl: String): String {
            val entryClean = fnConnectUrl.trimEnd('/')
            val page = runCatching { java.net.URI(pageUrl) }.getOrNull() ?: return entryClean
            val entry = runCatching { java.net.URI(entryClean) }.getOrNull() ?: return entryClean
            val pageHost = page.host ?: return entryClean
            val entryHost = entry.host ?: return entryClean
            if (pageHost.equals(entryHost, ignoreCase = true) || pageHost.endsWith(".5ddd.com", ignoreCase = true)) {
                val scheme = page.scheme ?: "https"
                val portPart = if (page.port > 0 && page.port != 80 && page.port != 443) ":${page.port}" else ""
                val entryPath = entry.rawPath?.trimEnd('/').orEmpty()
                return "$scheme://$pageHost$portPart$entryPath"
            }
            val scheme = page.scheme ?: "https"
            val portPart = if (page.port > 0 && page.port != 80 && page.port != 443) ":${page.port}" else ""
            return "$scheme://$pageHost$portPart"
        }

        /**
         * Preserves the `/<fnId>` path suffix from [fnConnectBaseUrl] when applying a
         * verified gateway origin from `/access_code_verify`.
         */
        fun applyVerifiedOriginToFnConnectBaseUrl(fnConnectBaseUrl: String, verifiedOrigin: String): String {
            val base = runCatching { java.net.URI(fnConnectBaseUrl) }.getOrNull() ?: return verifiedOrigin.trimEnd('/')
            val verified = runCatching { java.net.URI(verifiedOrigin) }.getOrNull() ?: return fnConnectBaseUrl.trimEnd('/')
            val verifiedHost = verified.host ?: return fnConnectBaseUrl.trimEnd('/')
            val scheme = verified.scheme ?: base.scheme ?: "https"
            val portPart = if (verified.port > 0 && verified.port != 80 && verified.port != 443) ":${verified.port}" else ""
            val verifiedPath = verified.rawPath?.trimEnd('/').orEmpty().let { if (it == "/") "" else it }
            if (verifiedPath.isNotEmpty()) {
                return "$scheme://$verifiedHost$portPart$verifiedPath"
            }
            val basePath = base.rawPath?.trimEnd('/').orEmpty().let { if (it == "/") "" else it }
            return "$scheme://$verifiedHost$portPart$basePath"
        }

        fun normalizeServer(value: String, useHttps: Boolean): String {
            val trimmed = value.trim().trimEnd('/')
            if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
            val scheme = if (useHttps) "https" else "http"
            return "$scheme://$trimmed"
        }
    }
}
