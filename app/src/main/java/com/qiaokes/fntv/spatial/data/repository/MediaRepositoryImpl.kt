package com.qiaokes.fntv.spatial.data.repository

import android.util.Log
import com.qiaokes.fntv.spatial.data.remote.FntvApi
import com.qiaokes.fntv.spatial.domain.model.Episode
import com.qiaokes.fntv.spatial.domain.model.ItemListPage
import com.qiaokes.fntv.spatial.domain.model.DecoderMode
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaLibrary
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.domain.model.PlayInfo
import com.qiaokes.fntv.spatial.domain.model.PlayListItem
import com.qiaokes.fntv.spatial.domain.model.ProjectionMode
import com.qiaokes.fntv.spatial.domain.model.Season
import com.qiaokes.fntv.spatial.domain.model.StereoMode
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.domain.model.VrProjectionType
import com.qiaokes.fntv.spatial.platform.DeviceCodecCapabilities

class MediaRepositoryImpl(
    private val authRepository: AuthRepositoryImpl,
    private val debugBuild: Boolean,
    private val demoEnabled: () -> Boolean = { false },
    private val readDemoSubtitle: (String) -> String,
) : MediaRepository {
    private companion object {
        const val TAG = "MediaRepository"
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
    ): PlaybackPlan {
        if (debugBuild && authRepository.currentAccount() != null) {
            DemoLibrary.byId(itemGuid)?.let { return it.playback(autoSubtitle, subtitleGuid) }
        }
        val api = api()
        val account = authRepository.currentAccount() ?: throw IllegalStateException("尚未登录")
        val playInfo = api.getPlayInfo(itemGuid)
            ?: throw IllegalStateException("无法获取播放信息")
        val streamList = api.getStreamList(playInfo.guid.ifBlank { itemGuid })
        val videoTracks = streamList.videoStreams
        if (videoTracks.isEmpty()) {
            throw IllegalStateException("该媒体没有可播放的视频流")
        }
        val selectedIndex = sourceIndex.coerceIn(0, videoTracks.lastIndex)
        val selected = videoTracks[selectedIndex]
        val streamInfo = api.getStream(selected.mediaGuid, account.account)
            ?: throw IllegalStateException("无法获取媒体流地址")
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
        val (directTarget, directFallback) = api.makeStreamTargets(
            mediaGuid = selected.mediaGuid,
            stream = streamInfo,
            files = streamList.files,
            useNasLocal = false,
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

        val resolvedAudioTracks = streamList.audioStreams.ifEmpty { streamInfo.audioStreams }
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
        val needsCompatibleStream = forceCompatibleTranscode ||
            isH264Hi10P ||
            // Software mode must never force HDR/DV/HEVC 10-bit through the
            // NAS transcoder: ExoPlayer still uses hardware HEVC for these.
            (decoderMode == DecoderMode.SOFTWARE && !hdrSource && !isHevc) ||
            (forceHevcToH264 && isHevc) ||
            exceedsHardwareDecoder ||
            (isDolbyVisionProfile5 && !dolbyVision) ||
            needsBitmapBurnIn

        Log.i(
            "FntvPlayer",
            "stream policy direct=${!needsCompatibleStream} video=${selected.width}x${selected.height} " +
                "codec=${selected.codecName} profile=${selected.profile} bit=${selected.bitDepth} " +
                "bps=${selected.bitrate} range=${selected.colorRangeType} " +
                "transfer=${selected.colorTransfer} dv=${selected.dvProfile} hdr=$hdrSource hi10p=$isH264Hi10P " +
                "forced=$forceCompatibleTranscode sw=${decoderMode == DecoderMode.SOFTWARE} " +
                "forceH264=$forceHevcToH264 exceedsHw=$exceedsHardwareDecoder " +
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
            val requestedResolution = quality?.resolution.orEmpty()
                .ifBlank { if (want4k) "4k" else "1080" }
            val requestedBitrate = when {
                mustForceReencode && isH264 && selected.bitrate > 0L &&
                    (quality == null || quality.bitrate >= selected.bitrate) ->
                    (selected.bitrate * 75L / 100L).coerceIn(2_500_000L, 6_000_000L)
                else -> quality?.bitrate ?: 0L
            }
            val audio = selectedAudio
            val playLink = runCatching {
                api.requestPlayLink(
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
                    forcedSdr = if (isDolbyVisionProfile5 || isH264Hi10P) true else if (isDolbyVision) !dolbyVision else forceSdr,
                )
            }.onFailure { Log.w("FntvPlayer", "transcode request failed", it) }.getOrNull()
            if (!playLink.isNullOrBlank()) {
                compatiblePlayLink = playLink
                isTranscoding = true
                transcodeResolution = requestedResolution
                transcodeBitrate = requestedBitrate
                val freshHeaders = LinkedHashMap(directTarget.headers)
                val cookie = api.buildCookieHeader()
                if (cookie.isNotBlank()) freshHeaders["Cookie"] = cookie
                freshHeaders["Referer"] = "${api.normalizedBaseUrl}/v/"
                target = directTarget.copy(
                    url = api.absoluteUrl(playLink),
                    headers = freshHeaders,
                )
                fallbackTarget = directTarget
                Log.i(
                    "FntvPlayer",
                    "compatible transcode resolution=$requestedResolution bitrate=$requestedBitrate (hi10p=$isH264Hi10P)",
                )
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
            "tracks video=${videoTracks.size} audio=${streamList.audioStreams.ifEmpty { streamInfo.audioStreams }.size} " +
                "subtitle=${resolvedSubtitles.size} requested=$subtitleGuid effective=$preferredSubtitleGuid " +
                "playInfoSub=${playInfo.subtitleGuid} " +
                "subs=" + resolvedSubtitles.joinToString("|") {
                    "${it.guid.take(8)}:${it.title}:${it.format}:${if (it.isExternal) "ext" else "embedded"}:${if (it.isBitmap) "bitmap" else "text"}"
                },
        )
        return PlaybackPlan(
            itemGuid = playInfo.guid.ifBlank { itemGuid },
            playInfo = playInfo,
            videoTracks = videoTracks,
            audioTracks = streamList.audioStreams.ifEmpty { streamInfo.audioStreams },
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

