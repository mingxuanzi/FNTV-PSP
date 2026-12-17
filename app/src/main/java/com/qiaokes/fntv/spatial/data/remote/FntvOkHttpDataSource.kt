package com.qiaokes.fntv.spatial.data.remote

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.qiaokes.fntv.spatial.domain.model.CloudStorageInfo
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Thrown when a progressive direct-play URL (such as an extensionless STRM 302 link)
 * actually resolves to an HLS `.m3u8` playlist so the controller can seamlessly reopen
 * it in HLS mode without retrying progressive extraction.
 */
@OptIn(UnstableApi::class)
internal class UnexpectedHlsStreamException(
    val resolvedUrl: String,
    val resolvedTarget: StreamTarget,
    dataSpec: DataSpec,
) : HttpDataSource.HttpDataSourceException(
    "Resolved direct stream is an HLS playlist",
    dataSpec,
    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
)

/** Shared per-playback state across repeated [FntvOkHttpDataSource.open] calls. */
internal class DirectStreamSessionState {
    val preferFallback = AtomicBoolean(false)
    val stripInitialRange = AtomicBoolean(false)
    val last115RequestAtMs = AtomicLong(0L)
}

internal fun extractBasicAuthAndStripUserInfo(rawUrl: String): Pair<String, String?> {
    val parsed = rawUrl.toHttpUrlOrNull() ?: return rawUrl to null
    if (parsed.username.isEmpty() && parsed.password.isEmpty()) return rawUrl to null
    val basic = Credentials.basic(parsed.username, parsed.password, Charsets.UTF_8)
    val stripped = parsed.newBuilder().username("").password("").build().toString()
    return stripped to basic
}

internal fun filterHeadersForCrossOriginRedirect(
    headers: Map<String, String>,
    isCloudDirect: Boolean,
): Map<String, String> = headers.filterKeys { name ->
    when {
        name.equals("Authorization", ignoreCase = true) -> false
        !isCloudDirect && name.equals("Cookie", ignoreCase = true) -> false
        !isCloudDirect && name.equals("Referer", ignoreCase = true) -> false
        else -> true
    }
}

internal fun parseContentRangeTotalLength(contentRange: String?): Long {
    if (contentRange.isNullOrBlank()) return -1L
    val slash = contentRange.lastIndexOf('/')
    if (slash < 0 || slash >= contentRange.lastIndex) return -1L
    return contentRange.substring(slash + 1).trim().toLongOrNull()?.takeIf { it > 0L } ?: -1L
}

internal fun parseContentRangeSpanLength(contentRange: String?): Long {
    if (contentRange.isNullOrBlank()) return -1L
    val rangePart = contentRange.substringAfter("bytes", "").substringBefore('/').trim()
    val dash = rangePart.indexOf('-')
    if (dash <= 0 || dash >= rangePart.lastIndex) return -1L
    val start = rangePart.substring(0, dash).trim().toLongOrNull() ?: return -1L
    val end = rangePart.substring(dash + 1).trim().toLongOrNull() ?: return -1L
    return if (end >= start) (end - start + 1L) else -1L
}

internal fun isFallbackHttpStatus(code: Int): Boolean =
    code in FALLBACK_HTTP_STATUSES || code in 500..599

internal fun isHlsMediaResponse(contentType: String?, finalUrl: String): Boolean =
    contentType?.contains("mpegurl", ignoreCase = true) == true ||
        finalUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

internal fun isHtmlErrorResponse(contentType: String?): Boolean =
    contentType?.contains("text/html", ignoreCase = true) == true

private val FALLBACK_HTTP_STATUSES = setOf(400, 401, 403, 404, 405, 410, 416, 429)

/**
 * Direct Media3 [DataSource] powered by OkHttp with HTTP/1.1 Keep-Alive and
 * HTTP/2 connection pooling. Streams directly from the NAS `/media/range` or
 * cloud/STRM direct link with:
 * - WebDAV / Alist URL `user:pass@host` BasicAuth extraction,
 * - safe cross-origin Authorization & NAS Cookie stripping on 302 chains,
 * - HTTP 416 open-Range retry and Quark 10 MiB chunked range alignment,
 * - 115 gentle request pacing,
 * - sticky fallback to [fallback] on unreachable/timed-out/error cloud links so
 *   repeated MP4/MKV header probes never stall on the same dead STRM URL,
 * - and immediate HLS playlist detection for extensionless STRM 302 targets.
 */
@OptIn(UnstableApi::class)
internal class FntvOkHttpDataSource(
    private val client: OkHttpClient,
    private val cloudProbeClient: OkHttpClient = client,
    private val primary: StreamTarget,
    private val fallback: StreamTarget?,
    private val sessionState: DirectStreamSessionState = DirectStreamSessionState(),
) : BaseDataSource(/* isNetwork = */ true) {

    class Factory(
        private val client: OkHttpClient,
        private val primary: StreamTarget,
        private val fallback: StreamTarget?,
        private val cloudProbeClient: OkHttpClient = client,
    ) : DataSource.Factory {
        internal val sessionState = DirectStreamSessionState()

        override fun createDataSource(): DataSource = FntvOkHttpDataSource(
            client = client,
            cloudProbeClient = cloudProbeClient,
            primary = primary,
            fallback = fallback,
            sessionState = sessionState,
        )
    }

    private val stateLock = Any()
    @Volatile private var closedByCaller = false
    @Volatile private var activeCall: Call? = null
    @Volatile private var activeResponse: Response? = null
    @Volatile private var responseStream: InputStream? = null
    @Volatile private var opened = false
    @Volatile private var currentUri: Uri? = null
    private var bytesToRead: Long = C.LENGTH_UNSET.toLong()
    private var bytesRead: Long = 0L

    // Seamless chunk continuation for cloud backends (such as Quark) that throttle
    // open-ended `Range: bytes=0-` streams and require bounded 10 MiB range windows.
    private var chunkedTarget: StreamTarget? = null
    private var chunkNextPosition: Long = 0L
    private var chunkTotalLength: Long = -1L
    private var chunkRemainingInResponse: Long = -1L
    private var activeDataSpec: DataSpec? = null

    override fun open(dataSpec: DataSpec): Long {
        synchronized(stateLock) {
            closeActiveResponseLocked(cancelCall = true)
            closedByCaller = false
        }
        transferInitializing(dataSpec)
        activeDataSpec = dataSpec
        resetChunkState()

        val requestedUrl = dataSpec.uri.toString()
        val isPrimaryStream = requestedUrl == primary.url ||
            requestedUrl == Uri.parse(primary.url).toString()
        val startOnFallback = isPrimaryStream && fallback != null && sessionState.preferFallback.get()
        var attemptTarget = when {
            startOnFallback -> fallback!!
            isPrimaryStream -> primary
            else -> primary.copy(url = requestedUrl)
        }
        var attemptedFallback = startOnFallback
        var redirects = 0
        var retriedWithoutRange = false
        var retriedOpenEnded = false
        var url = attemptTarget.url

        while (true) {
            val useQuarkChunking = !retriedOpenEnded &&
                attemptTarget.isCloudDirect &&
                attemptTarget.cloudType == CloudStorageInfo.TYPE_QUARK &&
                dataSpec.httpMethod != DataSpec.HTTP_METHOD_HEAD
            val rangeHeader = when {
                retriedWithoutRange -> null
                retriedOpenEnded -> "bytes=${dataSpec.position}-"
                useQuarkChunking -> buildQuarkRangeHeader(dataSpec.position, dataSpec.length)
                dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong() &&
                    sessionState.stripInitialRange.get() -> null
                else -> buildRangeHeader(dataSpec.position, dataSpec.length)
            }

            if (attemptTarget.isCloudDirect && attemptTarget.cloudType == CloudStorageInfo.TYPE_115) {
                pace115Request()
            }

            val useFastCloudClient = attemptTarget.isCloudDirect && !attemptedFallback && fallback != null
            val activeClient = if (useFastCloudClient) cloudProbeClient else client
            val call = activeClient.newCall(
                buildRequest(
                    rawUrl = url,
                    target = attemptTarget,
                    rangeHeader = rangeHeader,
                    httpMethod = dataSpec.httpMethod,
                ),
            )
            synchronized(stateLock) {
                if (closedByCaller) {
                    throw HttpDataSource.HttpDataSourceException(
                        IOException("DataSource closed before execute"),
                        dataSpec,
                        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                        HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                    )
                }
                activeCall = call
            }
            val response = try {
                call.execute()
            } catch (error: IOException) {
                synchronized(stateLock) {
                    if (activeCall === call) activeCall = null
                }
                val cancelledByCaller = call.isCanceled() || Thread.currentThread().isInterrupted
                if (isPrimaryStream && !attemptedFallback && fallback != null && !cancelledByCaller) {
                    Log.w(
                        TAG,
                        "Direct stream open failed (${error.javaClass.simpleName}: ${error.message}) " +
                            "host=${FntvApi.redactUrlForLog(url)}; switching session to NAS fallback",
                    )
                    sessionState.preferFallback.set(true)
                    attemptedFallback = true
                    attemptTarget = fallback
                    url = attemptTarget.url
                    redirects = 0
                    retriedWithoutRange = false
                    retriedOpenEnded = false
                    continue
                }
                throw HttpDataSource.HttpDataSourceException.createForIOException(
                    error,
                    dataSpec,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }

            val code = response.code
            if (code in REDIRECT_CODES) {
                val location = response.header("Location")
                val requestUrl = response.request.url
                response.close()
                activeCall = null
                if (location.isNullOrBlank() || redirects >= MAX_REDIRECTS) {
                    if (isPrimaryStream && !attemptedFallback && fallback != null) {
                        Log.w(TAG, "Direct stream redirect limit ($redirects) reached; switching to NAS fallback")
                        sessionState.preferFallback.set(true)
                        attemptedFallback = true
                        attemptTarget = fallback
                        url = attemptTarget.url
                        redirects = 0
                        retriedWithoutRange = false
                        retriedOpenEnded = false
                        continue
                    }
                    throw HttpDataSource.HttpDataSourceException(
                        "Too many redirects or missing Location ($code)",
                        dataSpec,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                        HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                    )
                }
                val nextUrl = requestUrl.resolve(location)
                    ?: throw HttpDataSource.HttpDataSourceException(
                        "Invalid redirect Location: $location",
                        dataSpec,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                        HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                    )
                if (nextUrl.host != requestUrl.host) {
                    attemptTarget = attemptTarget.copy(
                        headers = filterHeadersForCrossOriginRedirect(
                            attemptTarget.headers,
                            attemptTarget.isCloudDirect,
                        ),
                    )
                }
                redirects++
                url = nextUrl.toString()
                continue
            }

            if (code == 416 && rangeHeader != null && dataSpec.position == 0L && !retriedWithoutRange) {
                Log.w(TAG, "Upstream rejected initial Range ($rangeHeader) with HTTP 416; retrying without Range")
                response.close()
                activeCall = null
                retriedWithoutRange = true
                sessionState.stripInitialRange.set(true)
                continue
            }
            if (code == 416 && rangeHeader != null && dataSpec.position > 0L &&
                !retriedOpenEnded && (dataSpec.length != C.LENGTH_UNSET.toLong() || useQuarkChunking)
            ) {
                // fnOS rejects a bounded Range whose end passes EOF with HTTP 416
                // instead of clamping it (common for MP4 moov / MKV Cues near the
                // tail). Retry from the same offset to EOF so those reads succeed.
                Log.w(
                    TAG,
                    "Upstream rejected bounded Range ($rangeHeader) with HTTP 416; " +
                        "retrying open-ended from ${dataSpec.position}",
                )
                response.close()
                activeCall = null
                retriedOpenEnded = true
                continue
            }

            if (isPrimaryStream && isFallbackHttpStatus(code) && !attemptedFallback && fallback != null) {
                Log.w(
                    TAG,
                    "Direct stream returned HTTP $code host=${FntvApi.redactUrlForLog(url)}; " +
                        "switching session to NAS fallback",
                )
                response.close()
                activeCall = null
                sessionState.preferFallback.set(true)
                attemptedFallback = true
                attemptTarget = fallback
                url = attemptTarget.url
                redirects = 0
                retriedWithoutRange = false
                retriedOpenEnded = false
                continue
            }

            if (code < 200 || code > 299) {
                val headers = response.headers.toMultimap()
                response.close()
                activeCall = null
                throw HttpDataSource.InvalidResponseCodeException(
                    code,
                    response.message,
                    null,
                    headers,
                    dataSpec,
                    ByteArray(0),
                )
            }

            val contentType = response.header("Content-Type")
            val finalUrl = response.request.url.toString()

            // A cloud/STRM URL (or reverse proxy error page) may return 200 OK HTML instead of video.
            if (isPrimaryStream && attemptTarget.isCloudDirect && isHtmlErrorResponse(contentType)) {
                response.close()
                activeCall = null
                if (!attemptedFallback && fallback != null) {
                    Log.w(
                        TAG,
                        "Direct stream returned HTML ($contentType) host=${FntvApi.redactUrlForLog(finalUrl)}; " +
                            "switching session to NAS fallback",
                    )
                    sessionState.preferFallback.set(true)
                    attemptedFallback = true
                    attemptTarget = fallback
                    url = attemptTarget.url
                    redirects = 0
                    retriedWithoutRange = false
                    retriedOpenEnded = false
                    continue
                }
                throw HttpDataSource.HttpDataSourceException(
                    "直链返回了网页页面而非视频流（$contentType）",
                    dataSpec,
                    PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }

            // Extensionless STRM 302 targets can resolve to an HLS playlist (`application/vnd.apple.mpegurl`
            // or a redirected `.m3u8` URL). Signal the controller to reopen in HLS mode immediately.
            if (isPrimaryStream && dataSpec.position == 0L && isHlsMediaResponse(contentType, finalUrl)) {
                response.close()
                activeCall = null
                Log.i(TAG, "Direct stream resolved to HLS playlist: ${FntvApi.redactUrlForLog(finalUrl)}")
                throw UnexpectedHlsStreamException(
                    resolvedUrl = finalUrl,
                    resolvedTarget = attemptTarget.copy(url = finalUrl, isHls = true),
                    dataSpec = dataSpec,
                )
            }

            // If upstream ignored Range and returned 200 OK for a large seek/tail probe
            // (e.g., MP4 moov or MKV Cues at GB offset), never hang downloading gigabytes.
            val bytesToSkip = if (code == 200 && dataSpec.position > 0L) dataSpec.position else 0L
            if (bytesToSkip > MAX_SAFE_SKIP_BYTES) {
                response.close()
                activeCall = null
                if (isPrimaryStream && !attemptedFallback && fallback != null) {
                    Log.w(
                        TAG,
                        "Direct stream ignored Range (HTTP 200 for offset=$bytesToSkip); " +
                            "switching session to NAS fallback",
                    )
                    sessionState.preferFallback.set(true)
                    attemptedFallback = true
                    attemptTarget = fallback
                    url = attemptTarget.url
                    redirects = 0
                    retriedWithoutRange = false
                    retriedOpenEnded = false
                    continue
                }
                throw HttpDataSource.HttpDataSourceException(
                    "上游不支持 Range 随机定位（offset=$bytesToSkip）",
                    dataSpec,
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }

            synchronized(stateLock) {
                if (closedByCaller) {
                    response.close()
                    if (activeCall === call) activeCall = null
                    throw HttpDataSource.HttpDataSourceException(
                        IOException("DataSource closed during execute"),
                        dataSpec,
                        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                        HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                    )
                }
                activeResponse = response
                responseStream = response.body?.byteStream()
                currentUri = Uri.parse(finalUrl)
            }

            try {
                if (bytesToSkip > 0L) {
                    skipFully(bytesToSkip, dataSpec)
                }

                val contentLength = response.body?.contentLength() ?: -1L
                val contentRangeHeader = response.header("Content-Range")
                val contentRangeTotal = parseContentRangeTotalLength(contentRangeHeader)
                val effectiveChunkLength = contentLength.takeIf { it > 0L }
                    ?: parseContentRangeSpanLength(contentRangeHeader)
                if (useQuarkChunking && code == 206 && contentRangeTotal > 0L && effectiveChunkLength > 0L) {
                    val remainingFromPos = (contentRangeTotal - dataSpec.position).coerceAtLeast(0L)
                    bytesToRead = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                        min(dataSpec.length, remainingFromPos)
                    } else {
                        remainingFromPos
                    }
                    chunkedTarget = attemptTarget.copy(url = finalUrl)
                    chunkTotalLength = contentRangeTotal
                    chunkRemainingInResponse = effectiveChunkLength
                    chunkNextPosition = dataSpec.position + effectiveChunkLength
                } else {
                    bytesToRead = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                        dataSpec.length
                    } else if (contentLength >= 0L) {
                        (contentLength - bytesToSkip).coerceAtLeast(0L)
                    } else {
                        C.LENGTH_UNSET.toLong()
                    }
                }
                bytesRead = 0L
                opened = true
                transferStarted(dataSpec)
                return bytesToRead
            } catch (error: Throwable) {
                closeActiveResponse(cancelCall = true)
                throw error
            }
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesToRead != C.LENGTH_UNSET.toLong()) {
            val remaining = bytesToRead - bytesRead
            if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        }
        val toRead = if (bytesToRead == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            min(length.toLong(), bytesToRead - bytesRead).toInt()
        }

        while (true) {
            val stream = responseStream ?: return C.RESULT_END_OF_INPUT
            val read = try {
                stream.read(buffer, offset, toRead)
            } catch (error: IOException) {
                throw HttpDataSource.HttpDataSourceException.createForIOException(
                    error,
                    DataSpec(currentUri ?: Uri.EMPTY),
                    HttpDataSource.HttpDataSourceException.TYPE_READ,
                )
            }
            if (read != -1) {
                bytesRead += read
                if (chunkRemainingInResponse > 0L) {
                    chunkRemainingInResponse = (chunkRemainingInResponse - read).coerceAtLeast(0L)
                }
                bytesTransferred(read)
                return read
            }
            if (!openNextChunkIfNeeded()) {
                return C.RESULT_END_OF_INPUT
            }
        }
    }

    private fun openNextChunkIfNeeded(): Boolean {
        val target = chunkedTarget ?: return false
        if (chunkTotalLength <= 0L || chunkNextPosition >= chunkTotalLength) return false
        if (bytesToRead != C.LENGTH_UNSET.toLong() && bytesRead >= bytesToRead) return false

        val spec = activeDataSpec ?: DataSpec(currentUri ?: Uri.EMPTY)
        closeActiveResponse(cancelCall = false)

        val remainingRequested = if (bytesToRead != C.LENGTH_UNSET.toLong()) {
            bytesToRead - bytesRead
        } else {
            chunkTotalLength - chunkNextPosition
        }
        val chunkLen = min(QUARK_CHUNK_BYTES, min(remainingRequested, chunkTotalLength - chunkNextPosition))
        if (chunkLen <= 0L) return false
        val rangeHeader = "bytes=$chunkNextPosition-${chunkNextPosition + chunkLen - 1L}"

        var url = target.url
        var attemptTarget = target
        var redirects = 0
        while (true) {
            val call = client.newCall(
                buildRequest(
                    rawUrl = url,
                    target = attemptTarget,
                    rangeHeader = rangeHeader,
                    httpMethod = DataSpec.HTTP_METHOD_GET,
                ),
            )
            activeCall = call
            val response = try {
                call.execute()
            } catch (error: IOException) {
                activeCall = null
                throw HttpDataSource.HttpDataSourceException.createForIOException(
                    error,
                    spec,
                    HttpDataSource.HttpDataSourceException.TYPE_READ,
                )
            }
            val code = response.code
            if (code in REDIRECT_CODES) {
                val location = response.header("Location")
                val requestUrl = response.request.url
                response.close()
                activeCall = null
                if (location.isNullOrBlank() || redirects >= MAX_REDIRECTS) {
                    throw HttpDataSource.HttpDataSourceException(
                        "Chunk redirect failed ($code)",
                        spec,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                        HttpDataSource.HttpDataSourceException.TYPE_READ,
                    )
                }
                val nextUrl = requestUrl.resolve(location)
                    ?: throw HttpDataSource.HttpDataSourceException(
                        "Invalid chunk redirect Location: $location",
                        spec,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                        HttpDataSource.HttpDataSourceException.TYPE_READ,
                    )
                if (nextUrl.host != requestUrl.host) {
                    attemptTarget = attemptTarget.copy(
                        headers = filterHeadersForCrossOriginRedirect(
                            attemptTarget.headers,
                            attemptTarget.isCloudDirect,
                        ),
                    )
                }
                redirects++
                url = nextUrl.toString()
                continue
            }
            if (code != 206) {
                val headers = response.headers.toMultimap()
                response.close()
                activeCall = null
                throw HttpDataSource.InvalidResponseCodeException(
                    code,
                    response.message,
                    null,
                    headers,
                    spec,
                    ByteArray(0),
                )
            }
            val receivedLen = response.body?.contentLength()?.takeIf { it > 0L }
                ?: parseContentRangeSpanLength(response.header("Content-Range")).takeIf { it > 0L }
                ?: chunkLen
            synchronized(stateLock) {
                if (closedByCaller) {
                    response.close()
                    if (activeCall === call) activeCall = null
                    return false
                }
                activeResponse = response
                responseStream = response.body?.byteStream()
                currentUri = Uri.parse(response.request.url.toString())
            }
            chunkRemainingInResponse = receivedLen
            chunkNextPosition += receivedLen
            return responseStream != null
        }
    }

    override fun getUri(): Uri? = currentUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        activeResponse?.headers?.toMultimap() ?: emptyMap()

    override fun close() {
        val wasOpened = opened
        opened = false
        val incomplete = if (chunkedTarget != null) {
            chunkRemainingInResponse > 0L
        } else {
            bytesToRead == C.LENGTH_UNSET.toLong() || bytesRead < bytesToRead
        }
        synchronized(stateLock) {
            closedByCaller = true
            closeActiveResponseLocked(cancelCall = incomplete)
        }
        resetChunkState()
        activeDataSpec = null
        currentUri = null
        if (wasOpened) {
            transferEnded()
        }
    }

    private fun closeActiveResponse(cancelCall: Boolean) {
        synchronized(stateLock) {
            closeActiveResponseLocked(cancelCall)
        }
    }

    private fun closeActiveResponseLocked(cancelCall: Boolean) {
        val call = activeCall
        val stream = responseStream
        val response = activeResponse
        activeCall = null
        responseStream = null
        activeResponse = null
        if (cancelCall) {
            runCatching { call?.cancel() }
        }
        runCatching { stream?.close() }
        runCatching { response?.close() }
    }

    private fun resetChunkState() {
        chunkedTarget = null
        chunkNextPosition = 0L
        chunkTotalLength = -1L
        chunkRemainingInResponse = -1L
    }

    private fun buildRequest(
        rawUrl: String,
        target: StreamTarget,
        rangeHeader: String?,
        httpMethod: Int,
    ): Request {
        val (cleanUrl, basicAuth) = extractBasicAuthAndStripUserInfo(rawUrl)
        val requestBuilder = Request.Builder()
            .url(cleanUrl)
            .header("Accept-Encoding", "identity")
        var hasAuthorization = false
        target.headers.forEach { (name, value) ->
            if (name.equals("Authorization", ignoreCase = true)) hasAuthorization = true
            requestBuilder.header(name, value)
        }
        if (!hasAuthorization && basicAuth != null) {
            requestBuilder.header("Authorization", basicAuth)
        }
        if (rangeHeader != null) {
            requestBuilder.header("Range", rangeHeader)
        }
        when (httpMethod) {
            DataSpec.HTTP_METHOD_HEAD -> requestBuilder.head()
            else -> requestBuilder.get()
        }
        return requestBuilder.build()
    }

    private fun pace115Request() {
        synchronized(sessionState.last115RequestAtMs) {
            val now = System.currentTimeMillis()
            val last = sessionState.last115RequestAtMs.get()
            val waitMs = (last + RATE_LIMIT_115_MS) - now
            if (last > 0L && waitMs > 0L) {
                runCatching { Thread.sleep(waitMs.coerceAtMost(RATE_LIMIT_115_MS)) }
            }
            sessionState.last115RequestAtMs.set(System.currentTimeMillis())
        }
    }

    private fun skipFully(bytesToSkip: Long, dataSpec: DataSpec) {
        val stream = responseStream ?: return
        var remaining = bytesToSkip
        val skipBuf = ByteArray(16 * 1024)
        while (remaining > 0L) {
            val read = stream.read(skipBuf, 0, min(remaining, skipBuf.size.toLong()).toInt())
            if (read == -1) {
                throw HttpDataSource.HttpDataSourceException(
                    "Unexpected EOF while skipping to position ${dataSpec.position}",
                    dataSpec,
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }
            remaining -= read
        }
    }

    private fun buildRangeHeader(position: Long, length: Long): String? {
        if (position == 0L && length == C.LENGTH_UNSET.toLong()) return null
        return if (length == C.LENGTH_UNSET.toLong()) {
            "bytes=$position-"
        } else {
            "bytes=$position-${position + length - 1L}"
        }
    }

    private fun buildQuarkRangeHeader(position: Long, length: Long): String {
        val window = if (length != C.LENGTH_UNSET.toLong()) {
            min(length, QUARK_CHUNK_BYTES)
        } else {
            QUARK_CHUNK_BYTES
        }.coerceAtLeast(1L)
        return "bytes=$position-${position + window - 1L}"
    }

    private companion object {
        const val TAG = "FntvOkHttpDS"
        const val MAX_REDIRECTS = 10
        const val QUARK_CHUNK_BYTES = 10L * 1024L * 1024L
        const val MAX_SAFE_SKIP_BYTES = 4L * 1024L * 1024L
        const val RATE_LIMIT_115_MS = 1_000L
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
