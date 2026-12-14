package com.qiaokes.fntv.spatial.data.remote

import android.util.Base64
import android.util.Log
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A tiny loopback HTTP proxy.
 *
 * The Spatial SDK video player accepts a URL but cannot attach the
 * Authorization/Cookie headers required by fnOS media endpoints. This proxy
 * keeps those credentials on-device and relays Range requests to either the
 * NAS `/media/range` endpoint or a cloud/STRM direct link. It also rewrites HLS
 * playlists from the server-side compatibility transcode (or HLS STRM sources)
 * so every segment is fetched through the same authenticated loopback session.
 */
class LocalPlaybackProxy(private val http: FntvHttp) {
    private val sessions = ConcurrentHashMap<String, ProxySession>()
    private val pool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "fntv-playback-proxy").apply { isDaemon = true }
    }
    private val relayClient = http.client(trustAll = true).newBuilder()
        // Never leak NAS API session cookies onto external STRM/cloud hosts;
        // every StreamTarget carries its own explicit Cookie header.
        .cookieJar(CookieJar.NO_COOKIES)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        // Keep upstream NAS TCP/TLS sockets pooled so rapid MP4/MKV Range
        // probes and HLS segment fetches never pay repeated handshakes.
        .connectionPool(ConnectionPool(16, 2, TimeUnit.MINUTES))
        // ExoPlayer can open several range requests in parallel through the
        // loopback proxy. OkHttp's default 5-per-host cap queues the rest and
        // looks exactly like a stalled/black video, especially on 4K HDR.
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 32
            },
        )
        .build()

    // Shorter connect/read timeout when probing an external cloud/STRM direct link
    // that has a NAS fallback ready, so dead LAN/Docker STRM URLs fail over quickly.
    private val cloudProbeClient = relayClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** Shared high-concurrency OkHttpClient with Keep-Alive for direct ExoPlayer streaming. */
    fun sharedRelayClient(): OkHttpClient = relayClient

    /** Derived client sharing the same pool/dispatcher with shorter timeouts for cloud fallback probes. */
    fun cloudProbeClient(): OkHttpClient = cloudProbeClient

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var port: Int = 0
        private set

    @Synchronized
    fun start(): Int {
        if (serverSocket != null) return port
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 64)
        serverSocket = socket
        port = socket.localPort
        pool.execute {
            while (!socket.isClosed) {
                try {
                    val client = socket.accept()
                    pool.execute {
                        // A player seek or teardown can reset the loopback
                        // connection at any point. Never let that escape the
                        // worker thread, or the uncaught exception would kill
                        // the whole app process.
                        try {
                            handle(client)
                        } catch (error: Throwable) {
                            Log.w(TAG, "client handler failed", error)
                            runCatching { client.close() }
                        }
                    }
                } catch (error: Throwable) {
                    if (!socket.isClosed) Log.w(TAG, "accept failed", error)
                }
            }
        }
        Log.i(TAG, "local playback proxy listening on 127.0.0.1:$port")
        return port
    }

    fun register(target: StreamTarget, fallback: StreamTarget? = null): String {
        val port = start()
        val token = UUID.randomUUID().toString().replace("-", "")
        sessions[token] = ProxySession(token, target, fallback)
        return "http://127.0.0.1:$port/play/$token"
    }

    fun unregister(tokenOrUrl: String) {
        val token = tokenOrUrl.substringAfterLast('/').substringBefore('?')
        sessions.remove(token)
    }

    fun stop() {
        sessions.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        port = 0
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 30_000
            runCatching {
                socket.tcpNoDelay = true
                socket.sendBufferSize = 512 * 1024
            }
            val input = socket.getInputStream()
            val reader = BufferedReader(InputStreamReader(input, Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 3) return
            val method = parts[0].uppercase()
            val path = parts[1]
            var range: String? = null
            var ifRange: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) break
                val index = line.indexOf(':')
                if (index <= 0) continue
                val name = line.substring(0, index).trim().lowercase()
                val value = line.substring(index + 1).trim()
                when (name) {
                    "range" -> range = value
                    "if-range" -> ifRange = value
                }
            }
            if (method != "GET" && method != "HEAD") {
                writeSimple(socket, 405, "Method Not Allowed", "Only GET/HEAD are supported")
                return
            }
            val token = path.substringAfter("/play/", "").substringBefore('/').substringBefore('?')
            val subPath = path.substringAfter("/play/", "").substringAfter('/', "").substringBefore('?')
            val session = sessions[token]
            if (session == null) {
                writeSimple(socket, 404, "Not Found", "Playback session expired")
                return
            }
            val subResource = subPath.isNotBlank()
            val startOnFallback = !subResource && session.fallback != null && session.preferFallback.get()
            val activeBaseTarget = if (session.preferFallback.get() && session.fallback != null) {
                session.fallback
            } else {
                session.primary
            }
            val requestTarget = when {
                subResource -> {
                    val segmentUrl = when {
                        subPath.startsWith("abs/") -> runCatching {
                            String(
                                Base64.decode(
                                    subPath.removePrefix("abs/"),
                                    Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
                                ),
                                Charsets.UTF_8,
                            )
                        }.getOrDefault("")
                        else -> resolveUrl(activeBaseTarget.url, subPath)
                    }
                    if (segmentUrl.isBlank()) {
                        writeSimple(socket, 404, "Not Found", "Invalid HLS resource")
                        return
                    }
                    val baseHost = activeBaseTarget.url.toHttpUrlOrNull()?.host
                    val segmentHost = segmentUrl.toHttpUrlOrNull()?.host
                    val segmentHeaders = if (baseHost != null && segmentHost != null && baseHost != segmentHost) {
                        filterHeadersForCrossOriginRedirect(activeBaseTarget.headers, activeBaseTarget.isCloudDirect)
                    } else {
                        activeBaseTarget.headers
                    }
                    activeBaseTarget.copy(url = segmentUrl, headers = segmentHeaders)
                }
                startOnFallback -> session.fallback!!
                else -> session.primary
            }

            val output = BufferedOutputStream(socket.getOutputStream(), 256 * 1024)
            var attemptTarget = requestTarget
            var attemptedFallback = startOnFallback
            var redirects = 0
            var retriedWithoutRange = false
            var effectiveRange = range
            var url = attemptTarget.url
            while (true) {
                val (cleanUrl, basicAuth) = extractBasicAuthAndStripUserInfo(url)
                val requestBuilder = Request.Builder()
                    .url(cleanUrl)
                    .get()
                var hasAuthorization = false
                attemptTarget.headers.forEach { (name, value) ->
                    if (name.equals("Authorization", ignoreCase = true)) hasAuthorization = true
                    requestBuilder.header(name, value)
                }
                if (!hasAuthorization && basicAuth != null) {
                    requestBuilder.header("Authorization", basicAuth)
                }
                if (effectiveRange != null) requestBuilder.header("Range", effectiveRange)
                if (ifRange != null && effectiveRange != null) requestBuilder.header("If-Range", ifRange)
                requestBuilder.header("Accept-Encoding", "identity")
                // Do NOT send `Connection: close` upstream — allow OkHttp to
                // reuse keep-alive TCP/TLS connections to the NAS across seeks.
                if (method == "HEAD") requestBuilder.head()

                val activeClient = if (!subResource && attemptTarget.isCloudDirect && !attemptedFallback && session.fallback != null) {
                    cloudProbeClient
                } else {
                    relayClient
                }
                val call: Call = activeClient.newCall(requestBuilder.build())
                val response = try {
                    call.execute()
                } catch (error: Throwable) {
                    Log.w(TAG, "relay failed host=${FntvApi.redactUrlForLog(url)}: ${error.message}")
                    if (!subResource && !attemptedFallback && session.fallback != null && !call.isCanceled()) {
                        session.preferFallback.set(true)
                        attemptedFallback = true
                        attemptTarget = session.fallback
                        url = attemptTarget.url
                        redirects = 0
                        retriedWithoutRange = false
                        effectiveRange = range
                        continue
                    }
                    writeSimple(socket, 502, "Bad Gateway", "Cannot reach media source")
                    return
                }

                var relayed = false
                var shouldRetry = false
                response.use { result ->
                    if (result.code in REDIRECT_CODES) {
                        val location = result.header("Location")
                        if (location.isNullOrBlank() || redirects >= MAX_REDIRECTS) {
                            if (!subResource && !attemptedFallback && session.fallback != null) {
                                session.preferFallback.set(true)
                                attemptedFallback = true
                                attemptTarget = session.fallback
                                url = attemptTarget.url
                                redirects = 0
                                retriedWithoutRange = false
                                effectiveRange = range
                                shouldRetry = true
                                return@use
                            }
                            writeSimple(socket, 502, "Bad Gateway", "Media redirect failed")
                            return
                        }
                        redirects++
                        val nextUrl = result.request.url.resolve(location)
                        if (nextUrl == null) {
                            writeSimple(socket, 502, "Bad Gateway", "Invalid media redirect")
                            return
                        }
                        // Never forward NAS credentials/cookies across origins.
                        if (nextUrl.host != result.request.url.host) {
                            attemptTarget = attemptTarget.copy(
                                headers = filterHeadersForCrossOriginRedirect(
                                    attemptTarget.headers,
                                    attemptTarget.isCloudDirect,
                                ),
                            )
                        }
                        url = nextUrl.toString()
                        shouldRetry = true
                        return@use
                    }

                    if (result.code == 416 &&
                        effectiveRange != null &&
                        effectiveRange.startsWith("bytes=0-") &&
                        !retriedWithoutRange
                    ) {
                        retriedWithoutRange = true
                        effectiveRange = null
                        shouldRetry = true
                        return@use
                    }

                    if (!subResource &&
                        isFallbackHttpStatus(result.code) &&
                        !attemptedFallback &&
                        session.fallback != null
                    ) {
                        Log.w(
                            TAG,
                            "upstream HTTP ${result.code} host=${FntvApi.redactUrlForLog(url)}; switching proxy session to NAS fallback",
                        )
                        session.preferFallback.set(true)
                        attemptedFallback = true
                        attemptTarget = session.fallback
                        url = attemptTarget.url
                        redirects = 0
                        retriedWithoutRange = false
                        effectiveRange = range
                        shouldRetry = true
                        return@use
                    }

                    val contentType = result.header("Content-Type") ?: "application/octet-stream"
                    if (!subResource &&
                        attemptTarget.isCloudDirect &&
                        isHtmlErrorResponse(contentType) &&
                        !attemptedFallback &&
                        session.fallback != null
                    ) {
                        Log.w(
                            TAG,
                            "upstream returned HTML ($contentType) host=${FntvApi.redactUrlForLog(url)}; switching to NAS fallback",
                        )
                        session.preferFallback.set(true)
                        attemptedFallback = true
                        attemptTarget = session.fallback
                        url = attemptTarget.url
                        redirects = 0
                        retriedWithoutRange = false
                        effectiveRange = range
                        shouldRetry = true
                        return@use
                    }

                    if (result.code >= 400) {
                        Log.w(TAG, "upstream HTTP ${result.code} for ${FntvApi.redactUrlForLog(url)} (sub=$subResource)")
                    }
                    val contentLength = result.header("Content-Length")
                    val contentRange = result.header("Content-Range")
                    val acceptRanges = result.header("Accept-Ranges") ?: "bytes"
                    val etag = result.header("ETag")
                    val lastModified = result.header("Last-Modified")
                    val finalUrl = result.request.url.toString()
                    val isPlaylist = isHlsMediaResponse(contentType, finalUrl)

                    if (isPlaylist && method != "HEAD") {
                        val text = result.body?.string().orEmpty()
                        val rewritten = rewritePlaylist(text, token, finalUrl)
                        val bytes = rewritten.toByteArray(Charsets.UTF_8)
                        val headerText = buildString {
                            append("HTTP/1.1 ").append(result.code).append(' ').append(result.message.ifBlank { "OK" }).append("\r\n")
                            append("Content-Type: application/vnd.apple.mpegurl\r\n")
                            append("Content-Length: ").append(bytes.size).append("\r\n")
                            append("Cache-Control: no-store\r\n")
                            append("Connection: close\r\n")
                            append("\r\n")
                        }
                        output.write(headerText.toByteArray(Charsets.ISO_8859_1))
                        output.write(bytes)
                        output.flush()
                        relayed = true
                    } else {
                        val headerText = buildString {
                            append("HTTP/1.1 ").append(result.code).append(' ').append(result.message.ifBlank { "OK" }).append("\r\n")
                            append("Content-Type: ").append(contentType).append("\r\n")
                            if (contentLength != null) append("Content-Length: ").append(contentLength).append("\r\n")
                            if (contentRange != null) append("Content-Range: ").append(contentRange).append("\r\n")
                            append("Accept-Ranges: ").append(acceptRanges).append("\r\n")
                            if (etag != null) append("ETag: ").append(etag).append("\r\n")
                            if (lastModified != null) append("Last-Modified: ").append(lastModified).append("\r\n")
                            append("Cache-Control: no-store\r\n")
                            append("Connection: close\r\n")
                            append("\r\n")
                        }
                        output.write(headerText.toByteArray(Charsets.ISO_8859_1))
                        if (method != "HEAD") {
                            val body = result.body
                            if (body != null) {
                                try {
                                    body.byteStream().use { stream ->
                                        val buffer = ByteArray(256 * 1024)
                                        while (true) {
                                            val read = stream.read(buffer)
                                            if (read <= 0) break
                                            output.write(buffer, 0, read)
                                        }
                                    }
                                } catch (io: Throwable) {
                                    // Client aborted (seek/teardown): immediately cancel
                                    // the upstream call so disk/network I/O stops right away.
                                    call.cancel()
                                    throw io
                                }
                            }
                        }
                        output.flush()
                        relayed = true
                    }
                }

                if (relayed || !shouldRetry) break
            }
        }
    }

    /**
     * HLS playlists contain relative segment names such as `00000.ts`. The
     * SDK player resolves them against the loopback playlist URL, so rewrite
     * every resource to an absolute loopback URL that carries the original
     * upstream URL in a URL-safe Base64 path segment.
     */
    private fun rewritePlaylist(text: String, token: String, playlistUrl: String): String {
        val proxyBase = "http://127.0.0.1:$port/play/$token"
        val base = playlistUrl.substringBefore('?').substringBeforeLast('/')
        return text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> rewriteTagUris(line, base, proxyBase)
                else -> proxyUrlFor(trimmed, base, proxyBase)
            }
        }
    }

    private fun rewriteTagUris(line: String, base: String, proxyBase: String): String {
        if (!line.contains("URI=\"", ignoreCase = true)) return line
        return Regex("URI=\"([^\"]+)\"", RegexOption.IGNORE_CASE).replace(line) { match ->
            val uri = match.groupValues[1]
            "URI=\"${proxyUrlFor(uri, base, proxyBase)}\""
        }
    }

    private fun proxyUrlFor(uri: String, base: String, proxyBase: String): String {
        val absolute = if (uri.startsWith("http://", true) || uri.startsWith("https://", true)) {
            uri
        } else {
            resolveUrl("$base/", uri)
        }
        val encoded = Base64.encodeToString(
            absolute.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        return "$proxyBase/abs/$encoded"
    }

    private fun resolveUrl(base: String, relative: String): String {
        if (relative.startsWith("http://", true) || relative.startsWith("https://", true)) {
            return relative
        }
        // Preserve FN Connect `/<fnId>` path prefix when an HLS playlist uses root-relative `/v/...` URIs.
        if (relative.startsWith("/v/")) {
            val uri = runCatching { java.net.URI(base) }.getOrNull()
            val host = uri?.host.orEmpty()
            val basePath = uri?.rawPath.orEmpty()
            val apiIdx = basePath.indexOf("/v/")
            if (host.endsWith("5ddd.com", ignoreCase = true) && apiIdx > 0) {
                val prefix = basePath.substring(0, apiIdx).trimEnd('/')
                val portPart = if (uri != null && uri.port > 0 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
                return "${uri!!.scheme}://$host$portPart$prefix$relative"
            }
        }
        return runCatching { java.net.URI(base).resolve(relative).toString() }
            .getOrElse { base.substringBeforeLast('/') + "/" + relative }
    }

    private fun writeSimple(socket: Socket, code: Int, reason: String, message: String) {
        runCatching {
            val body = message.toByteArray(Charsets.UTF_8)
            val headers = "HTTP/1.1 $code $reason\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
            val output = socket.getOutputStream()
            output.write(headers.toByteArray(Charsets.ISO_8859_1))
            output.write(body)
            output.flush()
        }
    }

    private data class ProxySession(
        val token: String,
        val primary: StreamTarget,
        val fallback: StreamTarget?,
        val preferFallback: AtomicBoolean = AtomicBoolean(false),
    )

    private companion object {
        const val TAG = "FntvPlaybackProxy"
        const val MAX_REDIRECTS = 10
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
