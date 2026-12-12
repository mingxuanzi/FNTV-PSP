package com.qiaokes.fntv.spatial.ui.player

import android.graphics.Bitmap
import com.pico.spatial.core.ecs.video.CypressMediaPlayer
import com.qiaokes.fntv.spatial.domain.model.StereoMode
import com.qiaokes.fntv.spatial.domain.model.SubtitleSettings
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.Stereo2D3DPlaybackEngine

internal data class PlayerWindowUiState(
    val player: CypressMediaPlayer? = null,
    val stereoEngine: Stereo2D3DPlaybackEngine? = null,
    val ai2dTo3dActive: Boolean = false,
    val nativeStereoContent: Boolean = false,
    val ambientLightEnabled: Boolean = false,
    val superResolutionMode: SuperResolutionMode = SuperResolutionMode.OFF,
    val planKey: String? = null,
    val backendGeneration: Int = 0,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val error: String? = null,
) {
    val showsCaptionOverlay: Boolean
        get() = stereoEngine == null || nativeStereoContent

    val hasActiveBackend: Boolean
        get() = planKey != null && (stereoEngine != null || player != null)
}

internal fun PlayerUiState.windowState(
    backend: CypressMediaPlayer?,
    engine: Stereo2D3DPlaybackEngine?,
): PlayerWindowUiState {
    val windowOwned = plan != null && !shouldUseStage
    return PlayerWindowUiState(
        player = if (windowOwned) backend else null,
        stereoEngine = if (windowOwned) engine else null,
        ai2dTo3dActive = ai2dTo3dActive,
        nativeStereoContent = effectiveFormat().stereo != StereoMode.MONO,
        ambientLightEnabled = windowOwned && ambientLightEnabled &&
            engine?.directSurfaceMode == false,
        superResolutionMode = superResolutionMode,
        planKey = plan?.let { "${it.itemGuid}:${it.sourceIndex}:${it.target.url}" },
        backendGeneration = backendGeneration,
        videoWidth = videoWidth,
        videoHeight = videoHeight,
        error = error,
    )
}

internal data class WindowCaptions(
    val settings: SubtitleSettings,
    val text: String = "",
    val bitmap: Bitmap? = null,
    val position: Float = 0f,
    val size: Float = 0f,
    val bitmapHeight: Float = 0f,
)

internal fun PlayerUiState.windowCaptions() = WindowCaptions(
    text = subtitleText,
    settings = subtitleSettings,
    bitmap = subtitleBitmap,
    position = subtitleBitmapPosition,
    size = subtitleBitmapSize,
    bitmapHeight = subtitleBitmapHeight,
)

internal sealed interface PlayerWindowEvent {
    data object Attached : PlayerWindowEvent
    data object Detached : PlayerWindowEvent
    data object Unlock : PlayerWindowEvent
}
