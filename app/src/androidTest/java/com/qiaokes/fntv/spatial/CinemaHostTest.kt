package com.qiaokes.fntv.spatial

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qiaokes.fntv.spatial.domain.model.ImmersiveEnvironment
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.player.PlayerPanel
import org.junit.Assert.assertSame
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in, signed-in PICO headset smoke check. Only uses the bundled demo. */
@RunWith(AndroidJUnit4::class)
class CinemaHostTest {
    @Test
    fun systemRoomRoundTrip() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("cinemaHost") == "true")
        val host = InstrumentationRegistry.getInstrumentation()
        val context = host.targetContext
        host.runOnMainSync { AppGraph.init(context) }
        val player = AppGraph.playerController
        val saved = player.state.value
        fun until(label: String, condition: () -> Boolean) {
            val start = SystemClock.elapsedRealtime()
            while (!condition()) {
                check(SystemClock.elapsedRealtime() - start < 9500) {
                    "$label timed out, stage=${player.hasStageSurface()}, phase=${player.state.value.phase}"
                }
                SystemClock.sleep(80)
            }
            android.util.Log.i("CinemaHostTest", "$label at ${player.progress.value.positionMs}")
        }
        try {
            // Start the bundled demo through the normal shell launcher once
            // instrumentation is attached. Starting from a background test
            // context on Space OS creates a stopped, unfocused window.
            android.util.Log.i("CinemaHostTest", "Waiting for demo launch")
            until("First room") { player.hasStageSurface() && player.progress.value.positionMs > 400L }
            val engine = checkNotNull(player.stereoEngine)
            host.runOnMainSync { player.setPanel(PlayerPanel.ENVIRONMENT) }
            SystemClock.sleep(400)
            val start = player.progress.value.positionMs
            host.runOnMainSync { player.setCinemaMode(false) }
            until("System room") {
                !player.hasStageSurface() && player.state.value.playing && player.progress.value.positionMs > start + 400L
            }
            assertSame(engine, player.stereoEngine)
            val window = player.progress.value.positionMs
            host.runOnMainSync { player.setCinemaMode(true) }
            until("Cinema restored") {
                player.hasStageSurface() && player.state.value.playing && player.progress.value.positionMs > window + 400L
            }
            assertSame(engine, player.stereoEngine)
            val target = if (saved.immersiveEnvironment == ImmersiveEnvironment.VOID_CINEMA)
                ImmersiveEnvironment.IMAX_THEATER else ImmersiveEnvironment.VOID_CINEMA
            host.runOnMainSync { player.selectImmersiveEnvironment(target) }
            SystemClock.sleep(2000)
            assertSame(engine, player.stereoEngine)
        } finally {
            host.runOnMainSync {
                player.stop()
                player.selectImmersiveEnvironment(saved.immersiveEnvironment, enterIfInactive = false)
                player.setCinemaMode(saved.cinemaMode)
            }
        }
    }
}

