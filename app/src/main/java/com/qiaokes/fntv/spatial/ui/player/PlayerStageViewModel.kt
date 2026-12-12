package com.qiaokes.fntv.spatial.ui.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.qiaokes.fntv.spatial.platform.AppGraph

/** The Stage owns its lifecycle callbacks. Playback itself belongs to both hosts. */
internal class PlayerStageViewModel(val controller: PlayerController) : ViewModel() {
    val state = controller.state

    fun onEvent(event: PlayerStageEvent) {
        when (event) {
            PlayerStageEvent.Attached -> controller.attachStage()
            PlayerStageEvent.Detached -> controller.onStageDisposed()
            PlayerStageEvent.Paused -> if (controller.hasStageSurface()) controller.pause(report = true)
            PlayerStageEvent.Close -> controller.stop()
        }
    }

    companion object {
        val Factory = viewModelFactory {
            initializer { PlayerStageViewModel(AppGraph.playerController) }
        }
    }
}
