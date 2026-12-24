package com.qiaokes.fntv.spatial

import androidx.media3.common.PlaybackException
import com.qiaokes.fntv.spatial.data.remote.FntvApi
import com.qiaokes.fntv.spatial.data.repository.resolveTranscodeForcedSdr
import com.qiaokes.fntv.spatial.ui.player.PlayerController
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.PlaybackErrorKind
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.buildCinemaLoadControlParams
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.classifyPlaybackError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscodePlaybackRecoveryTest {
    @Test
    fun recordPlayStatusIncludesTranscodeSessionMetadataWhenTranscoding() {
        val fields = FntvApi.buildRecordPlayStatusFields(
            itemGuid = "item-1",
            mediaGuid = "media-1",
            videoGuid = "video-1",
            audioGuid = "audio-1",
            subtitleGuid = "sub-1",
            tsSec = 65,
            durationSec = 8598,
            playbackSpeed = 1.0f,
            playLink = "/v/media/sample-session-token/preset.m3u8",
            resolution = "4k",
            bitrate = 24118347L,
        )
        assertEquals("/v/media/sample-session-token/preset.m3u8", fields["play_link"])
        assertEquals("4k", fields["resolution"])
        assertEquals(24118347L, fields["bitrate"])
        assertEquals(65, fields["ts"])
    }

    @Test
    fun recordPlayStatusOmitsEmptyTranscodeFieldsForDirectPlay() {
        val fields = FntvApi.buildRecordPlayStatusFields(
            itemGuid = "item-1",
            mediaGuid = "media-1",
            videoGuid = "video-1",
            audioGuid = "audio-1",
            subtitleGuid = "no_display",
            tsSec = 120,
            durationSec = 3600,
        )
        assertFalse(fields.containsKey("play_link"))
        assertFalse(fields.containsKey("resolution"))
        assertFalse(fields.containsKey("bitrate"))
    }

    @Test
    fun classifyPlaybackErrorSeparatesHttp410NetworkAndDecoderFailures() {
        val expired = classifyPlaybackError(
            errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            errorCodeName = "ERROR_CODE_IO_BAD_HTTP_STATUS",
            httpStatusCode = 410,
            hasIoCause = true,
        )
        assertEquals(PlaybackErrorKind.SESSION_EXPIRED, expired.kind)
        assertEquals(410, expired.httpStatusCode)
        assertFalse(expired.message.contains("解码"))

        val gateway = classifyPlaybackError(
            errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            errorCodeName = "ERROR_CODE_IO_BAD_HTTP_STATUS",
            httpStatusCode = 502,
            hasIoCause = true,
        )
        assertEquals(PlaybackErrorKind.NETWORK, gateway.kind)
        assertEquals(502, gateway.httpStatusCode)
        assertTrue(gateway.message.contains("502"))

        val timeout = classifyPlaybackError(
            errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT",
            httpStatusCode = null,
            hasIoCause = true,
        )
        assertEquals(PlaybackErrorKind.NETWORK, timeout.kind)
        assertFalse(timeout.message.contains("解码"))

        val decoder = classifyPlaybackError(
            errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            errorCodeName = "ERROR_CODE_DECODING_FAILED",
            httpStatusCode = null,
            hasIoCause = false,
        )
        assertEquals(PlaybackErrorKind.DECODE, decoder.kind)
        assertTrue(decoder.message.startsWith("解码播放失败"))

        val unsupportedContainer = classifyPlaybackError(
            errorCode = PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            errorCodeName = "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED",
            httpStatusCode = null,
            hasIoCause = true,
        )
        assertEquals(PlaybackErrorKind.DECODE, unsupportedContainer.kind)
        assertTrue(unsupportedContainer.message.contains("封装格式"))
    }

    @Test
    fun transcodeSessionRecoveryOnlyTriggersForExpiredTranscodeWithinBudget() {
        assertTrue(
            PlayerController.shouldRecoverTranscodeSession(
                isTranscoding = true,
                isDemo = false,
                errorKind = PlaybackErrorKind.SESSION_EXPIRED,
                recentRecoveries = 0,
                maxRecoveries = 2,
            ),
        )
        assertTrue(
            PlayerController.shouldRecoverTranscodeSession(
                isTranscoding = true,
                isDemo = false,
                errorKind = PlaybackErrorKind.SESSION_EXPIRED,
                recentRecoveries = 1,
                maxRecoveries = 2,
            ),
        )
        assertFalse(
            PlayerController.shouldRecoverTranscodeSession(
                isTranscoding = true,
                isDemo = false,
                errorKind = PlaybackErrorKind.SESSION_EXPIRED,
                recentRecoveries = 2,
                maxRecoveries = 2,
            ),
        )
        assertFalse(
            PlayerController.shouldRecoverTranscodeSession(
                isTranscoding = false,
                isDemo = false,
                errorKind = PlaybackErrorKind.SESSION_EXPIRED,
                recentRecoveries = 0,
            ),
        )
        assertFalse(
            PlayerController.shouldRecoverTranscodeSession(
                isTranscoding = true,
                isDemo = false,
                errorKind = PlaybackErrorKind.DECODE,
                recentRecoveries = 0,
            ),
        )
        assertFalse(
            PlayerController.shouldRecoverTranscodeSession(
                isTranscoding = true,
                isDemo = true,
                errorKind = PlaybackErrorKind.SESSION_EXPIRED,
                recentRecoveries = 0,
            ),
        )
    }

    @Test
    fun hlsSubtitlePrefetchNeverRequestsPreviousSegmentBeforeSeekTarget() {
        assertEquals(listOf(0, 1), PlayerController.nextHlsSubtitlePrefetchIndices(0, 100))
        assertEquals(listOf(85, 86), PlayerController.nextHlsSubtitlePrefetchIndices(85, 4299))
        assertEquals(listOf(99), PlayerController.nextHlsSubtitlePrefetchIndices(99, 100))
        assertEquals(emptyList<Int>(), PlayerController.nextHlsSubtitlePrefetchIndices(0, 0))
    }

    @Test
    fun resolveTranscodeForcedSdrDisablesToneMappingForEightBitSdr() {
        // 8-bit SDR VP9 (>4K) must not invoke unnecessary HDR->SDR tone-mapping on fnOS.
        assertFalse(
            resolveTranscodeForcedSdr(
                hdrSource = false,
                isDolbyVision = false,
                isDolbyVisionProfile5 = false,
                isH264Hi10P = false,
                dolbyVisionEnabled = false,
                forceSdr = true,
            ),
        )
        assertTrue(
            resolveTranscodeForcedSdr(
                hdrSource = false,
                isDolbyVision = true,
                isDolbyVisionProfile5 = true,
                isH264Hi10P = false,
                dolbyVisionEnabled = true,
                forceSdr = false,
            ),
        )
        assertTrue(
            resolveTranscodeForcedSdr(
                hdrSource = false,
                isDolbyVision = false,
                isDolbyVisionProfile5 = false,
                isH264Hi10P = true,
                dolbyVisionEnabled = false,
                forceSdr = false,
            ),
        )
        assertTrue(
            resolveTranscodeForcedSdr(
                hdrSource = true,
                isDolbyVision = true,
                isDolbyVisionProfile5 = false,
                isH264Hi10P = false,
                dolbyVisionEnabled = false,
                forceSdr = false,
            ),
        )
        assertFalse(
            resolveTranscodeForcedSdr(
                hdrSource = true,
                isDolbyVision = true,
                isDolbyVisionProfile5 = false,
                isH264Hi10P = false,
                dolbyVisionEnabled = true,
                forceSdr = true,
            ),
        )
        assertTrue(
            resolveTranscodeForcedSdr(
                hdrSource = true,
                isDolbyVision = false,
                isDolbyVisionProfile5 = false,
                isH264Hi10P = false,
                dolbyVisionEnabled = false,
                forceSdr = true,
            ),
        )
    }

    @Test
    fun buildCinemaLoadControlParamsBalancesHlsRebufferCushionAndDirectStart() {
        val hls = buildCinemaLoadControlParams(
            isHls = true,
            directSurfaceMode = true,
            vrFastPathMode = false,
        )
        assertEquals(20_000, hls.minBufferMs)
        assertEquals(60_000, hls.maxBufferMs)
        assertEquals(500, hls.bufferForPlaybackMs)
        assertEquals(2_500, hls.bufferForPlaybackAfterRebufferMs)
        assertEquals(128 * 1024 * 1024, hls.targetBufferBytes)

        val flatHls = buildCinemaLoadControlParams(
            isHls = true,
            directSurfaceMode = false,
            vrFastPathMode = false,
        )
        assertEquals(96 * 1024 * 1024, flatHls.targetBufferBytes)

        val direct = buildCinemaLoadControlParams(
            isHls = false,
            directSurfaceMode = false,
            vrFastPathMode = false,
        )
        assertEquals(8_000, direct.minBufferMs)
        assertEquals(20_000, direct.maxBufferMs)
        assertEquals(200, direct.bufferForPlaybackMs)
        assertEquals(1_000, direct.bufferForPlaybackAfterRebufferMs)
        assertEquals(64 * 1024 * 1024, direct.targetBufferBytes)

        val directVr = buildCinemaLoadControlParams(
            isHls = false,
            directSurfaceMode = true,
            vrFastPathMode = false,
        )
        assertEquals(8_000, directVr.minBufferMs)
        assertEquals(20_000, directVr.maxBufferMs)
        assertEquals(64 * 1024 * 1024, directVr.targetBufferBytes)
    }
}
