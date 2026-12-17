package com.qiaokes.fntv.spatial

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel
import com.qiaokes.fntv.spatial.domain.model.SubtitleSettings
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.ui.player.PlayerPhase
import com.qiaokes.fntv.spatial.ui.player.PlayerUiState
import com.qiaokes.fntv.spatial.ui.player.eyeAspect
import com.qiaokes.fntv.spatial.ui.player.stageSurface
import com.qiaokes.fntv.spatial.ui.player.windowCaptions
import com.qiaokes.fntv.spatial.ui.player.windowState
import org.junit.Assert.*
import org.junit.Test

class PlayerPresentationTest {
    private val base = PlayerUiState(videoWidth = 1920, videoHeight = 1080)

    @Test
    fun controlsAndSubtitlesDoNotInvalidateTheWindowVideo() {
        val changed = base.copy(
            phase = PlayerPhase.PLAYING, autoPlayPending = true,
            playing = true, locked = true, brightness = 0.75f,
            subtitleText = "第一行\n第二行", subtitleSettings = SubtitleSettings(heightPercent = 35, fontSizePercent = 150),
            subtitleBitmapPosition = 0.1f, subtitleBitmapSize = 0.8f, subtitleBitmapHeight = 0.2f,
        )
        assertEquals(base.windowState(null, null), changed.windowState(null, null))
        val cue = changed.windowCaptions()
        assertEquals(changed.subtitleText, cue.text)
        assertEquals(0.35f, cue.settings.heightFraction)
        assertEquals(1.5f, cue.settings.fontScale)
        assertEquals(0.1f, cue.position)
        assertEquals(0.8f, cue.size)
        assertEquals(0.2f, cue.bitmapHeight)
        assertEquals(cue, changed.copy(locked = false, brightness = 1f).windowCaptions())
        assertTrue(changed.copy(subtitleText = "").windowCaptions().text.isEmpty())
    }

    @Test
    fun newBackendOrErrorStillInvalidatesTheVideo() {
        val initial = base.windowState(null, null)
        assertFalse(initial.hasActiveBackend)
        assertNotEquals(initial, base.copy(backendGeneration = 1).windowState(null, null))
        assertNotEquals(initial, base.copy(error = "offline").windowState(null, null))
        assertNotEquals(initial, base.copy(videoWidth = 3840).windowState(null, null))
        assertFalse(initial.nativeStereoContent)
        for (format in VideoFormat.flatStereoOptions()) {
            val video = base.copy(format = format)
            assertFalse(video.shouldUseStage)
            assertTrue(video.windowState(null, null).nativeStereoContent)
        }
    }

    @Test
    fun vrDecoderSizeAndViewChangesKeepTheSameSurfaceKeys() {
        for (format in VideoFormat.entries.filter { it.isImmersive }) {
            val vr = base.copy(format = format)
            assertTrue(vr.shouldUseStage)
            val first = vr.stageSurface(isDirectVr = true)
            val resized = vr.copy(
                videoWidth = 8192, videoHeight = 4096, vrFov = 120f, vrScreenDistance = 5f,
            ).stageSurface(isDirectVr = true)
            assertEquals(8192 to 4096, resized.surfaceW to resized.surfaceH)
            assertEquals(0 to 0, first.surfaceKeyW to first.surfaceKeyH)
            assertEquals(first.surfaceKeyW to first.surfaceKeyH, resized.surfaceKeyW to resized.surfaceKeyH)
        }
    }

    @Test
    fun cinemaBindsTheOriginalOrEnhancedSurfaceSize() {
        val cinema = base.copy(cinemaMode = true)
        assertTrue(cinema.shouldUseStage)
        val plain = cinema.stageSurface(isDirectVr = false)
        assertEquals(1920 to 1080, plain.surfaceKeyW to plain.surfaceKeyH)
        val sr = cinema.copy(superResolutionMode = SuperResolutionMode.SMART).stageSurface(false)
        assertEquals(3840 to 2160, sr.surfaceKeyW to sr.surfaceKeyH)
        val stereo = cinema.copy(stereo3DLevel = Stereo3DLevel.STANDARD).stageSurface(false)
        assertEquals(3840 to 1080, stereo.surfaceKeyW to stereo.surfaceKeyH)
        assertEquals(stereo.surfaceW to stereo.surfaceH, stereo.surfaceKeyW to stereo.surfaceKeyH)
    }

    @Test
    fun browseScaleAndHalfOrFullStereoPlaybackKeepTheirAspect() {
        assertEquals(DpSize(1584.dp, 880.dp), resolveBrowseWindowSize())
        assertEquals(1f, computeBrowseUiScale(1584.dp, 880.dp))
        assertEquals(0.5f, computeBrowseUiScale(792.dp, 440.dp))
        assertEquals(DpSize(2160.dp, 1200.dp), resolveBrowseWindowSize(2160.dp))
        val expected = resolvePlaybackWindowSize(16f / 9f)
        assertEquals(1480.dp, expected.width)
        val sbs = base.copy(format = VideoFormat.SBS_3D)
        val ou = base.copy(format = VideoFormat.TB_3D)
        for (video in listOf(base, sbs, sbs.copy(videoWidth = 3840), ou, ou.copy(videoHeight = 2160))) {
            assertEquals(expected, resolvePlaybackWindowSize(video.eyeAspect()))
        }
    }
}
