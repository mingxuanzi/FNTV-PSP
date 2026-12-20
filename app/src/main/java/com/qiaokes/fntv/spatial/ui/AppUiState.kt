package com.qiaokes.fntv.spatial.ui

import com.qiaokes.fntv.spatial.ui.player.PlayerPhase

internal sealed interface AppScreen {
    data object Home : AppScreen
    data object Account : AppScreen
    data class Library(
        val guid: String,
        val title: String,
        val ancestorGuid: String = "",
        val isFolder: Boolean = false,
    ) : AppScreen
    data class Detail(val guid: String) : AppScreen
}

internal data class AppUiState(
    val hasPlan: Boolean = false,
    val shouldUseStage: Boolean = true,
    val phase: PlayerPhase = PlayerPhase.IDLE,
    val error: String? = null,
)
