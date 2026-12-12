package com.qiaokes.fntv.spatial.data.remote

import com.qiaokes.fntv.spatial.data.repository.PlaybackPlan
import com.qiaokes.fntv.spatial.data.repository.VideoFormatResolver
import com.qiaokes.fntv.spatial.domain.model.AudioTrack
import com.qiaokes.fntv.spatial.domain.model.DecoderMode
import com.qiaokes.fntv.spatial.domain.model.Episode
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.domain.model.PlayInfo
import com.qiaokes.fntv.spatial.domain.model.StreamFileInfo
import com.qiaokes.fntv.spatial.domain.model.StreamInfo
import com.qiaokes.fntv.spatial.domain.model.SubtitleTrack
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.domain.model.VideoTrack
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Jellyfin direct play. Only the authenticated client constructs URLs and headers. */
internal class JellyfinPlayback(private val client: JellyfinClient) {
    // Some servers support only one shape of the playback/subtitle endpoints.
    // Never retry an authorization failure against another endpoint.
    private suspend fun <T> optionalEndpoint(request: suspend () -> T): T? = try {
        request()
    } catch (error: JellyfinHttpException) {
        if (error.code !in setOf(404, 405, 501)) throw error
        null
    }

    @Suppress("UNUSED_PARAMETER") // Decoder and color settings are applied by the player, not the server.
    suspend fun resolvePlayback(
        itemGuid: String,
        sourceIndex: Int,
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
    ): PlaybackPlan {
        val itemId = checkedId(itemGuid)
        val userId = checkedId(client.userId)
        if (forceCompatibleTranscode) {
            throw IOException("当前连接仅支持原文件播放。请更换片源或尝试其他解码方式。")
        }
        val user = mapOf("UserId" to userId)
        val detail = optionalEndpoint { client.get("Users/$userId/Items/$itemId") }
            ?: client.get("/Items/$itemId", user)
        val item = client.catalog.parseItem(detail)
        if (item.guid != itemId || !item.canPlay || detail.string("PlayAccess").equals("None", true)) {
            throw IOException("该账号无法播放此影片。")
        }
        val route = "/Items/$itemId/PlaybackInfo"
        val options = JSONObject().put("UserId", userId)
            .put("StartTimeTicks", ticks(startTimestampSec))
            .put("EnableDirectPlay", true).put("EnableDirectStream", true)
            .put("EnableTranscoding", false)
        val info = optionalEndpoint { client.post(route, options, user) }
            ?: optionalEndpoint { client.get(route, user) }
        if (info?.string("ErrorCode").orEmpty().isNotEmpty()) {
            throw IOException("服务器没有提供可直接播放的片源。")
        }

        val originals = detail.objects("MediaSources")
        val sources = info?.objects("MediaSources").orEmpty().ifEmpty { originals }.ifEmpty {
            // Older compatible servers may expose stream metadata on the item itself.
            if (detail.objects("MediaStreams").isEmpty()) throw IOException("未找到影片的媒体信息。")
            listOf(detail)
        }
        val selected = sourceIndex.coerceIn(sources.indices)
        val playKey = "jf-play:${UUID.randomUUID()}"
        val tracks = sources.mapIndexed { index, media ->
            val id = checkedId(media.string("Id").ifBlank { itemId })
            val original = originals.firstOrNull { it.string("Id") == id }
            val streams = media.objects("MediaStreams").ifEmpty {
                original?.objects("MediaStreams").orEmpty()
            }.ifEmpty { if (sources.size == 1) detail.objects("MediaStreams") else emptyList() }
            val video = streams.firstOrNull { it.isType("Video") && !it.optBoolean("IsExternal") }
                ?: JSONObject()
            val width = video.optInt("Width")
            val height = video.optInt("Height")
            val duration = seconds(media.optLong("RunTimeTicks")).takeIf { it > 0 }
                ?: seconds(detail.optLong("RunTimeTicks")).takeIf { it > 0 } ?: item.durationSec
            val file = listOf(media.string("Path"), original?.string("Path"), item.fileName, detail.string("Path"), media.string("Name"))
                .filterNotNull().firstNotNullOfOrNull(::fileName) ?: item.title
            val track = VideoTrack(
                guid = if (index == selected) playKey else "jf-video:$index", mediaGuid = id,
                title = fileName(media.string("Name")) ?: file,
                codecName = video.string("Codec"), width = width, height = height,
                resolutionType = if (height > 0) "${height}p" else "",
                durationSec = duration, bitrate = video.optLong("BitRate", media.optLong("Bitrate")),
                profile = video.string("Profile"), bitDepth = video.optInt("BitDepth"),
                colorRangeType = video.string("VideoRangeType").ifBlank { video.string("VideoRange") },
                colorTransfer = video.string("ColorTransfer"), colorPrimaries = video.string("ColorPrimaries"),
                dvProfile = video.optInt("DvProfile"), wrapper = media.string("Container"),
            )
            Source(media, streams, track, file)
        }
        val (source, streams, video, file) = tracks[selected]
        if (source.optBoolean("RequiresOpening") ||
            (!source.optBoolean("SupportsDirectPlay", true) && !source.optBoolean("SupportsDirectStream", true))
        ) throw IOException("此片源不支持直接播放，请选择其他片源。")
        val mediaId = video.mediaGuid
        val audio = streams.filter { it.isType("Audio") && !it.optBoolean("IsExternal") }.mapNotNull { stream ->
            val index = stream.index() ?: return@mapNotNull null
            AudioTrack(
                guid = "jf-audio:$index", title = stream.label("音轨", index),
                language = stream.string("Language"), codecName = stream.string("Codec"),
                channels = stream.optInt("Channels"), isDefault = stream.optBoolean("IsDefault"),
            )
        }
        val selectedAudio = audio.firstOrNull { it.guid == audioGuid }
            ?: audio.firstOrNull { it.guid == "jf-audio:${source.optInt("DefaultAudioStreamIndex", -1)}" }
            ?: audio.firstOrNull { it.isDefault } ?: audio.firstOrNull()
        val subtitles = streams.filter { it.isType("Subtitle") }.mapNotNull { stream ->
            val index = stream.index() ?: return@mapNotNull null
            val codec = stream.string("Codec").lowercase()
            val bitmap = codec in BITMAP_CODECS || !stream.optBoolean("IsTextSubtitleStream", true)
            SubtitleTrack(
                guid = "jf-sub:$itemId:$mediaId:${if (bitmap) "image" else "text"}:$index",
                title = stream.label("字幕", index), language = stream.string("Language"),
                format = codec.ifBlank { "vtt" }, isExternal = stream.optBoolean("IsExternal"), isBitmap = bitmap,
            )
        }
        val defaultSubtitle = source.optInt("DefaultSubtitleStreamIndex", -1)
        val selectedSubtitle = subtitles.firstOrNull { it.guid == subtitleGuid } ?: if (autoSubtitle) {
            subtitles.firstOrNull { it.guid.endsWith(":$defaultSubtitle") }
                ?: subtitles.firstOrNull { !it.isBitmap }
        } else null
        val start = item.watchedTs.coerceAtLeast(0)
        val season = detail.string("SeasonId").ifBlank { item.parentGuid }.takeIf(ID::matches).orEmpty()
        val playInfo = PlayInfo(
            guid = itemId, parentGuid = season, grandGuid = detail.string("SeriesId").takeIf(ID::matches).orEmpty(),
            mediaGuid = mediaId, videoGuid = playKey, audioGuid = selectedAudio?.guid.orEmpty(),
            subtitleGuid = selectedSubtitle?.guid.orEmpty(), durationSec = video.durationSec,
            tsSec = start, type = item.type, item = item,
        )
        val query = mapOf("Static" to "true", "MediaSourceId" to mediaId)
        // Never forward a server-supplied path, stream URL, or delivery URL to the player.
        val target = StreamTarget(client.url("/Videos/$itemId/stream", query), client.headers(), false, 0, file)
        val episode = Episode(
            guid = itemId, title = item.title, tvTitle = item.tvTitle, parentGuid = season,
            seasonNumber = item.seasonNumber, episodeNumber = item.episodeNumber,
            durationSec = video.durationSec, watchedTs = start,
        )
        val layout = source.string("Video3DFormat").ifBlank { detail.string("Video3DFormat") }
        val detectionName = when (layout.lowercase()) {
            "halfsidebyside", "fullsidebyside" -> "${file}_SBS"
            "halftopandbottom", "fulltopandbottom" -> "${file}_TB"
            else -> file
        }
        val plan = PlaybackPlan(
            itemGuid = itemId, playInfo = playInfo, videoTracks = tracks.map { it.video },
            audioTracks = audio, subtitleTracks = subtitles,
            streamInfo = StreamInfo(
                videoStream = video, audioStreams = audio, subtitleStreams = subtitles,
                fileStream = StreamFileInfo(mediaId, fileName = file, size = source.optLong("Size")),
            ),
            target = target, episodes = listOf(episode), currentIndex = 0,
            format = VideoFormatResolver.resolve(preferredFormat, detectionName, video.width, video.height, video.codecName),
            sourceIndex = selected, title = item.title.ifBlank { file },
            subtitle = if (item.type == MediaType.EPISODE) item.displaySubtitle() else item.ancestorName,
            startPositionSec = start, durationSec = video.durationSec, skipStartSec = null, skipEndSec = null,
            playLink = playKey, selectedAudioGuid = playInfo.audioGuid, selectedSubtitleGuid = playInfo.subtitleGuid,
            vrProjection = VideoFormatResolver.resolveVrProjection(file),
        )
        val session = info?.string("PlaySessionId")?.takeIf(ID::matches)
        synchronized(reports) {
            // Cancellation between preparing and opening an item must not grow this map without bound.
            if (reports.size >= 16) reports.remove(reports.keys.first())
            reports[playKey] = Report(itemId, mediaId, session)
        }
        return plan
    }

    suspend fun downloadSubtitle(guid: String): String? {
        // Bitmap tracks stay in Media3, preserving their original placement and palette.
        val (item, media, index) = TEXT_ID.matchEntire(guid)?.destructured ?: return null
        val base = "/Videos/$item/$media/Subtitles/$index"
        return optionalEndpoint { client.text("$base/Stream.vtt") }
            ?: optionalEndpoint { client.text("$base/0/Stream.vtt") }
            ?: optionalEndpoint { client.text("$base/Stream.srt") }
    }

    suspend fun recordProgress(
        itemGuid: String,
        mediaGuid: String,
        videoGuid: String,
        audioGuid: String,
        subtitleGuid: String,
        positionSec: Int,
        durationSec: Int,
        speed: Float,
    ): Boolean {
        val report = synchronized(reports) { reports[videoGuid] } ?: return false
        if (report.item != itemGuid || report.media != mediaGuid) return false
        return report.lock.withLock {
            if (report.closed) return@withLock false
            val position = if (durationSec > 0) positionSec.coerceAtMost(durationSec) else positionSec
            report.position = ticks(position)
            val audio = audioGuid.takeIf { it.startsWith("jf-audio:") }?.substringAfter(':')?.toIntOrNull()
            val subtitle = subtitleGuid.takeIf { it.startsWith("jf-sub:$itemGuid:$mediaGuid:") }
                ?.substringAfterLast(':')?.toIntOrNull() ?: -1
            val body = report.body()
                .put("PlayMethod", "DirectPlay").put("CanSeek", true)
                .put("PlaybackRate", speed.takeIf { it.isFinite() && it > 0 }?.toDouble() ?: 1.0)
                .put("SubtitleStreamIndex", subtitle)
            if (audio != null && audio >= 0) body.put("AudioStreamIndex", audio)
            // A request for metadata alone must not create a viewing-history entry.
            if (!report.started) {
                optionalEndpoint { client.post("/Sessions/Playing", body) }
                report.started = true
            }
            client.post("/Sessions/Playing/Progress", body)
            true
        }
    }

    suspend fun releasePlayback(playLink: String) {
        val report = synchronized(reports) { reports.remove(playLink) } ?: return
        report.lock.withLock {
            report.closed = true
            if (report.started) client.post("/Sessions/Playing/Stopped", report.body())
        }
    }

    private val reports = linkedMapOf<String, Report>()

    private class Report(val item: String, val media: String, val session: String?) {
        val lock = Mutex()
        var position = 0L
        var started = false
        var closed = false
        fun body() = JSONObject().put("ItemId", item).put("MediaSourceId", media)
            .put("PositionTicks", position).apply { if (session != null) put("PlaySessionId", session) }
    }

    private data class Source(
        val metadata: JSONObject, val streams: List<JSONObject>, val video: VideoTrack, val file: String,
    )

    private companion object {
        const val TICKS = 10_000_000L
        val ID = Regex("[A-Za-z0-9_-]{1,128}")
        val TEXT_ID = Regex("jf-sub:($ID):($ID):text:([0-9]{1,6})")
        val BITMAP_CODECS = setOf("pgs", "pgssub", "hdmv_pgs_subtitle", "dvdsub", "dvd_subtitle", "dvbsub", "vobsub")
        fun checkedId(value: String) = value.also { require(ID.matches(it)) { "媒体或账号标识无效。" } }
        fun ticks(sec: Int) = sec.coerceAtLeast(0) * TICKS
        fun seconds(ticks: Long) = (ticks / TICKS).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        fun JSONObject.string(key: String) = if (isNull(key)) "" else optString(key).trim()
        fun JSONObject.objects(key: String): List<JSONObject> {
            val list = optJSONArray(key) ?: return emptyList()
            return (0 until list.length()).mapNotNull { list.optJSONObject(it) }
        }
        fun JSONObject.isType(type: String) = string("Type").equals(type, ignoreCase = true)
        fun JSONObject.index() = optInt("Index", -1).takeIf { it in 0..999999 }
        fun JSONObject.label(kind: String, index: Int) = string("DisplayTitle").ifBlank {
            string("Title").ifBlank { string("Language").ifBlank { "$kind ${index + 1}" } }
        }
        fun fileName(value: String): String? = value.takeUnless { "://" in it }
            ?.substringBefore('?')?.substringBefore('#')?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() }
    }
}
