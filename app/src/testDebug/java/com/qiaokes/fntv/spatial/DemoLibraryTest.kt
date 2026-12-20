package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.data.repository.DemoLibrary
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.domain.usecase.SubtitleParser
import com.qiaokes.fntv.spatial.ui.player.PlayerUiState
import com.qiaokes.fntv.spatial.ui.player.eyeAspect
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoLibraryTest {
    @Test
    fun offlinePlaylistUsesOnlyPackagedAssetsAndNativeFormats() {
        val formats = listOf(VideoFormat.MONO_2D, VideoFormat.SBS_3D, VideoFormat.VR180_3D, VideoFormat.VR360_2D)
        assertEquals(formats, DemoLibrary.films.map { it.format })
        DemoLibrary.films.forEachIndexed { index, film ->
            val plan = film.playback(autoSubtitle = true, subtitleGuid = "")
            assertTrue(plan.isDemo)
            assertTrue(plan.target.url.startsWith("asset:///demo/"))
            assertTrue(plan.target.headers.isEmpty())
            assertNull(plan.fallbackTarget)
            assertNull(plan.playLink)
            assertFalse(plan.isTranscoding)
            assertEquals(index, plan.currentIndex)
            assertEquals(film.id, plan.episodes[plan.currentIndex].guid)
            val playback = PlayerUiState(plan = plan, format = VideoFormat.AUTO)
            assertTrue(playback.shouldUseStage)
            assertEquals(index < 2, playback.isImmersiveCinemaActive)
            if (index < 2) assertEquals(16f / 9f, playback.eyeAspect(), 0.001f)
            for (suffix in listOf(".mp4", ".jpg", "_backdrop.jpg")) {
                assertTrue(File("src/debug/assets/${film.asset}$suffix").length() > 0)
            }
        }
        assertNull(DemoLibrary.byId("demo:../file"))
        assertNull(DemoLibrary.bySubtitle("demo:../file:srt"))
    }

    @Test
    fun bilingualSidecarsCanBeDisabledAndSelectedAgain() {
        DemoLibrary.films.forEach { film ->
            assertEquals("", film.playback(false, "").selectedSubtitleGuid)
            for (plan in listOf(film.playback(true, ""), film.playback(false, film.subtitleId))) {
                assertEquals(film, DemoLibrary.bySubtitle(plan.selectedSubtitleGuid))
                assertTrue(plan.subtitleTracks.single().isExternal)
                val cues = SubtitleParser.parse(File("src/debug/assets/${film.asset}.srt").readBytes())
                assertEquals(4, cues.size)
                cues.forEach {
                    assertEquals(2, it.text.lines().size)
                    assertTrue(it.startMs >= 0 && it.endMs > it.startMs && it.endMs <= plan.durationSec * 1000L)
                }
            }
        }
    }
}
