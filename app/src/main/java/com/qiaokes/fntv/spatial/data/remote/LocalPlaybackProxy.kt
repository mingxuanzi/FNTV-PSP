package com.qiaokes.fntv.spatial.data.remote

import android.util.Log
import com.qiaokes.fntv.spatial.data.cache.CacheBlockTee
import com.qiaokes.fntv.spatial.data.cache.PlaybackCacheManager
import com.qiaokes.fntv.spatial.data.cache.PlaybackCacheSession
import com.qiaokes.fntv.spatial.data.cache.PlaybackDiskCache
import com.qiaokes.fntv.spatial.data.cache.boundedRangeEnd
import com.qiaokes.fntv.spatial.data.cache.canonicalCacheResource
import com.qiaokes.fntv.spatial.data.cache.guessCachedContentType
import com.qiaokes.fntv.spatial.data.cache.parseCacheByteRange
import com.qiaokes.fntv.spatial.data.cache.parseContentRangeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.min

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
class LocalPlaybackProxy(
    private val http: FntvHttp,
    private val cacheManager: PlaybackCacheManager? = null,
) {
    private val sessions = ConcurrentHashMap<String, ProxySession>()
    private val cacheScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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

    /** Loopback client used by background HLS segment prefetchers. */
    private val prefetchClient = relayClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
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
        logInfo("local playback proxy listening on 127.0.0.1:$port")
        return port
    }

    internal fun register(
        target: StreamTarget,
        fallback: StreamTarget? = null,
        cacheSession: PlaybackCacheSession? = null,
        isOnDemandTranscode: Boolean = false,
    ): String {
        val port = start()
        val token = UUID.randomUUID().toString().replace("-", "")
        sessions[token] = ProxySession(
            token = token,
            primary = target,
            fallback = fallback,
            cacheSession = cacheSession,
            isOnDemandTranscode = isOnDemandTranscode,
        )
        return "http://127.0.0.1:$port/play/$token"
    }

    fun unregister(tokenOrUrl: String) {
        val token = tokenOrUrl.substringAfterLast('/').substringBefore('?')
        val removed = sessions.remove(token)
        if (removed != null) cancelProxySession(removed)
    }

    fun stop() {
        sessions.values.forEach { cancelProxySession(it) }
        sessions.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        port = 0
    }

    private fun cancelProxySession(session: ProxySession) {
        session.hlsPrefetchJob?.cancel()
        session.hlsPrefetchJob = null
        session.hlsPrefetchCalls.values.forEach { call -> runCatching { call.cancel() } }
        session.hlsPrefetchCalls.clear()
        session.activePrefetchUpstreamCalls.values.forEach { call -> runCatching { call.cancel() } }
        session.activePrefetchUpstreamCalls.clear()
        session.activeForegroundHlsCalls.keys.forEach { call -> runCatching { call.cancel() } }
        session.activeForegroundHlsCalls.clear()
        session.hlsPrefetching.clear()
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            socket.soTimeout = CLIENT_SOCKET_TIMEOUT_MS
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
            var isPrefetchRequest = false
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
                    "x-fntv-prefetch" -> isPrefetchRequest = true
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
                                Base64.getUrlDecoder().decode(subPath.removePrefix("abs/")),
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
            val activeCacheManager = cacheManager
            val cacheActive = activeCacheManager != null &&
                activeCacheManager.enabled &&
                session.cacheSession?.cacheEnabled() == true
            val hlsEntry = if (subResource) session.hlsEntryFor(subPath) else null

            if (hlsEntry != null && isPrefetchRequest &&
                (session.isOnDemandTranscode || hlsEntry.index !in session.hlsPrefetching)
            ) {
                return
            }
            if (hlsEntry != null && !isPrefetchRequest) {
                val previousIndex = session.hlsCurrentIndex
                val isSeekJump = previousIndex >= 0 &&
                    (hlsEntry.index < previousIndex || hlsEntry.index > previousIndex + 1)
                session.hlsCurrentIndex = hlsEntry.index
                cancelPrefetchForSegment(session, hlsEntry.index)
                if (isSeekJump) {
                    session.hlsPrefetchDeferUntilNanos = System.nanoTime() + HLS_SEEK_PREFETCH_COOLDOWN_NANOS
                    cancelStalePrefetchCalls(session, hlsEntry.index)
                }
                cancelStaleForegroundCalls(session, hlsEntry.index, isSeekJump)
                if (cacheActive && !session.isOnDemandTranscode) {
                    val deferUntil = System.nanoTime() + HLS_FOREGROUND_PREFETCH_DEFER_NANOS
                    if (deferUntil > session.hlsPrefetchDeferUntilNanos) {
                        session.hlsPrefetchDeferUntilNanos = deferUntil
                    }
                }
            }
            if (!subResource && cacheActive &&
                tryServeProgressiveCache(session, method, range, ifRange, output)
            ) {
                return
            }
            if (hlsEntry != null && cacheActive &&
                tryServeCachedHlsObject(session, hlsEntry, method, range, output)
            ) {
                if (!isPrefetchRequest && !session.isOnDemandTranscode && session.hlsThroughputOk()) {
                    ensureHlsPrefetch(session)
                }
                return
            }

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
                if (hlsEntry != null) {
                    if (isPrefetchRequest &&
                        (session.isOnDemandTranscode || hlsEntry.index !in session.hlsPrefetching)
                    ) {
                        return
                    }
                    if (!isPrefetchRequest &&
                        session.isOnDemandTranscode &&
                        session.hlsCurrentIndex != hlsEntry.index
                    ) {
                        return
                    }
                }
                val call: Call = activeClient.newCall(requestBuilder.build())
                if (hlsEntry != null) {
                    if (isPrefetchRequest) {
                        session.activePrefetchUpstreamCalls[hlsEntry.index] = call
                    } else {
                        session.activeForegroundHlsCalls[call] = hlsEntry.index
                    }
                }
                val response = try {
                    call.execute()
                } catch (error: Throwable) {
                    if (hlsEntry != null) {
                        if (isPrefetchRequest) {
                            session.activePrefetchUpstreamCalls.remove(hlsEntry.index, call)
                        } else {
                            session.activeForegroundHlsCalls.remove(call)
                        }
                    }
                    if (!call.isCanceled()) {
                        logWarn("relay failed host=${FntvApi.redactUrlForLog(url)}: ${error.message}")
                    }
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
                    if (!call.isCanceled()) {
                        writeSimple(socket, 502, "Bad Gateway", "Cannot reach media source")
                    }
                    return
                }

                var relayed = false
                var shouldRetry = false
                try {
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
                        logWarn(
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
                        logWarn(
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
                        logWarn("upstream HTTP ${result.code} for ${FntvApi.redactUrlForLog(url)} (sub=$subResource)")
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
                        if (cacheManager != null && session.cacheSession != null) {
                            handleHlsPlaylist(session, text, finalUrl)
                        }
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
                        val contentRangeInfo = parseContentRangeInfo(contentRange)
                        val responseStart = when {
                            result.code == 206 && contentRangeInfo != null -> contentRangeInfo.start
                            result.code == 200 -> 0L
                            else -> -1L
                        }
                        val responseTotal = when {
                            contentRangeInfo != null && contentRangeInfo.totalLength > 0L ->
                                contentRangeInfo.totalLength
                            result.code == 200 ->
                                contentLength?.toLongOrNull()?.takeIf { it > 0L } ?: -1L
                            else -> -1L
                        }
                        val activeCacheManager = cacheManager
                        val activeCacheSession = session.cacheSession
                        val cacheActiveNow = activeCacheManager != null &&
                            activeCacheSession != null &&
                            activeCacheManager.enabled &&
                            activeCacheSession.cacheEnabled()
                        val generation = activeCacheManager?.clearGeneration ?: -1L

                        var tee: CacheBlockTee? = null
                        if (cacheActiveNow && !subResource && method == "GET" &&
                            result.code in 200..299 && responseStart >= 0L &&
                            !isHtmlErrorResponse(contentType)
                        ) {
                            tee = CacheBlockTee(activeCacheSession!!, responseStart, generation)
                            if (responseTotal > 0L) {
                                activeCacheSession.writeProgressiveMetaIfNeeded(responseTotal, contentType)
                            }
                        }
                        var objectWriter: PlaybackDiskCache.ObjectWriter? = null
                        if (cacheActiveNow && subResource && hlsEntry != null && method == "GET" &&
                            result.code in 200..299 && isFullSegmentRange(range) &&
                            !isHtmlErrorResponse(contentType)
                        ) {
                            objectWriter = activeCacheManager!!.openCachedObjectWriter(hlsEntry.cacheKey)
                        }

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
                        var copySucceeded = method == "HEAD"
                        val measureHls = subResource && hlsEntry != null && !isPrefetchRequest && method == "GET"
                        val hlsMeasureStartedAt = if (measureHls) System.nanoTime() else 0L
                        var hlsRelayedBytes = 0L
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
                                            if (measureHls) hlsRelayedBytes += read.toLong()
                                            tee?.write(buffer, 0, read)
                                            val writer = objectWriter
                                            if (writer != null) {
                                                try {
                                                    writer.write(buffer, 0, read)
                                                } catch (_: Throwable) {
                                                    objectWriter = null
                                                    runCatching { writer.close() }
                                                }
                                            }
                                        }
                                    }
                                    output.flush()
                                    copySucceeded = true
                                } catch (io: Throwable) {
                                    // Client aborted (seek/teardown): immediately cancel
                                    // the upstream call so disk/network I/O stops right away.
                                    call.cancel()
                                    tee?.finish()
                                    objectWriter?.let { runCatching { it.close() } }
                                    throw io
                                }
                            } else {
                                output.flush()
                                copySucceeded = true
                            }
                        } else {
                            output.flush()
                        }
                        tee?.finish()
                        val writerToCommit = objectWriter
                        if (writerToCommit != null) {
                            val canCommit = activeCacheManager != null &&
                                activeCacheSession != null &&
                                copySucceeded &&
                                activeCacheManager.enabled &&
                                activeCacheSession.cacheEnabled() &&
                                activeCacheManager.clearGeneration == generation
                            if (canCommit) {
                                if (writerToCommit.commit() && hlsEntry != null) {
                                    session.hlsContentTypes[hlsEntry.cacheKey] = contentType
                                }
                            } else {
                                runCatching { writerToCommit.close() }
                            }
                        }
                        if (!subResource && copySucceeded && method == "GET" &&
                            cacheActiveNow && responseTotal > 0L
                        ) {
                            val boundedEnd = boundedRangeEnd(range, responseTotal)
                            if (boundedEnd != null && boundedEnd + 1L < responseTotal) {
                                activeCacheSession!!.onPlayhead(boundedEnd + 1L)
                            }
                        }
                        if (measureHls && copySucceeded && hlsRelayedBytes > 0L &&
                            hlsMeasureStartedAt > 0L && cacheActiveNow
                        ) {
                            val elapsed = System.nanoTime() - hlsMeasureStartedAt
                            if (elapsed > 0L) {
                                session.recordHlsFetch(hlsRelayedBytes, elapsed)
                                if (!session.isOnDemandTranscode && session.hlsThroughputOk()) {
                                    ensureHlsPrefetch(session)
                                }
                            }
                        }
                        relayed = true
                    }
                    }
                } finally {
                    if (hlsEntry != null) {
                        if (isPrefetchRequest) {
                            session.activePrefetchUpstreamCalls.remove(hlsEntry.index, call)
                        } else {
                            session.activeForegroundHlsCalls.remove(call)
                        }
                    }
                }

                if (relayed || !shouldRetry) break
            }
        }
    }

    private fun tryServeProgressiveCache(
        session: ProxySession,
        method: String,
        range: String?,
        ifRange: String?,
        output: BufferedOutputStream,
    ): Boolean {
        if (!ifRange.isNullOrBlank()) return false
        val manager = cacheManager ?: return false
        if (!manager.enabled) return false
        val cacheSession = session.cacheSession ?: return false
        if (!cacheSession.cacheEnabled()) return false
        val meta = cacheSession.readProgressiveMeta() ?: return false
        val byteRange = parseCacheByteRange(range, meta.totalLength) ?: return false
        if (!cacheSession.hasCachedRange(byteRange.start, byteRange.endInclusive)) return false
        val bodyLength = byteRange.endInclusive - byteRange.start + 1L
        val status = if (byteRange.partial) "206 Partial Content" else "200 OK"
        val header = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(meta.contentType).append("\r\n")
            append("Content-Length: ").append(bodyLength).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (byteRange.partial) {
                append("Content-Range: bytes ")
                    .append(byteRange.start).append('-').append(byteRange.endInclusive)
                    .append('/').append(meta.totalLength).append("\r\n")
            }
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        return try {
            output.write(header.toByteArray(Charsets.ISO_8859_1))
            if (method == "GET") {
                if (!cacheSession.copyCachedRange(output, byteRange.start, byteRange.endInclusive)) {
                    // Headers were already sent; close the socket instead of
                    // appending a second HTTP response on the same stream.
                    return true
                }
            }
            val boundedEnd = boundedRangeEnd(range, meta.totalLength)
            if (boundedEnd != null && boundedEnd + 1L < meta.totalLength) {
                cacheSession.onPlayhead(boundedEnd + 1L)
            }
            output.flush()
            true
        } catch (_: Throwable) {
            true
        }
    }

    private fun tryServeCachedHlsObject(
        session: ProxySession,
        entry: HlsSegment,
        method: String,
        range: String?,
        output: BufferedOutputStream,
    ): Boolean {
        val manager = cacheManager ?: return false
        if (!manager.enabled) return false
        val cacheSession = session.cacheSession ?: return false
        if (!cacheSession.cacheEnabled()) return false
        val file = manager.readCachedObject(entry.cacheKey) ?: return false
        val totalLength = file.length()
        if (totalLength <= 0L) return false
        val byteRange = parseCacheByteRange(range, totalLength) ?: return false
        val bodyLength = byteRange.endInclusive - byteRange.start + 1L
        val contentType = session.hlsContentTypes[entry.cacheKey] ?: entry.contentTypeHint
        val status = if (byteRange.partial) "206 Partial Content" else "200 OK"
        val header = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bodyLength).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (byteRange.partial) {
                append("Content-Range: bytes ")
                    .append(byteRange.start).append('-').append(byteRange.endInclusive)
                    .append('/').append(totalLength).append("\r\n")
            }
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        return try {
            output.write(header.toByteArray(Charsets.ISO_8859_1))
            if (method == "GET") {
                streamFileRange(file, byteRange.start, bodyLength, output)
            }
            output.flush()
            true
        } catch (_: Throwable) {
            true
        }
    }

    private fun streamFileRange(
        file: File,
        start: Long,
        length: Long,
        output: BufferedOutputStream,
    ) {
        FileInputStream(file).use { input ->
            skipFully(input, start)
            val buffer = ByteArray(256 * 1024)
            var remaining = length
            while (remaining > 0L) {
                val read = input.read(buffer, 0, min(remaining, buffer.size.toLong()).toInt())
                if (read <= 0) break
                output.write(buffer, 0, read)
                remaining -= read.toLong()
            }
        }
    }

    private fun skipFully(input: FileInputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
                continue
            }
            if (input.read() < 0) break
            remaining--
        }
    }

    private fun isFullSegmentRange(rangeHeader: String?): Boolean {
        if (rangeHeader.isNullOrBlank()) return true
        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return false
        return trimmed.substringAfter('=').trim() == "0-"
    }

    private fun handleHlsPlaylist(session: ProxySession, text: String, playlistUrl: String) {
        if (!text.contains("#EXTINF", ignoreCase = true)) return
        val cacheSession = session.cacheSession ?: return
        val base = playlistUrl.substringBefore('?').substringBeforeLast('/')
        val segments = ArrayList<HlsSegment>()
        var pendingDuration = 0.0
        var index = 0
        for (rawLine in text.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("#")) {
                if (trimmed.startsWith("#EXTINF:", ignoreCase = true)) {
                    pendingDuration = trimmed.substringAfter(':').substringBefore(',')
                        .trim().toDoubleOrNull() ?: 0.0
                }
                continue
            }
            val absolute = resolvePlaylistUri(trimmed, base)
            val subPath = proxySubPathForAbsolute(absolute)
            val canonical = canonicalCacheResource(absolute)
            segments += HlsSegment(
                index = index,
                proxySubPath = subPath,
                cacheKey = cacheSession.hlsKey(canonical),
                durationSec = pendingDuration.coerceAtLeast(0.0),
                contentTypeHint = guessCachedContentType(absolute),
            )
            pendingDuration = 0.0
            index++
        }
        if (segments.isNotEmpty()) {
            session.updateHlsPlaylist(segments)
        }
    }

    private fun ensureHlsPrefetch(session: ProxySession) {
        if (session.isOnDemandTranscode) return
        val manager = cacheManager ?: return
        val cacheSession = session.cacheSession ?: return
        if (!manager.enabled || !cacheSession.cacheEnabled() || !session.hlsThroughputOk()) return
        val generation = manager.clearGeneration
        synchronized(session) {
            val existing = session.hlsPrefetchJob
            if (existing?.isActive == true && session.hlsPrefetchGeneration == generation) return
            existing?.cancel()
            session.hlsPrefetchGeneration = generation
            session.hlsPrefetchJob = cacheScope.launch {
                runHlsPrefetchLoop(session, cacheSession, generation)
            }
        }
    }

    private suspend fun runHlsPrefetchLoop(
        session: ProxySession,
        cacheSession: PlaybackCacheSession,
        generation: Long,
    ) {
        val manager = cacheManager ?: return
        while (currentCoroutineContext().isActive) {
            if (session.isOnDemandTranscode) break
            if (sessions[session.token] !== session) break
            if (!manager.enabled || !cacheSession.cacheEnabled() ||
                manager.clearGeneration != generation
            ) {
                break
            }
            val deferRemainingNs = session.hlsPrefetchDeferUntilNanos - System.nanoTime()
            if (deferRemainingNs > 0L) {
                delay((deferRemainingNs / 1_000_000L).coerceIn(25L, 250L))
                continue
            }
            if (!session.hlsThroughputOk()) {
                delay(500)
                continue
            }
            val segments = session.hlsSegments
            val current = session.hlsCurrentIndex
            if (segments.isEmpty() || current < 0 || current >= segments.size) {
                delay(300)
                continue
            }
            val candidates = ArrayList<HlsSegment>()
            var duration = 0.0
            var cursor = current + 1
            while (cursor < segments.size && candidates.size < HLS_MAX_PREFETCH_SEGMENTS) {
                val segment = segments[cursor]
                candidates += segment
                duration += if (segment.durationSec > 0.0) segment.durationSec else 2.0
                if (duration >= HLS_PREFETCH_WINDOW_SECONDS) break
                cursor++
            }
            var next: HlsSegment? = null
            for (segment in candidates) {
                if (manager.hasCachedObject(segment.cacheKey)) continue
                if (session.hlsPrefetching.add(segment.index)) {
                    next = segment
                    break
                }
            }
            if (next == null) {
                delay(300)
                continue
            }
            var succeeded = false
            try {
                succeeded = prefetchHlsSegment(session, next)
            } finally {
                session.hlsPrefetching.remove(next.index)
            }
            if (!succeeded) delay(1_000)
        }
    }

    private suspend fun prefetchHlsSegment(
        session: ProxySession,
        segment: HlsSegment,
    ): Boolean {
        val currentPort = port
        if (currentPort <= 0) return false
        val url = "http://127.0.0.1:$currentPort/play/${session.token}/${segment.proxySubPath}"
        val request = Request.Builder()
            .url(url)
            .header("X-Fntv-Prefetch", "1")
            .get()
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = prefetchClient.newCall(request)
            session.hlsPrefetchCalls[segment.index] = call
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (session.hlsPrefetchCalls[segment.index] === call) {
                        session.hlsPrefetchCalls.remove(segment.index)
                    }
                    if (continuation.isActive) continuation.resume(false)
                }

                override fun onResponse(call: Call, response: Response) {
                    var ok = false
                    try {
                        response.use { result ->
                            if (result.isSuccessful) {
                                val body = result.body
                                if (body != null) {
                                    body.byteStream().use { input ->
                                        val buffer = ByteArray(64 * 1024)
                                        while (true) {
                                            val read = input.read(buffer)
                                            if (read <= 0) break
                                        }
                                    }
                                }
                                ok = true
                            }
                        }
                    } catch (_: Throwable) {
                        ok = false
                    } finally {
                        if (session.hlsPrefetchCalls[segment.index] === call) {
                            session.hlsPrefetchCalls.remove(segment.index)
                        }
                        if (continuation.isActive) continuation.resume(ok)
                    }
                }
            })
        }
    }

    private fun resolvePlaylistUri(uri: String, base: String): String {
        return if (uri.startsWith("http://", true) || uri.startsWith("https://", true)) {
            uri
        } else {
            resolveUrl("$base/", uri)
        }
    }

    private fun cancelPrefetchForSegment(session: ProxySession, index: Int) {
        session.hlsPrefetching.remove(index)
        session.hlsPrefetchCalls.remove(index)?.let { call ->
            runCatching { call.cancel() }
        }
        session.activePrefetchUpstreamCalls.remove(index)?.let { call ->
            runCatching { call.cancel() }
        }
    }

    private fun cancelStalePrefetchCalls(session: ProxySession, targetIndex: Int) {
        val minKeep = targetIndex + 1
        val maxKeep = targetIndex + HLS_MAX_PREFETCH_SEGMENTS
        session.hlsPrefetchCalls.entries.removeIf { (idx, call) ->
            val stale = idx < minKeep || idx > maxKeep
            if (stale) {
                session.hlsPrefetching.remove(idx)
                runCatching { call.cancel() }
            }
            stale
        }
        session.activePrefetchUpstreamCalls.entries.removeIf { (idx, call) ->
            val stale = idx < minKeep || idx > maxKeep
            if (stale) {
                session.hlsPrefetching.remove(idx)
                runCatching { call.cancel() }
            }
            stale
        }
    }

    private fun cancelStaleForegroundCalls(
        session: ProxySession,
        targetIndex: Int,
        isSeekJump: Boolean,
    ) {
        if (!session.isOnDemandTranscode && !isSeekJump) return
        val toCancel = ArrayList<Call>()
        for ((call, idx) in session.activeForegroundHlsCalls) {
            val stale = if (session.isOnDemandTranscode) {
                idx != targetIndex
            } else {
                idx < targetIndex - 1 || idx > targetIndex + 1
            }
            if (stale) toCancel += call
        }
        for (call in toCancel) {
            session.activeForegroundHlsCalls.remove(call)
            runCatching { call.cancel() }
        }
    }

    private fun proxySubPathForAbsolute(absolute: String): String {
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(
            absolute.toByteArray(Charsets.UTF_8),
        )
        return "abs/$encoded"
    }

    private fun proxyUrlFor(uri: String, base: String, proxyBase: String): String {
        val absolute = resolvePlaylistUri(uri, base)
        return "$proxyBase/${proxySubPathForAbsolute(absolute)}"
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

    private data class HlsSegment(
        val index: Int,
        val proxySubPath: String,
        val cacheKey: String,
        val durationSec: Double,
        val contentTypeHint: String,
    )

    private class ProxySession(
        val token: String,
        val primary: StreamTarget,
        val fallback: StreamTarget?,
        val cacheSession: PlaybackCacheSession? = null,
        val isOnDemandTranscode: Boolean = false,
        val preferFallback: AtomicBoolean = AtomicBoolean(false),
    ) {
        @Volatile
        var hlsSegments: List<HlsSegment> = emptyList()

        @Volatile
        var hlsIndexBySubPath: Map<String, Int> = emptyMap()

        @Volatile
        var hlsCurrentIndex: Int = -1

        @Volatile
        var hlsPrefetchJob: Job? = null

        @Volatile
        var hlsPrefetchGeneration: Long = -1L

        @Volatile
        var hlsPrefetchDeferUntilNanos: Long = 0L

        @Volatile
        private var hlsThroughputBytesPerSec: Double = 0.0

        fun hlsThroughputOk(): Boolean =
            hlsThroughputBytesPerSec >= HLS_MIN_PREFETCH_THROUGHPUT_BYTES_PER_SEC

        @Synchronized
        fun recordHlsFetch(bytes: Long, elapsedNanos: Long) {
            if (bytes <= 0L || elapsedNanos <= 0L) return
            val current = bytes * 1_000_000_000.0 / elapsedNanos.toDouble()
            hlsThroughputBytesPerSec = if (hlsThroughputBytesPerSec <= 0.0) {
                current
            } else {
                hlsThroughputBytesPerSec * 0.6 + current * 0.4
            }
        }

        val hlsPrefetching: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val hlsPrefetchCalls: MutableMap<Int, Call> = ConcurrentHashMap()
        val activePrefetchUpstreamCalls: MutableMap<Int, Call> = ConcurrentHashMap()
        val activeForegroundHlsCalls: MutableMap<Call, Int> = ConcurrentHashMap()
        val hlsContentTypes = ConcurrentHashMap<String, String>()

        @Synchronized
        fun updateHlsPlaylist(segments: List<HlsSegment>) {
            val previous = hlsSegments.getOrNull(hlsCurrentIndex)?.proxySubPath
            hlsSegments = segments
            hlsIndexBySubPath = segments.associate { it.proxySubPath to it.index }
            hlsCurrentIndex = if (previous != null) {
                segments.firstOrNull { it.proxySubPath == previous }?.index ?: -1
            } else {
                -1
            }
        }

        @Synchronized
        fun hlsEntryFor(subPath: String): HlsSegment? {
            val index = hlsIndexBySubPath[subPath] ?: return null
            return hlsSegments.getOrNull(index)
        }
    }

    private fun logInfo(message: String) {
        runCatching { Log.i(TAG, message) }
    }

    private fun logWarn(message: String) {
        runCatching { Log.w(TAG, message) }
    }

    private companion object {
        const val TAG = "FntvPlaybackProxy"
        const val MAX_REDIRECTS = 10
        const val CLIENT_SOCKET_TIMEOUT_MS = 55_000
        const val HLS_PREFETCH_WINDOW_SECONDS = 40.0
        const val HLS_MAX_PREFETCH_SEGMENTS = 12
        const val HLS_MIN_PREFETCH_THROUGHPUT_BYTES_PER_SEC = 3.0 * 1024.0 * 1024.0
        const val HLS_SEEK_PREFETCH_COOLDOWN_NANOS = 600_000_000L
        const val HLS_FOREGROUND_PREFETCH_DEFER_NANOS = 200_000_000L
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
