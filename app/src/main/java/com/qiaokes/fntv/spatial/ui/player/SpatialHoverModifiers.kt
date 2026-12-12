package com.qiaokes.fntv.spatial.ui.player

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.foundation.hover.tween

/**
 * Gaze-hover feedback for the slider handle only.
 *
 * Pointer Enter/Exit is not delivered by PICO's gaze cursor. SpatialHoverEffect
 * is driven by the system gaze hit test on this node's bounds; because the
 * node contains just the knob (and its halo), the track never scales.
 */
internal fun Modifier.sliderHandleHover(activeScale: Float = 1.35f): Modifier =
    spatialHoverEffect { context ->
        animation(
            tween(durationMillis = if (context.isActive) 130 else 110),
        ) {
            scale(
                if (context.isActive) activeScale else 1f,
                origin = TransformOrigin.Center,
            )
            alpha(if (context.isActive) 1f else 0.92f)
        }
    }
