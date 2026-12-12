package com.qiaokes.fntv.spatial.ui.player

internal data class PlayerStageUiState(
    val surfaceW: Int,
    val surfaceH: Int,
    val isDirectVr: Boolean,
) {
    // In zero-copy VR mode, SurfaceRenderTexture auto-adapts to decoded buffer size
    // without recreation; keep its lifecycle keys independent of onVideoSizeChanged
    // and FOV/distance/projection slider changes so playback never flickers or stalls.
    val surfaceKeyW = if (isDirectVr) 0 else surfaceW
    val surfaceKeyH = if (isDirectVr) 0 else surfaceH
}

internal fun PlayerUiState.stageSurface(isDirectVr: Boolean): PlayerStageUiState {
    val (surfaceW, surfaceH) = if (isDirectVr) {
        computeVrDirectSurfaceSize(
            sourceWidth = videoWidth,
            sourceHeight = videoHeight,
        )
    } else {
        computeCinemaSurfaceSize(
            sourceWidth = videoWidth,
            sourceHeight = videoHeight,
            ai2dTo3dActive = ai2dTo3dActive,
            srMode = superResolutionMode,
        )
    }
    return PlayerStageUiState(surfaceW, surfaceH, isDirectVr)
}

internal sealed interface PlayerStageEvent {
    data object Attached : PlayerStageEvent
    data object Detached : PlayerStageEvent
    data object Paused : PlayerStageEvent
    data object Close : PlayerStageEvent
}
