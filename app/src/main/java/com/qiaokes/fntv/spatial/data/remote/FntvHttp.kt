package com.qiaokes.fntv.spatial.data.remote

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import com.qiaokes.fntv.spatial.domain.usecase.SubtitleTextDecoder
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.Charset
import kotlin.coroutines.resume
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * FnOS media server HTTP layer.
 *
 * The official web client signs every request with the Authx header:
 *   nonce=<6 digits>&timestamp=<ms>&sign=md5(apiKey_path_nonce_timestamp_md5(data)_apiSecret)
 * POST/PUT bodies additionally carry a random `nonce` field.
 */
class FntvHttp {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val cookieJar = MemoryCookieJar()

    private val standardClient: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .build()

    private val insecureClient: OkHttpClient by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        OkHttpClient.Builder()
            .cookieJar(cookieJar)
            .sslSocketFactory(context.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val standardRedirectClient: OkHttpClient by lazy {
        standardClient.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val insecureRedirectClient: OkHttpClient by lazy {
        insecureClient.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun client(trustAll: Boolean): OkHttpClient = if (trustAll) insecureClient else standardClient

    private fun redirectClient(trustAll: Boolean): OkHttpClient =
        if (trustAll) insecureRedirectClient else standardRedirectClient

    /**
     * Executes one signed API call. Relative redirects that stay inside the
     * `/v` API are followed; an absolute redirect to another origin updates
     * the returned [HttpOutcome.baseUrl] so the caller can persist it.
     */
    suspend fun call(
        baseUrl: String,
        path: String,
        method: String,
        token: String,
        accessCookie: String = "",
        body: JSONObject? = null,
        query: Map<String, String> = emptyMap(),
        extraHeaders: Map<String, String> = emptyMap(),
        trustAll: Boolean = false,
        isFnConnect: Boolean = false,
        allowApiRedirect: Boolean = true,
        maxAttempts: Int = 4,
        timeoutSeconds: Long = 30,
        captureRawBytes: Boolean = false,
    ): HttpOutcome {
        var currentBase = baseUrl.trimEnd('/')
        var currentPath = path
        var currentQuery = query
        var currentBody = body?.let { JSONObject(it.toString()) }
        var attempts = 0
        var lastError: String? = null

        while (attempts < maxAttempts) {
            attempts++
            val urlBuilder = (currentBase + currentPath).toHttpUrlOrNull()
                ?: return HttpOutcome.error("地址格式不正确: $currentBase$currentPath")
            val signedUrl = urlBuilder.newBuilder().apply {
                currentQuery.forEach { (key, value) -> addQueryParameter(key, value) }
            }.build()

            if (currentBody != null && (method == "POST" || method == "PUT")) {
                if (!currentBody.has("nonce")) {
                    currentBody.put("nonce", randomNonce())
                }
            }

            val authx = AuthxSigner.sign(
                path = currentPath,
                query = currentQuery,
                body = currentBody,
            )
            val headers = LinkedHashMap<String, String>()
            headers["Accept"] = "application/json"
            headers["Content-Type"] = "application/json"
            headers["User-Agent"] = USER_AGENT
            headers["x-trim-client"] = "web"
            headers["x-trim-client-version"] = "616"
            headers["Authx"] = authx
            if (token.isNotBlank()) headers["Authorization"] = token
            val cookie = buildCookie(signedUrl, token, accessCookie, isFnConnect)
            if (cookie.isNotBlank()) headers["Cookie"] = cookie
            headers.putAll(extraHeaders)

            val requestBuilder = Request.Builder()
                .url(signedUrl)
                .header("Connection", "keep-alive")
            headers.forEach { (key, value) -> requestBuilder.header(key, value) }

            when (method.uppercase()) {
                "GET" -> requestBuilder.get()
                "HEAD" -> requestBuilder.head()
                "POST" -> requestBuilder.post((currentBody?.toString() ?: "{}").toRequestBody(jsonMedia))
                "PUT" -> requestBuilder.put((currentBody?.toString() ?: "{}").toRequestBody(jsonMedia))
                "DELETE" -> {
                    if (currentBody != null) {
                        requestBuilder.delete(currentBody.toString().toRequestBody(jsonMedia))
                    } else {
                        requestBuilder.delete()
                    }
                }
                else -> return HttpOutcome.error("不支持的请求方法 $method")
            }

            val request = requestBuilder.build()
            val outcome = try {
                withContext(Dispatchers.IO) {
                    val base = client(trustAll)
                    val client = if (timeoutSeconds == 30L) {
                        base
                    } else {
                        base.newBuilder().readTimeout(timeoutSeconds, TimeUnit.SECONDS).build()
                    }
                    client.newCall(request).execute().use { response ->
                        val responseBody = response.body
                        val responseCharset = responseBody?.contentType()?.charset()
                        val rawBytes = if (captureRawBytes) responseBody?.bytes() else null
                        val text = if (rawBytes != null) {
                            SubtitleTextDecoder.decode(rawBytes, responseCharset)
                        } else {
                            responseBody?.string().orEmpty()
                        }
                        HttpOutcome(
                            httpCode = response.code,
                            body = text,
                            rawBody = rawBytes,
                            charset = responseCharset,
                            finalUrl = response.request.url.toString(),
                            baseUrl = currentBase,
                            location = response.header("Location"),
                            setCookies = response.headers("Set-Cookie"),
                            error = null,
                        )
                    }
                }
            } catch (error: Throwable) {
                lastError = error.message ?: error.javaClass.simpleName
                HttpOutcome.error(lastError)
            }

            if (outcome.error != null) return outcome

            val code = outcome.httpCode
            if (allowApiRedirect && code in setOf(301, 302, 307, 308)) {
                val location = outcome.location
                if (location.isNullOrBlank()) return outcome
                val resolved = signedUrl.resolve(location) ?: return outcome
                Log.i(TAG, "API redirect ${outcome.httpCode} -> $resolved")
                // Only treat redirects that keep the /v API shape as an API
                // base change (preserving any FN Connect /<fnId> path prefix).
                // A redirect to the web portal is returned to the caller.
                val split = splitApiBaseAndPath(resolved)
                if (split != null) {
                    currentBase = split.first
                    currentPath = split.second
                    currentQuery = buildMap {
                        resolved.queryParameterNames.forEach { name ->
                            resolved.queryParameterValues(name).firstOrNull()?.let { put(name, it) }
                        }
                    }
                    currentBody = if (method.uppercase() == "GET" || method.uppercase() == "HEAD") {
                        null
                    } else {
                        currentBody
                    }
                    continue
                }
                return outcome.copy(baseUrl = preserveFnConnectOrigin(resolved, currentBase))
            }
            return outcome
        }
        return HttpOutcome.error(lastError ?: "请求重试次数过多")
    }

    /** Follows access-code gateway redirects and returns the final base URL + cookie. */
    suspend fun verifyAccessCode(
        baseUrl: String,
        accessCode: String,
        trustAll: Boolean = false,
    ): AccessCodeOutcome {
        val trimmedBase = baseUrl.trimEnd('/')
        val baseParsed = trimmedBase.toHttpUrlOrNull()
        val preservedPrefix = baseParsed?.encodedPath?.trimEnd('/').orEmpty().let { if (it == "/") "" else it }
        var url = (trimmedBase + "/access_code_verify").toHttpUrlOrNull()
            ?: return AccessCodeOutcome.error("访问码验证地址无效")
        var attempts = 0
        while (attempts < 6) {
            attempts++
            val requestBuilder = Request.Builder()
                .url(url)
                .header("x-access-code", Base64.encodeToString(accessCode.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                .header("x-access-source", "web")
                .header("User-Agent", USER_AGENT)
                .get()
            val cookie = buildCookie(url, token = "", accessCookie = "", isFnConnect = url.host.contains("5ddd.com"))
            if (cookie.isNotBlank()) requestBuilder.header("Cookie", cookie)
            val request = requestBuilder.build()
            try {
                val response = withContext(Dispatchers.IO) {
                    client(trustAll).newBuilder()
                        .followRedirects(false)
                        .build()
                        .newCall(request)
                        .execute()
                }
                response.use { result ->
                    if (result.code in setOf(301, 302, 303, 307, 308)) {
                        val location = result.header("Location") ?: return AccessCodeOutcome.error("访问码验证未返回跳转地址")
                        val next = url.resolve(location) ?: return AccessCodeOutcome.error("访问码验证跳转无效")
                        val insecureDowngrade = url.scheme == "https" && next.scheme == "http"
                        val sameRelayFamily = url.host.endsWith("5ddd.com") && next.host.endsWith("5ddd.com")
                        if ((next.host != url.host && !sameRelayFamily) || insecureDowngrade) {
                            return AccessCodeOutcome.error("访问码验证拒绝跨主机或不安全跳转")
                        }
                        url = next
                        return@use
                    }
                    if (result.code in setOf(401, 403, 429)) {
                        return AccessCodeOutcome.rejected()
                    }
                    if (result.code !in 200..299) {
                        return AccessCodeOutcome.error("访问码验证服务返回 HTTP ${result.code}")
                    }
                    val finalOrigin = url.originString()
                    val finalBase = if (preservedPrefix.isNotEmpty() && url.host.endsWith("5ddd.com")) {
                        finalOrigin + preservedPrefix
                    } else {
                        finalOrigin
                    }
                    val cookieHeader = cookieJar.cookieHeader(finalBase.toHttpUrlOrNull() ?: url)
                    return AccessCodeOutcome.success(
                        baseUrl = finalBase,
                        cookie = cookieHeader,
                    )
                }
            } catch (error: Throwable) {
                return AccessCodeOutcome.error(error.message ?: "访问码验证网络错误")
            }
        }
        return AccessCodeOutcome.error("访问码验证重定向次数过多")
    }

    /** Raw byte request used by poster and subtitle loaders. */
    fun fetchBytes(
        url: String,
        headers: Map<String, String>,
        trustAll: Boolean = false,
        maxBytes: Long = 24L * 1024 * 1024,
        readTimeoutSeconds: Long? = null,
    ): ByteArray? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val builder = Request.Builder().url(parsed).header("User-Agent", USER_AGENT)
        headers.forEach { (key, value) -> builder.header(key, value) }
        val baseClient = redirectClient(trustAll)
        val client = if (readTimeoutSeconds != null && readTimeoutSeconds > 0L) {
            baseClient.newBuilder().readTimeout(readTimeoutSeconds, TimeUnit.SECONDS).build()
        } else {
            baseClient
        }
        return try {
            client
                .newCall(builder.get().build())
                .execute()
                .use { response ->
                    if (!response.isSuccessful) {
                        Log.w(TAG, "fetchBytes HTTP ${response.code}: $url")
                        return null
                    }
                    val body = response.body ?: return null
                    if (body.contentLength() > maxBytes) return null
                    body.bytes()
                }
        } catch (error: Throwable) {
            Log.w(TAG, "fetchBytes failed: $url", error)
            null
        }
    }

    /** Coroutine-cancellable byte fetch so seeking/exiting immediately aborts NAS sockets. */
    suspend fun fetchBytesCancellable(
        url: String,
        headers: Map<String, String>,
        trustAll: Boolean = false,
        maxBytes: Long = 24L * 1024 * 1024,
        readTimeoutSeconds: Long? = null,
    ): ByteArray? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val builder = Request.Builder().url(parsed).header("User-Agent", USER_AGENT)
        headers.forEach { (key, value) -> builder.header(key, value) }
        val baseClient = redirectClient(trustAll)
        val client = if (readTimeoutSeconds != null && readTimeoutSeconds > 0L) {
            baseClient.newBuilder().readTimeout(readTimeoutSeconds, TimeUnit.SECONDS).build()
        } else {
            baseClient
        }
        val call = client.newCall(builder.get().build())
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!call.isCanceled()) {
                        Log.w(TAG, "fetchBytes failed: $url", e)
                    }
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val bytes = try {
                        response.use { res ->
                            if (!res.isSuccessful) {
                                Log.w(TAG, "fetchBytes HTTP ${res.code}: $url")
                                null
                            } else {
                                val body = res.body
                                if (body == null || body.contentLength() > maxBytes) {
                                    null
                                } else {
                                    body.bytes()
                                }
                            }
                        }
                    } catch (error: Throwable) {
                        if (!call.isCanceled()) {
                            Log.w(TAG, "fetchBytes read failed: $url", error)
                        }
                        null
                    }
                    if (cont.isActive) cont.resume(bytes)
                }
            })
        }
    }

    fun cookieHeaderFor(baseUrl: String): String {
        val url = baseUrl.trimEnd('/').toHttpUrlOrNull() ?: return ""
        return cookieJar.cookieHeader(url)
    }

    /**
     * Resolves an FN ID through the official FN Connect routing API
     * (`POST https://5ddd.com/api/v1/fn/con`) and probes candidate endpoints via
     * `/trimcon` concurrently, returning reachable base URLs ordered by priority
     * (LAN IPv4 -> DDNS -> FN Connect relay -> default `<fnId>.fnos.net`).
     */
    suspend fun resolveFnConnectUrls(fnId: String, trustAll: Boolean = false): List<String> {
        val cleanId = fnId.trim()
        if (cleanId.isBlank()) return emptyList()
        val data = fetchFnConnectRoutes(cleanId, trustAll)
        val candidates = parseFnConnectCandidates(cleanId, data)
        val reachable = coroutineScope {
            candidates.map { candidate ->
                async(Dispatchers.IO) {
                    candidate to probeTrimcon(candidate.baseUrl, trustAll, candidate.probeTimeoutMs)
                }
            }.awaitAll()
        }
            .filter { it.second }
            .map { it.first.baseUrl }
            .distinct()
        if (reachable.isNotEmpty()) return reachable
        // Fall back to relay candidates even if /trimcon probe was blocked or slow.
        val relays = candidates.filter { it.isRelay }.map { it.baseUrl }.distinct()
        return relays.ifEmpty { listOf("https://$cleanId.fnos.net") }
    }

    private suspend fun fetchFnConnectRoutes(fnId: String, trustAll: Boolean): JSONObject? {
        val path = "/api/v1/fn/con"
        val bodyStr = JSONObject().put("fnId", fnId).toString()
        val nonce = randomNonce()
        val timestamp = System.currentTimeMillis()
        val authx = buildFnConnectAuthx(path, bodyStr, nonce, timestamp)
        val fnSign = buildFnConnectSign(fnId, timestamp)
        val request = Request.Builder()
            .url("https://5ddd.com$path")
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("User-Agent", USER_AGENT)
            .header("authx", authx)
            .header("fn-sign", fnSign)
            .post(bodyStr.toRequestBody(jsonMedia))
            .build()
        return withContext(Dispatchers.IO) {
            runCatching {
                client(trustAll).newBuilder()
                    .connectTimeout(8, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .build()
                    .newCall(request)
                    .execute()
                    .use { response ->
                        if (!response.isSuccessful) return@use null
                        val text = response.body?.string().orEmpty()
                        val root = JSONObject(text)
                        if (root.optInt("code", -1) != 0) return@use null
                        root.optJSONObject("data")
                    }
            }.onFailure { err ->
                Log.w(TAG, "FN Connect route lookup failed for $fnId: ${err.message}")
            }.getOrNull()
        }
    }

    private fun probeTrimcon(baseUrl: String, trustAll: Boolean, timeoutMs: Long): Boolean {
        val url = "${baseUrl.trimEnd('/')}/trimcon".toHttpUrlOrNull() ?: return false
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        return runCatching {
            client(trustAll).newBuilder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build()
                .newCall(request)
                .execute()
                .use { response -> response.code in 200..299 }
        }.getOrDefault(false)
    }

    private fun buildCookie(
        url: HttpUrl,
        token: String,
        accessCookie: String,
        isFnConnect: Boolean,
    ): String {
        val parts = mutableListOf<String>()
        if (token.isNotBlank()) {
            parts += "Trim-MC-token=$token"
            parts += "authorization=$token"
        }
        if (accessCookie.isNotBlank()) parts += accessCookie
        val stored = cookieJar.cookieHeader(url)
        if (stored.isNotBlank()) parts += stored
        val merged = mergeCookies(parts)
        if ((isFnConnect || url.host.contains("5ddd.com")) && !merged.lowercase().contains("mode=relay")) {
            return if (merged.isBlank()) "mode=relay" else "$merged; mode=relay"
        }
        return merged
    }

    private fun mergeCookies(cookies: List<String>): String {
        val map = LinkedHashMap<String, String>()
        cookies.asSequence()
            .flatMap { it.split(';').asSequence() }
            .map { it.trim() }
            .filter { it.contains('=') }
            .forEach { pair ->
                val name = pair.substringBefore('=').trim()
                val value = pair.substringAfter('=', "").trim()
                if (name.isNotEmpty() && !map.containsKey(name)) map[name] = value
            }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private class MemoryCookieJar : CookieJar {
        private val cookies = ConcurrentHashMap<String, MutableMap<String, Cookie>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val host = url.host
            val store = this.cookies.getOrPut(host) { ConcurrentHashMap() }
            cookies.forEach { cookie ->
                if (cookie.expiresAt > System.currentTimeMillis()) {
                    store[cookie.name] = cookie
                } else {
                    store.remove(cookie.name)
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            val store = cookies[url.host] ?: return emptyList()
            store.entries.removeIf { it.value.expiresAt <= now }
            return store.values.filter { cookie ->
                val domainMatch = url.host == cookie.domain || url.host.endsWith("." + cookie.domain.removePrefix("."))
                val pathMatch = url.encodedPath.startsWith(cookie.path)
                domainMatch && pathMatch
            }
        }

        fun cookieHeader(url: HttpUrl): String = loadForRequest(url)
            .joinToString("; ") { "${it.name}=${it.value}" }
    }

    companion object {
        private const val TAG = "FntvHttp"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36"
        private const val API_KEY = "NDzZTVxnRKP8Z0jXg1VAMonaG8akvh"
        private const val API_SECRET = "16CCEB3D-AB42-077D-36A1-F355324E4237"
        private const val FN_CONNECT_API_KEY = "zIGtkc3dqZnJpd29qZXJqa2w7c"
        private val random = SecureRandom()

        fun buildFnConnectSign(fnId: String, timestampMs: Long): String =
            sha256("trim_connect`$fnId`$timestampMs`anna")

        fun buildFnConnectAuthx(path: String, body: String, nonce: String, timestampMs: Long): String {
            val sign = md5(
                listOf(API_KEY, path, nonce, timestampMs.toString(), md5(body), FN_CONNECT_API_KEY)
                    .joinToString("_"),
            )
            return "nonce=$nonce&timestamp=$timestampMs&sign=$sign"
        }

        fun parseFnConnectCandidates(fnId: String, data: JSONObject?): List<FnConnectCandidate> {
            if (data == null) {
                return buildFnConnectCandidates(fnId = fnId)
            }
            val portObj = data.optJSONObject("port")
            val httpPort = portObj?.optInt("httpPort", 5666)?.takeIf { it > 0 } ?: 5666
            val httpsPort = portObj?.optInt("httpsPort", 5667)?.takeIf { it > 0 } ?: 5667

            val ipv4List = mutableListOf<String>()
            data.optJSONArray("ipv4")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf { it.isNotBlank() }?.let(ipv4List::add)
                }
            }
            val ddnsRaw = data.opt("ddns")
            val ddnsHosts = when (ddnsRaw) {
                is JSONArray -> (0 until ddnsRaw.length()).mapNotNull { ddnsRaw.optString(it).trim().ifBlank { null } }
                is String -> listOfNotNull(ddnsRaw.trim().ifBlank { null })
                else -> emptyList()
            }
            val fnHosts = mutableListOf<String>()
            data.optJSONArray("fn")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf { it.isNotBlank() }?.let(fnHosts::add)
                }
            }
            return buildFnConnectCandidates(
                fnId = fnId,
                ipv4 = ipv4List,
                ddnsHosts = ddnsHosts,
                fnHosts = fnHosts,
                httpPort = httpPort,
                httpsPort = httpsPort,
            )
        }

        fun buildFnConnectCandidates(
            fnId: String,
            ipv4: List<String> = emptyList(),
            ddnsHosts: List<String> = emptyList(),
            fnHosts: List<String> = emptyList(),
            httpPort: Int = 5666,
            httpsPort: Int = 5667,
        ): List<FnConnectCandidate> {
            val result = mutableListOf<FnConnectCandidate>()
            val seen = LinkedHashSet<String>()
            fun add(url: String, isRelay: Boolean, timeoutMs: Long) {
                val normalized = normalizeCandidateOrigin(url)
                if (normalized.isNotBlank() && seen.add(normalized)) {
                    result += FnConnectCandidate(normalized, isRelay = isRelay, probeTimeoutMs = timeoutMs)
                }
            }

            // 1. LAN IPv4 direct candidates (fastest when on the same Wi-Fi).
            ipv4.forEach { raw ->
                val ip = raw.trim()
                if (ip.isBlank()) return@forEach
                add("http://$ip:$httpPort", isRelay = false, timeoutMs = 1500L)
                add("https://$ip:$httpsPort", isRelay = false, timeoutMs = 1500L)
            }

            // 2. DDNS candidates (if configured).
            ddnsHosts.forEach { raw ->
                val host = raw.trim()
                if (host.isBlank()) return@forEach
                val withScheme = if (host.startsWith("http://", true) || host.startsWith("https://", true)) {
                    host
                } else if (host.contains(':')) {
                    "https://$host"
                } else if (httpsPort != 443) {
                    "https://$host:$httpsPort"
                } else {
                    "https://$host"
                }
                add(withScheme, isRelay = false, timeoutMs = 2500L)
            }

            // 3. Official FN Connect relay domains (e.g. `<fnId>.fnos.net:443`).
            fnHosts.forEach { raw ->
                val entry = raw.trim()
                if (entry.isBlank()) return@forEach
                val url = if (entry.startsWith("http://", true) || entry.startsWith("https://", true)) {
                    entry
                } else {
                    "https://$entry"
                }
                add(url, isRelay = true, timeoutMs = 5000L)
            }

            // 4. Guaranteed default relay fallback when route lookup is unavailable.
            val cleanId = fnId.trim()
            if (cleanId.isNotBlank()) {
                add("https://$cleanId.fnos.net", isRelay = true, timeoutMs = 5000L)
            }
            return result
        }

        private fun normalizeCandidateOrigin(raw: String): String {
            val parsed = raw.trim().trimEnd('/').toHttpUrlOrNull() ?: return ""
            return parsed.originString()
        }

        fun randomNonce(): String = (100000 + random.nextInt(900000)).toString()

        fun md5(value: String): String {
            val digest = MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun sha256(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun queryString(query: Map<String, String>): String {
            if (query.isEmpty()) return ""
            return query.entries.sortedBy { it.key }
                .joinToString("&") { (key, value) ->
                    "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
                }
        }

        /**
         * Splits an API redirect URL into `(baseUrl, apiPath)` where `apiPath` starts
         * with `/v/`. For FN Connect (`https://5ddd.com/<fnId>/v/api/...`), this keeps
         * `/<fnId>` on `baseUrl` and returns `/v/api/...` as `apiPath` for Authx signing.
         */
        fun splitApiBaseAndPath(url: HttpUrl): Pair<String, String>? {
            val encodedPath = url.encodedPath
            if (encodedPath.startsWith("/v/")) {
                return url.originString() to encodedPath
            }
            val apiIdx = encodedPath.indexOf("/v/")
            if (apiIdx > 0) {
                val prefix = encodedPath.substring(0, apiIdx).trimEnd('/')
                val apiPath = encodedPath.substring(apiIdx)
                return (url.originString() + prefix) to apiPath
            }
            return null
        }

        private fun preserveFnConnectOrigin(resolved: HttpUrl, fallbackBase: String): String {
            val origin = resolved.originString()
            if (resolved.host.endsWith("5ddd.com")) {
                val firstSeg = resolved.pathSegments.firstOrNull().orEmpty()
                if (firstSeg.isNotBlank() && firstSeg != "v" && firstSeg != "signin" && firstSeg != "login") {
                    return "$origin/$firstSeg"
                }
                val fallbackPrefix = fallbackBase.toHttpUrlOrNull()?.encodedPath?.trimEnd('/').orEmpty()
                if (fallbackPrefix.isNotEmpty() && fallbackPrefix != "/") {
                    return origin + fallbackPrefix
                }
            }
            return origin
        }

        private object AuthxSigner {
            fun sign(path: String, query: Map<String, String>, body: JSONObject?): String {
                val nonce = randomNonce()
                val timestamp = System.currentTimeMillis()
                val dataMd5 = when {
                    body != null -> md5(body.toString())
                    query.isNotEmpty() -> md5(
                        query.entries.sortedBy { it.key }
                            .joinToString("&") { (key, value) -> "$key=$value" },
                    )
                    else -> md5("")
                }
                val sign = md5(
                    listOf(API_KEY, path, nonce, timestamp.toString(), dataMd5, API_SECRET)
                        .joinToString("_"),
                )
                return "nonce=$nonce&timestamp=$timestamp&sign=$sign"
            }
        }
    }
}

private fun HttpUrl.originString(): String {
    val default = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
    return "$scheme://$host${if (default) "" else ":$port"}"
}

data class FnConnectCandidate(
    val baseUrl: String,
    val isRelay: Boolean,
    val probeTimeoutMs: Long,
)

data class HttpOutcome(
    val httpCode: Int = 0,
    val body: String = "",
    val rawBody: ByteArray? = null,
    val charset: Charset? = null,
    val finalUrl: String = "",
    val baseUrl: String = "",
    val location: String? = null,
    val setCookies: List<String> = emptyList(),
    val error: String? = null,
) {
    val isSuccessful: Boolean get() = error == null && httpCode in 200..299

    companion object {
        fun error(message: String): HttpOutcome = HttpOutcome(error = message)
    }
}

data class AccessCodeOutcome(
    val success: Boolean,
    val baseUrl: String = "",
    val cookie: String = "",
    val rejected: Boolean = false,
    val error: String? = null,
) {
    companion object {
        fun success(baseUrl: String, cookie: String) = AccessCodeOutcome(true, baseUrl, cookie)
        fun rejected() = AccessCodeOutcome(false, rejected = true, error = "访问码错误")
        fun error(message: String) = AccessCodeOutcome(false, error = message)
    }
}

data class ApiEnvelope(
    val success: Boolean,
    val code: Int,
    val message: String,
    val data: Any?,
    val httpCode: Int,
    val baseUrl: String,
    val raw: String,
    val tokenInvalid: Boolean = false,
) {
    fun obj(): JSONObject? = data as? JSONObject
    fun array(): JSONArray? = data as? JSONArray
    fun string(): String? = data as? String
    fun bool(): Boolean? = data as? Boolean

    companion object {
        fun from(outcome: HttpOutcome): ApiEnvelope {
            if (outcome.error != null) {
                return ApiEnvelope(false, -1, outcome.error, null, outcome.httpCode, outcome.baseUrl, "", false)
            }
            val text = outcome.body.trim()
            if (text.isEmpty()) {
                return ApiEnvelope(
                    success = outcome.isSuccessful,
                    code = if (outcome.isSuccessful) 0 else outcome.httpCode,
                    message = if (outcome.isSuccessful) "" else "HTTP ${outcome.httpCode}",
                    data = null,
                    httpCode = outcome.httpCode,
                    baseUrl = outcome.baseUrl,
                    raw = "",
                    tokenInvalid = outcome.httpCode == 401,
                )
            }
            val json = runCatching { JSONObject(text) }.getOrNull()
                ?: return ApiEnvelope(
                    success = false,
                    code = -1,
                    message = if (text.startsWith("<")) "服务器返回了网页而不是数据，请检查地址或访问权限" else text.take(180),
                    data = null,
                    httpCode = outcome.httpCode,
                    baseUrl = outcome.baseUrl,
                    raw = text,
                    tokenInvalid = outcome.httpCode == 401,
                )
            val code = json.optInt("code", if (outcome.isSuccessful) 0 else outcome.httpCode)
            val message = json.optString("msg").ifBlank {
                json.optString("message").ifBlank { if (code == 0) "" else "请求失败 ($code)" }
            }
            val data = if (json.has("data") && !json.isNull("data")) json.opt("data") else null
            return ApiEnvelope(
                success = code == 0 && outcome.isSuccessful,
                code = code,
                message = message,
                data = data,
                httpCode = outcome.httpCode,
                baseUrl = outcome.baseUrl,
                raw = text,
                tokenInvalid = code == -2 || outcome.httpCode == 401,
            )
        }
    }
}
