package dev.cinematic.p0

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class ArcDialGestureTest {
    @Test fun overSlopRejectsPredominantlyVerticalCrossingAndSubtractsHorizontalSlop() {
        // Vertical crossing (abs(x) < abs(y)) cancels without starting drag.
        assertNull(arcDialOverSlopDistance(Offset(6f, 8f), Offset(6f, 8f), Offset.Zero, touchSlop = 10f))
        assertNull(arcDialOverSlopDistance(Offset(-4f, -9f), Offset(-4f, -9f), Offset.Zero, touchSlop = 10f))

        // Left horizontal drag produces positive dial distance after subtracting touchSlop.
        val left = checkNotNull(arcDialOverSlopDistance(Offset(-10f, 0f), Offset(-25f, 0f), Offset.Zero, touchSlop = 10f))
        assertEquals(15f, left, 1e-5f)

        // Right horizontal drag produces negative dial distance after subtracting touchSlop.
        val right = checkNotNull(arcDialOverSlopDistance(Offset(10f, 0f), Offset(25f, 0f), Offset.Zero, touchSlop = 10f))
        assertEquals(-15f, right, 1e-5f)

        // Exact 45-degree crossing counts as horizontal and subtracts projected horizontal slop.
        val diag = checkNotNull(arcDialOverSlopDistance(Offset(-10f, 10f), Offset(-20f, 20f), Offset.Zero, touchSlop = 10f))
        assertEquals(20f - 10f / sqrt(2f), diag, 1e-4f)

        // Returning inside slop before the event ends clamps over-slop to zero instead of reversing sign.
        val returned = checkNotNull(arcDialOverSlopDistance(Offset(-10f, 0f), Offset(-4f, 0f), Offset.Zero, touchSlop = 10f))
        assertEquals(0f, returned, 0f)

        // Zero-length crossing returns 0f without NaN.
        assertEquals(0f, checkNotNull(arcDialOverSlopDistance(Offset.Zero, Offset.Zero, Offset.Zero, touchSlop = 0f)), 0f)
    }

    @Test fun horizontalTrackerDistinguishesSideTapsCenterDeadZoneDragAndVerticalCancel() {
        val leftTap = ArcDialHorizontalTracker(downX = 20f, downY = 24f, touchSlop = 5f, centerX = 60f, centerDeadZoneRadius = 10f)
        val leftUp = leftTap.update(22f, 24f, pressed = false, allowed = true)
        assertEquals(-1, leftUp.tapDirection)
        assertTrue(leftUp.consume && leftUp.completed)
        assertTrue(leftTap.ended)

        val rightTap = ArcDialHorizontalTracker(downX = 95f, downY = 24f, touchSlop = 5f, centerX = 60f, centerDeadZoneRadius = 10f)
        assertEquals(1, rightTap.update(95f, 24f, pressed = false, allowed = true).tapDirection)

        // Boundary of dead zone does not emit a side tap.
        for (x in listOf(50f, 60f, 70f)) {
            val centerTap = ArcDialHorizontalTracker(downX = x, downY = 24f, touchSlop = 5f, centerX = 60f, centerDeadZoneRadius = 10f)
            val step = centerTap.update(x, 24f, pressed = false, allowed = true)
            assertEquals(0, step.tapDirection)
            assertTrue(step.consume && step.completed)
        }

        // Horizontal drag marks dragStarted only once and emits full displacement then incremental deltas.
        val drag = ArcDialHorizontalTracker(downX = 60f, downY = 24f, touchSlop = 5f, centerX = 60f, centerDeadZoneRadius = 10f)
        assertEquals(ArcDialHorizontalStep(), drag.update(55f, 24f, pressed = true, allowed = true))
        val start = drag.update(48f, 24f, pressed = true, allowed = true)
        assertTrue(start.dragStarted && start.consume && !start.completed)
        assertEquals(12.0, start.dragDistancePx, 1e-9)
        val move = drag.update(36f, 24f, pressed = true, allowed = true)
        assertFalse(move.dragStarted)
        assertEquals(12.0, move.dragDistancePx, 1e-9)
        val up = drag.update(36f, 24f, pressed = false, allowed = true)
        assertTrue(up.consume && up.completed)
        assertEquals(0.0, up.dragDistancePx, 0.0)
        assertTrue(drag.ended)

        // Vertical scroll cancels without consuming or completing.
        val vertical = ArcDialHorizontalTracker(downX = 95f, downY = 24f, touchSlop = 5f, centerX = 60f, centerDeadZoneRadius = 10f)
        assertEquals(ArcDialHorizontalStep(), vertical.update(96f, 35f, pressed = true, allowed = true))
        assertTrue(vertical.ended)
        assertEquals(ArcDialHorizontalStep(), vertical.update(96f, 35f, pressed = false, allowed = true))
    }

    @Test fun detentStepsAccumulateRemainderHandleOffGridValuesAndDiscardEndpointOvershoot() {
        // 60px at 24px/step advances 2 detents and keeps 12px remainder.
        val first = arcDialDetentSteps(count = 51, gridPosition = 25.0, remainderPx = 0f, distancePx = 60f, stepPx = 24f)
        assertEquals(1, first.direction)
        assertEquals(2, first.count)
        assertEquals(12f, first.remainderPx, 1e-5f)

        // Subsequent 12px crosses the next detent cleanly.
        val second = arcDialDetentSteps(count = 51, gridPosition = 27.0, remainderPx = first.remainderPx, distancePx = 12f, stepPx = 24f)
        assertEquals(1, second.direction)
        assertEquals(1, second.count)
        assertEquals(0f, second.remainderPx, 1e-5f)

        // Off-grid legacy value (e.g., 0.63 on a 0.02 grid -> position 31.5) steps in either travel direction.
        val offGridUp = arcDialDetentSteps(count = 51, gridPosition = 31.5, remainderPx = 0f, distancePx = 24f, stepPx = 24f)
        assertEquals(1, offGridUp.direction)
        assertEquals(1, offGridUp.count)
        val offGridDown = arcDialDetentSteps(count = 51, gridPosition = 31.5, remainderPx = 0f, distancePx = -24f, stepPx = 24f)
        assertEquals(-1, offGridDown.direction)
        assertEquals(1, offGridDown.count)

        // Endpoints discard outward overshoot so immediate reversal starts cleanly.
        val atMin = arcDialDetentSteps(count = 51, gridPosition = 0.0, remainderPx = 0f, distancePx = -100f, stepPx = 24f)
        assertEquals(ArcDialDetentSteps(0f, 0, 0), atMin)
        val atMax = arcDialDetentSteps(count = 51, gridPosition = 50.0, remainderPx = 0f, distancePx = 100f, stepPx = 24f)
        assertEquals(ArcDialDetentSteps(0f, 0, 0), atMax)

        // Invalid inputs return zero steps safely.
        assertEquals(ArcDialDetentSteps(0f, 0, 0), arcDialDetentSteps(0, 0.0, 0f, 24f, 24f))
        assertEquals(ArcDialDetentSteps(0f, 0, 0), arcDialDetentSteps(10, Double.NaN, 0f, 24f, 24f))
        assertEquals(ArcDialDetentSteps(0f, 0, 0), arcDialDetentSteps(10, 5.0, 0f, 24f, 0f))
    }

    @Test fun rangeDragSupportsDevelopRangesQuantizationBaselineHoldAndPixelDistance() {
        // Strength (0..1, step 0.02, baseline 0.5) using 24px per step.
        val strengthRange = ArcDialValueRange(0.0, 1.0, 0.02)
        val strengthDrag = ArcDialRangeDrag(strengthRange, startValue = 0.46, baseline = 0.5, quantization = 0.02)
        // Cross baseline with a large move: catches and holds at 0.5.
        assertEquals(0.5, strengthDrag.moveByDistance(distancePx = 96f, stepPx = 24f), 0.0)
        // Default hold is step/3 (= 8px at 24px/step); 7px stays held at baseline.
        assertEquals(0.5, strengthDrag.moveByDistance(distancePx = 7f, stepPx = 24f), 0.0)
        // Additional 25px (total 32px, 24px beyond 8px hold) escapes to 0.52.
        assertEquals(0.52, strengthDrag.moveByDistance(distancePx = 25f, stepPx = 24f), 1e-12)

        // Temperature (-100..100, step 5, baseline 0) and Brightness (-2..2, step 0.1, baseline 0).
        val tempRange = ArcDialValueRange(-100.0, 100.0, 5.0)
        val tempDrag = ArcDialRangeDrag(tempRange, startValue = 0.0, baseline = 0.0, quantization = 5.0)
        assertEquals(0.0, tempDrag.moveByDistance(distancePx = -8f, stepPx = 24f), 0.0)
        assertEquals(-5.0, tempDrag.moveByDistance(distancePx = -24f, stepPx = 24f), 1e-12)
        assertFalse(tempDrag.atEnd(-1f))
        assertEquals(-100.0, tempDrag.moveByDistance(distancePx = -5000f, stepPx = 24f), 0.0)
        assertTrue(tempDrag.atEnd(-1f))
        assertFalse(tempDrag.atEnd(1f))

        // Concurrent owner change resets accumulated raw value and baseline hold.
        val brightRange = ArcDialValueRange(-2.0, 2.0, 0.1)
        val brightDrag = ArcDialRangeDrag(brightRange, startValue = 0.0, baseline = 0.0, quantization = 0.1)
        assertEquals(1.1, brightDrag.moveByDistance(distancePx = 24f, stepPx = 24f, ownerValue = 1.0), 1e-12)
        assertEquals(2.0, brightDrag.moveByDistance(distancePx = 2400f, stepPx = 24f), 0.0)
        assertTrue(brightDrag.atEnd(1f))

        // Invalid range or drag parameters are rejected.
        assertThrows(IllegalArgumentException::class.java) { ArcDialValueRange(1.0, 1.0, 0.1) }
        assertThrows(IllegalArgumentException::class.java) { ArcDialValueRange(0.0, 1.0, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { ArcDialRangeDrag(strengthRange, startValue = 1.5) }
        assertThrows(IllegalArgumentException::class.java) { ArcDialRangeDrag(strengthRange, startValue = 0.5, baseline = 2.0) }
        assertThrows(IllegalArgumentException::class.java) { ArcDialRangeDrag(strengthRange, startValue = 0.5, quantization = 0.0) }
        assertThrows(IllegalArgumentException::class.java) { strengthDrag.moveByDistance(24f, stepPx = 0f) }
    }
}
