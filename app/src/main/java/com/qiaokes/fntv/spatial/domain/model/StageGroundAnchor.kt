package com.qiaokes.fntv.spatial.domain.model

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One-shot Stage ground & viewer anchor captured when entering `FNTVPlayerStage`
 * (or after system recenter / warm resume / manual re-anchor).
 *
 * Coordinates are in Stage / SpatialView space (right-handed Y-up meters).
 * The viewer's eye sits at `(anchorX, eyeY, anchorZ)` with horizontal facing [yawRad]
 * around `+Y` (0 = looking down `-Z`, +PI/2 = looking down `-X`).
 */
data class StageAnchorPose(
    val anchorX: Float = 0f,
    val eyeY: Float = VrHudPosition.EYE_HEIGHT,
    val anchorZ: Float = 0f,
    val yawRad: Float = 0f,
    val floorY: Float = 0f,
) {
    val isFinite: Boolean
        get() = anchorX.isFinite() &&
            eyeY.isFinite() &&
            anchorZ.isFinite() &&
            yawRad.isFinite() &&
            floorY.isFinite()

    val headHeightAboveFloor: Float
        get() = (eyeY - floorY).coerceIn(MIN_HEAD_HEIGHT_M, MAX_HEAD_HEIGHT_M)

    val eyePosition: VrHudPosition
        get() = VrHudPosition(anchorX, eyeY, anchorZ)

    /** Maps a canonical Stage coordinate (viewer at `(0, EYE_HEIGHT, 0)` facing `-Z`) into live Stage space. */
    fun canonicalToStage(canonical: VrHudPosition): VrHudPosition {
        val lx = canonical.x
        val ly = canonical.y - VrHudPosition.EYE_HEIGHT
        val lz = canonical.z
        val c = cos(yawRad)
        val s = sin(yawRad)
        return VrHudPosition(
            x = anchorX + lx * c + lz * s,
            y = eyeY + ly,
            z = anchorZ - lx * s + lz * c,
        )
    }

    /** Inverse of [canonicalToStage] for persisting user-dragged HUD positions independent of room location. */
    fun stageToCanonical(stage: VrHudPosition): VrHudPosition {
        val dx = stage.x - anchorX
        val dy = stage.y - eyeY
        val dz = stage.z - anchorZ
        val c = cos(yawRad)
        val s = sin(yawRad)
        return VrHudPosition(
            x = dx * c - dz * s,
            y = VrHudPosition.EYE_HEIGHT + dy,
            z = dx * s + dz * c,
        )
    }

    companion object {
        const val MIN_HEAD_HEIGHT_M = 0.40f
        const val MAX_HEAD_HEIGHT_M = 2.35f
        val Default = StageAnchorPose()
    }
}

data class HmdPoseSample(
    val x: Float,
    val y: Float,
    val z: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
    val elapsedMs: Long,
)

data class FloorPlaneCandidate(
    val x: Float,
    val y: Float,
    val z: Float,
    val extentX: Float,
    val extentZ: Float,
    val isFloorSemantic: Boolean,
    val isHorizontalUpward: Boolean,
)

/**
 * Extracts horizontal yaw (radians around `+Y`) from an HMD orientation quaternion.
 * Uses right-handed convention where local `(0, 0, -1)` is forward and `0` rad faces `-Z`.
 * Falls back to local `+Y` when looking nearly straight up or down (e.g., lying flat).
 */
fun extractHorizontalYawRad(qx: Float, qy: Float, qz: Float, qw: Float): Float {
    if (!qx.isFinite() || !qy.isFinite() || !qz.isFinite() || !qw.isFinite()) return 0f
    val norm = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
    if (!norm.isFinite() || norm < 1e-5f) return 0f
    val x = qx / norm
    val y = qy / norm
    val z = qz / norm
    val w = qw / norm

    // Rotate local forward (0, 0, -1) by unit quaternion (x, y, z, w).
    val fwdX = -2f * (w * y + x * z)
    val fwdY = 2f * (w * x - y * z)
    val fwdZ = -(1f - 2f * (x * x + y * y))
    if (hypot(fwdX, fwdZ) >= 0.15f) {
        return atan2(-fwdX, -fwdZ)
    }

    // Gimbal fallback: rotate local +Y (0, 1, 0) by unit quaternion.
    val upX = 2f * (x * y - w * z)
    val upZ = 2f * (y * z + w * x)
    val dirX = if (fwdY >= 0f) -upX else upX
    val dirZ = if (fwdY >= 0f) -upZ else upZ
    return if (hypot(dirX, dirZ) >= 1e-4f) atan2(-dirX, -dirZ) else 0f
}

/**
 * Picks the most reliable physical floor Y coordinate beneath the HMD from detected planes.
 * Returns `null` when no plausible floor plane is available.
 */
fun selectFloorY(
    hmdX: Float,
    hmdY: Float,
    hmdZ: Float,
    planes: List<FloorPlaneCandidate>,
): Float? {
    if (!hmdX.isFinite() || !hmdY.isFinite() || !hmdZ.isFinite()) return null
    val eligible = planes.filter { candidate ->
        candidate.x.isFinite() &&
            candidate.y.isFinite() &&
            candidate.z.isFinite() &&
            candidate.extentX.isFinite() &&
            candidate.extentZ.isFinite() &&
            candidate.extentX >= 0f &&
            candidate.extentZ >= 0f &&
            (candidate.isFloorSemantic || candidate.isHorizontalUpward) &&
            (hmdY - candidate.y) in 0.35f..2.50f
    }
    if (eligible.isEmpty()) return null

    val semanticFloors = eligible.filter { it.isFloorSemantic }
    if (semanticFloors.isNotEmpty()) {
        val covering = semanticFloors.filter { candidate ->
            hypot(hmdX - candidate.x, hmdZ - candidate.z) <=
                maxOf(candidate.extentX, candidate.extentZ) * 0.65f + 0.50f
        }
        val coveringPick = covering.minWithOrNull(
            compareBy<FloorPlaneCandidate> { hypot(hmdX - it.x, hmdZ - it.z) }
                .thenBy { it.y },
        )
        if (coveringPick != null) return coveringPick.y

        val nearest = semanticFloors
            .filter { hypot(hmdX - it.x, hmdZ - it.z) <= 6.0f }
            .minWithOrNull(
                compareBy<FloorPlaneCandidate> { hypot(hmdX - it.x, hmdZ - it.z) }
                    .thenBy { it.y },
            )
        if (nearest != null) return nearest.y
    }

    val genericFloors = eligible.filter { candidate ->
        candidate.isHorizontalUpward &&
            candidate.extentX * candidate.extentZ >= 0.8f &&
            hypot(hmdX - candidate.x, hmdZ - candidate.z) <= 4.0f &&
            (hmdY - candidate.y) in 0.55f..2.30f
    }
    return genericFloors.minByOrNull { it.y }?.y
}

private fun isValidHmdSample(s: HmdPoseSample): Boolean =
    s.x.isFinite() &&
        s.y.isFinite() &&
        s.z.isFinite() &&
        s.qx.isFinite() &&
        s.qy.isFinite() &&
        s.qz.isFinite() &&
        s.qw.isFinite() &&
        !(
            abs(s.x) < 1e-4f &&
                abs(s.y) < 1e-4f &&
                abs(s.z) < 1e-4f &&
                abs(s.qx) < 1e-4f &&
                abs(s.qy) < 1e-4f &&
                abs(s.qz) < 1e-4f &&
                abs(s.qw - 1f) < 1e-4f
            ) &&
        !(abs(s.x) < 1e-4f && abs(s.y) < 1e-4f && abs(s.z) < 1e-4f)

/**
 * Returns `true` when the trailing valid HMD samples have stabilized within a tight
 * envelope for at least [minSpanMs] and [minSamples] readings, allowing entry anchoring
 * to finish immediately instead of waiting out the full settle window.
 */
fun hasConvergedStageAnchor(
    samples: List<HmdPoseSample>,
    minSamples: Int = 4,
    minSpanMs: Long = 120L,
): Boolean {
    val requiredSamples = minSamples.coerceAtLeast(1)
    val valid = samples.filter(::isValidHmdSample)
    if (valid.size < requiredSamples) return false

    val tail = valid.last()
    val tailYaw = extractHorizontalYawRad(tail.qx, tail.qy, tail.qz, tail.qw)
    var clusterCount = 0
    var earliestMs = tail.elapsedMs

    for (i in valid.lastIndex downTo 0) {
        val sample = valid[i]
        val yaw = extractHorizontalYawRad(sample.qx, sample.qy, sample.qz, sample.qw)
        val tightCluster = abs(sample.x - tail.x) <= 0.025f &&
            abs(sample.y - tail.y) <= 0.02f &&
            abs(sample.z - tail.z) <= 0.025f &&
            abs(shortestAngleDiffRad(yaw, tailYaw)) <= 0.06f
        if (!tightCluster) break
        clusterCount++
        earliestMs = sample.elapsedMs
    }

    return clusterCount >= requiredSamples && (tail.elapsedMs - earliestMs) >= minSpanMs
}

/**
 * Computes a settled [StageAnchorPose] from the contiguous stable tail cluster of [samples].
 * Sampling from the tail avoids locking onto a stale pre-recenter plateau reported during
 * delayed reference-frame transitions on PICO OS warm resumes.
 */
fun resolveStageAnchor(
    samples: List<HmdPoseSample>,
    detectedFloorY: Float? = null,
): StageAnchorPose? {
    val valid = samples.filter(::isValidHmdSample)
    if (valid.isEmpty()) return null

    val tail = valid.last()
    val tailYaw = extractHorizontalYawRad(tail.qx, tail.qy, tail.qz, tail.qw)

    var sumX = 0f
    var sumY = 0f
    var sumZ = 0f
    var sumSin = 0f
    var sumCos = 0f
    var count = 0

    for (i in valid.lastIndex downTo 0) {
        val sample = valid[i]
        val yaw = extractHorizontalYawRad(sample.qx, sample.qy, sample.qz, sample.qw)
        val withinCluster = abs(sample.x - tail.x) <= 0.04f &&
            abs(sample.y - tail.y) <= 0.03f &&
            abs(sample.z - tail.z) <= 0.04f &&
            abs(shortestAngleDiffRad(yaw, tailYaw)) <= 0.09f
        if (!withinCluster) break
        sumX += sample.x
        sumY += sample.y
        sumZ += sample.z
        sumSin += sin(yaw)
        sumCos += cos(yaw)
        count++
    }

    if (count == 0) return null
    val avgX = sumX / count
    val avgY = sumY / count
    val avgZ = sumZ / count
    val avgYaw = if (hypot(sumSin, sumCos) >= 1e-5f) atan2(sumSin, sumCos) else tailYaw

    val floorY: Float
    val eyeY: Float
    if (detectedFloorY != null && detectedFloorY.isFinite()) {
        floorY = detectedFloorY
        eyeY = floorY + (avgY - floorY).coerceIn(
            StageAnchorPose.MIN_HEAD_HEIGHT_M,
            StageAnchorPose.MAX_HEAD_HEIGHT_M,
        )
    } else {
        floorY = 0f
        eyeY = avgY
    }

    return StageAnchorPose(
        anchorX = avgX,
        eyeY = eyeY,
        anchorZ = avgZ,
        yawRad = avgYaw,
        floorY = floorY,
    ).takeIf { it.isFinite }
}

private fun shortestAngleDiffRad(a: Float, b: Float): Float {
    val twoPi = (2.0 * PI).toFloat()
    var diff = (a - b) % twoPi
    if (diff > PI.toFloat()) diff -= twoPi
    if (diff < -PI.toFloat()) diff += twoPi
    return diff
}
