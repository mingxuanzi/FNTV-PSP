package com.qiaokes.fntv.spatial

import android.content.SharedPreferences
import com.qiaokes.fntv.spatial.data.local.ConfigStore
import com.qiaokes.fntv.spatial.domain.model.FloorPlaneCandidate
import com.qiaokes.fntv.spatial.domain.model.HmdPoseSample
import com.qiaokes.fntv.spatial.domain.model.ImmersiveEnvironment
import com.qiaokes.fntv.spatial.domain.model.StageAnchorPose
import com.qiaokes.fntv.spatial.domain.model.VrHudPosition
import com.qiaokes.fntv.spatial.domain.model.computeImmersiveRootPose
import com.qiaokes.fntv.spatial.domain.model.extractHorizontalYawRad
import com.qiaokes.fntv.spatial.domain.model.hasConvergedStageAnchor
import com.qiaokes.fntv.spatial.domain.model.resolveStageAnchor
import com.qiaokes.fntv.spatial.domain.model.selectFloorY
import com.qiaokes.fntv.spatial.ui.player.AnchorSource
import com.qiaokes.fntv.spatial.ui.player.VrHudDrag
import com.qiaokes.fntv.spatial.ui.player.computeVrHudPose
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StageGroundAnchorTest {
    private fun quatAxisAngle(ax: Float, ay: Float, az: Float, rad: Float): FloatArray {
        val len = sqrt(ax * ax + ay * ay + az * az)
        val half = rad * 0.5f
        val s = sin(half) / len
        return floatArrayOf(ax * s, ay * s, az * s, cos(half))
    }

    private fun mulQuat(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
        a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
        a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
        a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
        a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2],
    )

    private fun angleDiff(a: Float, b: Float): Float {
        val twoPi = (2.0 * PI).toFloat()
        var d = (a - b) % twoPi
        if (d > PI.toFloat()) d -= twoPi
        if (d < -PI.toFloat()) d += twoPi
        return d
    }

    @Test
    fun extractHorizontalYawHandlesCardinalsTiltAndGimbalFallbacks() {
        val deg = (PI / 180.0).toFloat()
        val cardinals = listOf(0f, 90f * deg, -90f * deg, 180f * deg, -135f * deg, 37f * deg)
        for (yaw in cardinals) {
            val q = quatAxisAngle(0f, 1f, 0f, yaw)
            assertEquals("yaw=$yaw", 0f, angleDiff(yaw, extractHorizontalYawRad(q[0], q[1], q[2], q[3])), 1e-3f)

            // Combine with pitch (25 deg) and roll (-18 deg); horizontal yaw stays invariant.
            val pitch = quatAxisAngle(1f, 0f, 0f, 25f * deg)
            val roll = quatAxisAngle(0f, 0f, 1f, -18f * deg)
            val tilted = mulQuat(q, mulQuat(pitch, roll))
            assertEquals("tilted yaw=$yaw", 0f, angleDiff(yaw, extractHorizontalYawRad(tilted[0], tilted[1], tilted[2], tilted[3])), 1e-3f)
        }

        // Looking straight up (+90 deg pitch) while lying facing +90 deg yaw (-X).
        val yawUp = 90f * deg
        val qLookUp = mulQuat(quatAxisAngle(0f, 1f, 0f, yawUp), quatAxisAngle(1f, 0f, 0f, 90f * deg))
        assertEquals(0f, angleDiff(yawUp, extractHorizontalYawRad(qLookUp[0], qLookUp[1], qLookUp[2], qLookUp[3])), 1e-3f)

        // Looking straight down (-90 deg pitch) while facing -60 deg yaw.
        val yawDown = -60f * deg
        val qLookDown = mulQuat(quatAxisAngle(0f, 1f, 0f, yawDown), quatAxisAngle(1f, 0f, 0f, -90f * deg))
        assertEquals(0f, angleDiff(yawDown, extractHorizontalYawRad(qLookDown[0], qLookDown[1], qLookDown[2], qLookDown[3])), 1e-3f)

        // Degenerate / non-finite quaternions return 0 safely.
        assertEquals(0f, extractHorizontalYawRad(0f, 0f, 0f, 0f), 0f)
        assertEquals(0f, extractHorizontalYawRad(Float.NaN, 0f, 0f, 1f), 0f)
    }

    @Test
    fun resolveStageAnchorRejectsInvalidSamplesAndUsesSettledTailAfterRecenterJump() {
        assertNull(resolveStageAnchor(emptyList()))
        assertNull(
            resolveStageAnchor(
                listOf(
                    HmdPoseSample(0f, 0f, 0f, 0f, 0f, 0f, 1f, 0L),
                    HmdPoseSample(Float.NaN, 1.5f, 0f, 0f, 0f, 0f, 1f, 30L),
                    HmdPoseSample(0f, 0f, 0f, 0f, 0.7f, 0f, 0.7f, 60L),
                ),
            ),
        )

        val deg = (PI / 180.0).toFloat()
        val oldQ = quatAxisAngle(0f, 1f, 0f, 20f * deg)
        val newQ1 = quatAxisAngle(0f, 1f, 0f, 178f * deg)
        val newQ2 = quatAxisAngle(0f, 1f, 0f, -178f * deg)
        val samples = buildList {
            // Stale pre-recenter standing plateau (1.52m).
            repeat(8) { i ->
                add(HmdPoseSample(0.2f, 1.52f, -0.3f, oldQ[0], oldQ[1], oldQ[2], oldQ[3], i * 40L))
            }
            // Delayed transition to seated pose (0.91m) with yaw wrapping across +-180 deg.
            add(HmdPoseSample(1.80f, 0.90f, 2.40f, newQ1[0], newQ1[1], newQ1[2], newQ1[3], 800L))
            add(HmdPoseSample(1.82f, 0.92f, 2.42f, newQ2[0], newQ2[1], newQ2[2], newQ2[3], 840L))
            add(HmdPoseSample(1.81f, 0.91f, 2.41f, newQ1[0], newQ1[1], newQ1[2], newQ1[3], 880L))
            add(HmdPoseSample(1.81f, 0.91f, 2.41f, newQ2[0], newQ2[1], newQ2[2], newQ2[3], 920L))
        }
        val settled = resolveStageAnchor(samples)
        assertNotNull(settled)
        settled!!
        assertEquals(1.81f, settled.anchorX, 0.01f)
        assertEquals(0.91f, settled.eyeY, 0.01f)
        assertEquals(2.41f, settled.anchorZ, 0.01f)
        assertEquals(0f, angleDiff(PI.toFloat(), settled.yawRad), 0.02f)
        assertEquals(0f, settled.floorY, 1e-4f)
        assertEquals(0.91f, settled.headHeightAboveFloor, 0.01f)

        // Detected floor shifts floorY and clamps extreme head heights into [0.40, 2.35].
        val raisedFloor = resolveStageAnchor(samples, detectedFloorY = -0.20f)!!
        assertEquals(-0.20f, raisedFloor.floorY, 1e-4f)
        assertEquals(0.91f, raisedFloor.eyeY, 0.01f)
        assertEquals(1.11f, raisedFloor.headHeightAboveFloor, 0.01f)

        val clampedLow = resolveStageAnchor(
            listOf(HmdPoseSample(1f, 0.10f, 1f, 0f, 0f, 0f, 1f, 0L)),
            detectedFloorY = 0f,
        )!!
        assertEquals(StageAnchorPose.MIN_HEAD_HEIGHT_M, clampedLow.eyeY, 1e-4f)

        val clampedHigh = resolveStageAnchor(
            listOf(HmdPoseSample(1f, 2.90f, 1f, 0f, 0f, 0f, 1f, 0L)),
            detectedFloorY = 0f,
        )!!
        assertEquals(StageAnchorPose.MAX_HEAD_HEIGHT_M, clampedHigh.eyeY, 1e-4f)
    }

    @Test
    fun selectFloorYPrefersSemanticFloorUnderUserAndIgnoresTablesAndSofas() {
        assertNull(selectFloorY(0f, 1.2f, 0f, emptyList()))

        val candidates = listOf(
            // Coffee table beneath user's line of sight (not floor).
            FloorPlaneCandidate(x = 0.2f, y = 0.45f, z = -0.2f, extentX = 1.2f, extentZ = 0.8f, isFloorSemantic = false, isHorizontalUpward = true),
            // Raised sofa seat.
            FloorPlaneCandidate(x = 1.5f, y = 0.42f, z = 2.0f, extentX = 2.2f, extentZ = 0.9f, isFloorSemantic = false, isHorizontalUpward = true),
            // Sunken living room semantic floor covering user at (1.5, 1.15, 2.0).
            FloorPlaneCandidate(x = 1.6f, y = -0.18f, z = 1.8f, extentX = 4.5f, extentZ = 4.0f, isFloorSemantic = true, isHorizontalUpward = true),
            // Distant semantic floor in another room.
            FloorPlaneCandidate(x = 8.0f, y = 0.25f, z = 0.0f, extentX = 3.0f, extentZ = 3.0f, isFloorSemantic = true, isHorizontalUpward = true),
        )
        assertEquals(-0.18f, selectFloorY(1.5f, 1.15f, 2.0f, candidates)!!, 1e-4f)

        // When no semantic FLOOR exists, pick lowest sufficiently large horizontal upward plane.
        val genericOnly = listOf(
            FloorPlaneCandidate(x = 0f, y = 0.50f, z = 0f, extentX = 2.0f, extentZ = 2.0f, isFloorSemantic = false, isHorizontalUpward = true),
            FloorPlaneCandidate(x = 0.5f, y = 0.05f, z = 0.2f, extentX = 3.0f, extentZ = 3.0f, isFloorSemantic = false, isHorizontalUpward = true),
            FloorPlaneCandidate(x = 0f, y = -0.10f, z = 0f, extentX = 0.3f, extentZ = 0.3f, isFloorSemantic = false, isHorizontalUpward = true),
        )
        assertEquals(0.05f, selectFloorY(0f, 1.30f, 0f, genericOnly)!!, 1e-4f)
    }

    @Test
    fun immersiveRootPoseAdaptsEveryEnvironmentAndSeatToMovedRotatedAndSeatedAnchors() {
        val deg = (PI / 180.0).toFloat()
        val anchors = listOf(
            StageAnchorPose(anchorX = 2.3f, eyeY = 0.72f, anchorZ = -1.7f, yawRad = 90f * deg, floorY = 0f),
            StageAnchorPose(anchorX = -1.8f, eyeY = 1.15f, anchorZ = 3.2f, yawRad = -135f * deg, floorY = -0.10f),
            StageAnchorPose(anchorX = 0.6f, eyeY = 1.72f, anchorZ = 1.4f, yawRad = 180f * deg, floorY = 0.05f),
        )
        for (anchor in anchors) {
            val viewFwdX = -sin(anchor.yawRad)
            val viewFwdZ = -cos(anchor.yawRad)
            for (env in ImmersiveEnvironment.entries) {
                for (seat in env.seats) {
                    val pose = computeImmersiveRootPose(seat, anchor)
                    // Gravity stays strictly vertical (zero pitch / zero roll).
                    assertEquals(0f, pose.qx, 1e-6f)
                    assertEquals(0f, pose.qz, 1e-6f)

                    val (ex, ey, ez) = pose.roomToStage(seat.eyeX, seat.eyeY, seat.eyeZ)
                    assertEquals("${env.id}/${seat.id} eyeX", anchor.anchorX, ex, 1e-3f)
                    assertEquals("${env.id}/${seat.id} eyeY", anchor.eyeY, ey, 1e-3f)
                    assertEquals("${env.id}/${seat.id} eyeZ", anchor.anchorZ, ez, 1e-3f)

                    // Screen sits well ahead along the viewer's anchored forward vector.
                    val (sx, _, sz) = pose.roomToStage(env.screen.centerX, env.screen.centerY, env.screen.centerZ)
                    val dx = sx - anchor.anchorX
                    val dz = sz - anchor.anchorZ
                    val forwardProj = dx * viewFwdX + dz * viewFwdZ
                    assertTrue("${env.id}/${seat.id} screen must be ahead (proj=$forwardProj)", forwardProj > 2.5f)
                    val lateral = abs(dx * (-viewFwdZ) + dz * viewFwdX)
                    assertTrue(
                        "${env.id}/${seat.id} screen must stay centered in sightline (ratio=${lateral / forwardProj})",
                        lateral / forwardProj < 0.35f,
                    )
                }
            }
        }
    }

    @Test
    fun hudCanonicalRoundTripAndOffOriginFacingPoseStayRollFree() {
        val deg = (PI / 180.0).toFloat()
        val anchor = StageAnchorPose(anchorX = -1.6f, eyeY = 1.05f, anchorZ = 2.8f, yawRad = 123f * deg, floorY = -0.15f)
        val canonicalSamples = listOf(
            VrHudPosition.Home,
            VrHudPosition(0.8f, 1.4f, -2.2f),
            VrHudPosition(-1.2f, 2.1f, 0.7f),
        )
        for (canonical in canonicalSamples) {
            val stagePos = anchor.canonicalToStage(canonical)
            val roundTrip = anchor.stageToCanonical(stagePos)
            assertEquals(canonical.x, roundTrip.x, 1e-4f)
            assertEquals(canonical.y, roundTrip.y, 1e-4f)
            assertEquals(canonical.z, roundTrip.z, 1e-4f)

            val eye = anchor.eyePosition
            val pose = computeVrHudPose(stagePos, eye)
            val dx = stagePos.x - eye.x
            val dy = stagePos.y - eye.y
            val dz = stagePos.z - eye.z
            val radius = sqrt(dx * dx + dy * dy + dz * dz)
            val nzX = 2f * (pose.qx * pose.qz + pose.qw * pose.qy)
            val nzY = 2f * (pose.qy * pose.qz - pose.qw * pose.qx)
            val nzZ = 1f - 2f * (pose.qx * pose.qx + pose.qy * pose.qy)
            assertEquals(-dx / radius, nzX, 1e-3f)
            assertEquals(-dy / radius, nzY, 1e-3f)
            assertEquals(-dz / radius, nzZ, 1e-3f)
            val rxY = 2f * (pose.qx * pose.qy + pose.qw * pose.qz)
            assertTrue("Zero roll at $stagePos, got $rxY", abs(rxY) < 1e-4f)
        }

        val eye = anchor.eyePosition
        val startStage = anchor.canonicalToStage(VrHudPosition.Home)
        val drag = VrHudDrag(startStage, eye)
        assertTrue(drag.begin(AnchorSource.PANEL))
        assertTrue(drag.move(AnchorSource.PANEL, 0f, 0f, -100f, 0.002f))
        assertTrue(drag.end(AnchorSource.PANEL))
        val distBefore = hypot(
            hypot(startStage.x - eye.x, startStage.y - eye.y),
            startStage.z - eye.z,
        )
        val distAfter = hypot(
            hypot(drag.position.x - eye.x, drag.position.y - eye.y),
            drag.position.z - eye.z,
        )
        assertEquals(distBefore + 0.2f, distAfter, 1e-3f)
    }

    @Test
    fun configStorePersistsPerEnvironmentImmersiveSettingsAndMigratesLegacyPrefs() {
        val legacySecure = InMemorySharedPreferences()
        val playback = InMemorySharedPreferences()

        // Seed legacy V1.2.0 encrypted preferences.
        legacySecure.edit()
            .putBoolean("player_cinema_enabled", false)
            .putString("player_immersive_environment", ImmersiveEnvironment.VOID_CINEMA.id)
            .putString("player_immersive_seat_${ImmersiveEnvironment.VOID_CINEMA.id}", "void_low")
            .putFloat("player_immersive_env_brightness", 0.42f)
            .putFloat("player_screen_light_intensity", 1.25f)
            .putFloat("player_vr_hud_position_x", 0.35f)
            .putFloat("player_vr_hud_position_y", 1.12f)
            .putFloat("player_vr_hud_position_z", -1.80f)
            .apply()

        val store1 = ConfigStore(legacySecure, playback)
        // Transparent migration read from legacy secure prefs.
        assertEquals(false, store1.getCinemaMode())
        assertEquals(ImmersiveEnvironment.VOID_CINEMA.id, store1.getImmersiveEnvironmentId())
        assertEquals("void_low", store1.getImmersiveSeatId(ImmersiveEnvironment.VOID_CINEMA.id))
        assertEquals(0.42f, store1.getImmersiveEnvBrightness(ImmersiveEnvironment.VOID_CINEMA.id), 1e-4f)
        assertEquals(1.25f, store1.getScreenLightIntensity(ImmersiveEnvironment.VOID_CINEMA.id), 1e-4f)
        assertEquals(VrHudPosition(0.35f, 1.12f, -1.80f), store1.getVrHudPosition())

        // Write distinct per-environment settings into playback prefs.
        store1.setCinemaMode(true)
        store1.setImmersiveEnvironmentId(ImmersiveEnvironment.HIGH_RISE_CINEMA.id)
        store1.setImmersiveSeatId(ImmersiveEnvironment.HIGH_RISE_CINEMA.id, "ph_window_lounge")
        store1.setImmersiveEnvBrightness(0.30f, ImmersiveEnvironment.HIGH_RISE_CINEMA.id)
        store1.setScreenLightIntensity(0.75f, ImmersiveEnvironment.HIGH_RISE_CINEMA.id)
        store1.setImmersiveSeatId(ImmersiveEnvironment.IMAX_THEATER.id, "imax_back")
        store1.setImmersiveEnvBrightness(1.20f, ImmersiveEnvironment.IMAX_THEATER.id)
        store1.setScreenLightIntensity(1.40f, ImmersiveEnvironment.IMAX_THEATER.id)
        store1.setVrHudPosition(VrHudPosition(-0.20f, 1.25f, -1.55f))
        store1.markSpatialDataPermissionRequested()

        // Simulate cold restart with fresh ConfigStore backed by the same preferences.
        val store2 = ConfigStore(legacySecure, playback)
        assertEquals(true, store2.getCinemaMode())
        assertEquals(ImmersiveEnvironment.HIGH_RISE_CINEMA.id, store2.getImmersiveEnvironmentId())
        assertEquals("ph_window_lounge", store2.getImmersiveSeatId(ImmersiveEnvironment.HIGH_RISE_CINEMA.id))
        assertEquals(0.30f, store2.getImmersiveEnvBrightness(ImmersiveEnvironment.HIGH_RISE_CINEMA.id), 1e-4f)
        assertEquals(0.75f, store2.getScreenLightIntensity(ImmersiveEnvironment.HIGH_RISE_CINEMA.id), 1e-4f)
        assertEquals("imax_back", store2.getImmersiveSeatId(ImmersiveEnvironment.IMAX_THEATER.id))
        assertEquals(1.20f, store2.getImmersiveEnvBrightness(ImmersiveEnvironment.IMAX_THEATER.id), 1e-4f)
        assertEquals(1.40f, store2.getScreenLightIntensity(ImmersiveEnvironment.IMAX_THEATER.id), 1e-4f)
        assertEquals(VrHudPosition(-0.20f, 1.25f, -1.55f), store2.getVrHudPosition())
        assertTrue(store2.hasRequestedSpatialDataPermission())
    }

    @Test
    fun hasConvergedStageAnchorRequiresTightStationaryTailCluster() {
        val q = quatAxisAngle(0f, 1f, 0f, 0.25f)
        fun sample(x: Float, y: Float, z: Float, elapsedMs: Long, rot: FloatArray = q) =
            HmdPoseSample(x, y, z, rot[0], rot[1], rot[2], rot[3], elapsedMs)

        // Too few valid samples or insufficient span.
        val tooFew = listOf(
            sample(0f, 0f, 0f, 0L, floatArrayOf(0f, 0f, 0f, 1f)),
            sample(0.1f, 1.5f, -0.2f, 30L),
            sample(0.1f, 1.5f, -0.2f, 90L),
            sample(0.1f, 1.5f, -0.2f, 150L),
        )
        assertEquals(false, hasConvergedStageAnchor(tooFew))

        val shortSpan = listOf(
            sample(0.1f, 1.5f, -0.2f, 0L),
            sample(0.1f, 1.5f, -0.2f, 30L),
            sample(0.1f, 1.5f, -0.2f, 60L),
            sample(0.1f, 1.5f, -0.2f, 90L),
        )
        assertEquals(false, hasConvergedStageAnchor(shortSpan))

        // Still moving within the trailing window (exceeds 0.025m envelope).
        val moving = listOf(
            sample(0.10f, 1.50f, -0.20f, 0L),
            sample(0.12f, 1.50f, -0.20f, 40L),
            sample(0.14f, 1.50f, -0.20f, 80L),
            sample(0.16f, 1.50f, -0.20f, 120L),
        )
        assertEquals(false, hasConvergedStageAnchor(moving))

        // Initial zero / unstable poses followed by 4 tight stationary samples spanning >= 120ms.
        val converged = listOf(
            sample(0f, 0f, 0f, 0L, floatArrayOf(0f, 0f, 0f, 1f)),
            sample(0.50f, 1.50f, 0.30f, 20L),
            sample(0.10f, 1.50f, -0.20f, 50L),
            sample(0.105f, 1.502f, -0.195f, 90L),
            sample(0.11f, 1.498f, -0.202f, 130L),
            sample(0.108f, 1.501f, -0.198f, 170L),
        )
        assertTrue(hasConvergedStageAnchor(converged))
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = REMOVE }
            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v === REMOVE) data.remove(k) else data[k] = v
                }
                pending.clear()
                clearAll = false
            }
        }

        private object REMOVE
    }
}
