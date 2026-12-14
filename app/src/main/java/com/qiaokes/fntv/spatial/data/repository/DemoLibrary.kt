package com.qiaokes.fntv.spatial.data.repository

import com.qiaokes.fntv.spatial.data.remote.StreamTarget
import com.qiaokes.fntv.spatial.domain.model.AudioTrack
import com.qiaokes.fntv.spatial.domain.model.Episode
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.domain.model.PlayInfo
import com.qiaokes.fntv.spatial.domain.model.StreamFileInfo
import com.qiaokes.fntv.spatial.domain.model.StreamInfo
import com.qiaokes.fntv.spatial.domain.model.SubtitleTrack
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.domain.model.VideoTrack

/** Only entries declared here may select packaged content. No path comes from user input. */
internal object DemoLibrary {
    val films = listOf(
        Film("dusk_2D", "暮色航线", "平面电影", VideoFormat.MONO_2D, 1920, 1080),
        Film("orbit_SBS", "星环漫游", "左右立体", VideoFormat.SBS_3D, 3072, 864),
        Film("azure_VR180_LR", "冰蓝星海", "半球立体", VideoFormat.VR180_3D, 3072, 1536),
        Film("cosmos_VR360", "群星环绕", "全景环视", VideoFormat.VR360_2D, 3072, 1536),
    )

    val playlist = films.map { Episode(guid = it.id, title = it.title, durationSec = it.seconds) }

    fun byId(id: String) = films.firstOrNull { it.id == id }
    fun bySubtitle(id: String) = films.firstOrNull { it.subtitleId == id }

    data class Film(
        val stem: String,
        val title: String,
        val description: String,
        val format: VideoFormat,
        val width: Int,
        val height: Int,
        val seconds: Int = 24,
    ) {
        val id = "demo:$stem"
        val subtitleId = "$id:srt"
        val asset = "demo/$stem"
        val uri = "asset:///$asset.mp4"

        fun playback(autoSubtitle: Boolean, subtitleGuid: String): PlaybackPlan {
            val fileName = "$stem.mp4"
            val selected = if (subtitleGuid == subtitleId || autoSubtitle && subtitleGuid.isBlank()) subtitleId else ""
            val video = VideoTrack(
                guid = "$id:video", mediaGuid = id, title = title, codecName = "h264",
                width = width, height = height, resolutionType = "${height}p", durationSec = seconds,
                profile = "High", bitDepth = 8, wrapper = "mp4",
            )
            val audio = AudioTrack("$id:audio", "原创配乐", codecName = "aac", channels = 2, isDefault = true)
            val captions = SubtitleTrack(subtitleId, "中英双语", language = "zh", isExternal = true)
            val item = MediaItem(
                guid = id, title = title, type = MediaType.VIDEO, fileName = fileName,
                durationSec = seconds, ancestorName = "原创样片",
            )
            val info = PlayInfo(
                guid = id, mediaGuid = id, videoGuid = video.guid, audioGuid = audio.guid,
                subtitleGuid = selected, durationSec = seconds, type = item.type, item = item,
            )
            val stream = StreamInfo(
                videoStream = video, audioStreams = listOf(audio), subtitleStreams = listOf(captions),
                fileStream = StreamFileInfo(guid = id, path = uri, fileName = fileName),
            )
            return PlaybackPlan(
                itemGuid = id, playInfo = info, videoTracks = listOf(video),
                audioTracks = stream.audioStreams, subtitleTracks = stream.subtitleStreams, streamInfo = stream,
                target = StreamTarget(uri, emptyMap(), isCloudDirect = false, cloudType = 0, fileName = fileName),
                episodes = playlist, currentIndex = films.indexOf(this), format = format, sourceIndex = 0,
                title = title, subtitle = "原创样片 · ${format.label}", startPositionSec = 0, durationSec = seconds,
                skipStartSec = null, skipEndSec = null, selectedSubtitleGuid = selected, selectedAudioGuid = audio.guid,
                sourceOptions = MediaSourceCatalog.buildSourceOptions(listOf(video), listOfNotNull(stream.fileStream)),
                qualityOptions = MediaSourceCatalog.buildQualityOptions(video, stream),
            )
        }
    }
}
