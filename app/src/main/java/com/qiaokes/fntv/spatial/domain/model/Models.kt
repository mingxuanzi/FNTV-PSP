package com.qiaokes.fntv.spatial.domain.model

/**
 * Resolved stereoscopic packaging of the current stream.
 * The SDK only distinguishes MONO / SIDE_BY_SIDE / TOP_AND_DOWN / MULTIPLE_VIEW,
 * so projection (flat / 180 / 360) is kept as a separate axis.
 */
enum class StereoMode {
    MONO,
    SIDE_BY_SIDE,
    TOP_AND_DOWN,
    MULTIPLE_VIEW,
}

enum class ProjectionMode {
    FLAT,
    VR180,
    VR360,
}

/**
 * Lens / spherical mapping for VR180 playback.
 * Most standard VR180 streams use equirectangular (ERP), while many 8K cameras
 * and studios distribute equidistant fisheye (180° / 190° / MKX200).
 */
enum class VrProjectionType(val label: String, val fisheyeFovDegrees: Float = 0f) {
    ERP("等距柱状 180°"),
    FISHEYE_180("鱼眼 180°", 180f),
    FISHEYE_190("鱼眼 190°", 190f),
    FISHEYE_200("鱼眼 200° (MKX)", 200f),
    ;

    val isFisheye: Boolean get() = this != ERP
}

enum class DecoderMode {
    HARDWARE,
    SOFTWARE,
}

/** Native, top-down RGB input and single-channel output dimensions. */
enum class DepthModel(
    val label: String,
    val width: Int,
    val height: Int,
    val outputsDisparity: Boolean,
) {
    EDGEPAD("EdgePad", 512, 288, true),
    ZIPDEPTH("ZipDepth", 896, 512, true),
    DA3_SMALL("DA3 Small", 518, 518, false),
    ;

    companion object {
        val DEFAULT = EDGEPAD

        fun fromStored(value: String?): DepthModel =
            entries.firstOrNull { it.name == value } ?: DEFAULT
    }
}

/**
 * Curated, cinema-calibrated 2D-to-3D stereo depth presets for our V4 Hardware
 * Z-Buffered 3D Depth-Mesh renderer. Screen convergence sits at ~50–58% depth
 * so most of the scene recedes comfortably behind the window while foreground
 * subjects pop cleanly forward with zero window violation and zero jello.
 */
enum class Stereo3DLevel(
    val label: String,
    val maxShift: Float,
    val convergence: Float,
) {
    OFF("关闭", 0.0f, 0.56f),
    LIGHT("轻度", 0.0080f, 0.58f),
    STANDARD("标准", 0.0118f, 0.54f),
    STRONG("强烈", 0.0162f, 0.50f),
    ;

    val isEnabled: Boolean get() = this != OFF

    companion object {
        fun fromStored(value: String): Stereo3DLevel =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: STANDARD
    }
}

/**
 * Single-switch AI 4K Super Resolution powered by full-native-resolution Adreno 840 GPU
 * neural CNNs (FSRCNNX-8 2x GPU neural network + 4K detail composite; 0% NPU load).
 */
enum class SuperResolutionMode(
    val label: String,
    val description: String,
) {
    OFF("关闭", "原画点对点无损输出"),
    SMART("开启", "全分辨率 GPU 神经网络 2× 超分 + 4K 细节精修（满帧流畅、零涂抹）"),
    ;

    val isEnabled: Boolean get() = this != OFF

    companion object {
        fun fromStored(value: String): SuperResolutionMode = when (value.uppercase()) {
            "SMART", "CINEMA", "ANIME", "ON", "TRUE" -> SMART
            else -> OFF
        }
    }
}

/** Passive runtime classification reported by the Smart 4K SR engine. */
enum class SmartSrProfile(val label: String, val detail: String) {
    CINEMA("影院 4K", "FSRCNNX-8 全分辨率 2× GPU 神经网络超分 + 4K 影院精修"),
    ANIME("动漫 4K", "FSRCNNX-8 全分辨率 2× GPU 神经网络超分 + 动漫线稿精修"),
}

/**
 * User-selectable playback packaging. AUTO resolves from the file name and
 * stream dimensions in [VideoFormatResolver].
 */
enum class VideoFormat(
    val label: String,
    val stereo: StereoMode,
    val projection: ProjectionMode,
) {
    AUTO("自动识别", StereoMode.MONO, ProjectionMode.FLAT),
    MONO_2D("2D 平面", StereoMode.MONO, ProjectionMode.FLAT),
    SBS_3D("左右 3D", StereoMode.SIDE_BY_SIDE, ProjectionMode.FLAT),
    TB_3D("上下 3D", StereoMode.TOP_AND_DOWN, ProjectionMode.FLAT),
    MV_HEVC_3D("MV-HEVC 3D", StereoMode.MULTIPLE_VIEW, ProjectionMode.FLAT),
    VR180_2D("180° 全景", StereoMode.MONO, ProjectionMode.VR180),
    VR180_3D("180° 3D 左右", StereoMode.SIDE_BY_SIDE, ProjectionMode.VR180),
    VR180_3D_TB("180° 3D 上下", StereoMode.TOP_AND_DOWN, ProjectionMode.VR180),
    VR360_2D("360° 全景", StereoMode.MONO, ProjectionMode.VR360),
    VR360_3D("360° 3D 左右", StereoMode.SIDE_BY_SIDE, ProjectionMode.VR360),
    VR360_3D_TB("360° 3D 上下", StereoMode.TOP_AND_DOWN, ProjectionMode.VR360),
    ;

    val isStereo: Boolean get() = stereo != StereoMode.MONO
    val isImmersive: Boolean get() = projection != ProjectionMode.FLAT

    companion object {
        fun flatStereoOptions(): List<VideoFormat> = listOf(SBS_3D, TB_3D, MV_HEVC_3D)
    }
}

enum class MediaType {
    MOVIE,
    TV,
    SEASON,
    EPISODE,
    VIDEO,
    DIRECTORY,
    MEDIA_DB,
    UNKNOWN,
}

data class LoginHistoryItem(
    val domain: String,
    val account: String,
    val password: String,
    val accessCode: String = "",
    val useHttps: Boolean = false,
)

data class AccountConfig(
    val account: String,
    val domain: String,
    val token: String,
    val accessCode: String = "",
    val accessCookie: String = "",
    val useHttps: Boolean = false,
    val isFnConnect: Boolean = false,
    val displayName: String = "",
    val serverName: String = "",
    val isAdmin: Boolean = false,
)

data class PasswordChangeResult(
    val success: Boolean,
    val token: String = "",
    val message: String = "",
)

data class AccountProfile(
    val username: String = "",
    val nickname: String = "",
    val isAdmin: Boolean = false,
)

enum class FnConnectPreference(val label: String, val description: String) {
    AUTO("自动选择", "局域网优先，其次按公网直连、FN Connect 中继顺序尝试"),
    PUBLIC_FIRST("公网连接优先", "优先尝试公网 IP / DDNS 直连，再回退中继转发"),
    RELAY_FIRST("中继转发优先", "优先使用 FN Connect 中继转发，适合直连受限的网络"),
    ;

    companion object {
        fun fromStored(value: String?): FnConnectPreference =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: AUTO
    }
}

enum class AppThemeMode(val label: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色"),
    ;

    companion object {
        fun fromStored(value: String?): AppThemeMode =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: LIGHT
    }
}

data class MediaUserInfo(
    val guid: String = "",
    val username: String = "",
    val nickname: String = "",
    val isAdmin: Boolean = false,
    val isBanned: Boolean = false,
    val bannedUntil: Long = 0L,
    /** fnOS MediaPermission enum: 0 = None, 1 = Part, 2 = All. */
    val mediaPermission: Int = 2,
    val mediaDbGuids: List<String> = emptyList(),
    val mediaDbTitles: List<String> = emptyList(),
    val sourceName: String = "",
    val lastLoginTimeSec: Long = 0L,
) {
    val displayName: String get() = nickname.ifBlank { username }

    companion object {
        const val PERMISSION_NONE = 0
        const val PERMISSION_PART = 1
        const val PERMISSION_ALL = 2
    }
}

data class DefaultMediaPermission(
    val mediaPermission: Int = MediaUserInfo.PERMISSION_PART,
    val mediaDbGuids: List<String> = emptyList(),
)

data class TaskScheduleItem(
    val title: String,
    val description: String = "",
    val schedule: String = "",
    val enabled: Boolean? = null,
    val name: String = "",
    val type: String = "",
    val status: Int = 0,
    val interval: Int = 0,
    val totalCount: Int = 0,
    val finishedCount: Int = 0,
    val lastRunStartTimeMs: Long = 0L,
    val lastRunEndTimeMs: Long = 0L,
)

data class MediaLibrary(
    val guid: String,
    val title: String,
    val category: String = "",
    val poster: String = "",
    val count: Int = 0,
)

/** Full media-library record returned by the admin `/mdb/list` and `/mdb/:guid` endpoints. */
data class AdminMediaLibrary(
    val guid: String = "",
    val name: String = "",
    val category: String = "Movie",
    val dirList: List<String> = emptyList(),
    val language: String = "zh-CN",
    val includeAdult: Boolean = false,
    val autoScrapSubtitle: Boolean = true,
    val subtitleLanguage: String = "zh-CN",
    val preferLocalNfo: Boolean = true,
    val skipFileSize: Int = 0,
    val autoProgressThumb: Boolean = true,
    val viewType: Int = 0,
    val poster: String = "",
    val posters: List<String> = emptyList(),
    val posterType: Int = 0,
    val refreshDisabled: Boolean = false,
    val rawJson: String = "{}",
)

data class GpuInfo(
    val sequence: Int = 1,
    val model: String = "",
)

data class AuthorizedDir(
    val path: String,
    val storageType: Int = 0,
    val type: Int = 0,
    val comment: String = "",
)

data class MediaServerInfo(
    val guid: String = "",
    val name: String = "",
    val language: String = "zh-CN",
    val supportedLanguages: List<String> = listOf("zh-CN"),
    val defaultLanguage: String = "zh-CN",
    val gpuAcc: Boolean = true,
    val gpuPrefer: Int = 1,
    val cpuAllowDecoding: Boolean = true,
    val directLinkEnable: Boolean = true,
    val directLinkAllowedLevel: Int = 0,
    val fileMonitor: Boolean = true,
    val metaDir: String = "",
    val metaDirVolIndex: Int = 0,
    val cacheDir: String = "",
    val cacheVolIndex: Int = 0,
    val region: String = "",
    val rawJson: String = "{}",
)

data class MediaItem(
    val guid: String,
    val title: String,
    val tvTitle: String = "",
    val parentTitle: String = "",
    val parentGuid: String = "",
    val type: MediaType = MediaType.UNKNOWN,
    val poster: String = "",
    val stillPath: String = "",
    val overview: String = "",
    val voteAverage: String = "",
    val releaseDate: String = "",
    val isFavorite: Boolean = false,
    val watched: Boolean = false,
    val watchedTs: Int = 0,
    val durationSec: Int = 0,
    val seasonNumber: Int = 0,
    val episodeNumber: Int = 0,
    val numberOfSeasons: Int = 0,
    val numberOfEpisodes: Int = 0,
    val localNumberOfEpisodes: Int = 0,
    val localNumberOfSeasons: Int = 0,
    val ancestorGuid: String = "",
    val ancestorName: String = "",
    val ancestorCategory: String = "",
    val singleChildGuid: String = "",
    val fileName: String = "",
    val canPlay: Boolean = true,
    val playError: String = "",
    val resolutions: List<String> = emptyList(),
    val audioTypes: List<String> = emptyList(),
) {
    fun displaySubtitle(): String = when (type) {
        MediaType.EPISODE -> {
            val season = if (seasonNumber > 0) "第 $seasonNumber 季" else ""
            val episode = if (episodeNumber > 0) "第 $episodeNumber 集" else parentTitle
            listOf(tvTitle.ifBlank { title }, listOf(season, episode).filter { it.isNotBlank() }.joinToString(" · "))
                .filter { it.isNotBlank() }
                .joinToString("  ")
        }
        MediaType.TV -> if (localNumberOfEpisodes > 0) "$localNumberOfEpisodes 集" else "剧集"
        MediaType.SEASON -> if (localNumberOfEpisodes > 0) "$localNumberOfEpisodes 集" else "季"
        MediaType.MOVIE -> "电影"
        else -> ancestorName
    }
}

data class Episode(
    val guid: String,
    val title: String,
    val tvTitle: String = "",
    val parentGuid: String = "",
    val parentTitle: String = "",
    val seasonNumber: Int = 0,
    val episodeNumber: Int = 0,
    val poster: String = "",
    val durationSec: Int = 0,
    val watchedTs: Int = 0,
    val watched: Boolean = false,
    val overview: String = "",
)

data class Season(
    val guid: String,
    val title: String,
    val parentGuid: String = "",
    val seasonNumber: Int = 0,
    val episodeNumber: Int = 0,
    val localNumberOfEpisodes: Int = 0,
    val poster: String = "",
)

data class SubtitleTrack(
    val guid: String,
    val title: String,
    val language: String = "",
    val format: String = "srt",
    val isExternal: Boolean = false,
    val isBitmap: Boolean = false,
)

data class AudioTrack(
    val guid: String,
    val title: String,
    val language: String = "",
    val codecName: String = "",
    val channels: Int = 0,
    val isDefault: Boolean = false,
    val mediaGuid: String = "",
)

data class VideoTrack(
    val guid: String,
    val mediaGuid: String,
    val title: String = "",
    val codecName: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val resolutionType: String = "",
    val durationSec: Int = 0,
    val bitrate: Long = 0L,
    val rotation: Int = 0,
    val profile: String = "",
    val bitDepth: Int = 0,
    val colorRangeType: String = "",
    val colorTransfer: String = "",
    val colorPrimaries: String = "",
    val dvProfile: Int = 0,
    val wrapper: String = "",
)

data class StreamQuality(
    val resolution: String = "",
    val bitrate: Long = 0L,
    val isM3u8: Boolean = false,
    val progressive: Boolean = true,
)

data class StreamFileInfo(
    val guid: String,
    val path: String = "",
    val fileName: String = "",
    val size: Long = 0L,
    val canPlay: Boolean = true,
    val playError: String = "",
)

/**
 * Playable file/version entry for a movie or episode (e.g. multiple files grouped under
 * the same episode in fnOS), combining track metadata with file path and byte size.
 */
data class MediaSourceOption(
    val index: Int,
    val mediaGuid: String,
    val videoGuid: String = "",
    val label: String,
    val resolutionType: String = "",
    val colorRangeType: String = "",
    val codecName: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val bitrate: Long = 0L,
    val dvProfile: Int = 0,
    val fileName: String = "",
    val filePath: String = "",
    val fileSize: Long = 0L,
    val canPlay: Boolean = true,
    val playError: String = "",
)

/**
 * Video quality tier shown in the player's quality popup (defaults to [ORIGINAL]).
 */
data class PlaybackQualityOption(
    val id: String,
    val label: String,
    val detail: String = "",
    val isOriginal: Boolean = false,
    val resolution: String = "",
    val bitrate: Long = 0L,
    val directLinkUrl: String? = null,
    val isM3u8: Boolean = false,
) {
    companion object {
        const val ORIGINAL_ID = "original"
        val ORIGINAL = PlaybackQualityOption(
            id = ORIGINAL_ID,
            label = "原画",
            detail = "最高画质无损直出",
            isOriginal = true,
        )
    }
}

data class CloudStorageInfo(
    val type: Int = 0,
    val nickname: String = "",
    val valid: Boolean = false,
    val disabled: Boolean = false,
    val isVip: Boolean = false,
) {
    val isStrm: Boolean get() = type == TYPE_STRM
    val isQuark: Boolean get() = type == TYPE_QUARK
    val is115: Boolean get() = type == TYPE_115

    companion object {
        const val TYPE_BAIDU = 1
        const val TYPE_ALIYUN = 2
        const val TYPE_115 = 3
        const val TYPE_QUARK = 4
        const val TYPE_123 = 5
        const val TYPE_STRM = 9001
    }
}

data class DirectLink(
    val url: String,
    val resolution: String = "",
    val bitrate: Long = 0L,
    val isM3u8: Boolean = false,
    val expiredAt: Long = 0L,
)

data class StreamInfo(
    val videoStream: VideoTrack? = null,
    val audioStreams: List<AudioTrack> = emptyList(),
    val subtitleStreams: List<SubtitleTrack> = emptyList(),
    val fileStream: StreamFileInfo? = null,
    val cloudStorageInfo: CloudStorageInfo? = null,
    val cloudCookie: String = "",
    val userAgent: String = "",
    val responseHeaders: Map<String, String> = emptyMap(),
    val directLinks: List<DirectLink> = emptyList(),
    val qualities: List<StreamQuality> = emptyList(),
)

data class PlayInfo(
    val guid: String,
    val parentGuid: String = "",
    val grandGuid: String = "",
    val mediaGuid: String = "",
    val videoGuid: String = "",
    val audioGuid: String = "",
    val subtitleGuid: String = "",
    val tsSec: Int = 0,
    val durationSec: Int = 0,
    val type: MediaType = MediaType.UNKNOWN,
    val item: MediaItem? = null,
    val skipOpening: Int? = null,
    val skipEnding: Int? = null,
)

data class PlayListItem(
    val guid: String,
    val title: String,
    val tvTitle: String = "",
    val parentGuid: String = "",
    val type: MediaType = MediaType.UNKNOWN,
    val poster: String = "",
    val stillPath: String = "",
    val tsSec: Int = 0,
    val durationSec: Int = 0,
    val seasonNumber: Int = 0,
    val episodeNumber: Int = 0,
    val watched: Boolean = false,
    val watchedTs: Int = 0,
    val ancestorName: String = "",
    val overview: String = "",
)

data class ItemListPage(
    val total: Int = 0,
    val list: List<MediaItem> = emptyList(),
    val mdbName: String = "",
    val dir: String = "",
)

data class ResolvedPlayback(
    val item: PlayListItem,
    val playInfo: PlayInfo,
    val streamInfo: StreamInfo,
    val episodes: List<Episode>,
    val currentIndex: Int,
    val format: VideoFormat,
    val localProxyUrl: String,
    val subtitleCues: List<SubtitleCue> = emptyList(),
)

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

data class SearchResult(
    val items: List<MediaItem> = emptyList(),
)
