package com.qiaokes.fntv.spatial.ui

import android.content.Intent
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.qiaokes.fntv.spatial.data.repository.AuthRepositoryImpl
import com.qiaokes.fntv.spatial.data.repository.MediaRepository
import com.qiaokes.fntv.spatial.domain.model.AccountConfig
import com.qiaokes.fntv.spatial.domain.model.ImmersiveEnvironment
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.player.PlayerController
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
            error = state.error,
        )
    }.distinctUntilChanged()

    suspend fun restoreAccount(
        debugIntent: Intent?,
        launchFnId: (String, String, String, String) -> Unit,
    ) {
        if (AppGraph.debugBuild) {
            val server = debugIntent?.getStringExtra("debug_server")
            val username = debugIntent?.getStringExtra("debug_username")
            val password = debugIntent?.getStringExtra("debug_password")
            if (!server.isNullOrBlank() && !username.isNullOrBlank() && !password.isNullOrBlank()) {
                runCatching {
                    withContext(Dispatchers.IO) {
                        auth.login(
                            server = server,
                            username = username,
                            password = password,
                            accessCode = debugIntent.getStringExtra("debug_access_code").orEmpty(),
                            useHttps = debugIntent.getBooleanExtra("debug_https", false),
                            trustAll = debugIntent.getBooleanExtra("debug_trust_all", true),
                        )
                    }
                }.onFailure { Log.w("FntvDebug", "debug login failed", it) }
            }
            val debugFnId = debugIntent?.getStringExtra("debug_fnid").orEmpty()
            if (debugFnId.isNotBlank() && !password.isNullOrBlank()) {
                val nativeOk = if (!username.isNullOrBlank()) {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            auth.login(
                                server = debugFnId,
                                username = username,
                                password = password,
                                accessCode = debugIntent.getStringExtra("debug_access_code").orEmpty(),
                                useHttps = true,
                                trustAll = debugIntent.getBooleanExtra("debug_trust_all", true),
                            )
                        }
                    }.onFailure { Log.w("FntvDebug", "native debug FNID login failed, falling back to WebView", it) }
                        .isSuccess
                } else {
                    false
                }
                if (!nativeOk) {
                    launchFnId(debugFnId, username.orEmpty(), password, debugIntent.getStringExtra("debug_access_code").orEmpty())
                }
            }
            // Token injection is the fastest way to restore an existing NAS session
            // without an uninstall clearing the encrypted account. Debug builds only.
            val token = debugIntent?.getStringExtra("debug_token").orEmpty()
            val domain = debugIntent?.getStringExtra("debug_domain").orEmpty()
            val accountName = debugIntent?.getStringExtra("debug_account")
                .orEmpty()
                .ifBlank { username.orEmpty() }
            if (token.isNotBlank() && domain.isNotBlank()) {
                runCatching {
                    AppGraph.configStore.saveAccount(
                        AccountConfig(
                            account = accountName.ifBlank { "debug_user" },
                            domain = domain,
                            token = token,
                            useHttps = domain.startsWith("https://"),
                            displayName = accountName.ifBlank { "debug_user" },
                        ),
                    )
                    Log.i("FntvDebug", "debug token session injected")
                }.onFailure { Log.w("FntvDebug", "debug token injection failed", it) }
            }
        }
        withContext(Dispatchers.IO) {
            runCatching { auth.restore() }
        }
        Log.i("FntvDebug", "account restored: ${auth.currentAccount() != null}")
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
            if (debugIntent?.hasExtra("debug_dolby_vision") == true) {
                player.setDolbyVision(debugIntent.getBooleanExtra("debug_dolby_vision", false))
            }
            if (debugIntent?.hasExtra("debug_spatial_audio") == true) {
                player.setSpatialAudio(debugIntent.getBooleanExtra("debug_spatial_audio", false))
            }
            val debugEnv = debugIntent?.getStringExtra("debug_immersive_env").orEmpty()
            if (debugEnv.isNotBlank()) {
                val env = ImmersiveEnvironment.fromStored(debugEnv)
                player.selectImmersiveEnvironment(env, enterIfInactive = true)
                val debugSeat = debugIntent?.getStringExtra("debug_immersive_seat").orEmpty()
                if (debugSeat.isNotBlank()) {
                    player.selectImmersiveSeat(env.seatById(debugSeat))
                }
            } else if (debugIntent?.getBooleanExtra("debug_cinema_mode", false) == true) {
                player.setCinemaMode(true)
            }
            debugIntent?.getFloatExtra("debug_env_brightness", -1f)
                ?.takeIf { it >= 0f }
                ?.let { player.setImmersiveEnvBrightness(it) }
            debugIntent?.getFloatExtra("debug_screen_light", -1f)
                ?.takeIf { it >= 0f }
                ?.let { player.setScreenLightIntensity(it) }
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
