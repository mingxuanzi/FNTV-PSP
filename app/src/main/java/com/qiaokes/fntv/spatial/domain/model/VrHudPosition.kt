package com.qiaokes.fntv.spatial.domain.model

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Absolute Stage coordinates in metres, with +Y up and +Z toward the viewer at home. */
data class VrHudPosition(val x: Float, val y: Float, val z: Float) {
    val isFinite: Boolean get() = x.isFinite() && y.isFinite() && z.isFinite()

    fun translated(dx: Float, dy: Float, dz: Float): VrHudPosition =
        VrHudPosition(x + dx, y + dy, z + dz).takeIf { it.isFinite } ?: this

    companion object {
        const val EYE_HEIGHT = 1.65f
        val Home = fromLegacy(0f, 0f)

        // Older builds stored two arc lengths on a 1.45 m sphere. Decode once so
        // the first launch after upgrading preserves the user's actual position.
        fun fromLegacy(horizontal: Float, vertical: Float): VrHudPosition {
            val radius = 1.45f
            val yaw = horizontal / radius
            val pitch = atan2(-0.50f, radius) + vertical / radius
            val horizontalRadius = radius * cos(pitch)
            return VrHudPosition(
                horizontalRadius * sin(yaw),
                EYE_HEIGHT + radius * sin(pitch),
                -horizontalRadius * cos(yaw),
            )
        }
    }
}
