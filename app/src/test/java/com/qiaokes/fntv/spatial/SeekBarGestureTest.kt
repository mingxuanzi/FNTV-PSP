package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.ui.player.SeekBarGesture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeekBarGestureTest {
    private val insetPx = 20f
    private val usableWidthPx = 1000f
    private val dragSlopPx = 10f
    private val thumbHitRadiusPx = 32f

    private fun xAt(fraction: Float): Float = insetPx + usableWidthPx * fraction

    @Test
    fun pressOnThumbKeepsOriginalPositionAndDragsRelatively() {
        val start = 0.25f
        val downX = xAt(start) + 20f // off-center inside thumb hit area
        val gesture = SeekBarGesture(downX, start, insetPx, usableWidthPx, dragSlopPx, thumbHitRadiusPx)

        assertTrue(gesture.startedOnThumb)
        assertTrue(gesture.isScrubbing)
        assertFalse(gesture.hasDragged)
        assertEquals(start, gesture.scrubFraction, 1e-6f)

        // Sub-slop tremor stays locked at original dot position.
        assertNull(gesture.onMove(downX + 8f))
        assertFalse(gesture.hasDragged)
        assertEquals(start, gesture.scrubFraction, 1e-6f)

        // Crossing slop subtracts slop and moves relatively from start.
        val afterSlop = gesture.onMove(downX + 60f)
        assertEquals(start + 0.05f, afterSlop!!, 1e-6f)
        assertTrue(gesture.hasDragged)
        assertEquals(start + 0.05f, gesture.scrubFraction, 1e-6f)

        // Further drag continues incrementally.
        val further = gesture.onMove(downX + 160f)
        assertEquals(start + 0.15f, further!!, 1e-6f)

        // Dragging backwards reverses relatively.
        val back = gesture.onMove(downX - 40f)
        assertEquals(start - 0.05f, back!!, 1e-6f)

        assertEquals(start - 0.05f, gesture.onRelease()!!, 1e-6f)
    }

    @Test
    fun pressOnTrackAndDragMovesRelativelyFromLiveDotPosition() {
        val downX = xAt(0.70f)
        val gesture = SeekBarGesture(downX, 0.20f, insetPx, usableWidthPx, dragSlopPx, thumbHitRadiusPx)

        assertFalse(gesture.startedOnThumb)
        assertFalse(gesture.isScrubbing)
        assertEquals(0.20f, gesture.scrubFraction, 1e-6f)

        // Within drag slop, dot does not jump to 0.70f.
        assertNull(gesture.onMove(downX + 5f, liveFraction = 0.22f))
        assertFalse(gesture.isScrubbing)
        assertFalse(gesture.hasDragged)

        // Crossing drag slop starts dragging from live dot position (0.22f), NOT 0.70f.
        val afterSlop = gesture.onMove(downX + 110f, liveFraction = 0.22f)
        assertEquals(0.32f, afterSlop!!, 1e-6f)
        assertTrue(gesture.hasDragged)
        assertTrue(gesture.isScrubbing)

        // Release commits tracked drag fraction, never jumping to downX.
        assertEquals(0.32f, gesture.onRelease()!!, 1e-6f)
    }

    @Test
    fun tapOnTrackWithoutDraggingJumpsToClickedPosition() {
        val downX = xAt(0.70f)
        val gesture = SeekBarGesture(downX, 0.20f, insetPx, usableWidthPx, dragSlopPx, thumbHitRadiusPx)

        assertFalse(gesture.startedOnThumb)
        assertNull(gesture.onMove(downX + 6f, liveFraction = 0.21f))
        assertFalse(gesture.hasDragged)

        assertEquals(0.70f, gesture.onRelease()!!, 1e-6f)
    }

    @Test
    fun tapOnThumbWithoutDraggingDoesNotSeek() {
        val start = 0.40f
        val downX = xAt(start) + 25f
        val gesture = SeekBarGesture(downX, start, insetPx, usableWidthPx, dragSlopPx, thumbHitRadiusPx)

        assertTrue(gesture.startedOnThumb)
        assertNull(gesture.onMove(downX - 7f))
        assertFalse(gesture.hasDragged)

        assertNull(gesture.onRelease())
    }

    @Test
    fun draggingPastEndsClampsAndReversesImmediatelyWithoutDeadZone() {
        val start = 0.95f
        val downX = xAt(start)
        val gesture = SeekBarGesture(downX, start, insetPx, usableWidthPx, dragSlopPx, thumbHitRadiusPx)

        // Push well past the right end.
        assertEquals(1.0f, gesture.onMove(downX + 110f)!!, 1e-6f)
        assertNull(gesture.onMove(downX + 510f))
        assertEquals(1.0f, gesture.scrubFraction, 1e-6f)

        // Moving left by 50px immediately moves back by 0.05f from 1.0f.
        assertEquals(0.95f, gesture.onMove(downX + 460f)!!, 1e-6f)

        // Push well past the left end.
        assertEquals(0.0f, gesture.onMove(downX - 1040f)!!, 1e-6f)
        assertNull(gesture.onMove(downX - 1540f))
        assertEquals(0.0f, gesture.scrubFraction, 1e-6f)

        // Moving right by 100px immediately moves forward by 0.10f from 0.0f.
        assertEquals(0.10f, gesture.onMove(downX - 1440f)!!, 1e-6f)
        assertEquals(0.10f, gesture.onRelease()!!, 1e-6f)
    }

    @Test
    fun nonFiniteCoordinatesAreIgnoredSafely() {
        val start = 0.50f
        val downX = xAt(start)
        val gesture = SeekBarGesture(downX, start, insetPx, usableWidthPx, dragSlopPx, thumbHitRadiusPx)

        assertNull(gesture.onMove(Float.NaN))
        assertNull(gesture.onMove(Float.POSITIVE_INFINITY))
        assertNull(gesture.onMove(Float.NEGATIVE_INFINITY))
        assertFalse(gesture.hasDragged)
        assertEquals(start, gesture.scrubFraction, 1e-6f)

        // Valid drag still works after ignored non-finite samples.
        assertEquals(0.55f, gesture.onMove(downX + 60f)!!, 1e-6f)
        assertNull(gesture.onMove(Float.NaN))
        assertEquals(0.55f, gesture.scrubFraction, 1e-6f)
        assertEquals(0.55f, gesture.onRelease()!!, 1e-6f)
    }

    @Test
    fun thumbDragUsesSmallerSlopThanTrackTapToDrag() {
        val start = 0.30f
        val thumbDownX = xAt(start) + 4f
        val thumbGesture = SeekBarGesture(
            downX = thumbDownX,
            startFraction = start,
            insetPx = insetPx,
            usableWidthPx = usableWidthPx,
            dragSlopPx = 12f,
            thumbHitRadiusPx = thumbHitRadiusPx,
            thumbDragSlopPx = 2f,
        )
        assertTrue(thumbGesture.startedOnThumb)
        assertNull(thumbGesture.onMove(thumbDownX + 1.5f))
        assertEquals(start + 0.004f, thumbGesture.onMove(thumbDownX + 6f)!!, 1e-6f)
        assertTrue(thumbGesture.hasDragged)
        assertEquals(start + 0.004f, thumbGesture.onRelease()!!, 1e-6f)

        val trackDownX = xAt(0.75f)
        val trackGesture = SeekBarGesture(
            downX = trackDownX,
            startFraction = start,
            insetPx = insetPx,
            usableWidthPx = usableWidthPx,
            dragSlopPx = 12f,
            thumbHitRadiusPx = thumbHitRadiusPx,
            thumbDragSlopPx = 2f,
        )
        assertFalse(trackGesture.startedOnThumb)
        assertNull(trackGesture.onMove(trackDownX + 6f, liveFraction = 0.31f))
        assertFalse(trackGesture.hasDragged)
        assertEquals(0.75f, trackGesture.onRelease()!!, 1e-6f)

        val trackDragGesture = SeekBarGesture(
            downX = trackDownX,
            startFraction = start,
            insetPx = insetPx,
            usableWidthPx = usableWidthPx,
            dragSlopPx = 12f,
            thumbHitRadiusPx = thumbHitRadiusPx,
            thumbDragSlopPx = 2f,
        )
        assertEquals(0.35f, trackDragGesture.onMove(trackDownX + 52f, liveFraction = 0.31f)!!, 1e-6f)
        assertTrue(trackDragGesture.hasDragged)
        assertEquals(0.35f, trackDragGesture.onRelease()!!, 1e-6f)
    }
}
