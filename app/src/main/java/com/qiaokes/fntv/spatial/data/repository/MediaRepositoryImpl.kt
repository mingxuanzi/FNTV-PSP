package com.qiaokes.fntv.spatial.data.repository

import android.util.Log
import com.qiaokes.fntv.spatial.data.remote.FntvApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import com.qiaokes.fntv.spatial.data.remote.FntvHttp
import com.qiaokes.fntv.spatial.domain.model.AudioTrack
import com.qiaokes.fntv.spatial.domain.model.Episode
import com.qiaokes.fntv.spatial.domain.model.ItemListPage
import com.qiaokes.fntv.spatial.domain.model.DecoderMode
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaLibrary
import com.qiaokes.fntv.spatial.domain.model.MediaSourceOption
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.domain.model.PlayInfo
import com.qiaokes.fntv.spatial.domain.model.PlayListItem
import com.qiaokes.fntv.spatial.domain.model.PlaybackQualityOption
import com.qiaokes.fntv.spatial.domain.model.ProjectionMode
import com.qiaokes.fntv.spatial.domain.model.Season
import com.qiaokes.fntv.spatial.domain.model.StereoMode
import com.qiaokes.fntv.spatial.domain.model.StreamFileInfo
import com.qiaokes.fntv.spatial.domain.model.StreamInfo
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.domain.model.VideoTrack
import com.qiaokes.fntv.spatial.domain.model.VrProjectionType
import com.qiaokes.fntv.spatial.platform.DeviceCodecCapabilities
import com.qiaokes.fntv.spatial.ui.common.formatBitrate
import com.qiaokes.fntv.spatial.ui.common.formatFileSize

class MediaRepositoryImpl(
    private val authRepository: AuthRepositoryImpl,
    private val debugBuild: Boolean,
    private val demoEnabled: () -> Boolean = { false },
    private val readDemoSubtitle: (String) -> String,
) : MediaRepository {
    private companion object {
        const val TAG = "MediaRepository"
        val UNSUPPORTED_DIRECT_CONTAINERS = setOf("rmvb", "rm", "wmv", "asf", "vob", "iso")
    }

    private val catalog by lazy { DemoCatalog() }
    internal val demo: DemoCatalog? get() = if (debugBuild && demoEnabled()) catalog else null

    private fun api(): FntvApi {
        check(demo == null) { "演示片库仅提供本地原创样片" }
        return authRepository.currentApi() ?: throw IllegalStateException("尚未登录飞牛影视服务器")
    }

    override suspend fun continueWatching(): List<PlayListItem> {
        demo?.let { return it.continueWatching() }
        Log.d(TAG, "continueWatching begin")
        return api().getPlayList().also { list ->
            Log.d(TAG, "continueWatching size=${list.size}")
            if (debugBuild) {
                Log.d(
                    "FntvDebug",
                    "continueWatching " + list.take(10).joinToString(" | ") { "${it.tvTitle.ifBlank { it.title }}=${it.guid}" },
                )
            }
        }
    }

    override suspend fun libraries(): List<MediaLibrary> {
        demo?.let { return it.libraries }
        Log.d(TAG, "libraries begin")
        return api().getMediaDbList().also {
            Log.d(TAG, "libraries size=${it.size} titles=${it.joinToString(" | ") { library -> library.title }}")
        }
    }

    override suspend fun library(
        guid: String,
        page: Int,
        pageSize: Int,
        sortColumn: String,
        sortType: String,
        excludeGroupedVideo: Boolean,
        parentGuid: String,
    ): ItemListPage {
        demo?.let { return it.page(guid, page, pageSize, sortColumn, sortType) }
        val result = api().getItemList(
            ancestorGuid = guid,
            page = page,
            pageSize = pageSize,
            sortColumn = sortColumn,
            sortType = sortType,
            excludeGroupedVideo = excludeGroupedVideo,
            parentGuid = parentGuid,
        )
        if (debugBuild) {
            Log.d(
                "FntvDebug",
                "library=$guid " + result.list.take(10).joinToString(" | ") { "${it.title}=${it.guid}" },
            )
        }
        return result
    }

    override suspend fun detail(guid: String): MediaItem? {
        demo?.let { return it.detail(guid) }
        return api().getItemDetail(guid)
    }

    override suspend fun streamSources(itemGuid: String): List<MediaSourceOption> {
        if (demo != null) {
            val film = DemoLibrary.byId(itemGuid) ?: return emptyList()
            val plan = film.playback(autoSubtitle = false, subtitleGuid = "")
            return MediaSourceCatalog.buildSourceOptions(plan.videoTracks, listOfNotNull(plan.streamInfo.fileStream))
        }
        val streamList = runCatching { api().getStreamList(itemGuid) }.getOrNull() ?: return emptyList()
        return MediaSourceCatalog.buildSourceOptions(streamList.videoStreams, streamList.files)
    }

    override suspend fun seasons(tvGuid: String): List<Season> =
        if (demo != null) emptyList() else api().getSeasonList(tvGuid)

    override suspend fun episodes(seasonGuid: String): List<Episode> =
        if (demo != null) emptyList() else api().getEpisodeList(seasonGuid)

    override suspend fun search(query: String): List<MediaItem> = demo?.search(query) ?: api().search(query)

    override suspend fun resolvePlayback(
        itemGuid: String,
        sourceIndex: Int,
        preferredFormat: VideoFormat,
        forceHevcToH264: Boolean,
        forceSdr: Boolean,
        subtitleGuid: String,
        audioGuid: String,
        decoderMode: DecoderMode,
        dolbyVision: Boolean,
        autoSubtitle: Boolean,
        forceCompatibleTranscode: Boolean,
        startTimestampSec: Int,
        useNasLocal: Boolean,
        preferredQuality: PlaybackQualityOption?,
    ): PlaybackPlan {
        if (debugBuild && authRepository.currentAccount() != null) {
            DemoLibrary.byId(itemGuid)?.let { return it.playback(autoSubtitle, subtitleGuid) }
        }
        val api = api()
        val account = authRepository.currentAccount() ?: throw IllegalStateException("尚未登录")
        val (playInfo, streamList) = coroutineScope {
            val playInfoDeferred = async { api.getPlayInfo(itemGuid) }
            val speculativeStreamList = async {
                runCatching { api.getStreamList(itemGuid) }.getOrNull()
            }
            val resolvedPlayInfo = playInfoDeferred.await()
                ?: throw IllegalStateException("无法获取播放信息")
            val targetGuid = resolvedPlayInfo.guid.ifBlank { itemGuid }
            val resolvedStreams = if (targetGuid == itemGuid) {
                speculativeStreamList.await() ?: api.getStreamList(targetGuid)
            } else {
                speculativeStreamList.cancel()
                api.getStreamList(targetGuid)
            }
            resolvedPlayInfo to resolvedStreams
        }
        val rawVideoTracks = streamList.videoStreams
        val catalogOptions = MediaSourceCatalog.buildSourceOptions(rawVideoTracks, streamList.files)
        val (videoTracks, selectedIndex, streamInfo) = if (rawVideoTracks.isNotEmpty()) {
            val idx = if (sourceIndex in rawVideoTracks.indices) {
                sourceIndex
            } else {
                MediaSourceCatalog.pickDefaultSourceIndex(catalogOptions).coerceIn(0, rawVideoTracks.lastIndex)
            }
            val chosen = rawVideoTracks[idx]
            val info = api.getStream(chosen.mediaGuid, account.account)
                ?: throw IllegalStateException("无法获取媒体流地址")
            Triple(rawVideoTracks, idx, info)
        } else {
            // Unprobed STRM items can have an empty video_streams list while still
            // carrying a playable media_guid on play/info or stream/list.files.
            val fallbackMediaGuid = playInfo.mediaGuid.ifBlank {
                streamList.files.firstOrNull { it.guid.isNotBlank() }?.guid.orEmpty()
            }
            if (fallbackMediaGuid.isBlank()) {
                throw IllegalStateException("该媒体没有可播放的视频流")
            }
            Log.i("FntvPlayer", "video_streams empty; resolving via fallback media_guid=${fallbackMediaGuid.take(12)}")
            val info = api.getStream(fallbackMediaGuid, account.account)
                ?: throw IllegalStateException("无法获取媒体流地址")
            val synthesized = info.videoStream?.let { track ->
                if (track.mediaGuid.isBlank()) track.copy(mediaGuid = fallbackMediaGuid) else track
            } ?: VideoTrack(
                guid = playInfo.videoGuid,
                mediaGuid = fallbackMediaGuid,
                title = playInfo.item?.title.orEmpty(),
                durationSec = playInfo.durationSec,
            )
            Triple(listOf(synthesized), 0, info)
        }
        val selected = videoTracks[selectedIndex]
        val resolvedSourceOptions = if (catalogOptions.isNotEmpty()) {
            catalogOptions
        } else {
            MediaSourceCatalog.buildSourceOptions(videoTracks, listOfNotNull(streamInfo.fileStream))
        }
        val selectedSourceFile = streamList.files.firstOrNull { it.guid == selected.mediaGuid }
            ?: streamList.files.getOrNull(selectedIndex)
        val qualityOptions = MediaSourceCatalog.buildQualityOptions(selected, streamInfo)
        val requestedQuality = preferredQuality
            ?.takeUnless { it.isOriginal }
            ?.let { chosen ->
                qualityOptions.firstOrNull { it.id == chosen.id } ?: chosen
            }
        val resolvedSubtitleTracks = streamList.subtitleStreams.ifEmpty { streamInfo.subtitleStreams }
        // Reuse the NAS-remembered subtitle when autoSubtitle is active, but prefer
        // text subtitles so we never silently force NAS transcoding for a bitmap track.
        val preferredSubtitleGuid = subtitleGuid.ifBlank {
            if (!autoSubtitle) {
                ""
            } else {
                val remembered = playInfo.subtitleGuid
                    .takeUnless { it.isBlank() || it == "no_display" }
                    ?.let { guid -> resolvedSubtitleTracks.firstOrNull { it.guid == guid } }
                when {
                    remembered != null && !remembered.isBitmap -> remembered.guid
                    else -> resolvedSubtitleTracks.firstOrNull { !it.isBitmap }?.guid.orEmpty()
                }
            }
        }
        val (baseDirectTarget, directFallback) = api.makeStreamTargets(
            mediaGuid = selected.mediaGuid,
            stream = streamInfo,
            files = listOfNotNull(selectedSourceFile) + streamList.files,
            useNasLocal = useNasLocal,
        )
        val directTarget = if (requestedQuality?.directLinkUrl != null && !useNasLocal) {
            baseDirectTarget.copy(
                url = api.absoluteUrl(requestedQuality.directLinkUrl),
                isCloudDirect = true,
                isHls = requestedQuality.isM3u8 || requestedQuality.directLinkUrl.contains(".m3u8", ignoreCase = true),
            )
        } else {
            baseDirectTarget
        }
        val firstDirect = streamInfo.directLinks.firstOrNull()
        Log.i(
            "FntvPlayer",
            "stream route cloudDirect=${directTarget.isCloudDirect} cloudType=${directTarget.cloudType} " +
                "useNasLocal=$useNasLocal hls=${directTarget.isHlsStream} " +
                "source=$selectedIndex/${videoTracks.size} quality=${requestedQuality?.id ?: PlaybackQualityOption.ORIGINAL_ID} " +
                "directLinks=${streamInfo.directLinks.size} " +
                "firstDirect=${firstDirect?.url?.takeIf { it.isNotBlank() }?.let { FntvApi.redactUrlForLog(it) } ?: "empty"} " +
                "firstExp=${firstDirect?.expiredAt ?: 0L} " +
                "target=${FntvApi.redactUrlForLog(directTarget.url)} " +
                "fallback=${directFallback?.let { FntvApi.redactUrlForLog(it.url) } ?: "none"}",
        )

        val fileNameHint = directTarget.fileName.ifBlank { playInfo.item?.fileName.orEmpty() }
        val resolvedFormatPreview = VideoFormatResolver.resolve(
            preferred = preferredFormat,
            fileName = fileNameHint,
            width = selected.width,
            height = selected.height,
            codecName = selected.codecName,
        )
        // Only MV-HEVC multi-view requires CypressMediaPlayer; flat 2D/3D and
        // VR180/VR360 run on Media3 ExoPlayer (zero-copy direct surface for VR
        // 8K, GPU cinema renderer for flat 2D/3D) with instant keyframe seek,
        // direct OkHttp NAS streaming, and FFmpeg audio decoding.
        val usesCypressBackend = resolvedFormatPreview == VideoFormat.MV_HEVC_3D
        // True HDR transfer (PQ/HLG/DV/explicit non-SDR range). Plain 10-bit
        // SDR (e.g. HEVC Main10 BT.709 VR180 or anime) is NOT HDR and must
        // never trigger HDR tone-mapping or forced NAS transcoding.
        val hdrSource = selected.dvProfile > 0 ||
            (selected.colorRangeType.isNotBlank() && !selected.colorRangeType.equals("SDR", true)) ||
            selected.colorTransfer.equals("smpte2084", true) ||
            selected.colorTransfer.equals("arib-std-b67", true)
        val exceedsHardwareDecoder = !DeviceCodecCapabilities.supportsHardwareDecode(
            codecName = selected.codecName,
            width = selected.width,
            height = selected.height,
        )
        val canSoftwareDirectDecode = !usesCypressBackend &&
            exceedsHardwareDecoder &&
            DeviceCodecCapabilities.supportsSoftwareDirectDecode(
                codecName = selected.codecName,
                width = selected.width,
                height = selected.height,
                bitDepth = selected.bitDepth,
                hdrSource = hdrSource,
                profile = selected.profile,
            )
        val codec = selected.codecName.lowercase()
        val isHevc = codec.contains("hevc") ||
            codec.contains("h265") ||
            codec.contains("h.265")
        val isH264 = codec.contains("h264") ||
            codec.contains("h.264") ||
            codec.contains("avc")
        // 10-bit H.264 (Hi10P, e.g. avc1.6E0032 common in classic BD anime) is NOT
        // supported by Qualcomm c2.qti.avc.decoder or Android MediaCodec; must transcode
        // to standard 8-bit H.264 instead of direct play or `-c:v copy` remuxing!
        val isH264Hi10P = isH264 && (
            selected.bitDepth > 8 ||
                selected.profile.contains("10", ignoreCase = true)
        )
        val isDolbyVision = selected.dvProfile > 0
        // DV Profile 5 has no HDR10 base layer (proprietary IPTPQc2); Profile 8.1/8.4/7
        // contain a standard 10-bit HEVC HDR10 base layer and play directly at 4K lossless.
        val isDolbyVisionProfile5 = selected.dvProfile == 5
        val explicitSelectedSubtitle = subtitleGuid.takeIf { it.isNotBlank() }
            ?.let { guid -> resolvedSubtitleTracks.firstOrNull { it.guid == guid } }
        // ExoPlayer decodes and renders PGS bitmap subtitles natively; only
        // CypressMediaPlayer needs server-side bitmap burn-in.
        val needsBitmapBurnIn = usesCypressBackend && explicitSelectedSubtitle?.isBitmap == true

        val resolvedAudioTracks = resolveAudioTracksForVersion(
            streamListAudio = streamList.audioStreams,
            streamInfoAudio = streamInfo.audioStreams,
            selectedMediaGuid = selected.mediaGuid,
        )
        val selectedAudio = audioGuid.takeIf { it.isNotBlank() }
            ?.let { guid -> resolvedAudioTracks.firstOrNull { it.guid == guid } }
            // Prefer a stereo track for the direct 3D path. Picking a 5.1 track
            // first lets the system downmix clip on hot action soundtracks.
            ?: resolvedAudioTracks.firstOrNull { it.isDefault && it.channels in 1..2 }
            ?: resolvedAudioTracks.firstOrNull { it.channels in 1..2 }
            ?: resolvedAudioTracks.firstOrNull { it.isDefault }
            ?: resolvedAudioTracks.firstOrNull()
        // All hardware-supported streams (including 8K 8192x4096 10-bit HEVC/AV1
        // VR180/VR360, 4K/8K HDR10/HLG/DV8.1, MV-HEVC 3D, and PGS subtitles)
        // stream 100% lossless Direct Play; transcoding is only used when hardware
        // cannot decode the format or as an automatic runtime error fallback.
        val explicitTranscodeQuality = requestedQuality?.takeIf { it.directLinkUrl == null }
        val needsCompatibleStream = explicitTranscodeQuality != null ||
            forceCompatibleTranscode ||
            isH264Hi10P ||
            // Software mode must never force HDR/DV/HEVC 10-bit through the
            // NAS transcoder: ExoPlayer still uses hardware HEVC for these.
            (decoderMode == DecoderMode.SOFTWARE && !hdrSource && !isHevc) ||
            (forceHevcToH264 && isHevc) ||
            (exceedsHardwareDecoder && !canSoftwareDirectDecode) ||
            (isDolbyVisionProfile5 && !dolbyVision) ||
            needsBitmapBurnIn

        val hwMax = DeviceCodecCapabilities.maxHardwareResolution(selected.codecName)
        Log.i(
            "FntvPlayer",
            "stream policy direct=${!needsCompatibleStream} video=${selected.width}x${selected.height} " +
                "codec=${selected.codecName} profile=${selected.profile} bit=${selected.bitDepth} " +
                "bps=${selected.bitrate} range=${selected.colorRangeType} " +
                "transfer=${selected.colorTransfer} dv=${selected.dvProfile} hdr=$hdrSource hi10p=$isH264Hi10P " +
                "forced=$forceCompatibleTranscode sw=${decoderMode == DecoderMode.SOFTWARE} " +
                "forceH264=$forceHevcToH264 exceedsHw=$exceedsHardwareDecoder swDirect=$canSoftwareDirectDecode " +
                "hwMax=${hwMax?.first}x${hwMax?.second} " +
                "bitmapSub=$needsBitmapBurnIn cypress=$usesCypressBackend",
        )

        var target = directTarget
        var fallbackTarget = directFallback
        var compatiblePlayLink: String? = null
        var isTranscoding = false
        var transcodeResolution = ""
        var transcodeBitrate = 0L
        if (needsCompatibleStream) {
            val want4k = selected.width >= 2560 || selected.height >= 1440 ||
                fileNameHint.contains("vr", true) ||
                fileNameHint.contains("180", true) ||
                fileNameHint.contains("360", true)
            val mustForceReencode = isH264Hi10P ||
                forceCompatibleTranscode ||
                (isDolbyVisionProfile5 && !dolbyVision) ||
                needsBitmapBurnIn
            val validQualities = streamInfo.qualities
                .filter { it.resolution.isNotBlank() && it.bitrate > 0 }
            Log.i(
                "FntvPlayer",
                "available qualities=" + validQualities.joinToString("|") {
                    "${it.resolution}:${it.bitrate}:m3u8=${it.isM3u8}:prog=${it.progressive}"
                },
            )
            // When source is already H.264 (e.g. Hi10P 10-bit AVC), requesting the exact
            // original bitrate + video_encoder="h264" causes fnOS NAS to remux (`-c:v copy`)
            // the undecodable Hi10P track untouched! Prefer a non-original bitrate tier so
            // fnOS invokes its encoder and outputs clean 8-bit H.264 High Profile.
            val candidateQualities = if (mustForceReencode && isH264 && selected.bitrate > 0L) {
                validQualities
                    .filter { it.bitrate < selected.bitrate }
                    .ifEmpty { validQualities }
            } else {
                validQualities
            }
            val quality = candidateQualities.let { list ->
                if (want4k) {
                    list.filter {
                        it.resolution.equals("4k", true) ||
                            it.resolution.contains("2160", true)
                    }.maxByOrNull { it.bitrate }
                        ?: list.maxByOrNull { it.bitrate }
                } else {
                    list.filter {
                        it.resolution.equals("1080", true) ||
                            it.resolution.contains("1080", true)
                    }.maxByOrNull { it.bitrate }
                        ?: list.maxByOrNull { it.bitrate }
                }
            }
            val requestedResolution = explicitTranscodeQuality?.resolution?.takeIf { it.isNotBlank() }
                ?: quality?.resolution.orEmpty().ifBlank { if (want4k) "4k" else "1080" }
            val requestedBitrate = when {
                explicitTranscodeQuality != null && explicitTranscodeQuality.bitrate > 0L ->
                    explicitTranscodeQuality.bitrate
                mustForceReencode && isH264 && selected.bitrate > 0L &&
                    (quality == null || quality.bitrate >= selected.bitrate) ->
                    (selected.bitrate * 75L / 100L).coerceIn(2_500_000L, 6_000_000L)
                quality != null && quality.bitrate > 0L -> quality.bitrate
                selected.bitrate > 0L -> selected.bitrate
                else -> if (want4k) 12_000_000L else 4_000_000L
            }
            val audio = selectedAudio
            val playLinkOutcome = runCatching {
                api.requestPlayLinkOutcome(
                    itemGuid = playInfo.guid.ifBlank { itemGuid },
                    mediaGuid = selected.mediaGuid,
                    videoGuid = selected.guid,
                    videoEncoder = "h264",
                    resolution = requestedResolution,
                    bitrate = requestedBitrate,
                    startTimestamp = startTimestampSec.coerceAtLeast(0),
                    audioEncoder = "aac",
                    audioGuid = audio?.guid.orEmpty(),
                    subtitleGuid = preferredSubtitleGuid,
                    channels = 2,
                    forcedSdr = resolveTranscodeForcedSdr(
                        hdrSource = hdrSource,
                        isDolbyVision = isDolbyVision,
                        isDolbyVisionProfile5 = isDolbyVisionProfile5,
                        isH264Hi10P = isH264Hi10P,
                        dolbyVisionEnabled = dolbyVision,
                        forceSdr = forceSdr,
                    ),
                )
            }.onFailure { Log.w("FntvPlayer", "transcode request failed", it) }.getOrNull()
            val playLink = playLinkOutcome?.playLink
            if (!playLink.isNullOrBlank()) {
                compatiblePlayLink = playLink
                isTranscoding = true
                transcodeResolution = requestedResolution
                transcodeBitrate = requestedBitrate
                // Always authenticate NAS transcode playlists with NAS credentials even when
                // the original directTarget was an external cloud/STRM direct link.
                val freshHeaders = linkedMapOf<String, String>()
                freshHeaders["User-Agent"] = FntvHttp.USER_AGENT
                if (api.currentToken.isNotBlank()) freshHeaders["Authorization"] = api.currentToken
                val cookie = api.buildCookieHeader()
                if (cookie.isNotBlank()) freshHeaders["Cookie"] = cookie
                freshHeaders["Referer"] = "${api.normalizedBaseUrl}/v/"
                target = directTarget.copy(
                    url = api.absoluteUrl(playLink),
                    headers = freshHeaders,
                    isCloudDirect = false,
                    isHls = true,
                )
                fallbackTarget = directFallback ?: directTarget
                Log.i(
                    "FntvPlayer",
                    "compatible transcode resolution=$requestedResolution bitrate=$requestedBitrate (hi10p=$isH264Hi10P)",
                )
            } else if (forceCompatibleTranscode) {
                if (directTarget.isCloudDirect && directFallback != null) {
                    Log.w("FntvPlayer", "transcode unavailable for cloud/STRM; falling back to NAS proxy stream")
                    target = directFallback
                    fallbackTarget = null
                } else {
                    val fileExt = fileNameHint.substringAfterLast('.', "").lowercase()
                    val codeDetail = playLinkOutcome?.let { outcome ->
                        listOfNotNull(
                            outcome.code.takeIf { it != 0 }?.let { "错误码 $it" },
                            outcome.message.takeIf { it.isNotBlank() },
                        ).joinToString(" ")
                    }.orEmpty().let { if (it.isNotBlank()) "（$it）" else "" }
                    val reason = when {
                        fileExt in UNSUPPORTED_DIRECT_CONTAINERS ->
                            "当前文件 ${fileNameHint.ifBlank { fileExt.uppercase() }} 为 ${fileExt.uppercase()} 封装格式，播放器不支持直出，且飞牛服务端转码失败$codeDetail"
                        directTarget.isCloudDirect ->
                            "直连与兼容转码均不可用$codeDetail，请在高级设置中尝试切换 NAS 代理模式"
                        else ->
                            "无法直接播放该媒体，且飞牛服务端转码失败$codeDetail"
                    }
                    throw IllegalStateException(reason)
                }
            }
        }

        val currentMedia = playInfo.item
        val title = currentMedia?.tvTitle?.ifBlank { currentMedia.title }
            ?: currentMedia?.title
            ?: playInfo.guid
        val subtitle = when {
            currentMedia == null -> ""
            playInfo.type == MediaType.EPISODE -> {
                val season = currentMedia.seasonNumber.takeIf { it > 0 }?.let { "第 $it 季" }.orEmpty()
                val episode = currentMedia.episodeNumber.takeIf { it > 0 }?.let { "第 $it 集" }.orEmpty()
                listOf(currentMedia.title, season, episode).filter { it.isNotBlank() }.joinToString(" · ")
            }
            playInfo.type == MediaType.MOVIE -> "电影"
            else -> currentMedia.title
        }

        // Do not block playback startup with a synchronous 500-item folder/episode
        // fetch. Return the active item immediately; PlayerController populates
        // the full episode list asynchronously right after playback begins.
        val resolvedEpisodes = listOf(
            Episode(
                guid = playInfo.guid.ifBlank { itemGuid },
                title = currentMedia?.title ?: playInfo.guid,
                tvTitle = title,
                parentGuid = playInfo.parentGuid,
                seasonNumber = currentMedia?.seasonNumber ?: 0,
                episodeNumber = currentMedia?.episodeNumber ?: 0,
                poster = currentMedia?.poster.orEmpty(),
                durationSec = playInfo.durationSec,
                watchedTs = playInfo.tsSec,
            ),
        )
        val currentIndex = 0
        val effectiveFileName = target.fileName.ifBlank { currentMedia?.fileName.orEmpty() }
        val format = VideoFormatResolver.resolve(
            preferred = preferredFormat,
            fileName = effectiveFileName,
            width = selected.width,
            height = selected.height,
            codecName = selected.codecName,
        )
        val vrProjection = VideoFormatResolver.resolveVrProjection(effectiveFileName)
        Log.i(
            "FntvPlayer",
            "resolved format=$format vrProj=$vrProjection file=${target.fileName} video=${selected.width}x${selected.height}",
        )
        val resolvedSubtitles = resolvedSubtitleTracks
        Log.i(
            "FntvPlayer",
            "tracks video=${videoTracks.size} audio=${resolvedAudioTracks.size} " +
                "subtitle=${resolvedSubtitles.size} requested=$subtitleGuid effective=$preferredSubtitleGuid " +
                "playInfoSub=${playInfo.subtitleGuid} " +
                "subs=" + resolvedSubtitles.joinToString("|") {
                    "${it.guid.take(8)}:${it.title}:${it.format}:${if (it.isExternal) "ext" else "embedded"}:${if (it.isBitmap) "bitmap" else "text"}"
                },
        )
        val effectiveQualityId = when {
            requestedQuality != null && (isTranscoding || requestedQuality.directLinkUrl != null) -> requestedQuality.id
            else -> PlaybackQualityOption.ORIGINAL_ID
        }
        val knownContentLength = if (!isTranscoding && !target.isHlsStream && requestedQuality == null) {
            (selectedSourceFile?.size?.takeIf { it > 0L }
                ?: streamInfo.fileStream?.size?.takeIf { it > 0L }
                ?: -1L)
        } else {
            -1L
        }
        return PlaybackPlan(
            itemGuid = playInfo.guid.ifBlank { itemGuid },
            playInfo = playInfo,
            videoTracks = videoTracks,
            audioTracks = resolvedAudioTracks,
            selectedAudioGuid = selectedAudio?.guid.orEmpty(),
            subtitleTracks = resolvedSubtitles,
            streamInfo = streamInfo,
            target = target,
            fallbackTarget = fallbackTarget,
            episodes = resolvedEpisodes,
            currentIndex = currentIndex,
            format = format,
            sourceIndex = selectedIndex,
            title = title.ifBlank { "飞牛影视" },
            subtitle = subtitle,
            startPositionSec = playInfo.tsSec,
            durationSec = playInfo.durationSec.takeIf { it > 0 }
                ?: currentMedia?.durationSec
                ?: 0,
            skipStartSec = playInfo.skipOpening,
            skipEndSec = playInfo.skipEnding,
            playLink = compatiblePlayLink,
            selectedSubtitleGuid = preferredSubtitleGuid,
            isTranscoding = isTranscoding,
            transcodeResolution = transcodeResolution,
            transcodeBitrate = transcodeBitrate,
            isAnimeContentHint = AnimeContentClassifier.isLikelyAnime(
                ancestorName = currentMedia?.ancestorName.orEmpty(),
                ancestorCategory = currentMedia?.ancestorCategory.orEmpty(),
                title = title,
                fileName = effectiveFileName,
            ),
            vrProjection = vrProjection,
            sourceOptions = resolvedSourceOptions,
            qualityOptions = qualityOptions,
            selectedQualityId = effectiveQualityId,
            contentLength = knownContentLength,
        )
    }

    override suspend fun loadEpisodesForPlayback(playInfo: PlayInfo): List<Episode> {
        if (demo != null) return DemoLibrary.playlist
        val api = runCatching { api() }.getOrNull() ?: return emptyList()
        return runCatching { loadEpisodes(api, playInfo) }.getOrDefault(emptyList())
    }

    private suspend fun loadEpisodes(api: FntvApi, playInfo: PlayInfo): List<Episode> {
        return when {
            playInfo.type == MediaType.EPISODE && playInfo.parentGuid.isNotBlank() -> {
                api.getEpisodeList(playInfo.parentGuid)
            }
            playInfo.type == MediaType.VIDEO && playInfo.parentGuid.isNotBlank() -> {
                api.getItemList(
                    ancestorGuid = playInfo.parentGuid,
                    pageSize = 500,
                    sortColumn = "sort_title",
                    sortType = "ASC",
                ).list.map { item ->
                    Episode(
                        guid = item.guid,
                        title = item.title,
                        tvTitle = item.tvTitle,
                        parentGuid = item.parentGuid,
                        seasonNumber = item.seasonNumber,
                        episodeNumber = item.episodeNumber,
                        poster = item.poster,
                        durationSec = item.durationSec,
                        watchedTs = item.watchedTs,
                        watched = item.watched,
                        overview = item.overview,
                    )
                }
            }
            else -> emptyList()
        }
    }

    override suspend fun recordProgress(
        itemGuid: String,
        mediaGuid: String,
        videoGuid: String,
        audioGuid: String,
        subtitleGuid: String,
        positionSec: Int,
        durationSec: Int,
        speed: Float,
        playLink: String?,
        resolution: String,
        bitrate: Long,
    ): Boolean = demo?.recordPosition(itemGuid, positionSec) ?: api().recordPlayStatus(
        itemGuid = itemGuid,
        mediaGuid = mediaGuid,
        videoGuid = videoGuid,
        audioGuid = audioGuid,
        subtitleGuid = subtitleGuid,
        tsSec = positionSec,
        durationSec = durationSec,
        playbackSpeed = speed,
        playLink = playLink,
        resolution = resolution,
        bitrate = bitrate,
    )

    override suspend fun setSkip(itemGuid: String, skipStart: Int, skipEnd: Int): Boolean =
        if (demo != null) false else api().setSkipConfig(itemGuid, skipStart, skipEnd)

    override suspend fun setFavorite(guid: String, favorite: Boolean): Boolean =
        demo?.setFavorite(guid, favorite) ?: api().setFavorite(guid, favorite)

    override suspend fun setWatched(guid: String, watched: Boolean): Boolean =
        demo?.setWatched(guid, watched) ?: api().setWatched(guid, watched)

    override suspend fun downloadSubtitle(guid: String): String? {
        if (debugBuild && authRepository.currentAccount() != null) {
            DemoLibrary.bySubtitle(guid)?.let { return readDemoSubtitle("${it.asset}.srt") }
        }
        return if (demo != null) null else api().downloadSubtitle(guid)
    }

    override suspend fun fetchText(url: String, headers: Map<String, String>): String? =
        if (demo != null) null else api().fetchText(url, headers)

    override suspend fun releasePlayback(playLink: String) {
        if (demo != null) return
        runCatching { api().quitPlayLink(playLink) }
    }

    override fun imageUrl(path: String): String = if (demo != null) path else api().imageUrl(path)

    override fun imageHeaders(path: String): Map<String, String> = if (demo != null) emptyMap() else api().imageHeaders(path)
}

object VideoFormatResolver {
    fun resolve(
        preferred: VideoFormat,
        fileName: String,
        width: Int,
        height: Int,
        codecName: String,
    ): VideoFormat {
        if (preferred != VideoFormat.AUTO) return preferred
        val name = fileName.lowercase()
        val codec = codecName.lowercase()
        val is360 = name.contains("360") || name.contains("vr360") || name.contains("pano") ||
            name.contains("equirect")
        val is180 = name.contains("180") || name.contains("vr180") ||
            (name.contains("vr") && !is360)
        val tbToken = Regex("(^|[^a-z0-9])(ou|hou|fou|tb|htb|tab|htab)([^a-z0-9]|$)")
        val lrToken = Regex("(^|[^a-z0-9])(lr|sbs|hsbs|fsbs)([^a-z0-9]|$)")
        val stereo = when {
            name.contains("mvhevc") || name.contains("mv-hevc") || name.contains("multiview") ||
                codec.contains("mvhevc") || codec.contains("multiview") -> StereoMode.MULTIPLE_VIEW
            lrToken.containsMatchIn(name) || name.contains("side by side") ||
                name.contains("side-by-side") || name.contains("左右") -> StereoMode.SIDE_BY_SIDE
            tbToken.containsMatchIn(name) || name.contains("tb3d") ||
                name.contains("top and bottom") || name.contains("top-bottom") ||
                name.contains("上下") -> StereoMode.TOP_AND_DOWN
            name.contains("3d") -> StereoMode.SIDE_BY_SIDE
            else -> StereoMode.MONO
        }
        val effectiveStereo = if (stereo == StereoMode.MONO && width > 0 && height > 0) {
            val ratio = width.toFloat() / height.toFloat()
            when {
                ratio >= 3.2f -> StereoMode.SIDE_BY_SIDE
                // A full top-and-bottom 16:9 frame is 1920x2160 (0.889).
                // Do not classify ordinary 9:16 portrait video as 3D.
                ratio in 0.8f..0.92f -> StereoMode.TOP_AND_DOWN
                else -> StereoMode.MONO
            }
        } else {
            stereo
        }
        val projection = when {
            is360 -> ProjectionMode.VR360
            is180 -> ProjectionMode.VR180
            else -> ProjectionMode.FLAT
        }
        return when (projection) {
            ProjectionMode.VR360 -> when (effectiveStereo) {
                StereoMode.MONO -> VideoFormat.VR360_2D
                StereoMode.TOP_AND_DOWN -> VideoFormat.VR360_3D_TB
                else -> VideoFormat.VR360_3D
            }
            ProjectionMode.VR180 -> when (effectiveStereo) {
                StereoMode.MONO -> VideoFormat.VR180_2D
                StereoMode.TOP_AND_DOWN -> VideoFormat.VR180_3D_TB
                else -> VideoFormat.VR180_3D
            }
            ProjectionMode.FLAT -> when (effectiveStereo) {
                StereoMode.SIDE_BY_SIDE -> VideoFormat.SBS_3D
                StereoMode.TOP_AND_DOWN -> VideoFormat.TB_3D
                StereoMode.MULTIPLE_VIEW -> VideoFormat.MV_HEVC_3D
                StereoMode.MONO -> VideoFormat.MONO_2D
            }
        }
    }

    fun resolveVrProjection(fileName: String): VrProjectionType {
        val name = fileName.lowercase()
        return when {
            name.contains("mkx200") || name.contains("fisheye200") ||
                name.contains("fe200") || name.contains("200_f") -> VrProjectionType.FISHEYE_200
            name.contains("fisheye190") || name.contains("fe190") ||
                name.contains("190_f") -> VrProjectionType.FISHEYE_190
            name.contains("fisheye") || name.contains("rf52") ||
                name.contains("180x180_f") || name.contains("180_f") -> VrProjectionType.FISHEYE_180
            else -> VrProjectionType.ERP
        }
    }
}

/**
 * Fast zero-cost metadata detector that identifies anime/animation libraries
 * and releases so Smart 4K Super Resolution locks onto Anime4K from Frame 1
 * (while real-time GPU frame structure analysis handles anime movies placed
 * inside general Movie/TV libraries).
 */
object AnimeContentClassifier {
    private val ANIME_TOKENS = listOf(
        "番剧",
        "动漫",
        "动画",
        "国漫",
        "日漫",
        "新番",
        "anime",
        "animation",
        "cartoon",
        "vcb-studio",
        "sakurato",
        "ank-raws",
        "snow-raws",
        "hi10p",
    )
    private val ANIME_WORD_REGEX = Regex("(^|[^a-z0-9])(ova|oad|sp|bdrip.*10bit)([^a-z0-9]|$)")

    fun isLikelyAnime(
        ancestorName: String,
        ancestorCategory: String,
        title: String,
        fileName: String,
    ): Boolean {
        val combined = "$ancestorName $ancestorCategory $title $fileName".lowercase()
        if (ANIME_TOKENS.any { combined.contains(it) }) return true
        return ANIME_WORD_REGEX.containsMatchIn(fileName.lowercase())
    }
}

/**
 * Builds user-facing version choices (combining fnOS `video_streams` + `files`)
 * and video quality tiers (always defaulting to highest-quality Original / 原画).
 */
object MediaSourceCatalog {
    private val UNSUPPORTED_CONTAINERS = setOf("rmvb", "rm", "wmv", "asf", "vob", "iso")

    fun buildSourceOptions(
        videoTracks: List<VideoTrack>,
        files: List<StreamFileInfo>,
    ): List<MediaSourceOption> {
        val raw = if (videoTracks.isNotEmpty()) {
            videoTracks.mapIndexed { index, track ->
                val file = files.firstOrNull { it.guid.isNotBlank() && it.guid == track.mediaGuid }
                    ?: files.getOrNull(index)
                val fileName = file?.fileName?.takeIf { it.isNotBlank() }
                    ?: file?.path?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                    ?: track.title
                val baseLabel = formatSourceBaseLabel(track, fileName)
                MediaSourceOption(
                    index = index,
                    mediaGuid = track.mediaGuid.ifBlank { file?.guid.orEmpty() },
                    videoGuid = track.guid,
                    label = baseLabel,
                    resolutionType = track.resolutionType,
                    colorRangeType = track.colorRangeType,
                    codecName = track.codecName,
                    width = track.width,
                    height = track.height,
                    bitrate = track.bitrate,
                    dvProfile = track.dvProfile,
                    fileName = fileName,
                    filePath = file?.path.orEmpty().ifBlank { fileName },
                    fileSize = file?.size ?: 0L,
                    canPlay = file?.canPlay ?: true,
                    playError = file?.playError.orEmpty(),
                )
            }
        } else {
            files.mapIndexed { index, file ->
                val fileName = file.fileName.ifBlank { file.path.substringAfterLast('/') }
                val baseLabel = formatSourceBaseLabel(VideoTrack(guid = "", mediaGuid = file.guid), fileName)
                MediaSourceOption(
                    index = index,
                    mediaGuid = file.guid,
                    label = baseLabel,
                    fileName = fileName,
                    filePath = file.path.ifBlank { fileName },
                    fileSize = file.size,
                    canPlay = file.canPlay,
                    playError = file.playError,
                )
            }
        }

        val labelCounts = raw.groupingBy { it.label }.eachCount()
        return raw.map { option ->
            if ((labelCounts[option.label] ?: 0) <= 1) {
                option
            } else {
                val suffix = formatFileSize(option.fileSize).ifBlank {
                    option.fileName.substringAfterLast('.', "").uppercase().takeIf { it.isNotBlank() }
                        ?: "#${option.index + 1}"
                }
                option.copy(label = "${option.label} · $suffix")
            }
        }
    }

    /**
     * Picks the best default version when the user has not chosen a specific index:
     * prefers playable, supported containers (MKV/MP4 over RMVB/WMV), highest resolution,
     * probed metadata, and largest file size.
     */
    fun pickDefaultSourceIndex(options: List<MediaSourceOption>): Int {
        if (options.size <= 1) return 0
        return options.indices.maxWithOrNull(
            compareBy<Int> { options[it].canPlay }
                .thenBy { !isUnsupportedContainer(options[it].fileName) }
                .thenBy { resolutionRank(options[it]) }
                .thenBy { options[it].width > 0 && options[it].height > 0 }
                .thenBy { options[it].fileSize }
                .thenBy { options[it].bitrate }
                .thenByDescending { it },
        ) ?: 0
    }

    fun buildQualityOptions(
        videoTrack: VideoTrack,
        streamInfo: StreamInfo,
    ): List<PlaybackQualityOption> {
        val originalDetail = listOfNotNull(
            formatResolutionLabel(videoTrack.resolutionType, videoTrack.width, videoTrack.height)
                .takeIf { it.isNotBlank() },
            formatBitrate(videoTrack.bitrate).takeIf { it.isNotBlank() },
            "无损直出",
        ).joinToString(" · ")
        val original = PlaybackQualityOption(
            id = PlaybackQualityOption.ORIGINAL_ID,
            label = "原画",
            detail = originalDetail.ifBlank { "最高画质无损直出" },
            isOriginal = true,
            resolution = videoTrack.resolutionType,
            bitrate = videoTrack.bitrate,
        )

        val extras = mutableListOf<PlaybackQualityOption>()
        val seenKeys = mutableSetOf<String>()

        // Secondary cloud direct-link tiers (if server offers multiple direct resolutions).
        streamInfo.directLinks.drop(1).forEachIndexed { idx, link ->
            if (link.url.isBlank()) return@forEachIndexed
            val resLabel = normalizeQualityLabel(link.resolution)
            if (resLabel.isBlank() && link.bitrate <= 0L) return@forEachIndexed
            val key = "direct:${resLabel.lowercase()}:${link.bitrate}"
            if (!seenKeys.add(key)) return@forEachIndexed
            val label = resLabel.ifBlank { "清晰度 ${idx + 2}" }
            val detail = listOfNotNull(
                formatBitrate(link.bitrate).takeIf { it.isNotBlank() },
                "直连",
            ).joinToString(" · ")
            extras += PlaybackQualityOption(
                id = "direct_${link.resolution.lowercase()}_${link.bitrate}_$idx",
                label = label,
                detail = detail,
                isOriginal = false,
                resolution = link.resolution,
                bitrate = link.bitrate,
                directLinkUrl = link.url,
                isM3u8 = link.isM3u8,
            )
        }

        // Server transcode quality tiers from `/v/api/v1/stream` `qualities`.
        streamInfo.qualities.forEach { q ->
            if (q.resolution.isBlank() && q.bitrate <= 0L) return@forEach
            val resLabel = normalizeQualityLabel(q.resolution)
            if (resLabel.isBlank()) return@forEach
            val key = "tx:${resLabel.lowercase()}:${q.bitrate}"
            if (!seenKeys.add(key)) return@forEach
            val detail = listOfNotNull(
                formatBitrate(q.bitrate).takeIf { it.isNotBlank() },
                "转码",
            ).joinToString(" · ")
            extras += PlaybackQualityOption(
                id = "tx_${q.resolution.lowercase()}_${q.bitrate}",
                label = resLabel,
                detail = detail,
                isOriginal = false,
                resolution = q.resolution,
                bitrate = q.bitrate,
            )
        }

        val sortedExtras = extras.sortedWith(
            compareByDescending<PlaybackQualityOption> { qualityResolutionRank(it.resolution, it.label) }
                .thenByDescending { it.bitrate },
        )
        return listOf(original) + sortedExtras
    }

    private fun isUnsupportedContainer(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext.isNotBlank() && ext in UNSUPPORTED_CONTAINERS
    }

    private fun formatSourceBaseLabel(track: VideoTrack, fileName: String): String {
        val res = formatResolutionLabel(track.resolutionType, track.width, track.height)
            .ifBlank { inferResolutionFromFileName(fileName) }
        val range = when {
            track.dvProfile > 0 -> "DV"
            track.colorRangeType.isNotBlank() -> track.colorRangeType.uppercase()
            fileName.contains("dovi", ignoreCase = true) ||
                Regex("(^|[^a-z0-9])dv([^a-z0-9]|$)", RegexOption.IGNORE_CASE).containsMatchIn(fileName) -> "DV"
            fileName.contains("hdr", ignoreCase = true) -> "HDR"
            else -> ""
        }
        val combined = listOf(res, range).filter { it.isNotBlank() }.joinToString(" ")
        if (combined.isNotBlank()) return combined
        val ext = fileName.substringAfterLast('.', "").uppercase()
        return if (ext.isNotBlank() && ext.length <= 5) "$ext 版本" else "未知版本"
    }

    private fun formatResolutionLabel(resolutionType: String, width: Int, height: Int): String {
        val norm = normalizeQualityLabel(resolutionType)
        if (norm.isNotBlank()) return norm
        return when {
            width >= 7000 || height >= 3800 -> "8K"
            width >= 3600 || height >= 2000 -> "4K"
            width >= 2400 || height >= 1350 -> "2K"
            width >= 1800 || height >= 1000 -> "1080P"
            width >= 1200 || height >= 680 -> "720P"
            width >= 600 || height >= 420 -> "480P"
            width > 0 && height > 0 -> "${height}P"
            else -> ""
        }
    }

    private fun inferResolutionFromFileName(fileName: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.contains("4320p") || lower.contains("8k") -> "8K"
            lower.contains("2160p") || Regex("(^|[^a-z0-9])4k([^a-z0-9]|$)").containsMatchIn(lower) -> "4K"
            lower.contains("1440p") || Regex("(^|[^a-z0-9])2k([^a-z0-9]|$)").containsMatchIn(lower) -> "2K"
            lower.contains("1080p") || lower.contains("1080i") -> "1080P"
            lower.contains("720p") -> "720P"
            lower.contains("480p") -> "480P"
            else -> ""
        }
    }

    internal fun normalizeQualityLabel(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        val lower = trimmed.lowercase()
        return when {
            lower == "original" || lower == "原画" -> "原画"
            lower == "other" || lower == "其他" -> "其他"
            lower.contains("8k") || lower.contains("4320") -> "8K"
            lower.contains("4k") || lower.contains("2160") -> "4K"
            lower.contains("2k") || lower.contains("1440") -> "2K"
            lower.contains("1080") -> "1080P"
            lower.contains("720") -> "720P"
            lower.contains("480") -> "480P"
            lower.contains("360") -> "360P"
            else -> trimmed.uppercase()
        }
    }

    private fun resolutionRank(option: MediaSourceOption): Int {
        val res = formatResolutionLabel(option.resolutionType, option.width, option.height)
            .ifBlank { inferResolutionFromFileName(option.fileName) }
        return qualityResolutionRank(res, option.label)
    }

    private fun qualityResolutionRank(resolution: String, label: String): Int {
        val text = "$resolution $label".lowercase()
        return when {
            text.contains("8k") || text.contains("4320") -> 8000
            text.contains("4k") || text.contains("2160") -> 4000
            text.contains("2k") || text.contains("1440") -> 2000
            text.contains("1080") -> 1080
            text.contains("720") -> 720
            text.contains("480") -> 480
            text.contains("360") -> 360
            text.contains("其他") || text.contains("other") -> 100
            else -> 0
        }
    }
}

internal fun resolveTranscodeForcedSdr(
    hdrSource: Boolean,
    isDolbyVision: Boolean,
    isDolbyVisionProfile5: Boolean,
    isH264Hi10P: Boolean,
    dolbyVisionEnabled: Boolean,
    forceSdr: Boolean,
): Boolean = when {
    isDolbyVisionProfile5 || isH264Hi10P -> true
    !hdrSource -> false
    isDolbyVision -> !dolbyVisionEnabled
    else -> forceSdr
}

internal fun resolveAudioTracksForVersion(
    streamListAudio: List<AudioTrack>,
    streamInfoAudio: List<AudioTrack>,
    selectedMediaGuid: String,
): List<AudioTrack> {
    val versionFiltered = if (selectedMediaGuid.isNotBlank()) {
        streamListAudio.filter { it.mediaGuid.isBlank() || it.mediaGuid == selectedMediaGuid }
    } else {
        streamListAudio
    }
    return when {
        versionFiltered.size > streamInfoAudio.size -> versionFiltered
        streamInfoAudio.isNotEmpty() -> streamInfoAudio
        versionFiltered.isNotEmpty() -> versionFiltered
        else -> streamListAudio
    }
}

