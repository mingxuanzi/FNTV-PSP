package com.qiaokes.fntv.spatial.data.download

import com.qiaokes.fntv.spatial.data.remote.FntvHttp
import com.qiaokes.fntv.spatial.data.repository.AuthRepositoryImpl
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadRequest
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadSource
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadTask

fun interface OfflineDownloadSourceResolver {
    suspend fun resolve(request: OfflineDownloadRequest): OfflineDownloadSource?
}

/**
 * Resolves an offline download target using the same fnOS endpoints as the
 * native client: original quality streams from `/v/api/v1/media/range/:mediaGuid`
 * (range-resumable), and transcode qualities from the selected item's stream
 * qualities + `/v/api/v1/play/play` HLS output.
 */
class FntvOfflineDownloadResolver(
    private val authRepository: AuthRepositoryImpl,
) : OfflineDownloadSourceResolver {
    override suspend fun resolve(request: OfflineDownloadRequest): OfflineDownloadSource? {
        val api = authRepository.currentApi() ?: return null
        val account = authRepository.currentAccount() ?: return null
        val requested = request.resolution.trim()
        val wantsOriginal = requested.isBlank() ||
            requested.equals(OfflineDownloadTask.RESOLUTION_ORIGINAL, ignoreCase = true) ||
            requested.equals("原画", ignoreCase = true)

        val playInfo = runCatching { api.getPlayInfo(request.itemGuid) }.getOrNull()
        val lookupGuid = playInfo?.guid?.takeIf { it.isNotBlank() } ?: request.itemGuid
        val streamList = runCatching { api.getStreamList(lookupGuid) }.getOrNull()
        val chosenTrack = streamList?.videoStreams
            ?.firstOrNull { it.mediaGuid.isNotBlank() }
            ?: streamList?.videoStreams?.firstOrNull()
        val mediaGuid = chosenTrack?.mediaGuid?.takeIf { it.isNotBlank() }
            ?: playInfo?.mediaGuid?.takeIf { it.isNotBlank() }
            ?: streamList?.files?.firstOrNull { it.guid.isNotBlank() }?.guid
            ?: return null
        val streamInfo = runCatching { api.getStream(mediaGuid, account.account) }.getOrNull()
        val selectedFile = streamList?.files?.firstOrNull { it.guid == mediaGuid }
            ?: streamList?.files?.firstOrNull()
        val fileName = streamInfo?.fileStream?.fileName?.takeIf { it.isNotBlank() }
            ?: selectedFile?.fileName?.takeIf { it.isNotBlank() }
            ?: playInfo?.item?.fileName.orEmpty()
        val videoGuid = chosenTrack?.guid?.takeIf { it.isNotBlank() } ?: playInfo?.videoGuid.orEmpty()

        val nasHeaders = linkedMapOf<String, String>()
        nasHeaders["User-Agent"] = FntvHttp.USER_AGENT
        if (api.currentToken.isNotBlank()) nasHeaders["Authorization"] = api.currentToken
        val cookie = api.buildCookieHeader()
        if (cookie.isNotBlank()) nasHeaders["Cookie"] = cookie

        fun originalSource(): OfflineDownloadSource = OfflineDownloadSource(
            url = "${api.normalizedBaseUrl}/v/api/v1/media/range/$mediaGuid",
            headers = nasHeaders,
            isHls = false,
            expectedSize = selectedFile?.size ?: 0L,
            isTranscode = false,
            isOriginal = true,
            resolutionLabel = "原画",
            mediaGuid = mediaGuid,
            videoGuid = videoGuid,
            fileName = fileName,
        )

        if (wantsOriginal) return originalSource()
        val info = streamInfo ?: return originalSource()

        val normalizedRequested = normalizeQualityToken(requested)
        val qualities = info.qualities.filter { it.resolution.isNotBlank() }
        val matchedQuality = qualities.firstOrNull {
            normalizeQualityToken(it.resolution) == normalizedRequested
        }
        val highestQuality = qualities.filter { it.bitrate > 0L }.maxByOrNull { it.bitrate }
            ?: qualities.firstOrNull()
        val quality = matchedQuality ?: highestQuality
        val resolutionValue = quality?.resolution?.takeIf { it.isNotBlank() }
            ?: normalizedRequested.ifBlank { "1080" }
        val bitrate = quality?.bitrate?.takeIf { it > 0L }
            ?: chosenTrack?.bitrate?.takeIf { it > 0L }
            ?: 4_000_000L
        val audioTrack = info.audioStreams.firstOrNull { it.isDefault && it.channels in 1..2 }
            ?: info.audioStreams.firstOrNull { it.channels in 1..2 }
            ?: info.audioStreams.firstOrNull()

        val outcome = runCatching {
            api.requestPlayLinkOutcome(
                itemGuid = playInfo?.guid?.takeIf { it.isNotBlank() } ?: request.itemGuid,
                mediaGuid = mediaGuid,
                videoGuid = videoGuid,
                videoEncoder = "h264",
                resolution = resolutionValue,
                bitrate = bitrate,
                startTimestamp = 0,
                audioEncoder = "aac",
                audioGuid = audioTrack?.guid.orEmpty(),
                subtitleGuid = "",
                channels = 2,
                forcedSdr = false,
            )
        }.getOrNull()
        val playLink = outcome?.playLink?.takeIf { it.isNotBlank() }
        if (playLink == null) {
            // The selected quality is unavailable for this file: mirror the native
            // app's behaviour by falling back to the highest/original download.
            return originalSource()
        }

        val headers = linkedMapOf<String, String>()
        headers["User-Agent"] = FntvHttp.USER_AGENT
        if (api.currentToken.isNotBlank()) headers["Authorization"] = api.currentToken
        val playCookie = api.buildCookieHeader()
        if (playCookie.isNotBlank()) headers["Cookie"] = playCookie
        headers["Referer"] = "${api.normalizedBaseUrl}/v/"
        return OfflineDownloadSource(
            url = api.absoluteUrl(playLink),
            headers = headers,
            isHls = true,
            expectedSize = 0L,
            isTranscode = true,
            isOriginal = false,
            resolutionLabel = requested.ifBlank { "1080p" },
            mediaGuid = mediaGuid,
            videoGuid = videoGuid,
            fileName = fileName,
            playLink = playLink,
        )
    }

    companion object {
        /** Normalizes "1080p" / "1080P" / "1080" to the token used by play/play qualities. */
        fun normalizeQualityToken(raw: String): String {
            val trimmed = raw.trim().lowercase()
            if (trimmed.isBlank()) return ""
            if (trimmed == "others" || trimmed == "other") return ""
            if (trimmed == "original" || trimmed == "原画") return ""
            val withoutP = trimmed.removeSuffix("p")
            return if (withoutP.isNotEmpty() && withoutP.all { it.isDigit() }) withoutP else trimmed
        }

        /** Quality chip options shown on the detail download sheet. */
        fun displayResolutions(serverResolutions: List<String>): List<String> {
            val result = mutableListOf<String>()
            for (raw in serverResolutions) {
                val value = raw.trim()
                if (value.isBlank()) continue
                val lower = value.lowercase()
                if (lower == "others" || lower == "other" || lower == "original" || value == "原画") continue
                if (value !in result) result.add(value)
            }
            return result
        }
    }
}
