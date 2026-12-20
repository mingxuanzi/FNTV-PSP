package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.ui.player.CinemaHandoff
import com.qiaokes.fntv.spatial.ui.player.CinemaIris
import com.qiaokes.fntv.spatial.ui.player.PlayerPanel
import com.qiaokes.fntv.spatial.ui.player.ImmersiveCinemaRig
import com.qiaokes.fntv.spatial.ui.player.PlayerPhase
import com.qiaokes.fntv.spatial.ui.player.PlayerUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaHandoffTest {
    @Test
    fun systemRoomAppliesToFlatFormatsAndBackdropOnlyDismissesTheUnlockedBar() {
        for (format in VideoFormat.entries) {
            val state = PlayerUiState(format = format, cinemaMode = false)
            assertEquals(format.isImmersive, state.shouldUseStage)
            assertFalse(state.isImmersiveCinemaActive)
            val stage = state.copy(cinemaMode = true)
            assertTrue(stage.shouldUseStage)
            assertTrue(CinemaHandoff.canDismissControls(stage, false, false, 500))
            assertFalse(CinemaHandoff.canDismissControls(stage.copy(locked = true), false, false, 500))
            assertFalse(CinemaHandoff.canDismissControls(stage.copy(panel = PlayerPanel.SETTINGS), false, false, 500))
            assertFalse(CinemaHandoff.canDismissControls(stage, true, false, 500))
            assertFalse(CinemaHandoff.canDismissControls(stage, false, true, 500))
            assertFalse(CinemaHandoff.canDismissControls(stage, false, false, 80))
        }
    }

    @Test
    fun apertureOpensOutwardAndKeepsTheCenterOpenWhileChangingRooms() {
        assertTrue(CinemaIris.angle(0f, true) > 0f)
        assertTrue(CinemaIris.angle(0f, false) < 0f)
        for (roomOnly in listOf(true, false)) {
            for (i in 1..60) {
                assertTrue(CinemaIris.angle(i / 60f, roomOnly) > CinemaIris.angle((i - 1) / 60f, roomOnly))
            }
        }
    }

    @Test
    fun blackEndpointsAndMonotonicBrightnessSurviveMotionReversal() {
        assertEquals(1f, CinemaHandoff.opacity(-0.1f))
        assertEquals(1f, CinemaHandoff.opacity(0f))
        assertEquals(0.75f, CinemaHandoff.opacity(0.5f))
        assertEquals(0f, CinemaHandoff.opacity(1f))
        assertEquals(0f, CinemaHandoff.opacity(1.1f))
        for (step in 1..100) {
            assertTrue(CinemaHandoff.opacity(step / 100f) < CinemaHandoff.opacity((step - 1) / 100f))
        }
    }

    @Test
    fun roomOnlyTransitionUsesTheSameLightCurveAndRestoresEveryDimmerLevel() {
        for (setting in listOf(.15f, .35f, 1f, 1.35f)) {
            val reference = ImmersiveCinemaRig.computeIblExponent(9.92f, setting)
            var last = -12f
            for (frame in 0..100) {
                val value = frame / 100f
                val gain = CinemaHandoff.lightGain(value)
                assertEquals(1f, gain + CinemaHandoff.opacity(value), .0001f)
                val ev = ImmersiveCinemaRig.computeIblExponent(9.92f, setting, gain)
                assertTrue(ev.isFinite() && ev in last..reference)
                if (frame == 0) assertEquals(-12f, ev, 0f)
                if (frame == 50) assertEquals(reference - 2f, ev, .0001f)
                last = ev
            }
            assertEquals(reference, last, 0f)
        }
    }

    @Test
    fun resolvingTheNextSourceRetainsOnlyAnAlreadyRevealedCinema() {
        val visit = CinemaHandoff()
        val waiting = PlayerUiState(phase = PlayerPhase.LOADING)
        assertFalse(visit.keepRoomWhileLoading(waiting))
        visit.showingCinema = true
        assertFalse(visit.keepRoomWhileLoading(waiting))
        visit.revealed = true
        assertTrue(visit.keepRoomWhileLoading(waiting))
        assertFalse(visit.keepRoomWhileLoading(waiting.copy(error = "网络异常")))
        assertFalse(visit.keepRoomWhileLoading(waiting.copy(phase = PlayerPhase.ERROR)))
        assertFalse(visit.keepRoomWhileLoading(waiting.copy(phase = PlayerPhase.IDLE)))
        visit.showingCinema = false
        assertFalse(visit.keepRoomWhileLoading(waiting))
    }

    @Test
    fun repeatedBackDoesNotToggleExitOrCarryItIntoTheNextVisit() {
        val first = CinemaHandoff()
        assertFalse(first.exiting)
        first.requestExit()
        first.requestExit()
        assertTrue(first.exiting)
        val second = CinemaHandoff()
        assertFalse(second.exiting)
        assertFalse(second.revealed)
    }
}
