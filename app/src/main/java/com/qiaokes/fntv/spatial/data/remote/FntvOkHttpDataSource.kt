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
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import kotlin.math.min

/** Media3 byte-range streaming with a strict origin boundary for authenticated requests. */
@OptIn(UnstableApi::class)
internal class FntvOkHttpDataSource(
    client: OkHttpClient,
    private val primary: StreamTarget,
    private val fallback: StreamTarget?,
) : BaseDataSource(/* isNetwork = */ true) {
    private val mediaClient = if (client.followRedirects || client.followSslRedirects) {
        client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    } else client

    class Factory(
        private val client: OkHttpClient,
        private val primary: StreamTarget,
        private val fallback: StreamTarget?,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            FntvOkHttpDataSource(client, primary, fallback)
    }

    private var activeCall: Call? = null
    private var activeResponse: Response? = null
    private var responseStream: InputStream? = null
    private var opened = false
    private var currentUri: Uri? = null
    private var bytesToRead: Long = C.LENGTH_UNSET.toLong()
    private var bytesRead: Long = 0L

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        fun invalidTarget(): Nothing = throw HttpDataSource.HttpDataSourceException(
            "Invalid playback origin",
            dataSpec,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            HttpDataSource.HttpDataSourceException.TYPE_OPEN,
        )
        val origin = primary.url.toHttpUrlOrNull() ?: invalidTarget()
        val requestedUrl = dataSpec.uri.toString().toHttpUrlOrNull() ?: invalidTarget()
        val isPrimaryStream = requestedUrl == origin
        val safeFallback = fallback?.takeIf { it.url.toHttpUrlOrNull()?.let(origin::acceptsPlaybackUrl) == true }
        var attemptTarget = primary
        var attemptedFallback = false
        var redirects = 0
        var url: HttpUrl = requestedUrl

        val rangeHeader = buildRangeHeader(dataSpec.position, dataSpec.length)

        while (true) {
            if (!origin.acceptsPlaybackUrl(url)) invalidTarget()
            val requestBuilder = Request.Builder()
                .url(url)
                .header("Accept-Encoding", "identity")
            attemptTarget.headers.forEach { (name, value) ->
                requestBuilder.header(name, value)
            }
            if (rangeHeader != null) {
                requestBuilder.header("Range", rangeHeader)
            }
            when (dataSpec.httpMethod) {
                DataSpec.HTTP_METHOD_HEAD -> requestBuilder.head()
                else -> requestBuilder.get()
            }

            val call = mediaClient.newCall(requestBuilder.build())
            activeCall = call
            val response = try {
                call.execute()
            } catch (error: IOException) {
                activeCall = null
                if (isPrimaryStream && !attemptedFallback && safeFallback != null &&
                    error !is InterruptedIOException
                ) {
                    Log.w(TAG, "Direct stream unavailable, trying same-origin fallback")
                    attemptedFallback = true
                    attemptTarget = safeFallback
                    url = safeFallback.url.toHttpUrlOrNull() ?: invalidTarget()
                    redirects = 0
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
                    throw HttpDataSource.HttpDataSourceException(
                        "Too many redirects or missing Location ($code)",
                        dataSpec,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                        HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                    )
                }
                val nextUrl = requestUrl.resolve(location) ?: invalidTarget()
                redirects++
                url = nextUrl
                continue
            }

            if (isPrimaryStream &&
                (code == 404 || code == 410) &&
                !attemptedFallback &&
                safeFallback != null
            ) {
                Log.w(TAG, "Direct stream returned HTTP $code, trying fallback")
                response.close()
                activeCall = null
                attemptedFallback = true
                attemptTarget = safeFallback
                url = safeFallback.url.toHttpUrlOrNull() ?: invalidTarget()
                redirects = 0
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

            activeResponse = response
            responseStream = response.body?.byteStream()
            currentUri = Uri.parse(response.request.url.toString())

            // If server returned 200 OK instead of 206 Partial Content for a non-zero
            // start position, skip forward to honor DataSpec.position.
            val bytesToSkip = if (code == 200 && dataSpec.position > 0L) dataSpec.position else 0L
            if (bytesToSkip > 0L) {
                skipFully(bytesToSkip, dataSpec)
            }

            bytesToRead = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                dataSpec.length
            } else {
                val contentLength = response.body?.contentLength() ?: -1L
                if (contentLength >= 0L) {
                    (contentLength - bytesToSkip).coerceAtLeast(0L)
                } else {
                    C.LENGTH_UNSET.toLong()
                }
            }
            bytesRead = 0L
            opened = true
            transferStarted(dataSpec)
            return bytesToRead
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
        if (read == -1) return C.RESULT_END_OF_INPUT
        bytesRead += read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = currentUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        activeResponse?.headers?.toMultimap() ?: emptyMap()

    override fun close() {
        val wasOpened = opened
        opened = false
        // Cancel the OkHttp call FIRST if the stream was aborted mid-transfer
        // (e.g. seek) so we never block draining gigabytes from the NAS.
        val incomplete = bytesToRead == C.LENGTH_UNSET.toLong() || bytesRead < bytesToRead
        if (incomplete) {
            runCatching { activeCall?.cancel() }
        }
        runCatching { responseStream?.close() }
        runCatching { activeResponse?.close() }
        responseStream = null
        activeResponse = null
        activeCall = null
        currentUri = null
        if (wasOpened) {
            transferEnded()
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

    private companion object {
        const val TAG = "FntvOkHttpDS"
        const val MAX_REDIRECTS = 6
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
