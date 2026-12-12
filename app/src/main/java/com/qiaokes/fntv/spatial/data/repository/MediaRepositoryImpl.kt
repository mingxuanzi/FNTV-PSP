package com.qiaokes.fntv.spatial.data.repository

import com.qiaokes.fntv.spatial.data.remote.JellyfinClient
import com.qiaokes.fntv.spatial.data.remote.acceptsPlaybackUrl
import com.qiaokes.fntv.spatial.domain.model.DecoderMode
import com.qiaokes.fntv.spatial.domain.model.Episode
import com.qiaokes.fntv.spatial.domain.model.ItemListPage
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
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class MediaRepositoryImpl(
    private val authRepository: AuthRepositoryImpl,
    private val debugBuild: Boolean,
    private val readDemoSubtitle: (String) -> String,
) : MediaRepository {
    private fun api(): JellyfinClient = authRepository.currentApi()
        ?: throw IllegalStateException("请先登录影视服务器。")

    override suspend fun continueWatching(): List<PlayListItem> = api().catalog.getPlayList()

    override suspend fun libraries(): List<MediaLibrary> = api().catalog.getMediaDbList()

    override suspend fun library(
        guid: String,
        page: Int,
        pageSize: Int,
        sortColumn: String,
        sortType: String,
        excludeGroupedVideo: Boolean,
        parentGuid: String,
    ): ItemListPage = api().catalog.getItemList(
        ancestorGuid = guid, page = page, pageSize = pageSize,
        sortColumn = sortColumn, sortType = sortType,
        excludeGroupedVideo = excludeGroupedVideo, parentGuid = parentGuid,
    )

    override suspend fun detail(guid: String): MediaItem? = api().catalog.getItemDetail(guid)

    override suspend fun seasons(tvGuid: String): List<Season> = api().catalog.getSeasonList(tvGuid)

    override suspend fun episodes(seasonGuid: String): List<Episode> = api().catalog.getEpisodeList(seasonGuid)

    override suspend fun search(query: String): List<MediaItem> = api().catalog.search(query)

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
        DemoLibrary.byId(itemGuid)?.let { return it.playback(autoSubtitle, subtitleGuid) }
        return api().playback.resolvePlayback(
            itemGuid = itemGuid, sourceIndex = sourceIndex, preferredFormat = preferredFormat,
            forceHevcToH264 = forceHevcToH264, forceSdr = forceSdr,
            subtitleGuid = subtitleGuid, audioGuid = audioGuid, decoderMode = decoderMode,
            dolbyVision = dolbyVision, autoSubtitle = autoSubtitle,
            forceCompatibleTranscode = forceCompatibleTranscode, startTimestampSec = startTimestampSec,
        )
    }

    override suspend fun loadEpisodesForPlayback(playInfo: PlayInfo): List<Episode> {
        if (DemoLibrary.byId(playInfo.guid) != null) return DemoLibrary.playlist
        if (playInfo.parentGuid.isBlank()) return emptyList()
        val catalog = authRepository.currentApi()?.catalog ?: return emptyList()
        // This optional prefetch runs after playback starts. A failed listing must not stop the movie.
        return try {
            when (playInfo.type) {
                MediaType.EPISODE -> catalog.getEpisodeList(playInfo.parentGuid)
                MediaType.VIDEO -> catalog.getItemList(
                    ancestorGuid = playInfo.parentGuid, pageSize = 500,
                    sortColumn = "sort_title", sortType = "ASC", includeFolders = false,
                ).list.filter { it.canPlay && it.type == MediaType.VIDEO }.map { item ->
                    Episode(
                        guid = item.guid, title = item.title, tvTitle = item.tvTitle,
                        parentGuid = item.parentGuid, seasonNumber = item.seasonNumber,
                        episodeNumber = item.episodeNumber, poster = item.poster,
                        durationSec = item.durationSec, watchedTs = item.watchedTs,
                        watched = item.watched, overview = item.overview,
                    )
                }.takeIf { rows -> rows.any { it.guid == playInfo.guid } }.orEmpty()
                else -> emptyList()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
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
    ): Boolean {
        if (DemoLibrary.byId(itemGuid) != null) return false
        return authRepository.currentApi()?.playback?.recordProgress(
            itemGuid, mediaGuid, videoGuid, audioGuid, subtitleGuid, positionSec, durationSec, speed,
        ) ?: false
    }

    // There is no standard Jellyfin route for writing a per-item opening/ending skip configuration.
    override suspend fun setSkip(itemGuid: String, skipStart: Int, skipEnd: Int): Boolean = false

    override suspend fun setFavorite(guid: String, favorite: Boolean): Boolean =
        api().catalog.setFavorite(guid, favorite)

    override suspend fun setWatched(guid: String, watched: Boolean): Boolean =
        api().catalog.setWatched(guid, watched)

    override suspend fun downloadSubtitle(guid: String): String? {
        DemoLibrary.bySubtitle(guid)?.let { return readDemoSubtitle("${it.asset}.srt") }
        return authRepository.currentApi()?.playback?.downloadSubtitle(guid)
    }

    override suspend fun fetchText(url: String, headers: Map<String, String>): String? {
        val client = authRepository.currentApi() ?: return null
        val resource = url.toHttpUrlOrNull() ?: return null
        if (!client.url("/Items").toHttpUrl().acceptsPlaybackUrl(resource)) return null
        return client.playlist(resource.toString())
    }

    override suspend fun releasePlayback(playLink: String) {
        authRepository.currentApi()?.playback?.releasePlayback(playLink)
    }

    override fun imageUrl(path: String): String = authRepository.currentApi()?.imageUrl(path).orEmpty()

    override fun imageHeaders(path: String): Map<String, String> {
        val client = authRepository.currentApi() ?: return emptyMap()
        // Only the current client's validated item-image routes may receive its credentials.
        return if (client.imageUrl(path) != null) client.headers() else emptyMap()
    }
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

