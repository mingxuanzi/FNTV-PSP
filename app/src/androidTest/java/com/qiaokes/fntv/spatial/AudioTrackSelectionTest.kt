package com.qiaokes.fntv.spatial

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import com.qiaokes.fntv.spatial.domain.model.AudioTrack
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.matchAudioTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(UnstableApi::class)
class AudioTrackSelectionTest {
    private fun track(channels: Int, language: String = "en") =
        Format.Builder().setLanguage(language).setChannelCount(channels).build()

    private val stereo = AudioTrack("a", "", "eng", channels = 2)

    @Test fun sameLanguageTracksRespectChannelsAndManualIndex() {
        val formats = listOf(track(6), track(2), track(6))
        assertEquals(1, matchAudioTrack(formats, 0, stereo))
        assertEquals(2, matchAudioTrack(formats, 2, stereo.copy(channels = 6)))
    }

    @Test fun unsupportedEntriesDoNotShiftIndices() {
        assertEquals(2, matchAudioTrack(listOf(null, track(2), track(2)), 2, stereo))
        assertNull(matchAudioTrack(listOf(null), 0, stereo))
    }

    @Test fun normalizedLanguageIdentifiesReorderedTracks() {
        assertEquals(1, matchAudioTrack(listOf(track(2, "fr"), track(2)), 0, stereo))
    }
}
