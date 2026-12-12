package com.qiaokes.fntv.spatial.data.remote

import com.qiaokes.fntv.spatial.data.repository.AuthRepositoryImpl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class ServerAddress(val nativeBase: String?, val webUrl: String, val fnId: String? = null) {
    companion object {
        fun parse(raw: String, https: Boolean = false): ServerAddress? {
            val input = raw.trim()
            if (input.isBlank() || input.any { it.isWhitespace() || it in "@\\?#" || it.isISOControl() }) return null
            AuthRepositoryImpl.extractFnId(input)?.let { return ServerAddress(null, "https://5ddd.com/$it/v/", it) }
            val schemeGiven = "://" in input
            val host = input.substringAfter("://").substringBefore('/')
            if (host.isEmpty() || host.endsWith(":")) return null
            val scheme = if (https || host.endsWith(":5667") || host.endsWith(":8001")) "https" else "http"
            val bareV6 = !schemeGiven && input.count { it == ':' } > 1 && !input.startsWith("[")
            val address = when {
                schemeGiven -> input
                bareV6 -> "$scheme://[$input]"
                else -> "$scheme://$input"
            }
            val url = address.toHttpUrlOrNull() ?: return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.host == "5ddd.com" ||
                url.host.endsWith(".5ddd.com") || url.host.endsWith(".")) return null
            val isWeb = url.port in setOf(5666, 5667, 8000, 8001) || url.pathSegments.firstOrNull() == "v"
            val bare = bareV6 || !host.substringAfterLast(']').contains(':')
            val ip = ':' in url.host || url.host.matches(Regex("[0-9.]+"))
            val native = if (isWeb) null else url.newBuilder().apply {
                if (bare && !url.isHttps && (!schemeGiven || (ip && url.encodedPath == "/"))) port(8005)
            }.build().toString().trimEnd('/')
            val web = url.newBuilder().apply {
                if ((bare && !schemeGiven) || (!isWeb && (url.port == 8005 || (ip && bare && !url.isHttps)))) {
                    port(if (url.isHttps) 5667 else 5666)
                }
                encodedPath("/v/")
            }.build().toString()
            return ServerAddress(native, web)
        }
    }
}
