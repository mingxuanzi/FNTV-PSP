package com.qiaokes.fntv.spatial

import android.graphics.Bitmap
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.AppViewModel
import com.qiaokes.fntv.spatial.ui.player.PlayerStageViewModel
import com.qiaokes.fntv.spatial.ui.player.PlayerUiState
import com.qiaokes.fntv.spatial.ui.player.PlayerWindowViewModel
import com.qiaokes.fntv.spatial.ui.player.windowCaptions
import com.qiaokes.fntv.spatial.ui.player.windowState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerHostTest {
    private class Host : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    @Test
    fun independentHostsShareTheProcessPlayer() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            AppGraph.init(instrumentation.targetContext.applicationContext)
            val window = Host()
            val stage = Host()
            try {
                val app = ViewModelProvider(window, AppViewModel.Factory)[AppViewModel::class.java]
                val flat = ViewModelProvider(window, PlayerWindowViewModel.Factory)[PlayerWindowViewModel::class.java]
                val vr = ViewModelProvider(stage, PlayerStageViewModel.Factory)[PlayerStageViewModel::class.java]
                assertSame(AppGraph.playerController, app.player)
                assertSame(app.player, flat.controller)
                assertSame(flat.controller, vr.controller)
                assertSame(flat.controller.state, vr.state)
                val before = flat.controller.state.value
                stage.viewModelStore.clear()
                assertSame(before, flat.controller.state.value)
                assertSame(flat, ViewModelProvider(window, PlayerWindowViewModel.Factory)[PlayerWindowViewModel::class.java])
            } finally {
                stage.viewModelStore.clear()
                window.viewModelStore.clear()
            }
        }
    }

    @Test
    fun bitmapCueIsPassedThroughAndClearedWithoutChangingTheVideo() {
        val bitmap = Bitmap.createBitmap(64, 24, Bitmap.Config.ARGB_8888)
        try {
            val before = PlayerUiState(subtitleText = "text")
            val pgs = before.copy(subtitleBitmap = bitmap)
            assertSame(bitmap, pgs.windowCaptions().bitmap)
            assertNull(pgs.copy(subtitleBitmap = null).windowCaptions().bitmap)
            assertEquals(before.windowState(null, null), pgs.windowState(null, null))
        } finally {
            bitmap.recycle()
        }
    }
}
