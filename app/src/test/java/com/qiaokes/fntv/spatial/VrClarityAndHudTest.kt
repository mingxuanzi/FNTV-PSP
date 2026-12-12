package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.domain.model.VrHudPosition
import com.qiaokes.fntv.spatial.ui.player.AnchorSource
import com.qiaokes.fntv.spatial.ui.player.SphereMeshFactory
import com.qiaokes.fntv.spatial.ui.player.StageLockOrbFactory
import com.qiaokes.fntv.spatial.ui.player.VrHudDrag
import com.qiaokes.fntv.spatial.ui.player.computeVrDirectSurfaceSize
import com.qiaokes.fntv.spatial.ui.player.computeVrHudPose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

class VrClarityAndHudTest {
    @Test
    fun vrDirectSurfacePreservesFullNative8kAnd4k() {
        val (w8k, h8k) = computeVrDirectSurfaceSize(8192, 4096)
        assertEquals(8192, w8k)
        assertEquals(4096, h8k)

        val (w4k, h4k) = computeVrDirectSurfaceSize(4096, 2048)
        assertEquals(4096, w4k)
        assertEquals(2048, h4k)
    }

    @Test
    fun denseSharedSphereIndicesFitUnsignedShortAndHaveExactCounts() {
        val lon = 128
        val lat = 128
        val vertexCount = (lon + 1) * (lat + 1)
        assertTrue("vertexCount=$vertexCount must fit UNSIGNED_SHORT", vertexCount <= 65_535)

        val indexCount = lon * lat * 6
        val buf = ByteBuffer.allocate(indexCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        SphereMeshFactory.writeGridIndices(buf, lon, lat)
        assertEquals(indexCount * 2, buf.position())
        buf.flip()
        var maxIndex = 0
        repeat(indexCount) {
            val idx = buf.short.toInt() and 0xFFFF
            if (idx > maxIndex) maxIndex = idx
        }
        assertEquals(vertexCount - 1, maxIndex)
    }

    @Test
    fun denseFisheyeIndicesFitUnsignedShortAndHaveExactCounts() {
        val radial = 80
        val angular = 144
        val vertexCount = (radial + 1) * (angular + 1)
        assertTrue("vertexCount=$vertexCount must fit UNSIGNED_SHORT", vertexCount <= 65_535)

        val indexCount = radial * angular * 6
        val buf = ByteBuffer.allocate(indexCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        SphereMeshFactory.writeFisheyeIndices(buf, radial, angular)
        assertEquals(indexCount * 2, buf.position())
        buf.flip()
        var maxIndex = 0
        repeat(indexCount) {
            val idx = buf.short.toInt() and 0xFFFF
            if (idx > maxIndex) maxIndex = idx
        }
        assertEquals(vertexCount - 1, maxIndex)
    }

    @Test
    fun legacyAnchorStartsAtTheSamePointOnUpgrade() {
        val home = VrHudPosition.Home
        val slope = 1.45f / sqrt(1.45f * 1.45f + 0.50f * 0.50f)
        assertEquals(0f, home.x, 0f)
        assertEquals(1.65f - 0.50f * slope, home.y, 1e-5f)
        assertEquals(-1.45f * slope, home.z, 1e-5f)
        val right = VrHudPosition.fromLegacy(1.45f * Math.PI.toFloat() / 2f, 0f)
        assertEquals(-home.z, right.x, 1e-5f)
        assertEquals(home.y, right.y, 1e-5f)
        assertEquals(0f, right.z, 1e-5f)
    }

    @Test
    fun draggingCanMoveOnlyInDepthOrBeyondAllOldBoundsInBothDirections() {
        val start = VrHudPosition(0f, 1f, -2f)
        val drag = VrHudDrag(start)
        val owner = AnchorSource.COLLIDER
        assertTrue(drag.begin(owner))
        assertTrue(drag.move(owner, 0f, 0f, -32f, 0.125f))
        assertEquals(VrHudPosition(0f, 1f, -6f), drag.position)
        drag.move(owner, 64f, -32f, 80f, 0.125f)
        assertEquals(VrHudPosition(8f, 5f, 4f), drag.position)
        drag.move(owner, -128f, 80f, -96f, 0.125f)
        assertEquals(VrHudPosition(-8f, -5f, -8f), drag.position)
        assertTrue(drag.end(owner))
        drag.sync(start)
        assertEquals(start, drag.position)
    }

    @Test
    fun oneGestureHasOneOwnerAndSavedStateCannotInterruptIt() {
        val start = VrHudPosition.Home
        val drag = VrHudDrag(start)
        val panel = AnchorSource.PANEL
        val collider = AnchorSource.COLLIDER
        assertTrue(drag.begin(panel))
        assertTrue(!drag.begin(collider))
        assertTrue(!drag.move(collider, 2f, 1f, 3f, 0.5f))
        assertTrue(!drag.end(collider))
        assertTrue(drag.move(panel, 2f, 1f, 3f, 0.5f))
        drag.sync(start)
        assertTrue(!drag.move(panel, 1f, 1f, Float.NaN, 0.5f))
        assertTrue(drag.end(panel))
        assertTrue(!drag.move(panel, 1f, 0f, 0f, 1f))
        assertEquals(computeVrHudPose(start).localPoint(1f, -0.5f, 1.5f), drag.position)
        assertTrue(drag.begin(collider))
        assertTrue(drag.end()) // Locking or hiding the HUD releases the active input.
        assertTrue(!drag.end(collider))
        assertTrue(drag.begin(panel))
        assertTrue(drag.end(panel))
    }

    @Test
    fun panelDepthUsesOneFixedFrameThroughoutEachPinch() {
        val start = VrHudPosition(1.2f, 0.9f, -0.7f)
        val drag = VrHudDrag(start)
        val source = AnchorSource.PANEL
        val reference = drag.inputPose
        assertTrue(drag.begin(source))
        // Push away along a tilted panel's normal, then retrace the same path.
        repeat(200) { index ->
            val sign = if (index < 100) -1f else 1f
            assertTrue(drag.move(source, 0f, 0f, sign * 25f, 0.0004f))
            val depth = if (index < 100) -(index + 1) else index - 199
            val expected = reference.localPoint(0f, 0f, depth * 0.01f)
            assertEquals(expected.x, drag.position.x, 1e-5f)
            assertEquals(expected.y, drag.position.y, 1e-5f)
            assertEquals(expected.z, drag.position.z, 1e-5f)
            assertEquals(reference, drag.inputPose)
        }
        assertTrue(drag.end(source))
        assertEquals(drag.position, drag.inputPose.position)
    }

    @Test
    fun diagonalPullAndStationaryHoldCannotFeedBackIntoTheInputSurface() {
        val drag = VrHudDrag(VrHudPosition.Home)
        for (source in listOf(AnchorSource.PANEL, AnchorSource.COLLIDER)) {
            val reference = drag.inputPose
            assertTrue(drag.begin(source))
            repeat(60) {
                drag.move(source, 14f, -4f, 9f, 0.0004f)
                assertEquals(reference, drag.inputPose)
            }
            val held = drag.position
            repeat(120) {
                drag.sync(VrHudPosition.Home)
                assertTrue(!drag.move(source, 0f, 0f, 0f, 0.0004f))
                assertEquals(reference, drag.inputPose)
                assertEquals(held, drag.position)
            }
            assertTrue(drag.end(source))
            assertEquals(computeVrHudPose(held), drag.inputPose)
        }
    }

    @Test
    fun freeHudFacesEyeWithZeroRollIncludingBehindAndOverhead() {
        val eyeY = VrHudPosition.EYE_HEIGHT
        val samples = listOf(
            VrHudPosition.Home,
            VrHudPosition(-4f, -3f, -12f),
            VrHudPosition(5f, 6f, 3f),
            VrHudPosition(0f, eyeY, 3f),
            VrHudPosition(0f, eyeY + 1f, 0f),
            VrHudPosition(0f, eyeY - 1f, 0f),
            VrHudPosition(0f, eyeY, -0.01f),
        )
        for (position in samples) {
            val p = computeVrHudPose(position)
            assertEquals(position, p.position)
            val dx = position.x
            val dy = position.y - eyeY
            val dz = position.z
            val radius = sqrt(dx * dx + dy * dy + dz * dz)
            val qNorm = sqrt(p.qx * p.qx + p.qy * p.qy + p.qz * p.qz + p.qw * p.qw)
            assertEquals("Unit quaternion at $position", 1f, qNorm, 1e-4f)

            val nzX = 2f * (p.qx * p.qz + p.qw * p.qy)
            val nzY = 2f * (p.qy * p.qz - p.qw * p.qx)
            val nzZ = 1f - 2f * (p.qx * p.qx + p.qy * p.qy)
            assertEquals("Normal X faces eye at $position", -dx / radius, nzX, 1e-3f)
            assertEquals("Normal Y faces eye at $position", -dy / radius, nzY, 1e-3f)
            assertEquals("Normal Z faces eye at $position", -dz / radius, nzZ, 1e-3f)

            val rxY = 2f * (p.qx * p.qy + p.qw * p.qz)
            assertTrue("Zero roll at $position, got rxY=$rxY", abs(rxY) < 1e-4f)
        }
        val coincident = computeVrHudPose(VrHudPosition(0f, eyeY, 0f))
        assertEquals(1f, coincident.qw, 0f)
    }

    @Test
    fun pullAndPushFollowTheLocalNormalAtAnyOrientation() {
        val eye = VrHudPosition(0f, VrHudPosition.EYE_HEIGHT, 0f)
        for (position in listOf(eye.translated(3f, 4f, 0f), eye.translated(0f, -4f, 3f))) {
            val pose = computeVrHudPose(position)
            for (step in listOf(0.15f, -0.15f)) {
                val point = pose.localPoint(0f, 0f, step)
                val dx = point.x - eye.x
                val dy = point.y - eye.y
                val dz = point.z - eye.z
                assertEquals(5f - step, sqrt(dx * dx + dy * dy + dz * dz), 1e-5f)
            }
        }
    }

    @Test
    fun lockOrbFollowsTheActualButtonEvenWhenTheBarMovesBehindTheViewer() {
        val eye = VrHudPosition(0f, VrHudPosition.EYE_HEIGHT, 0f)
        for (depth in listOf(-4f, -0.4f, 3f)) {
            val pose = computeVrHudPose(eye.translated(0f, 0f, depth))
            val orb = pose.localPoint(0.27f, 0.055f, 0.02f)
            val facing = if (depth < 0f) 1f else -1f
            assertEquals(facing * 0.27f, orb.x, 1e-5f)
            assertEquals(eye.y + 0.055f, orb.y, 1e-5f)
            assertEquals(depth + facing * 0.02f, orb.z, 1e-5f)
        }
    }

    @Test
    fun lockOrbShackleMeshHasValidOutwardGeometry() {
        val pathSamples = 28
        val ringSegments = 14
        val vertexCount = (pathSamples + 1) * (ringSegments + 1)
        val indexCount = pathSamples * ringSegments * 6
        val vBuf = ByteBuffer.allocate(vertexCount * 32).order(ByteOrder.LITTLE_ENDIAN)
        val iBuf = ByteBuffer.allocate(indexCount * 2).order(ByteOrder.LITTLE_ENDIAN)

        StageLockOrbFactory.writeShackleVertices(vBuf, pathSamples, ringSegments)
        StageLockOrbFactory.writeShackleIndices(iBuf, pathSamples, ringSegments)

        assertEquals(indexCount * 2, iBuf.position())
        iBuf.flip()
        var maxIdx = 0
        repeat(indexCount) {
            val idx = iBuf.short.toInt() and 0xFFFF
            if (idx > maxIdx) maxIdx = idx
        }
        assertEquals(vertexCount - 1, maxIdx)

        // Check first triangle has positive dot product with vertex normal (CCW outward).
        val i0 = iBuf.getShort(0).toInt() and 0xFFFF
        val i1 = iBuf.getShort(2).toInt() and 0xFFFF
        val i2 = iBuf.getShort(4).toInt() and 0xFFFF
        fun pos(i: Int) = Triple(vBuf.getFloat(i * 32), vBuf.getFloat(i * 32 + 4), vBuf.getFloat(i * 32 + 8))
        val (x0, y0, z0) = pos(i0)
        val (x1, y1, z1) = pos(i1)
        val (x2, y2, z2) = pos(i2)
        val e1x = x1 - x0; val e1y = y1 - y0; val e1z = z1 - z0
        val e2x = x2 - x0; val e2y = y2 - y0; val e2z = z2 - z0
        val cx = e1y * e2z - e1z * e2y
        val cy = e1z * e2x - e1x * e2z
        val cz = e1x * e2y - e1y * e2x
        val nx = vBuf.getFloat(i0 * 32 + 12)
        val ny = vBuf.getFloat(i0 * 32 + 16)
        val nz = vBuf.getFloat(i0 * 32 + 20)
        assertTrue("Shackle winding must be outward CCW", cx * nx + cy * ny + cz * nz > 0f)
    }
}
