package com.qiaokes.fntv.spatial.data.remote

import com.qiaokes.fntv.spatial.domain.model.AccountConfig
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal fun HttpUrl.sameOrigin(other: HttpUrl) =
    scheme == other.scheme && host == other.host && port == other.port

internal class JellyfinHttpException(val code: Int) : IOException("媒体服务返回 HTTP $code")

internal class JellyfinClient(
    http: OkHttpClient,
    baseUrl: String,
    val userId: String,
    private val token: String,
    private val deviceId: String,
) {
    private val http = http.newBuilder().followRedirects(false).followSslRedirects(false)
        // Allow OkHttp to recover stale pooled sockets after sign-in. Never replay a password.
        .retryOnConnectionFailure(token.isNotEmpty()).build()
    private val base = baseUrl.trimEnd('/').toHttpUrl()
    val catalog by lazy { JellyfinCatalog(this) }
    val playback by lazy { JellyfinPlayback(this) }

    init {
        require(base.username.isEmpty() && base.password.isEmpty() && base.query == null && base.fragment == null)
        require(ID.matches(deviceId) && (userId.isEmpty() || ID.matches(userId)))
        require(token.all { it in '!'..'~' && it !in "\"\\," })
    }

    fun headers(): Map<String, String> {
        val auth = "MediaBrowser Client=\"FNTV Spatial\", Device=\"PICO Space Pro\", " +
            "DeviceId=\"$deviceId\", Version=\"1.0\""
        return mapOf("Authorization" to if (token.isEmpty()) auth else "$auth, Token=\"$token\"")
    }

    fun url(path: String, query: Map<String, String> = emptyMap()): String {
        val builder = base.newBuilder()
        path.removePrefix("/").split('/').forEach {
            require(it.isNotBlank() && it != "." && it != ".." && it.none { c -> c in "\\?#:" })
            builder.addPathSegment(it)
        }
        query.forEach { (name, value) -> builder.addQueryParameter(name, value) }
        return builder.build().toString()
    }

    private fun request(uri: String): Request.Builder {
        val target = uri.toHttpUrl()
        require(target.sameOrigin(base) && target.username.isEmpty() && target.password.isEmpty())
        return Request.Builder().url(target).apply { headers().forEach { (k, v) -> header(k, v) } }
    }

    private fun bytes(builder: Request.Builder, maxBytes: Long): ByteArray =
        http.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) throw JellyfinHttpException(response.code)
            val body = response.body ?: return@use byteArrayOf()
            if (body.contentLength() > maxBytes || body.source().request(maxBytes + 1)) {
                throw IOException("媒体服务响应过大")
            }
            body.bytes()
        }

    private suspend fun read(builder: Request.Builder) = withContext(Dispatchers.IO) {
        bytes(builder, 16L * 1024 * 1024).toString(Charsets.UTF_8).removePrefix("\uFEFF")
    }

    private suspend fun json(builder: Request.Builder): JSONObject {
        val raw = read(builder).trim()
        return when {
            raw.isEmpty() -> JSONObject()
            raw.startsWith("[") -> JSONObject().put("Items", JSONArray(raw))
            else -> JSONObject(raw)
        }
    }

    suspend fun get(path: String, query: Map<String, String> = emptyMap()) = json(request(url(path, query)))
    suspend fun post(path: String, body: JSONObject? = null, query: Map<String, String> = emptyMap()) =
        json(request(url(path, query)).post((body?.toString() ?: "").toRequestBody(JSON)))
    suspend fun delete(path: String, query: Map<String, String> = emptyMap()) =
        json(request(url(path, query)).delete())
    suspend fun text(path: String, query: Map<String, String> = emptyMap()) = read(request(url(path, query)))
    suspend fun playlist(uri: String) = read(request(uri))
    fun imageUrl(path: String) = if (IMAGE.matches(path)) url(path) else null
    fun fetchPoster(path: String): ByteArray? = imageUrl(path)?.let { bytes(request(it), 16L * 1024 * 1024) }

    companion object {
        private val ID = Regex("[a-zA-Z0-9_-]{1,128}")
        private val IMAGE = Regex("/Items/[a-zA-Z0-9_-]{1,128}/Images/(Primary|Thumb|Backdrop)")
        private val JSON = "application/json; charset=utf-8".toMediaType()

        suspend fun authenticate(
            http: OkHttpClient,
            baseUrl: String,
            username: String,
            password: String,
            deviceId: String,
        ): AccountConfig {
            val client = JellyfinClient(http, baseUrl, "", "", deviceId)
            val reply = client.post(
                "Users/AuthenticateByName",
                JSONObject().put("Username", username).put("Pw", password),
            )
            val user = reply.getJSONObject("User")
            val id = user.getString("Id")
            val session = reply.getString("AccessToken")
            require(ID.matches(id) && session.isNotBlank() && !reply.isNull("AccessToken") && !user.isNull("Id"))
            return AccountConfig(
                account = username,
                domain = baseUrl,
                token = session,
                userId = id,
                deviceId = deviceId,
                useHttps = client.base.isHttps,
                displayName = user.optString("Name").ifBlank { username },
                serverName = client.base.host,
            )
        }
    }
}
