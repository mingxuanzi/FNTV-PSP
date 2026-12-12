package com.qiaokes.fntv.spatial.data.remote

/**
 * Integration point for an independently authorized NAS request provider.
 * Return null when authorization cannot be supplied. No fallback signature is sent.
 * Keep credentials outside the source tree and any distributed APK.
 */
internal fun interface RequestAuthorization {
    fun header(path: String, query: Map<String, String>, body: String?): String?
}

internal object ServiceAuthorization {
    const val UNAVAILABLE = "此版本未配置服务授权，暂时无法连接 NAS。"
    val provider: RequestAuthorization? = null
    val configured: Boolean get() = provider != null

    fun header(path: String, query: Map<String, String>, body: String?): String? =
        provider?.header(path, query, body)?.takeIf { it.isNotBlank() }
}
