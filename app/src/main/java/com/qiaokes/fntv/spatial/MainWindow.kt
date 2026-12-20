package com.qiaokes.fntv.spatial

import android.util.Log
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pico.spatial.ui.platform.containers.LocalWindowContainerParamsUpdater
import com.pico.spatial.ui.platform.containers.WindowContainerParamsUpdater
import com.pico.spatial.ui.platform.resize.CaptionBarType
import com.pico.spatial.ui.platform.resize.ContainerResizeRestriction
import com.pico.spatial.ui.platform.resize.SpatialContainerUtils
import com.qiaokes.fntv.spatial.platform.AppGraph
import com.qiaokes.fntv.spatial.ui.AppRoot
import com.qiaokes.fntv.spatial.ui.player.PlayerPhase
import com.qiaokes.fntv.spatial.ui.player.eyeAspect
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.map

private data class WindowPlaybackMode(
    val flatPlayback: Boolean = false,
    val targetSize: DpSize? = null,
)

@Composable
internal fun MainWindow(windowBounds: (Dp, Dp) -> Modifier) {
    val context = LocalActivity.current ?: LocalContext.current
    val intent = LocalActivity.current?.intent
    val framingWidth = if (AppGraph.debugBuild) {
        intent?.getIntExtra("debug_framing_width", 0)?.takeIf { it in 792..1584 }?.dp
    } else null
    val density = LocalDensity.current
    val paramsUpdater = LocalWindowContainerParamsUpdater.current

    val modeFlow = remember {
        AppGraph.playerController.state
            .map { state ->
                val flatPlayback = state.plan != null &&
                    state.phase != PlayerPhase.IDLE &&
                    !state.shouldUseStage
                WindowPlaybackMode(
                    flatPlayback = flatPlayback,
                    targetSize = if (flatPlayback) {
                        val size = resolvePlaybackWindowSize(state.eyeAspect())
                        if (framingWidth != null && framingWidth < size.width) {
                            DpSize(framingWidth, size.height * (framingWidth / size.width))
                        } else size
                    } else {
                        null
                    },
                )
            }
            .distinctUntilChanged()
    }
    val mode by modeFlow.collectAsStateWithLifecycle(initialValue = WindowPlaybackMode())
    var lastBrowseSizePx by remember { mutableStateOf<IntSize?>(null) }
    var wasFlatPlayback by remember { mutableStateOf(false) }
    // A recording can request the same uniformly scaled window as a manual resize.
    LaunchedEffect(framingWidth) {
        if (framingWidth == null) return@LaunchedEffect
        delay(500)
        if (mode.flatPlayback) return@LaunchedEffect
        val target = resolveBrowseWindowSize(framingWidth)
        with(density) {
            SpatialContainerUtils.resizeCurrentWindowContainer(
                context, target.width.roundToPx(), target.height.roundToPx()
            )
        }
    }

    // The shell still owns the material and floor shadow in both modes.
    LaunchedEffect(paramsUpdater) {
        runCatching {
            paramsUpdater.setResizeRestriction(ContainerResizeRestriction.UniformResizable)
        }.onFailure { error ->
            Log.w("FNTVWindow", "paramsUpdater failed", error)
        }
    }

    // PICO wakes the bottom logo on window interaction, including movie
    // attachment taps. Leave the initial browse caption to the manifest.
    LaunchedEffect(paramsUpdater) {
        snapshotFlow { mode.flatPlayback }.dropWhile { !it }.collectLatest { playing ->
            val type = if (playing) CaptionBarType.AutomaticHide else CaptionBarType.Default
            var result = paramsUpdater.setCaptionBarType(type)
            // A window resize can delay the SDK reply beyond its 100ms timeout.
            // A newer playback mode cancels this retry.
            if (result is WindowContainerParamsUpdater.UpdateResult.Failure && result.code == -3) {
                delay(250)
                result = paramsUpdater.setCaptionBarType(type)
            }
            if (result is WindowContainerParamsUpdater.UpdateResult.Failure) {
                Log.w("FNTVWindow", "Caption $type failed: ${result.code} ${result.reason}")
            }
        }
    }

    // Snap the window once to the video aspect when entering flat
    // playback (or when video resolution updates), and restore the
    // previous 9:5 browse size when exiting back to the library.
    LaunchedEffect(mode.flatPlayback, mode.targetSize) {
        val target = mode.targetSize
        if (mode.flatPlayback && target != null) {
            wasFlatPlayback = true
            val widthPx = with(density) { target.width.toPx().roundToInt() }
            val heightPx = with(density) { target.height.toPx().roundToInt() }
            val ok = runCatching {
                SpatialContainerUtils.resizeCurrentWindowContainer(context, widthPx, heightPx)
            }.getOrDefault(false)
            Log.i("FNTVWindow", "snap playback ${target.width}x${target.height} (${widthPx}x${heightPx}px) ok=$ok")
        } else if (!mode.flatPlayback && wasFlatPlayback) {
            wasFlatPlayback = false
            val savedWidthDp = lastBrowseSizePx?.width
                ?.takeIf { it > 0 }
                ?.let { with(density) { it.toDp() } }
                ?: BROWSE_DEFAULT_WIDTH
            val browseTarget = resolveBrowseWindowSize(savedWidthDp)
            val widthPx = with(density) { browseTarget.width.toPx().roundToInt() }
            val heightPx = with(density) { browseTarget.height.toPx().roundToInt() }
            val ok = runCatching {
                SpatialContainerUtils.resizeCurrentWindowContainer(context, widthPx, heightPx)
            }.getOrDefault(false)
            Log.i("FNTVWindow", "restore browse ${browseTarget.width}x${browseTarget.height} (${widthPx}x${heightPx}px) ok=$ok")
        }
    }

    val constraints = if (mode.flatPlayback) {
        windowBounds(PLAYBACK_MIN_WIDTH, PLAYBACK_MIN_HEIGHT)
    } else {
        windowBounds(BROWSE_MIN_WIDTH, BROWSE_MIN_HEIGHT)
    }

    BoxWithConstraints(
        modifier = constraints
            .fillMaxSize()
            .onSizeChanged { size ->
                if (!mode.flatPlayback && size.width > 0 && size.height > 0) {
                    lastBrowseSizePx = size
                }
            },
    ) {
        // Always keep a SINGLE AppRoot() composition slot across browse <-> playback
        // transitions so AppRoot never disposes/resets when mode.flatPlayback flips!
        // In browse mode, scale LocalDensity proportionally from the 1584x880 baseline
        // so every card, font, and control scales 1:1 with the window size.
        val browseScale = computeBrowseUiScale(maxWidth, maxHeight)
        val effectiveDensity = remember(density, mode.flatPlayback, browseScale) {
            if (mode.flatPlayback) {
                density
            } else {
                Density(
                    density = density.density * browseScale,
                    fontScale = density.fontScale,
                )
            }
        }
        CompositionLocalProvider(LocalDensity provides effectiveDensity) {
            AppRoot()
        }
    }
}
