package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.data.remote.FntvApi
import com.qiaokes.fntv.spatial.data.remote.FntvHttp
import com.qiaokes.fntv.spatial.data.remote.extractBasicAuthAndStripUserInfo
import com.qiaokes.fntv.spatial.data.remote.filterHeadersForCrossOriginRedirect
import com.qiaokes.fntv.spatial.data.remote.isFallbackHttpStatus
import com.qiaokes.fntv.spatial.data.remote.isHlsMediaResponse
import com.qiaokes.fntv.spatial.data.remote.isHtmlErrorResponse
import com.qiaokes.fntv.spatial.data.remote.parseContentRangeSpanLength
import com.qiaokes.fntv.spatial.data.remote.parseContentRangeTotalLength
import com.qiaokes.fntv.spatial.domain.model.CloudStorageInfo
import com.qiaokes.fntv.spatial.domain.model.DirectLink
import com.qiaokes.fntv.spatial.domain.model.StreamFileInfo
import com.qiaokes.fntv.spatial.domain.model.StreamInfo
import okhttp3.Credentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StrmPlaybackTest {

    private fun testApi(): FntvApi = FntvApi(
        http = FntvHttp(),
        baseUrl = "http://192.168.1.10:5666",
        token = "nas-token-123",
        accessCookie = "gate=ok",
    )

    @Test
    fun strmDirectLinkUsesTrimPlayerDefaultUaAndPreservesRefererAndNasFallback() {
        val api = testApi()
        val stream = StreamInfo(
            fileStream = StreamFileInfo(guid = "m1", fileName = "movie.strm"),
            cloudStorageInfo = CloudStorageInfo(type = CloudStorageInfo.TYPE_STRM, valid = true),
            cloudCookie = "cloud_sid=abc",
            userAgent = "",
            responseHeaders = mapOf("Referer" to "https://openlist.example.com/"),
            directLinks = listOf(
                DirectLink(url = "https://openlist.example.com/d/movie.mkv", expiredAt = 0L),
            ),
        )

        val (primary, fallback) = api.makeStreamTargets(
            mediaGuid = "m1",
            stream = stream,
            files = emptyList(),
            useNasLocal = false,
        )

        assertTrue(primary.isCloudDirect)
        assertFalse(primary.isHlsStream)
        assertEquals(CloudStorageInfo.TYPE_STRM, primary.cloudType)
        assertEquals("https://openlist.example.com/d/movie.mkv", primary.url)
        assertEquals(FntvApi.STREAM_USER_AGENT, primary.headers["User-Agent"])
        assertEquals("cloud_sid=abc", primary.headers["Cookie"])
        assertEquals("https://openlist.example.com/", primary.headers["Referer"])
        assertNull(primary.headers["Authorization"])

        assertNotNull(fallback)
        assertFalse(fallback!!.isCloudDirect)
        assertEquals("http://192.168.1.10:5666/v/api/v1/media/range/m1", fallback.url)
        assertEquals("nas-token-123", fallback.headers["Authorization"])
        assertTrue(fallback.headers["Cookie"].orEmpty().contains("Trim-MC-token=nas-token-123"))
    }

    @Test
    fun strmDirectLinkHonorsServerProvidedUserAgentFor115() {
        val api = testApi()
        val stream = StreamInfo(
            cloudStorageInfo = CloudStorageInfo(type = CloudStorageInfo.TYPE_115, valid = true),
            userAgent = "115Browser/27.0",
            directLinks = listOf(DirectLink(url = "https://cdn.115.com/video.mkv")),
        )

        val (primary, _) = api.makeStreamTargets("m115", stream, emptyList(), useNasLocal = false)
        assertTrue(primary.isCloudDirect)
        assertEquals("115Browser/27.0", primary.headers["User-Agent"])

        val baiduStream = StreamInfo(
            cloudStorageInfo = CloudStorageInfo(type = CloudStorageInfo.TYPE_BAIDU, valid = true),
            userAgent = "",
            directLinks = listOf(DirectLink(url = "https://d.pcs.baidu.com/file/demo.mp4")),
        )
        val (baiduPrimary, _) = api.makeStreamTargets("mbaidu", baiduStream, emptyList(), useNasLocal = false)
        assertTrue(baiduPrimary.isCloudDirect)
        assertEquals(FntvApi.BAIDU_USER_AGENT, baiduPrimary.headers["User-Agent"])
    }

    @Test
    fun strmHlsDirectLinkIsAcceptedWhenNoProgressiveLinkExists() {
        val api = testApi()
        val stream = StreamInfo(
            cloudStorageInfo = CloudStorageInfo(type = CloudStorageInfo.TYPE_STRM, valid = true),
            directLinks = listOf(
                DirectLink(url = "https://cdn.example.com/live/master.m3u8", isM3u8 = true),
            ),
        )

        val (primary, fallback) = api.makeStreamTargets("m-hls", stream, emptyList(), useNasLocal = false)
        assertTrue(primary.isCloudDirect)
        assertTrue(primary.isHlsStream)
        assertEquals("https://cdn.example.com/live/master.m3u8", primary.url)
        assertNotNull(fallback)
    }

    @Test
    fun strmPrefersProgressiveLinkOverHlsWhenBothAreValid() {
        val api = testApi()
        val stream = StreamInfo(
            cloudStorageInfo = CloudStorageInfo(type = CloudStorageInfo.TYPE_STRM, valid = true),
            directLinks = listOf(
                DirectLink(url = "https://cdn.example.com/live/master.m3u8", isM3u8 = true),
                DirectLink(url = "https://cdn.example.com/direct/movie.mp4", isM3u8 = false),
            ),
        )

        val (primary, _) = api.makeStreamTargets("m-both", stream, emptyList(), useNasLocal = false)
        assertTrue(primary.isCloudDirect)
        assertFalse(primary.isHlsStream)
        assertEquals("https://cdn.example.com/direct/movie.mp4", primary.url)
    }

    @Test
    fun strmSkipsLoopbackAndBlankDirectLinksAndFallsBackToNas() {
        val api = testApi()
        val stream = StreamInfo(
            cloudStorageInfo = CloudStorageInfo(type = CloudStorageInfo.TYPE_STRM, valid = true),
            directLinks = listOf(
                DirectLink(url = "   ", expiredAt = 0L),
                DirectLink(url = "http://127.0.0.1:5244/d/local-alist.mkv", expiredAt = 0L),
                DirectLink(url = "http://localhost:5244/d/local-alist2.mkv", expiredAt = 0L),
            ),
        )

        val (primary, fallback) = api.makeStreamTargets(
            mediaGuid = "m-loop",
            stream = stream,
            files = emptyList(),
            useNasLocal = false,
        )

        assertFalse(primary.isCloudDirect)
        assertEquals("http://192.168.1.10:5666/v/api/v1/media/range/m-loop", primary.url)
        assertNull(fallback)
    }

    @Test
    fun freshDirectLinkSurvivesDeviceClockSkewAndRelativeTtlExpiredAt() {
        val api = testApi()
        val stream = StreamInfo(
            cloudStorageInfo = CloudStorageInfo(type = CloudStorageInfo.TYPE_BAIDU, valid = true),
            directLinks = listOf(
                // Even if device clock is far ahead of server clock (or expired_at is a relative TTL),
                // a freshly fetched /v/api/v1/stream direct link must not be discarded upfront.
                DirectLink(url = "https://d.pcs.baidu.com/file/fresh.mp4", expiredAt = 1_700_000_000L),
            ),
        )

        val (primary, fallback) = api.makeStreamTargets(
            mediaGuid = "m-skew",
            stream = stream,
            files = emptyList(),
            useNasLocal = false,
        )

        assertTrue(primary.isCloudDirect)
        assertEquals("https://d.pcs.baidu.com/file/fresh.mp4", primary.url)
        assertEquals(FntvApi.BAIDU_USER_AGENT, primary.headers["User-Agent"])
        assertNotNull(fallback)
    }

    @Test
    fun useNasLocalForcesNasProxyEvenWithValidDirectLink() {
        val api = testApi()
        val stream = StreamInfo(
            cloudStorageInfo = CloudStorageInfo(type = CloudStorageInfo.TYPE_STRM, valid = true),
            directLinks = listOf(DirectLink(url = "https://cdn.example.com/movie.mkv")),
        )

        val (primary, fallback) = api.makeStreamTargets("m-nas", stream, emptyList(), useNasLocal = true)
        assertFalse(primary.isCloudDirect)
        assertEquals("http://192.168.1.10:5666/v/api/v1/media/range/m-nas", primary.url)
        assertNull(fallback)
    }

    @Test
    fun extractBasicAuthStripsUserInfoFromWebDavStrmUrl() {
        val (clean, auth) = extractBasicAuthAndStripUserInfo("http://alist_user:p%40ss@dav.example.com:5244/dav/film.mkv?sign=1")
        assertEquals("http://dav.example.com:5244/dav/film.mkv?sign=1", clean)
        assertEquals(Credentials.basic("alist_user", "p@ss", Charsets.UTF_8), auth)

        val (plainUrl, plainAuth) = extractBasicAuthAndStripUserInfo("https://cdn.example.com/film.mkv")
        assertEquals("https://cdn.example.com/film.mkv", plainUrl)
        assertNull(plainAuth)

        val (cjkClean, cjkAuth) = extractBasicAuthAndStripUserInfo("http://u:p@dav.example.com:5244/dav/电影/测试 4K.mkv")
        assertTrue(cjkClean.startsWith("http://dav.example.com:5244/dav/"))
        assertFalse(cjkClean.contains("u:p@"))
        assertEquals(Credentials.basic("u", "p", Charsets.UTF_8), cjkAuth)
    }

    @Test
    fun crossOriginRedirectStripsNasCookieAndAuthorizationButPreservesCloudCookie() {
        val nasHeaders = mapOf(
            "User-Agent" to FntvHttp.USER_AGENT,
            "Authorization" to "nas-token",
            "Cookie" to "Trim-MC-token=nas-token; mode=relay",
            "Referer" to "http://192.168.1.10:5666/v/",
        )
        val filteredNas = filterHeadersForCrossOriginRedirect(nasHeaders, isCloudDirect = false)
        assertEquals(FntvHttp.USER_AGENT, filteredNas["User-Agent"])
        assertNull(filteredNas["Authorization"])
        assertNull(filteredNas["Cookie"])
        assertNull(filteredNas["Referer"])

        val cloudHeaders = mapOf(
            "User-Agent" to FntvApi.STREAM_USER_AGENT,
            "Authorization" to "Basic dXNlcjpwYXNz",
            "Cookie" to "quark_token=xyz",
            "Referer" to "https://pan.quark.cn/",
        )
        val filteredCloud = filterHeadersForCrossOriginRedirect(cloudHeaders, isCloudDirect = true)
        assertEquals(FntvApi.STREAM_USER_AGENT, filteredCloud["User-Agent"])
        assertNull(filteredCloud["Authorization"])
        assertEquals("quark_token=xyz", filteredCloud["Cookie"])
        assertEquals("https://pan.quark.cn/", filteredCloud["Referer"])
    }

    @Test
    fun contentRangeAndMediaResponseHelpersHandleCloudEdgeCases() {
        assertEquals(5_368_709_120L, parseContentRangeTotalLength("bytes 0-10485759/5368709120"))
        assertEquals(10_485_760L, parseContentRangeSpanLength("bytes 0-10485759/5368709120"))
        assertEquals(-1L, parseContentRangeTotalLength("bytes 0-100/*"))
        assertEquals(-1L, parseContentRangeTotalLength(null))

        assertTrue(isFallbackHttpStatus(401))
        assertTrue(isFallbackHttpStatus(403))
        assertTrue(isFallbackHttpStatus(416))
        assertTrue(isFallbackHttpStatus(502))
        assertFalse(isFallbackHttpStatus(200))
        assertFalse(isFallbackHttpStatus(206))

        assertTrue(isHlsMediaResponse("application/vnd.apple.mpegurl", "https://cdn.example.com/stream"))
        assertTrue(isHlsMediaResponse("application/octet-stream", "https://cdn.example.com/live/index.m3u8?token=1"))
        assertFalse(isHlsMediaResponse("video/mp4", "https://cdn.example.com/movie.mp4"))

        assertTrue(isHtmlErrorResponse("text/html; charset=utf-8"))
        assertFalse(isHtmlErrorResponse("video/x-matroska"))
    }
}
