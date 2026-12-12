package com.qiaokes.fntv.spatial.ui

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.qiaokes.fntv.spatial.data.repository.AuthRepositoryImpl
import com.qiaokes.fntv.spatial.data.repository.MediaRepository
import com.qiaokes.fntv.spatial.domain.model.AccountConfig
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.player.PlayerController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Data work runs in the caller's lifecycle. The window owns navigation and Activity effects. */
internal class AppViewModel(
    private val auth: AuthRepositoryImpl,
    private val media: MediaRepository,
    val player: PlayerController,
) : ViewModel() {
    val account = auth.account
    val playback = player.state.map { state ->
        AppUiState(
            hasPlan = state.plan != null,
            shouldUseStage = state.shouldUseStage,
            phase = state.phase,
        )
    }.distinctUntilChanged()

    suspend fun restore() {
        try {
            withContext(Dispatchers.IO) { auth.restore() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Leave the login screen and offline library available when restoration fails.
        }
    }

    suspend fun handleDebugPlayback(
        debugIntent: Intent?,
        account: AccountConfig?,
        onOpen: (String, Int, String?) -> Unit,
    ) {
        if (!AppGraph.debugBuild) return
        var guid = debugIntent?.getStringExtra("debug_play_guid").orEmpty()
        val activeAccount = account ?: auth.currentAccount()
        // Debug-only: "continue:N" plays the N-th continue-watching item (headset automation).
        if (activeAccount != null && guid.startsWith("continue:")) {
            val index = guid.removePrefix("continue:").toIntOrNull() ?: 0
            val items = runCatching {
                withContext(Dispatchers.IO) { media.continueWatching() }
            }.getOrDefault(emptyList())
            guid = items.getOrNull(index)?.guid.orEmpty()
        }
        if (activeAccount != null && guid.isNotBlank()) {
            val debug3dLevel = debugIntent?.getStringExtra("debug_3d_level").orEmpty()
            val enableAi2d3d = debugIntent?.getBooleanExtra("debug_ai_2d3d", false) == true
            if (debug3dLevel.isNotBlank()) {
                player.setStereo3DLevel(Stereo3DLevel.fromStored(debug3dLevel))
            } else if (enableAi2d3d) {
                player.setStereo3DLevel(Stereo3DLevel.STANDARD)
            }
            val debugSr = debugIntent?.getStringExtra("debug_sr").orEmpty()
            if (debugSr.isNotBlank()) {
                player.setSuperResolutionMode(SuperResolutionMode.fromStored(debugSr))
            }
            val debugStartSec = debugIntent?.getIntExtra("debug_start_sec", 0)?.coerceAtLeast(0) ?: 0
            debugIntent?.getFloatExtra("debug_hdr_brightness", -1f)
                ?.takeIf { it >= 0f }
                ?.let { player.setHdrBrightness(it) }
            debugIntent?.getFloatExtra("debug_saturation", -1f)
                ?.takeIf { it >= 0f }
                ?.let { player.setVideoSaturation(it) }
            debugIntent?.getFloatExtra("debug_contrast", -1f)
                ?.takeIf { it >= 0f }
                ?.let { player.setVideoContrast(it) }
            debugIntent?.getIntExtra("debug_high_nits_clip", -1)
                ?.takeIf { it >= 0 }
                ?.let { player.setHighNitsClip(it) }
            player.debugFrameCapturePath =
                debugIntent?.getStringExtra("debug_frame_path")
            onOpen(guid, debugStartSec, debugIntent?.getStringExtra("debug_subtitle"))
        }
    }

    companion object {
        val Factory = viewModelFactory {
            initializer { AppViewModel(AppGraph.authRepository, AppGraph.mediaRepository, AppGraph.playerController) }
        }
    }
}
