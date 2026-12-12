package com.qiaokes.fntv.spatial.data.remote

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Keep API and stream redirects under explicit origin checks. */
class FntvHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .build()
}
