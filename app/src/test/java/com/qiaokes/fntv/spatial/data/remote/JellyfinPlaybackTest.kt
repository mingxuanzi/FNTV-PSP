package com.qiaokes.fntv.spatial.data.remote

import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JellyfinPlaybackTest {
    private val usersRoute = "/Users"

    // Every request is answered in memory. This interceptor never calls chain.proceed().
    private class Fixture(
        private val answer: (Request) -> Pair<Int, String>,
    ) {
        val requests = mutableListOf<Request>()
        private val marker = UUID.randomUUID().toString()
        private val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            assertEquals("video.example.invalid", request.url.host)
            assertFalse(request.url.toString().contains(marker))
            val (status, value) = answer(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Fixture")
                .code(status).body(value.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = JellyfinClient(http, "https://video.example.invalid", "user", marker, "test-device")
        val playback = JellyfinPlayback(client)
    }

    @Test
    fun directPlaySelectsTheRequestedVersionAndPreservesRealStreamIndexes() = runBlocking {
        val fixture = Fixture(::normal)
        val plan = fixture.playback.resolvePlayback("movie", 1, VideoFormat.AUTO)
        assertEquals(2, plan.videoTracks.size)
        assertEquals(1, plan.sourceIndex)
        assertEquals("stereo", plan.playInfo.mediaGuid)
        assertEquals(VideoFormat.SBS_3D, plan.format)
        assertEquals("orbit_SBS.mkv", plan.target.fileName)
        assertEquals(3600, plan.durationSec)
        assertEquals(51, plan.startPositionSec)
        assertEquals(3072, plan.streamInfo.videoStream!!.width)
        assertEquals(2, plan.audioTracks.size)
        assertEquals(plan.audioTracks[1].guid, plan.selectedAudioGuid)
        assertEquals(2, plan.subtitleTracks.size)
        assertEquals(plan.subtitleTracks[0].guid, plan.selectedSubtitleGuid)
        assertTrue(plan.subtitleTracks[0].isExternal)
        assertTrue(plan.subtitleTracks[1].isBitmap)
        assertEquals(fixture.client.headers(), plan.target.headers)
        assertEquals(
            fixture.client.url("/Videos/movie/stream", mapOf("Static" to "true", "MediaSourceId" to "stereo")),
            plan.target.url,
        )
        assertNull(plan.fallbackTarget)
        assertFalse(plan.isTranscoding)
        val changed = fixture.playback.resolvePlayback(
            "movie", 1, VideoFormat.MONO_2D, audioGuid = plan.audioTracks.first().guid,
            subtitleGuid = plan.subtitleTracks[1].guid, autoSubtitle = false,
        )
        assertEquals(VideoFormat.MONO_2D, changed.format)
        assertEquals(plan.audioTracks.first().guid, changed.selectedAudioGuid)
        assertEquals(plan.subtitleTracks[1].guid, changed.selectedSubtitleGuid)
        assertNull(fixture.playback.downloadSubtitle(changed.selectedSubtitleGuid))
        val disabled = fixture.playback.resolvePlayback("movie", 1, VideoFormat.AUTO, autoSubtitle = false)
        assertTrue(disabled.selectedSubtitleGuid.isEmpty())
        assertTrue(fixture.requests.none { it.url.encodedPath.startsWith("/Sessions/") })
    }

    @Test
    fun unsupportedMethodsUseLegacyMetadataAndSubtitleRoutes() = runBlocking {
        val fixture = Fixture { request ->
            when {
                request.url.encodedPath.endsWith("PlaybackInfo") && request.method == "POST" -> 405 to ""
                request.url.encodedPath.endsWith("/7/Stream.vtt") -> 404 to ""
                request.url.encodedPath.endsWith("/7/0/Stream.vtt") -> 200 to "WEBVTT\n"
                else -> normal(request)
            }
        }
        val plan = fixture.playback.resolvePlayback("movie", 1, VideoFormat.AUTO)
        assertEquals("WEBVTT", fixture.playback.downloadSubtitle(plan.selectedSubtitleGuid)?.trim())
        assertEquals(
            listOf("GET", "POST", "GET", "GET", "GET"),
            fixture.requests.map { it.method },
        )
        assertEquals("/Videos/movie/stereo/Subtitles/7/0/Stream.vtt", fixture.requests.last().url.encodedPath)
    }

    @Test
    fun itemMetadataAloneCanDriveDirectPlay() = runBlocking {
        val fixture = Fixture { request ->
            if (request.url.encodedPath.endsWith("/PlaybackInfo")) 404 to "" else 200 to
                """{"Type":"Movie","Id":"movie","Name":"sky","MediaSources":[{"Id":"single","Path":"sky_VR360.mp4"}]}"""
        }
        val plan = fixture.playback.resolvePlayback("movie", 0, VideoFormat.AUTO)
        assertEquals(VideoFormat.VR360_2D, plan.format)
        assertEquals("single", plan.playInfo.mediaGuid)
        assertTrue(plan.audioTracks.isEmpty() && plan.subtitleTracks.isEmpty())
    }

    @Test
    fun progressReportsActualPositionsThenStopsOnlyOnce() = runBlocking {
        val fixture = Fixture(::normal)
        val player = fixture.playback
        val plan = player.resolvePlayback("movie", 1, VideoFormat.AUTO)
        val info = plan.playInfo
        suspend fun report(seconds: Int, subtitle: String) = player.recordProgress(
            info.guid, info.mediaGuid, info.videoGuid, info.audioGuid, subtitle, seconds, 3600, 1.5f,
        )
        assertTrue(report(60, info.subtitleGuid))
        assertTrue(report(94, "no_display"))
        val link = requireNotNull(plan.playLink)
        player.releasePlayback(link)
        player.releasePlayback(link)
        assertFalse(report(98, info.subtitleGuid))
        val reports = fixture.requests.filter { it.url.encodedPath.startsWith("/Sessions/") }
        assertEquals(
            listOf("/Sessions/Playing", "/Sessions/Playing/Progress", "/Sessions/Playing/Progress", "/Sessions/Playing/Stopped"),
            reports.map { it.url.encodedPath },
        )
        val bodies = reports.map { request ->
            assertEquals("POST", request.method)
            val buffer = Buffer()
            requireNotNull(request.body).writeTo(buffer)
            JSONObject(buffer.readUtf8())
        }
        assertTrue(bodies.all { it.getString("PlaySessionId") == "playback-id" })
        assertEquals(600_000_000L, bodies[1].getLong("PositionTicks"))
        assertEquals(5, bodies[1].getInt("AudioStreamIndex"))
        assertEquals(7, bodies[1].getInt("SubtitleStreamIndex"))
        assertEquals(-1, bodies[2].getInt("SubtitleStreamIndex"))
        assertEquals(940_000_000L, bodies.last().getLong("PositionTicks"))
    }

    @Test
    fun validationPrecedesNetworkAndPermissionFailuresAreFinal() = runBlocking {
        val fixture = Fixture { request ->
            if (request.url.encodedPath.endsWith("/PlaybackInfo")) 403 to "" else normal(request)
        }
        val player = fixture.playback
        assertTrue(runCatching {
            player.resolvePlayback("../movie", 0, VideoFormat.AUTO)
        }.exceptionOrNull() is IllegalArgumentException)
        assertNull(player.downloadSubtitle("jf-sub:movie:../source:text:7"))
        assertTrue(fixture.requests.isEmpty())
        val error = runCatching { player.resolvePlayback("movie", 0, VideoFormat.AUTO) }.exceptionOrNull()
        assertEquals(403, (error as JellyfinHttpException).code)
        assertEquals(2, fixture.requests.size)
    }

    private fun normal(request: Request): Pair<Int, String> = when (request.url.encodedPath) {
        "$usersRoute/user/Items/movie" -> 200 to """
            {"Id":"movie","Name":"星环漫游","Type":"Movie","RunTimeTicks":36000000000,
             "UserData":{"PlaybackPositionTicks":510000000}}
        """.trimIndent()
        "/Items/movie/PlaybackInfo" -> 200 to """
            {"PlaySessionId":"playback-id","MediaSources":[
                {"Id":"flat","Path":"orbit.mp4"},
                {"Id":"stereo","Path":"/movies/orbit_SBS.mkv","Container":"mkv",
                 "DirectStreamUrl":"https://unrelated.invalid/unused",
                 "DefaultAudioStreamIndex":5,"DefaultSubtitleStreamIndex":7,
                 "MediaStreams":[
                     {"Type":"Video","Codec":"h264","Index":0,"Width":3072,"Height":864},
                     {"Type":"Audio","Codec":"aac","Index":1,"Language":"eng","IsDefault":true},
                     {"Type":"Audio","Codec":"flac","Index":5,"Language":"zho"},
                     {"Type":"Subtitle","Codec":"srt","Index":7,"IsExternal":true,"Language":"zho"},
                     {"Type":"Subtitle","Codec":"hdmv_pgs_subtitle","Index":8}
                 ]}
            ]}
        """.trimIndent()
        "/Sessions/Playing", "/Sessions/Playing/Progress", "/Sessions/Playing/Stopped" -> 204 to ""
        else -> error("Unexpected endpoint: ${request.url.encodedPath}")
    }
}
