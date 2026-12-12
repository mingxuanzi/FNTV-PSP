package com.qiaokes.fntv.spatial.ui.player

import com.qiaokes.fntv.spatial.domain.model.VrHudPosition
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

internal data class VrHudPose(
    val position: VrHudPosition,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
) {
    /** Rotate a panel-local offset into Stage axes, then translate to the panel. */
    fun localPoint(x: Float, y: Float, z: Float): VrHudPosition {
        val tx = 2f * (qy * z - qz * y)
        val ty = 2f * (qz * x - qx * z)
        val tz = 2f * (qx * y - qy * x)
        return position.translated(
            x + qw * tx + qy * tz - qz * ty,
            y + qw * ty + qz * tx - qx * tz,
            z + qw * tz + qx * ty - qy * tx,
        )
    }
}

/** Face the eye without rolling or projecting the position onto a sphere. */
internal fun computeVrHudPose(position: VrHudPosition): VrHudPose {
    val horizontal = hypot(position.x, position.z)
    val yaw = if (horizontal == 0f) 0f else atan2(-position.x, -position.z)
    val pitch = atan2(position.y - VrHudPosition.EYE_HEIGHT, horizontal)
    val sy = sin(yaw * 0.5f)
    val cy = cos(yaw * 0.5f)
    val sp = sin(pitch * 0.5f)
    val cp = cos(pitch * 0.5f)
    return VrHudPose(position, cy * sp, sy * cp, -sy * sp, cy * cp)
}

internal enum class AnchorSource { COLLIDER, PANEL }

/** The collider and Compose handle can see the same pinch. Only its owner moves the bar. */
internal class VrHudDrag(initial: VrHudPosition) {
    var position = initial
        private set
    // The SDK reports attachment input in its local coordinate system. Keep both
    // the input surface and the axes used to interpret its deltas fixed until up.
    var inputPose = computeVrHudPose(initial)
        private set
    private var owner: AnchorSource? = null
    private var displacement = VrHudPosition(0f, 0f, 0f)

    fun sync(saved: VrHudPosition) {
        if (owner != null || !saved.isFinite) return
        position = saved
        inputPose = computeVrHudPose(saved)
    }

    fun begin(source: AnchorSource): Boolean {
        if (owner != null) return false
        displacement = VrHudPosition(0f, 0f, 0f)
        owner = source
        return true
    }

    fun move(source: AnchorSource, dx: Float, dy: Float, dz: Float, metresPerPixel: Float): Boolean {
        if (owner != source) return false
        val offset = displacement.translated(dx * metresPerPixel, -dy * metresPerPixel, dz * metresPerPixel)
        if (offset == displacement) return false
        displacement = offset
        val next = when (source) {
            AnchorSource.PANEL -> inputPose.localPoint(offset.x, offset.y, offset.z)
            AnchorSource.COLLIDER -> inputPose.position.translated(offset.x, offset.y, offset.z)
        }
        if (position == next) return false
        position = next
        return true
    }

    /** Hiding the entire HUD releases any active input before its target disappears. */
    fun end(source: AnchorSource? = null): Boolean {
        if (owner == null || (source != null && owner != source)) return false
        owner = null
        inputPose = computeVrHudPose(position)
        return true
    }
}
