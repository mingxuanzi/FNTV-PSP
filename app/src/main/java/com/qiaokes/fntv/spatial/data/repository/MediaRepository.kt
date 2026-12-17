package com.qiaokes.fntv.spatial.data.repository

import com.qiaokes.fntv.spatial.domain.model.DecoderMode
import com.qiaokes.fntv.spatial.domain.model.Episode
import com.qiaokes.fntv.spatial.domain.model.ItemListPage
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaLibrary
import com.qiaokes.fntv.spatial.domain.model.MediaSourceOption
import com.qiaokes.fntv.spatial.domain.model.PlayInfo
import com.qiaokes.fntv.spatial.domain.model.PlayListItem
import com.qiaokes.fntv.spatial.domain.model.PlaybackQualityOption
import com.qiaokes.fntv.spatial.domain.model.Season
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.domain.model.VrProjectionType

interface MediaRepository {
    suspend fun continueWatching(): List<PlayListItem>
    suspend fun libraries(): List<MediaLibrary>
    suspend fun library(
        guid: String,
        page: Int,
        pageSize: Int = 60,
        sortColumn: String = "create_time",
        sortType: String = "DESC",
        excludeGroupedVideo: Boolean = true,
        parentGuid: String = "",
    ): ItemListPage

    suspend fun detail(guid: String): MediaItem?
    suspend fun streamSources(itemGuid: String): List<MediaSourceOption>
    suspend fun seasons(tvGuid: String): List<Season>
    suspend fun episodes(seasonGuid: String): List<Episode>
    suspend fun loadEpisodesForPlayback(playInfo: PlayInfo): List<Episode>
    suspend fun search(query: String): List<MediaItem>
    suspend fun resolvePlayback(
        itemGuid: String,
        sourceIndex: Int = -1,
        preferredFormat: VideoFormat,
        forceHevcToH264: Boolean = false,
        forceSdr: Boolean = true,
        subtitleGuid: String = "",
        audioGuid: String = "",
        decoderMode: DecoderMode = DecoderMode.HARDWARE,
        dolbyVision: Boolean = false,
        autoSubtitle: Boolean = true,
        forceCompatibleTranscode: Boolean = false,
        startTimestampSec: Int = 0,
        useNasLocal: Boolean = false,
        preferredQuality: PlaybackQualityOption? = null,
    ): PlaybackPlan

    suspend fun recordProgress(
        itemGuid: String,
        mediaGuid: String,
        videoGuid: String,
        audioGuid: String,
        subtitleGuid: String,
        positionSec: Int,
        durationSec: Int,
        speed: Float,
        playLink: String? = null,
        resolution: String = "",
        bitrate: Long = 0L,
    ): Boolean

    suspend fun setSkip(itemGuid: String, skipStart: Int, skipEnd: Int): Boolean
    suspend fun setFavorite(guid: String, favorite: Boolean): Boolean
    suspend fun setWatched(guid: String, watched: Boolean): Boolean
    suspend fun downloadSubtitle(guid: String): String?
    suspend fun fetchText(url: String, headers: Map<String, String>): String?
    suspend fun releasePlayback(playLink: String)
    fun imageUrl(path: String): String
    fun imageHeaders(path: String): Map<String, String>
}

data class PlaybackPlan(
    val itemGuid: String,
    val playInfo: com.qiaokes.fntv.spatial.domain.model.PlayInfo,
    val videoTracks: List<com.qiaokes.fntv.spatial.domain.model.VideoTrack>,
    val audioTracks: List<com.qiaokes.fntv.spatial.domain.model.AudioTrack>,
    val subtitleTracks: List<com.qiaokes.fntv.spatial.domain.model.SubtitleTrack>,
    val streamInfo: com.qiaokes.fntv.spatial.domain.model.StreamInfo,
    val target: com.qiaokes.fntv.spatial.data.remote.StreamTarget,
    val fallbackTarget: com.qiaokes.fntv.spatial.data.remote.StreamTarget? = null,
    val episodes: List<Episode>,
    val currentIndex: Int,
    val format: VideoFormat,
    val sourceIndex: Int,
    val title: String,
    val subtitle: String,
    val startPositionSec: Int,
    val durationSec: Int,
    val skipStartSec: Int?,
    val skipEndSec: Int?,
    val playLink: String? = null,
    val selectedSubtitleGuid: String = "",
    val selectedAudioGuid: String = "",
    val isTranscoding: Boolean = false,
    val transcodeResolution: String = "",
    val transcodeBitrate: Long = 0L,
    val isAnimeContentHint: Boolean = false,
    val vrProjection: VrProjectionType = VrProjectionType.ERP,
    val sourceOptions: List<MediaSourceOption> = emptyList(),
    val qualityOptions: List<PlaybackQualityOption> = listOf(PlaybackQualityOption.ORIGINAL),
    val selectedQualityId: String = PlaybackQualityOption.ORIGINAL_ID,
    val contentLength: Long = -1L,
) {
    val isDemo: Boolean get() = target.url.startsWith("asset:///demo/") && DemoLibrary.byId(itemGuid)?.uri == target.url
}

