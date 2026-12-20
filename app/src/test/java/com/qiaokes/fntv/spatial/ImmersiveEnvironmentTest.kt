package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.domain.model.ImmersiveEnvironment
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.domain.model.VrHudPosition
import com.qiaokes.fntv.spatial.domain.model.computeImmersiveRootPose
import com.qiaokes.fntv.spatial.ui.player.CurvedScreenMeshFactory
import com.qiaokes.fntv.spatial.ui.player.EnvironmentDimRole
import com.qiaokes.fntv.spatial.ui.player.ImmersiveCinemaRig
import com.qiaokes.fntv.spatial.ui.player.PlayerUiState
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.AmbientLightSample
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.ScreenLight
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImmersiveEnvironmentTest {
    @Test
    fun onlyTheBarLooksAtTheBackOfTheSofa() {
        val room = ImmersiveEnvironment.HIGH_RISE_CINEMA
        for (seat in room.seats) {
            assertEquals(seat.id, seat.eyeZ > 1.08f, ImmersiveCinemaRig.usesBakedSofa(seat))
        }
        assertFalse(ImmersiveCinemaRig.usesBakedSofa(room.seatById(null)))
    }

    @Test
    fun defaultsToFirstEnvironmentWhenUnsetOrUnknown() {
        assertEquals(3, ImmersiveEnvironment.entries.size)
        assertEquals(ImmersiveEnvironment.IMAX_THEATER, ImmersiveEnvironment.DEFAULT)
        assertEquals(ImmersiveEnvironment.IMAX_THEATER, ImmersiveEnvironment.fromStored(null))
        assertEquals(ImmersiveEnvironment.IMAX_THEATER, ImmersiveEnvironment.fromStored(""))
        assertEquals(ImmersiveEnvironment.IMAX_THEATER, ImmersiveEnvironment.fromStored("nonexistent"))
        assertEquals(ImmersiveEnvironment.VOID_CINEMA, ImmersiveEnvironment.fromStored("void_cinema"))

        for (env in ImmersiveEnvironment.entries) {
            assertEquals(env, ImmersiveEnvironment.fromStored(env.id))
            assertEquals(env, ImmersiveEnvironment.fromStored(env.name))
            assertTrue("${env.id} should offer multiple distinct seats", env.seats.size >= 4)
            assertEquals(env.defaultSeatId, env.seatById(null).id)
            assertEquals(env.defaultSeatId, env.seatById("invalid_seat").id)
            for (seat in env.seats) {
                assertEquals(seat, env.seatById(seat.id))
            }
        }

        // Verify custom 360 HDR IBLs on architectural rooms and pure null IBL on Void Cinema
        assertNotNull(ImmersiveEnvironment.IMAX_THEATER.lighting.iblAssetPath)
        assertNotNull(ImmersiveEnvironment.HIGH_RISE_CINEMA.lighting.iblAssetPath)
        assertNull(ImmersiveEnvironment.VOID_CINEMA.lighting.iblAssetPath)
    }

    @Test
    fun allViewingSeatsLandViewerEyeAtStageOriginAndFrameScreenAhead() {
        for (env in ImmersiveEnvironment.entries) {
            val screen = env.screen
            for (seat in env.seats) {
                val pose = computeImmersiveRootPose(seat, VrHudPosition.EYE_HEIGHT)
                val qLen = sqrt(
                    pose.qx * pose.qx + pose.qy * pose.qy + pose.qz * pose.qz + pose.qw * pose.qw,
                )
                assertEquals("${env.id}/${seat.id} quat unit", 1f, qLen, 1e-4f)

                val (ex, ey, ez) = pose.roomToStage(seat.eyeX, seat.eyeY, seat.eyeZ)
                assertEquals("${env.id}/${seat.id} eyeX", 0f, ex, 1e-3f)
                assertEquals("${env.id}/${seat.id} eyeY", VrHudPosition.EYE_HEIGHT, ey, 1e-3f)
                assertEquals("${env.id}/${seat.id} eyeZ", 0f, ez, 1e-3f)

                val (sx, _, sz) = pose.roomToStage(screen.centerX, screen.centerY, screen.centerZ)
                assertTrue("${env.id}/${seat.id} screen must be well ahead (sz=$sz)", sz < -2.5f)
                val lateralRatio = abs(sx) / (-sz)
                assertTrue(
                    "${env.id}/${seat.id} screen should sit comfortably within forward sightline (ratio=$lateralRatio)",
                    lateralRatio < 0.35f,
                )
            }
        }

        val ph = ImmersiveEnvironment.HIGH_RISE_CINEMA
        for (seat in ph.seats) {
            val pose = computeImmersiveRootPose(seat, VrHudPosition.EYE_HEIGHT)
            val (wx, _, _) = pose.roomToStage(-4.25f, 1.5f, seat.eyeZ)
            assertTrue("${seat.id} left window must sit on -X side (wx=$wx)", wx < -1.0f)
        }
    }

    @Test
    fun screenFitPreservesAspectInsideArchitecturalFrame() {
        val aspects = listOf(16f / 9f, 2.39f, 4f / 3f, 1.43f, 1.85f)
        for (env in ImmersiveEnvironment.entries) {
            val spec = env.screen
            for (aspect in aspects) {
                val (w, h) = spec.fitVideoSize(aspect)
                assertTrue(w > 0f && w <= spec.maxWidth + 1e-4f)
                assertTrue(h > 0f && h <= spec.maxHeight + 1e-4f)
                assertEquals(aspect, w / h, 1e-3f)
            }
            val (fw, fh) = spec.fitVideoSize(Float.NaN)
            assertEquals(16f / 9f, fw / fh, 1e-3f)
        }
    }

    @Test
    fun curvedImaxScreenGeometryHasValidInwardNormalsAndCcwWinding() {
        val hSegs = 24
        val vSegs = 4
        val cols = hSegs + 1
        val rows = vSegs + 1
        val vertexCount = cols * rows
        val indexCount = hSegs * vSegs * 6
        assertTrue(vertexCount <= Short.MAX_VALUE)

        val vBuf = ByteBuffer.allocateDirect(vertexCount * 32).order(ByteOrder.nativeOrder())
        val iBuf = ByteBuffer.allocateDirect(indexCount * 2).order(ByteOrder.nativeOrder())
        val spec = ImmersiveEnvironment.IMAX_THEATER.screen
        CurvedScreenMeshFactory.writeCurvedVertices(vBuf, spec.maxWidth, spec.maxHeight, spec.curveRadius, hSegs, vSegs)
        CurvedScreenMeshFactory.writeCurvedIndices(iBuf, hSegs, vSegs)

        fun vx(i: Int) = vBuf.getFloat(i * 32)
        fun vy(i: Int) = vBuf.getFloat(i * 32 + 4)
        fun vz(i: Int) = vBuf.getFloat(i * 32 + 8)
        fun nx(i: Int) = vBuf.getFloat(i * 32 + 12)
        fun ny(i: Int) = vBuf.getFloat(i * 32 + 16)
        fun nz(i: Int) = vBuf.getFloat(i * 32 + 20)
        fun u(i: Int) = vBuf.getFloat(i * 32 + 24)
        fun v(i: Int) = vBuf.getFloat(i * 32 + 28)

        val midIdx = (vSegs / 2) * cols + (hSegs / 2)
        assertEquals(0f, vx(midIdx), 1e-4f)
        assertEquals(0f, vy(midIdx), 1e-4f)
        assertEquals(0f, vz(midIdx), 1e-4f)
        assertEquals(0f, nx(midIdx), 1e-4f)
        assertEquals(1f, nz(midIdx), 1e-4f)
        assertEquals(0.5f, u(midIdx), 1e-4f)
        assertEquals(0.5f, v(midIdx), 1e-4f)

        val bottomLeft = 0
        val bottomRight = hSegs
        val topRight = vSegs * cols + hSegs
        assertTrue(vx(bottomLeft) < -7f && vz(bottomLeft) > 1.0f)
        assertTrue(vx(bottomRight) > 7f && vz(bottomRight) > 1.0f)
        assertEquals(0f, u(bottomLeft), 1e-4f)
        assertEquals(0f, v(bottomLeft), 1e-4f)
        assertEquals(1f, u(topRight), 1e-4f)
        assertEquals(1f, v(topRight), 1e-4f)

        for (tri in 0 until (indexCount / 3)) {
            val i0 = iBuf.getShort(tri * 6).toInt() and 0xFFFF
            val i1 = iBuf.getShort(tri * 6 + 2).toInt() and 0xFFFF
            val i2 = iBuf.getShort(tri * 6 + 4).toInt() and 0xFFFF
            assertTrue(i0 < vertexCount && i1 < vertexCount && i2 < vertexCount)
            val e1x = vx(i1) - vx(i0)
            val e1y = vy(i1) - vy(i0)
            val e1z = vz(i1) - vz(i0)
            val e2x = vx(i2) - vx(i0)
            val e2y = vy(i2) - vy(i0)
            val e2z = vz(i2) - vz(i0)
            val cx = e1y * e2z - e1z * e2y
            val cy = e1z * e2x - e1x * e2z
            val cz = e1x * e2y - e1y * e2x
            val dot = cx * nx(i0) + cy * ny(i0) + cz * nz(i0)
            assertTrue("Triangle $tri should face audience (+Z inward normal), dot=$dot", dot > 0f)
        }
    }

    @Test
    fun realtimeMovieSpotLightSuppressesBlackPreservesChromaAndSteersHorizontally() {
        val black = ImmersiveCinemaRig.computeMovieScreenLight(
            sample = AmbientLightSample(
                left = ScreenLight(0.01f, 0.01f, 0.01f),
                right = ScreenLight(0.01f, 0.01f, 0.01f),
                top = ScreenLight(0.01f, 0.01f, 0.01f),
                bottom = ScreenLight(0.01f, 0.01f, 0.01f),
            ),
            peakLumens = 11_500f,
            videoBrightness = 1f,
            intensityScale = 1f,
        )
        assertEquals(0f, black.lumens, 0f)

        val disabled = ImmersiveCinemaRig.computeMovieScreenLight(
            sample = AmbientLightSample(
                left = ScreenLight(1f, 0.5f, 0.2f),
                right = ScreenLight(1f, 0.5f, 0.2f),
                top = ScreenLight(1f, 0.5f, 0.2f),
                bottom = ScreenLight(1f, 0.5f, 0.2f),
            ),
            peakLumens = 11_500f,
            videoBrightness = 1f,
            intensityScale = 0f,
        )
        assertEquals(0f, disabled.lumens, 0f)

        val warmLeftBright = ImmersiveCinemaRig.computeMovieScreenLight(
            sample = AmbientLightSample(
                left = ScreenLight(0.95f, 0.42f, 0.12f),
                right = ScreenLight(0.12f, 0.10f, 0.08f),
                top = ScreenLight(0.65f, 0.30f, 0.10f),
                bottom = ScreenLight(0.80f, 0.36f, 0.12f),
            ),
            peakLumens = 11_500f,
            videoBrightness = 1f,
            intensityScale = 1f,
        )
        assertTrue("Active sunset frame must emit bright lumens (${warmLeftBright.lumens})", warmLeftBright.lumens > 3_500f)
        assertTrue("Warm sunset chromaticity must preserve orange hue", warmLeftBright.r > warmLeftBright.g && warmLeftBright.g > warmLeftBright.b)
        assertTrue("Brighter left screen must steer spotlight toward -X (${warmLeftBright.steerX})", warmLeftBright.steerX < -0.35f)

        val coolRightBright = ImmersiveCinemaRig.computeMovieScreenLight(
            sample = AmbientLightSample(
                left = ScreenLight(0.08f, 0.10f, 0.14f),
                right = ScreenLight(0.14f, 0.58f, 0.98f),
                top = ScreenLight(0.12f, 0.44f, 0.85f),
                bottom = ScreenLight(0.16f, 0.50f, 0.90f),
            ),
            peakLumens = 32_000f,
            videoBrightness = 1f,
            intensityScale = 1f,
        )
        assertTrue("Cool ocean frame must preserve cyan-blue hue", coolRightBright.b > coolRightBright.g && coolRightBright.g > coolRightBright.r)
        assertTrue("Brighter right screen must steer spotlight toward +X (${coolRightBright.steerX})", coolRightBright.steerX > 0.35f)
    }

    @Test
    fun realtimeIblAndDirectLightDimmingKeepsSkylineLuminousAndHighlightSafe() {
        val baseExp = 0.15f
        val normalExp = ImmersiveCinemaRig.computeIblExponent(baseExp, 1.0f)
        val darkExp = ImmersiveCinemaRig.computeIblExponent(baseExp, 0.20f)
        val brightExp = ImmersiveCinemaRig.computeIblExponent(baseExp, 1.35f)
        assertEquals(baseExp, normalExp, 1e-4f)
        assertTrue("Lights-out IBL must drop >= 3 EV stops ($darkExp vs $baseExp)", darkExp < baseExp - 3.0f)
        assertTrue("Bright IBL must stay highlight-safe ($brightExp)", brightExp in (baseExp + 0.3f)..(baseExp + 0.7f))

        val darkHouse = ImmersiveCinemaRig.computeDirectLightGain(0.25f, isTwilightRim = false)
        val darkTwilight = ImmersiveCinemaRig.computeDirectLightGain(0.25f, isTwilightRim = true)
        assertTrue("House key dims deeply ($darkHouse)", darkHouse < 0.12f)
        assertTrue("City twilight rim retains gentle moonlight floor ($darkTwilight)", darkTwilight > 0.42f)

        val darkSkyline = ImmersiveCinemaRig.computeUnlitAccentGain(0.25f, EnvironmentDimRole.SKYLINE)
        val darkLed = ImmersiveCinemaRig.computeUnlitAccentGain(0.25f, EnvironmentDimRole.ACCENT_LED)
        val brightLed = ImmersiveCinemaRig.computeUnlitAccentGain(1.35f, EnvironmentDimRole.ACCENT_LED)
        assertEquals("City lights are independent of the room", 1f, darkSkyline, .0001f)
        assertTrue("Accent LEDs dim more than skyline ($darkLed)", darkLed < darkSkyline)
        assertTrue("Accent LEDs stay highlight-safe ($brightLed)", brightLed <= 1.20f)
    }

    @Test
    fun imaxGpuInstancingPartitionCoversAll130SeatsWith16HeroSeats() {
        val halfN = ImmersiveCinemaRig.IMAX_SEATS_PER_ROW / 2
        var heroCount = 0
        var farCount = 0
        for (r in 0 until ImmersiveCinemaRig.IMAX_NUM_ROWS) {
            for (c in -halfN..halfN) {
                if (ImmersiveCinemaRig.isImaxHeroSeatSlot(r, c)) heroCount++ else farCount++
            }
        }
        assertEquals(16, heroCount)
        assertEquals(114, farCount)
        assertEquals(130, heroCount + farCount)
        // Center prime seat neighbors must be hero seats
        assertTrue(ImmersiveCinemaRig.isImaxHeroSeatSlot(4, 0))
        assertTrue(ImmersiveCinemaRig.isImaxHeroSeatSlot(5, 0))
        assertTrue(ImmersiveCinemaRig.isImaxHeroSeatSlot(5, 1))
        assertTrue(ImmersiveCinemaRig.isImaxHeroSeatSlot(5, -1))
    }

    @Test
    fun everyImaxViewKeepsItsClosestSeatsInTheDetailedBatch() {
        val assignments = ImmersiveEnvironment.IMAX_THEATER.seats.map { seat ->
            val near = mutableSetOf<Pair<Int, Int>>()
            val halfN = ImmersiveCinemaRig.IMAX_SEATS_PER_ROW / 2
            for (row in 0 until ImmersiveCinemaRig.IMAX_NUM_ROWS) for (column in -halfN..halfN) {
                val detailed = ImmersiveCinemaRig.isImaxHeroSeatSlot(row, column, seat.id)
                if (detailed) near.add(row to column)
                val x = column * ImmersiveCinemaRig.IMAX_SEAT_PITCH_X - seat.eyeX
                val z = ImmersiveCinemaRig.imaxRowZ(row) - seat.eyeZ
                if (x * x + z * z < 3.35f) {
                    assertTrue("Missing nearby chair at $row/$column for ${seat.id}", detailed)
                }
            }
            assertEquals(16, near.size)
            near
        }
        assertEquals(4, assignments.distinct().size)
    }

    @Test
    fun justTheOccupiedChairHasALowBackForHeadTurns() {
        for (seat in ImmersiveEnvironment.IMAX_THEATER.seats) {
            var occupied = 0
            val halfN = ImmersiveCinemaRig.IMAX_SEATS_PER_ROW / 2
            for (row in 0 until ImmersiveCinemaRig.IMAX_NUM_ROWS) for (column in -halfN..halfN) {
                val height = ImmersiveCinemaRig.imaxSeatScaleY(row, column, seat)
                if (height == 1f) continue
                occupied++
                assertTrue(ImmersiveCinemaRig.isImaxHeroSeatSlot(row, column, seat.id))
                assertTrue(seat.eyeY - ImmersiveCinemaRig.imaxRiserY(row) - 1.11f * height >= .35f)
            }
            assertEquals(1, occupied)
        }
    }

    @Test
    fun foldedMatteLightingDimsWithoutDarkeningTheWindowOrLeavingAFlatGlow() {
        val gain = ImmersiveCinemaRig.Companion::computeUnlitAccentGain
        val dark = gain(.15f, EnvironmentDimRole.DIFFUSE)
        assertTrue(dark < .06f)
        assertTrue(gain(.15f, EnvironmentDimRole.UPHOLSTERY) < dark)
        for (brightness in listOf(.15f, 1f, 1.35f)) {
            assertEquals(1f, gain(brightness, EnvironmentDimRole.SKYLINE), .0001f)
        }
        assertEquals(1f, gain(1f, EnvironmentDimRole.DIFFUSE), .001f)
        assertTrue(gain(1.35f, EnvironmentDimRole.DIFFUSE) > 1f)
    }

    @Test
    fun directionQuaternionAlignsLocalMinusZWithTargetEmitDirection() {
        val cases = listOf(
            Triple(0f, 0f, 1f),
            Triple(0f, 0f, -1f),
            Triple(0f, -1f, 0f),
            Triple(0f, -0.24f, 0.97f),
            Triple(-0.22f, -0.88f, 0.42f),
            Triple(0.88f, -0.36f, 0.30f),
        )
        for ((dx, dy, dz) in cases) {
            val len = sqrt(dx * dx + dy * dy + dz * dz)
            val tx = dx / len
            val ty = dy / len
            val tz = dz / len
            val q = ImmersiveCinemaRig.quatForForwardDirection(dx, dy, dz)
            val qLen = sqrt(q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w)
            assertEquals(1f, qLen, 1e-4f)
            // Rotate local (0, 0, -1) by q: v' = v + 2*w*(q_vec x v) + 2*(q_vec x (q_vec x v))
            val vx = 0f; val vy = 0f; val vz = -1f
            val cx1 = q.y * vz - q.z * vy
            val cy1 = q.z * vx - q.x * vz
            val cz1 = q.x * vy - q.y * vx
            val cx2 = q.y * cz1 - q.z * cy1
            val cy2 = q.z * cx1 - q.x * cz1
            val cz2 = q.x * cy1 - q.y * cx1
            val rx = vx + 2f * (q.w * cx1 + cx2)
            val ry = vy + 2f * (q.w * cy1 + cy2)
            val rz = vz + 2f * (q.w * cz1 + cz2)
            assertEquals("dir=($dx,$dy,$dz) rx", tx, rx, 1e-3f)
            assertEquals("dir=($dx,$dy,$dz) ry", ty, ry, 1e-3f)
            assertEquals("dir=($dx,$dy,$dz) rz", tz, rz, 1e-3f)
        }
    }

    @Test
    fun allPlaybackUsesStageAndNonVrUsesImmersiveCinema() {
        val cinema2d = PlayerUiState(format = VideoFormat.MONO_2D)
        assertTrue(cinema2d.cinemaMode)
        assertTrue(cinema2d.shouldUseStage)
        assertTrue(cinema2d.isImmersiveCinemaActive)

        val cinemaSbs = cinema2d.copy(format = VideoFormat.SBS_3D)
        assertTrue(cinemaSbs.shouldUseStage)
        assertTrue(cinemaSbs.isImmersiveCinemaActive)

        val vr180 = cinema2d.copy(format = VideoFormat.VR180_3D)
        assertFalse(vr180.isImmersiveCinemaActive)
        assertTrue(vr180.shouldUseStage)
    }
}
