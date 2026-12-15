package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.data.repository.MediaSourceCatalog
import com.qiaokes.fntv.spatial.data.repository.resolveAudioTracksForVersion
import com.qiaokes.fntv.spatial.domain.model.AudioTrack
import com.qiaokes.fntv.spatial.domain.model.DirectLink
import com.qiaokes.fntv.spatial.domain.model.PlaybackQualityOption
import com.qiaokes.fntv.spatial.domain.model.StreamFileInfo
import com.qiaokes.fntv.spatial.domain.model.StreamInfo
import com.qiaokes.fntv.spatial.domain.model.StreamQuality
import com.qiaokes.fntv.spatial.domain.model.VideoTrack
import com.qiaokes.fntv.spatial.ui.player.formatAudioTrackLabel
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.formatAudioCodecLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSourceCatalogTest {

    @Test
    fun buildSourceOptionsMatchesFilesDisambiguatesLabelsAndPrefers4kMkvOverRmvb() {
        val tracks = listOf(
            VideoTrack(guid = "v0", mediaGuid = "m0", resolutionType = "other", colorRangeType = "SDR"),
            VideoTrack(guid = "v1", mediaGuid = "m1"),
            VideoTrack(guid = "v2", mediaGuid = "m2"),
        )
        val files = listOf(
            StreamFileInfo(
                guid = "m0",
                path = "/cloud/sample-show/01.rmvb",
                fileName = "01.rmvb",
                size = 180L * 1024 * 1024,
            ),
            StreamFileInfo(
                guid = "m1",
                path = "/cloud/sample-show/Season 1 - 2160p WEB-DL DV H265/SampleShow S01E01 - 2160p WEB-DL DV H265.mkv",
                fileName = "SampleShow S01E01 - 2160p WEB-DL DV H265.mkv",
                size = 8_680_000_000L,
            ),
            StreamFileInfo(
                guid = "m2",
                path = "/cloud/sample-show/Season 1 - 1080p/SampleShow S01E01 - 1080p.mkv",
                fileName = "SampleShow S01E01 - 1080p.mkv",
                size = 2_100_000_000L,
            ),
        )

        val options = MediaSourceCatalog.buildSourceOptions(tracks, files)
        assertEquals(3, options.size)
        assertEquals("其他 SDR", options[0].label)
        assertEquals("4K DV", options[1].label)
        assertEquals("1080P", options[2].label)
        assertEquals("/cloud/sample-show/Season 1 - 2160p WEB-DL DV H265/SampleShow S01E01 - 2160p WEB-DL DV H265.mkv", options[1].filePath)
        assertEquals(8_680_000_000L, options[1].fileSize)

        // Automatically selects the 2160p MKV instead of index 0's 01.rmvb.
        assertEquals(1, MediaSourceCatalog.pickDefaultSourceIndex(options))
    }

    @Test
    fun duplicateVersionLabelsAreDisambiguatedWithFileSize() {
        val tracks = listOf(
            VideoTrack(guid = "v0", mediaGuid = "m0"),
            VideoTrack(guid = "v1", mediaGuid = "m1"),
        )
        val files = listOf(
            StreamFileInfo(guid = "m0", fileName = "ep01.mkv", size = 1_500_000_000L),
            StreamFileInfo(guid = "m1", fileName = "ep01_remux.mkv", size = 9_200_000_000L),
        )

        val options = MediaSourceCatalog.buildSourceOptions(tracks, files)
        assertTrue(options[0].label.contains("GB"))
        assertTrue(options[1].label.contains("GB"))
        assertTrue(options[0].label != options[1].label)
        assertEquals(1, MediaSourceCatalog.pickDefaultSourceIndex(options))
    }

    @Test
    fun buildQualityOptionsAlwaysStartsWithOriginalAndSortsAdditionalTiersDescending() {
        val track = VideoTrack(
            guid = "v1",
            mediaGuid = "m1",
            width = 3840,
            height = 2160,
            resolutionType = "4k",
            bitrate = 24_500_000L,
        )
        val stream = StreamInfo(
            directLinks = listOf(
                DirectLink(url = "https://cdn.example.com/original.mkv", resolution = "4k", bitrate = 24_500_000L),
                DirectLink(url = "https://cdn.example.com/1080p.mp4", resolution = "1080p", bitrate = 6_000_000L),
            ),
            qualities = listOf(
                StreamQuality(resolution = "480", bitrate = 1_500_000L),
                StreamQuality(resolution = "1080", bitrate = 8_000_000L),
                StreamQuality(resolution = "720", bitrate = 4_000_000L),
                StreamQuality(resolution = "4k", bitrate = 20_000_000L),
            ),
        )

        val options = MediaSourceCatalog.buildQualityOptions(track, stream)
        assertEquals(PlaybackQualityOption.ORIGINAL_ID, options.first().id)
        assertEquals("原画", options.first().label)
        assertTrue(options.first().isOriginal)
        assertEquals(listOf("原画", "4K", "1080P", "1080P", "720P", "480P"), options.map { it.label })
        // Within 1080P, higher bitrate (8 Mbps) comes before lower bitrate (6 Mbps).
        assertEquals(8_000_000L, options[2].bitrate)
        assertEquals(6_000_000L, options[3].bitrate)
    }

    @Test
    fun buildQualityOptionsStillExposesOriginalWhenServerReturnsNoExtraQualities() {
        val track = VideoTrack(guid = "v1", mediaGuid = "m1")
        val options = MediaSourceCatalog.buildQualityOptions(track, StreamInfo())
        assertEquals(1, options.size)
        assertEquals(PlaybackQualityOption.ORIGINAL_ID, options[0].id)
        assertEquals("原画", options[0].label)
    }

    @Test
    fun resolveAudioTracksPrefersSelectedVersionAndFallsBackCleanly() {
        val v1Tracks = listOf(
            AudioTrack(guid = "a1", title = "国语", mediaGuid = "m1"),
        )
        val v2Tracks = listOf(
            AudioTrack(guid = "a2", title = "日语原声", codecName = "eac3", channels = 6, mediaGuid = "m2"),
            AudioTrack(guid = "a3", title = "国语配音", codecName = "aac", channels = 2, mediaGuid = "m2"),
        )
        // Multi-version stream/list has tracks from both m1 and m2 -> filters to selected m2.
        val resolved = resolveAudioTracksForVersion(
            streamListAudio = v1Tracks + v2Tracks,
            streamInfoAudio = emptyList(),
            selectedMediaGuid = "m2",
        )
        assertEquals(listOf("a2", "a3"), resolved.map { it.guid })

        // Unprobed STRM where stream/list is empty but /stream returned tracks -> uses streamInfo.
        val fromStreamInfo = resolveAudioTracksForVersion(
            streamListAudio = emptyList(),
            streamInfoAudio = v2Tracks,
            selectedMediaGuid = "m2",
        )
        assertEquals(listOf("a2", "a3"), fromStreamInfo.map { it.guid })

        // Codec & UI label formatting.
        assertEquals("EAC3 Atmos", formatAudioCodecLabel("audio/eac3-joc"))
        assertEquals("AAC", formatAudioCodecLabel("audio/mp4a-latm"))
        assertEquals("DTS", formatAudioCodecLabel("audio/vnd.dts"))
        assertEquals(
            "日语原声 · EAC3 · 6ch",
            formatAudioTrackLabel(v2Tracks[0]),
        )
    }
}
