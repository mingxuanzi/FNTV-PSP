package com.qiaokes.fntv.spatial

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp

private const val BROWSE_ASPECT = 9f / 5f
internal val BROWSE_DEFAULT_WIDTH = 1584.dp
private val BROWSE_DEFAULT_HEIGHT = 880.dp
internal val BROWSE_MIN_WIDTH = 792.dp
internal val BROWSE_MIN_HEIGHT = 440.dp

internal val PLAYBACK_MIN_WIDTH = 480.dp
internal val PLAYBACK_MIN_HEIGHT = 270.dp
private val PLAYBACK_INITIAL_WIDTH = 1480.dp
private val PLAYBACK_SYSTEM_MAX_WIDTH = 2700.dp
private val PLAYBACK_SYSTEM_MAX_HEIGHT = 1800.dp

/**
 * Computes proportional UI scale factor relative to the 1584x880 browse design
 * baseline so elements shrink/grow 1:1 with the window container size.
 */
internal fun computeBrowseUiScale(windowWidth: Dp, windowHeight: Dp): Float {
    val scaleW = windowWidth.value / BROWSE_DEFAULT_WIDTH.value
    val scaleH = windowHeight.value / BROWSE_DEFAULT_HEIGHT.value
    val raw = minOf(scaleW, scaleH)
    return if (raw.isFinite() && raw > 0f) raw.coerceIn(0.45f, 2.50f) else 1f
}

/**
 * Normalizes a browse window width to the locked 9:5 (1.80:1) widescreen ratio
 * within valid Planar bounds so returning from any movie aspect restores exact 9:5.
 */
internal fun resolveBrowseWindowSize(preferredWidth: Dp = BROWSE_DEFAULT_WIDTH): DpSize {
    val maxWidthForAspect = minOf(PLAYBACK_SYSTEM_MAX_WIDTH, PLAYBACK_SYSTEM_MAX_HEIGHT * BROWSE_ASPECT)
    val width = preferredWidth.coerceIn(BROWSE_MIN_WIDTH, maxWidthForAspect)
    val height = (width / BROWSE_ASPECT).coerceIn(BROWSE_MIN_HEIGHT, PLAYBACK_SYSTEM_MAX_HEIGHT)
    return DpSize(width, height)
}

/**
 * Picks a crisp initial playback window matching the video eye aspect while
 * leaving ample headroom to scale up to the system Planar maximum or down to
 * a compact floating window.
 */
internal fun resolvePlaybackWindowSize(aspect: Float): DpSize {
    val safeAspect = if (aspect.isFinite() && aspect > 0.1f) aspect else 16f / 9f
    var width = PLAYBACK_INITIAL_WIDTH
    var height = width / safeAspect

    if (height > PLAYBACK_SYSTEM_MAX_HEIGHT) {
        height = PLAYBACK_SYSTEM_MAX_HEIGHT
        width = height * safeAspect
    }
    if (width > PLAYBACK_SYSTEM_MAX_WIDTH) {
        width = PLAYBACK_SYSTEM_MAX_WIDTH
        height = width / safeAspect
    }
    if (width < PLAYBACK_MIN_WIDTH) {
        width = PLAYBACK_MIN_WIDTH
        height = width / safeAspect
    }
    if (height < PLAYBACK_MIN_HEIGHT) {
        height = PLAYBACK_MIN_HEIGHT
        width = height * safeAspect
    }
    width = width.coerceIn(PLAYBACK_MIN_WIDTH, PLAYBACK_SYSTEM_MAX_WIDTH)
    height = height.coerceIn(PLAYBACK_MIN_HEIGHT, PLAYBACK_SYSTEM_MAX_HEIGHT)
    return DpSize(width, height)
}
