package com.qiaokes.fntv.spatial.ui.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.qiaokes.fntv.spatial.platform.AppGraph
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Collect only while the window is active. Never cache a detached video surface. */
internal class PlayerWindowViewModel(val controller: PlayerController) : ViewModel() {
    val shell = controller.state.map { state ->
        state.windowState(controller.player, controller.stereoEngine)
    }.distinctUntilChanged()
    val captions = controller.state.map { it.windowCaptions() }.distinctUntilChanged()
    val locked = controller.state.map { it.locked }.distinctUntilChanged()
    val brightness = controller.state.map { it.brightness }.distinctUntilChanged()
    val buffering = controller.state.map {
        it.plan != null && !it.shouldUseStage && it.phase == PlayerPhase.LOADING && it.error == null
    }.distinctUntilChanged()

    fun onEvent(event: PlayerWindowEvent) {
        when (event) {
            PlayerWindowEvent.Attached -> controller.attachWindow()
            PlayerWindowEvent.Detached -> controller.onWindowDisposed()
            PlayerWindowEvent.Unlock -> controller.setLocked(false)
        }
    }

    companion object {
        val Factory = viewModelFactory {
            initializer { PlayerWindowViewModel(AppGraph.playerController) }
        }
    }
}
