package dev.cinematic.p0

import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.IntSize
import dev.cinematic.p0.photoedit.PhotoAdjustmentPolicy
import dev.cinematic.p0.photoedit.PhotoEditBarInput
import dev.cinematic.p0.photoedit.PhotoEditScale
import dev.cinematic.p0.photoedit.dispatchPhotoEditBarInput
import dev.cinematic.p0.photoedit.photoEditCommitGridSelection
import dev.cinematic.p0.photoedit.photoEditFlingAtEnd
import dev.cinematic.p0.photoedit.photoEditMajorGridIndices
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.yield
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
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

    @Test fun baselineDevelopDragUpdatesDraftPerDetentAndCommitsOnlyOnRelease() = runBlocking {
        val scale = PhotoAdjustmentPolicy.scales.strength
        var draft = 0.5
        val drafts = mutableListOf<Double>()
        val committed = mutableListOf<Double>()
        var remainderPx = 0f
        val key = Any()

        val down = change(id = 1L, millis = 0L, x = 200f, y = 40f, pressed = true, previousPressed = false)
        val move1 = change(id = 1L, millis = 40L, x = 160f, y = 40f, pressed = true, previous = down) // dx=-40 -> +40px -> 1 step (0.52), rem=16
        val move2 = change(id = 1L, millis = 80L, x = 140f, y = 40f, pressed = true, previous = move1) // +20px (total 36) -> 1 step (0.54), rem=12
        val up = change(id = 1L, millis = 350L, x = 140f, y = 40f, pressed = false, previous = move2) // slow release -> no flick

        runTrackArcDial(
            steps = listOf(
                DialStep.Event(PointerEvent(listOf(down))),
                DialStep.Event(PointerEvent(listOf(move1))),
                DialStep.Event(PointerEvent(listOf(move2))),
                DialStep.Event(PointerEvent(listOf(up))),
            ),
        ) {
            trackArcDial(
                canInteract = { true },
                pass = PointerEventPass.Main,
                slopMode = ArcDialSlopMode.AXIS_FULL_DELTA,
                onDown = { _, width, _ -> remainderPx = 0f; width > 0 },
                advance = { distance ->
                    val steps = arcDialDetentSteps(scale.lastDetent + 1, scale.detentPosition(draft), remainderPx, distance, 24f)
                    remainderPx = steps.remainderPx
                    repeat(steps.count) {
                        dispatchPhotoEditBarInput(scale, key, key, true, { draft }, PhotoEditBarInput.DetentStep(steps.direction)) {
                            draft = it
                            drafts += it
                        }
                    }
                    true
                },
                finishDrag = { remainderPx = 0f },
                onComplete = { committed += draft },
                tapDeadZoneRadiusPx = { 24f },
                onTap = { dir ->
                    dispatchPhotoEditBarInput(scale, key, key, true, { draft }, PhotoEditBarInput.DetentStep(dir)) {
                        draft = it
                        drafts += it
                    }
                },
            )
        }

        assertEquals(listOf(0.52, 0.54), drafts)
        assertEquals(listOf(0.54), committed)
        assertTrue(move1.isConsumed && move2.isConsumed && up.isConsumed)
    }

    @Test fun baselineDevelopSideTapsDeadZoneVerticalScrollAndCancelKeepExactSemantics() = runBlocking {
        val scale = PhotoAdjustmentPolicy.scales.strength
        var draft = 0.5
        val committed = mutableListOf<Double>()
        var tapCount = 0
        val key = Any()

        // 1. Right side tap (x=350 > center 200 + 24) -> +1 detent (0.52) and commit.
        val rDown = change(1L, 0L, 350f, 40f, pressed = true, previousPressed = false)
        val rUp = change(1L, 40L, 350f, 40f, pressed = false, previous = rDown)
        // 2. Left side tap (x=50 < center 200 - 24) -> -1 detent (0.50) and commit.
        val lDown = change(2L, 100L, 50f, 40f, pressed = true, previousPressed = false)
        val lUp = change(2L, 140L, 50f, 40f, pressed = false, previous = lDown)
        // 3. Center dead zone tap (x=200) -> no value change, still completes without tap.
        val cDown = change(3L, 200L, 200f, 40f, pressed = true, previousPressed = false)
        val cUp = change(3L, 240L, 200f, 40f, pressed = false, previous = cDown)
        // 4. Vertical scroll -> cancels without consuming, changing value, or committing.
        val vDown = change(4L, 300L, 350f, 40f, pressed = true, previousPressed = false)
        val vMove = change(4L, 330L, 351f, 65f, pressed = true, previous = vDown)
        val vUp = change(4L, 360L, 351f, 65f, pressed = false, previous = vMove)

        runTrackArcDial(
            steps = listOf(
                DialStep.Event(PointerEvent(listOf(rDown))),
                DialStep.Event(PointerEvent(listOf(rUp))),
                DialStep.Event(PointerEvent(listOf(lDown))),
                DialStep.Event(PointerEvent(listOf(lUp))),
                DialStep.Event(PointerEvent(listOf(cDown))),
                DialStep.Event(PointerEvent(listOf(cUp))),
                DialStep.Event(PointerEvent(listOf(vDown))),
                DialStep.Event(PointerEvent(listOf(vMove))),
                DialStep.Event(PointerEvent(listOf(vUp))),
            ),
        ) {
            trackArcDial(
                canInteract = { true },
                pass = PointerEventPass.Main,
                slopMode = ArcDialSlopMode.AXIS_FULL_DELTA,
                advance = { true },
                onComplete = { committed += draft },
                tapDeadZoneRadiusPx = { 24f },
                onTap = { dir ->
                    tapCount++
                    dispatchPhotoEditBarInput(scale, key, key, true, { draft }, PhotoEditBarInput.DetentStep(dir)) {
                        draft = it
                    }
                },
            )
        }

        assertEquals(2, tapCount)
        assertEquals(0.5, draft, 1e-12)
        assertEquals(listOf(0.52, 0.5, 0.5), committed)
        assertFalse("Vertical scroll must not consume pointer", vMove.isConsumed)
    }

    @Test fun baselineCaptureEuclideanModeSupportsFlingAndLongPressGrid() = runBlocking {
        var index = 42
        var flinging = false
        var flingSawActive = false
        val maxIndex = 50

        // Fast left flick: drag reaches 47, then fling carries to maxIndex (50) and stops at bound.
        val fDown = change(1L, 0L, 200f, 40f, pressed = true, previousPressed = false)
        val fMove = change(1L, 20L, 180f, 40f, pressed = true, previous = fDown)
        val fUp = change(1L, 60L, 60f, 40f, pressed = false, previous = fMove) // speed ~ 2800 px/s

        // Long-press grid: hold timeout opens grid, move hovers, release closes with apply=true.
        val gDown = change(2L, 500L, 200f, 40f, pressed = true, previousPressed = false)
        val gMove = change(2L, 960L, 120f, 10f, pressed = true, previous = gDown)
        val gUp = change(2L, 1000L, 120f, 10f, pressed = false, previous = gMove)

        var gridOpens = 0
        val hoveredPositions = mutableListOf<Offset>()
        val gridCloses = mutableListOf<Boolean>()
        var remainderPx = 0f

        runTrackArcDial(
            steps = listOf(
                DialStep.Event(PointerEvent(listOf(fDown))),
                DialStep.Event(PointerEvent(listOf(fMove))),
                DialStep.Event(PointerEvent(listOf(fUp))),
                DialStep.AwaitIdle { flingSawActive && !flinging },
                DialStep.Event(PointerEvent(listOf(gDown))),
                DialStep.Timeout,
                DialStep.Event(PointerEvent(listOf(gMove))),
                DialStep.Event(PointerEvent(listOf(gUp))),
            ),
        ) {
            trackArcDial(
                canInteract = { true },
                pass = PointerEventPass.Initial,
                slopMode = ArcDialSlopMode.EUCLIDEAN_OVER_SLOP,
                advance = { distance ->
                    val steps = arcDialDetentSteps(maxIndex + 1, index.toDouble(), remainderPx, distance, 24f)
                    remainderPx = steps.remainderPx
                    index = (index + steps.direction * steps.count).coerceIn(0, maxIndex)
                    true
                },
                finishDrag = { remainderPx = 0f },
                fling = ArcDialFlingConfig(
                    enabled = true,
                    atEnd = { if (it > 0f) index >= maxIndex else index <= 0 },
                    setFling = {
                        flinging = it
                        if (it) flingSawActive = true
                    },
                ),
                grid = ArcDialGridConfig(
                    enabled = true,
                    open = { gridOpens++ },
                    hover = { pos, _, _ -> hoveredPositions += pos },
                    close = { apply -> gridCloses += apply },
                ),
            )
        }

        assertTrue("Fling should have started", flingSawActive)
        assertFalse("Fling should have stopped", flinging)
        assertEquals(maxIndex, index)
        assertEquals(1, gridOpens)
        assertEquals(listOf(Offset(200f, 40f), Offset(120f, 10f), Offset(120f, 10f)), hoveredPositions)
        // First close(true) is from user release; final close(false) is from outer finally on cancellation.
        assertEquals(true, gridCloses.first())
    }

    @Test fun developFlingStopsAtBothBoundsAndCommitsOnlyAfterFlingEndsAcrossAllScales() = runBlocking {
        val cases = listOf(
            PhotoAdjustmentPolicy.scales.strength,
            requireNotNull(PhotoAdjustmentPolicy.scales.temperature),
            requireNotNull(PhotoAdjustmentPolicy.scales.brightness),
        )
        for (scale in cases) {
            // Left flick toward maximum bound.
            verifyDevelopFlingBound(
                scale = scale,
                startDetent = scale.lastDetent - 7,
                dragLeft = true,
                expectedEnd = scale.maximum,
            )
            // Right flick toward minimum bound.
            verifyDevelopFlingBound(
                scale = scale,
                startDetent = 7,
                dragLeft = false,
                expectedEnd = scale.minimum,
            )
        }
    }

    private suspend fun verifyDevelopFlingBound(
        scale: PhotoEditScale,
        startDetent: Int,
        dragLeft: Boolean,
        expectedEnd: Double,
    ) {
        var draft = scale.detentValue(startDetent)
        var flinging = false
        var flingSawActive = false
        var committedWhileFlinging = false
        val draftsDuringFling = mutableListOf<Double>()
        val committed = mutableListOf<Double>()
        var remainderPx = 0f
        val key = Any()

        val sign = if (dragLeft) -1f else 1f
        val down = change(1L, 0L, 200f, 40f, pressed = true, previousPressed = false)
        val move = change(1L, 20L, 200f + sign * 24f, 40f, pressed = true, previous = down) // 1 detent
        val up = change(1L, 60L, 200f + sign * 120f, 40f, pressed = false, previous = move) // +4 detents -> 2 left before bound, speed ~2400px/s

        runTrackArcDial(
            steps = listOf(
                DialStep.Event(PointerEvent(listOf(down))),
                DialStep.Event(PointerEvent(listOf(move))),
                DialStep.Event(PointerEvent(listOf(up))),
                DialStep.AwaitIdle { flingSawActive && !flinging },
            ),
        ) {
            trackArcDial(
                canInteract = { true },
                pass = PointerEventPass.Main,
                slopMode = ArcDialSlopMode.AXIS_FULL_DELTA,
                onDown = { _, width, _ -> remainderPx = 0f; width > 0 },
                advance = { distance ->
                    val steps = arcDialDetentSteps(scale.lastDetent + 1, scale.detentPosition(draft), remainderPx, distance, 24f)
                    remainderPx = steps.remainderPx
                    repeat(steps.count) {
                        dispatchPhotoEditBarInput(scale, key, key, true, { draft }, PhotoEditBarInput.DetentStep(steps.direction)) {
                            draft = it
                            if (flinging) draftsDuringFling += it
                        }
                    }
                    true
                },
                finishDrag = { remainderPx = 0f },
                onComplete = {
                    if (flinging) committedWhileFlinging = true
                    committed += draft
                },
                tapDeadZoneRadiusPx = { 24f },
                fling = ArcDialFlingConfig(
                    enabled = true,
                    atEnd = { photoEditFlingAtEnd(scale, draft, it) },
                    setFling = {
                        flinging = it
                        if (it) flingSawActive = true
                    },
                ),
            )
        }

        assertTrue("Fling should activate for $scale (dragLeft=$dragLeft)", flingSawActive)
        assertFalse("Fling should stop at bound for $scale", flinging)
        assertTrue("Draft must advance during fling before stopping at bound", draftsDuringFling.isNotEmpty())
        assertFalse("Commit must not occur while fling is still active", committedWhileFlinging)
        assertEquals(expectedEnd, draft, 1e-12)
        assertEquals(listOf(expectedEnd), committed)
    }

    @Test fun developFlingCommitTimingHandlesNaturalStopExternalTouchRetouchAndInvalidation() = runBlocking {
        val scale = PhotoAdjustmentPolicy.scales.strength

        // 1. Natural decay stop in mid-range commits once after fling settles.
        run {
            var draft = 0.5
            var flinging = false
            var flingSawActive = false
            val committed = mutableListOf<Double>()
            var remainderPx = 0f
            val key = Any()
            val down = change(1L, 0L, 200f, 40f, pressed = true, previousPressed = false)
            val move = change(1L, 20L, 176f, 40f, pressed = true, previous = down)
            val up = change(1L, 60L, 80f, 40f, pressed = false, previous = move) // reaches 0.60 on release, flings further
            runTrackArcDial(
                steps = listOf(
                    DialStep.Event(PointerEvent(listOf(down))),
                    DialStep.Event(PointerEvent(listOf(move))),
                    DialStep.Event(PointerEvent(listOf(up))),
                    DialStep.AwaitIdle { flingSawActive && !flinging },
                ),
            ) {
                trackArcDial(
                    canInteract = { true },
                    pass = PointerEventPass.Main,
                    slopMode = ArcDialSlopMode.AXIS_FULL_DELTA,
                    advance = { distance ->
                        val steps = arcDialDetentSteps(scale.lastDetent + 1, scale.detentPosition(draft), remainderPx, distance, 24f)
                        remainderPx = steps.remainderPx
                        repeat(steps.count) {
                            dispatchPhotoEditBarInput(scale, key, key, true, { draft }, PhotoEditBarInput.DetentStep(steps.direction)) {
                                draft = it
                            }
                        }
                        true
                    },
                    finishDrag = { remainderPx = 0f },
                    onComplete = { committed += draft },
                    fling = ArcDialFlingConfig(
                        enabled = true,
                        atEnd = { photoEditFlingAtEnd(scale, draft, it) },
                        setFling = { flinging = it; if (it) flingSawActive = true },
                    ),
                )
            }
            assertTrue("Natural fling should advance past release value 0.60", draft > 0.60)
            assertEquals(listOf(draft), committed)
        }

        // 2. External touch (touchGeneration increment while still interactive) stops fling and commits draft.
        run {
            var draft = 0.5
            var flinging = false
            var flingSawActive = false
            var generation = 0
            val committed = mutableListOf<Double>()
            var remainderPx = 0f
            val key = Any()
            val down = change(1L, 0L, 200f, 40f, pressed = true, previousPressed = false)
            val move = change(1L, 20L, 176f, 40f, pressed = true, previous = down)
            val up = change(1L, 60L, 80f, 40f, pressed = false, previous = move)
            runTrackArcDial(
                steps = listOf(
                    DialStep.Event(PointerEvent(listOf(down))),
                    DialStep.Event(PointerEvent(listOf(move))),
                    DialStep.Event(PointerEvent(listOf(up))),
                    DialStep.AwaitIdle { flingSawActive && !flinging },
                ),
                onFrameTick = { frame -> if (frame == 3) generation++ },
            ) {
                trackArcDial(
                    canInteract = { true },
                    pass = PointerEventPass.Main,
                    slopMode = ArcDialSlopMode.AXIS_FULL_DELTA,
                    advance = { distance ->
                        val steps = arcDialDetentSteps(scale.lastDetent + 1, scale.detentPosition(draft), remainderPx, distance, 24f)
                        remainderPx = steps.remainderPx
                        repeat(steps.count) {
                            dispatchPhotoEditBarInput(scale, key, key, true, { draft }, PhotoEditBarInput.DetentStep(steps.direction)) {
                                draft = it
                            }
                        }
                        true
                    },
                    finishDrag = { remainderPx = 0f },
                    onComplete = { committed += draft },
                    fling = ArcDialFlingConfig(
                        enabled = true,
                        touchGeneration = { generation },
                        atEnd = { photoEditFlingAtEnd(scale, draft, it) },
                        setFling = { flinging = it; if (it) flingSawActive = true },
                    ),
                )
            }
            assertEquals(listOf(draft), committed)
        }

        // 3. New touch on the dial catches fling without premature commit, then commits on release.
        run {
            var draft = 0.5
            var flinging = false
            var flingSawActive = false
            val committed = mutableListOf<Double>()
            var remainderPx = 0f
            val key = Any()
            val down = change(1L, 0L, 200f, 40f, pressed = true, previousPressed = false)
            val move = change(1L, 20L, 176f, 40f, pressed = true, previous = down)
            val up = change(1L, 60L, 80f, 40f, pressed = false, previous = move)
            val catchDown = change(2L, 80L, 200f, 40f, pressed = true, previousPressed = false)
            val catchUp = change(2L, 120L, 200f, 40f, pressed = false, previous = catchDown)
            runTrackArcDial(
                steps = listOf(
                    DialStep.Event(PointerEvent(listOf(down))),
                    DialStep.Event(PointerEvent(listOf(move))),
                    DialStep.Event(PointerEvent(listOf(up))),
                    DialStep.AwaitIdle { flingSawActive },
                    DialStep.Event(PointerEvent(listOf(catchDown))),
                    DialStep.AwaitIdle { !flinging && committed.isEmpty() },
                    DialStep.Event(PointerEvent(listOf(catchUp))),
                ),
            ) {
                trackArcDial(
                    canInteract = { true },
                    pass = PointerEventPass.Main,
                    slopMode = ArcDialSlopMode.AXIS_FULL_DELTA,
                    advance = { distance ->
                        val steps = arcDialDetentSteps(scale.lastDetent + 1, scale.detentPosition(draft), remainderPx, distance, 24f)
                        remainderPx = steps.remainderPx
                        repeat(steps.count) {
                            dispatchPhotoEditBarInput(scale, key, key, true, { draft }, PhotoEditBarInput.DetentStep(steps.direction)) {
                                draft = it
                            }
                        }
                        true
                    },
                    finishDrag = { remainderPx = 0f },
                    onComplete = { committed += draft },
                    tapDeadZoneRadiusPx = { 24f },
                    fling = ArcDialFlingConfig(
                        enabled = true,
                        atEnd = { photoEditFlingAtEnd(scale, draft, it) },
                        setFling = { flinging = it; if (it) flingSawActive = true },
                    ),
                )
            }
            assertEquals(listOf(draft), committed)
        }

        // 4. Session invalidation mid-fling (canInteract -> false) stops fling without committing.
        run {
            var draft = 0.5
            var flinging = false
            var flingSawActive = false
            var active = true
            val committed = mutableListOf<Double>()
            var remainderPx = 0f
            val key = Any()
            val down = change(1L, 0L, 200f, 40f, pressed = true, previousPressed = false)
            val move = change(1L, 20L, 176f, 40f, pressed = true, previous = down)
            val up = change(1L, 60L, 80f, 40f, pressed = false, previous = move)
            runTrackArcDial(
                steps = listOf(
                    DialStep.Event(PointerEvent(listOf(down))),
                    DialStep.Event(PointerEvent(listOf(move))),
                    DialStep.Event(PointerEvent(listOf(up))),
                    DialStep.AwaitIdle { flingSawActive && !flinging },
                ),
                onFrameTick = { frame -> if (frame == 3) active = false },
            ) {
                trackArcDial(
                    canInteract = { active },
                    pass = PointerEventPass.Main,
                    slopMode = ArcDialSlopMode.AXIS_FULL_DELTA,
                    advance = { distance ->
                        val steps = arcDialDetentSteps(scale.lastDetent + 1, scale.detentPosition(draft), remainderPx, distance, 24f)
                        remainderPx = steps.remainderPx
                        repeat(steps.count) {
                            dispatchPhotoEditBarInput(scale, key, key, active, { draft }, PhotoEditBarInput.DetentStep(steps.direction)) {
                                draft = it
                            }
                        }
                        true
                    },
                    finishDrag = { remainderPx = 0f },
                    onComplete = { committed += draft },
                    fling = ArcDialFlingConfig(
                        enabled = true,
                        atEnd = { photoEditFlingAtEnd(scale, draft, it) },
                        setFling = { flinging = it; if (it) flingSawActive = true },
                    ),
                )
            }
            assertTrue("Invalidated session must not commit draft", committed.isEmpty())
        }
    }

    @Test fun developLongPressGridSelectsMajorDetentAndCancelsOutsideAcrossAllScales() = runBlocking {
        // Width 500px (5 cols of 100px each), height 85px, rowPx 50px.
        // Strength has 11 major detents (3 rows -> top = 85 - 150 = -65): cell (row 1, col 3) = index 8 -> detent 40 -> 0.80.
        // Temperature has 9 major detents (2 rows -> top = 85 - 100 = -15): cell (row 1, col 2) = index 7 -> detent 35 -> +75.0.
        // Brightness has 9 major detents (2 rows -> top = 85 - 100 = -15): cell (row 0, col 1) = index 1 -> detent 5 -> -1.5.
        data class Case(val scale: PhotoEditScale, val start: Double, val targetPos: Offset, val expected: Double)
        val cases = listOf(
            Case(PhotoAdjustmentPolicy.scales.strength, 0.5, Offset(350f, 10f), 0.8),
            Case(requireNotNull(PhotoAdjustmentPolicy.scales.temperature), 0.0, Offset(250f, 60f), 75.0),
            Case(requireNotNull(PhotoAdjustmentPolicy.scales.brightness), 0.0, Offset(150f, 10f), -1.5),
        )

        for (case in cases) {
            val gridIndices = photoEditMajorGridIndices(case.scale)
            var draft = case.start
            val drafts = mutableListOf<Double>()
            val committed = mutableListOf<Double>()
            var gridOpen = false
            var hovered: Int? = null
            val key = Any()
            val rowPx = 50

            // Gesture 1: Hold 450ms -> hover target cell -> release -> updates draft & commits once.
            val g1Down = change(1L, 0L, 250f, 40f, pressed = true, previousPressed = false)
            val g1Move = change(1L, 500L, case.targetPos.x, case.targetPos.y, pressed = true, previous = g1Down)
            val g1Up = change(1L, 550L, case.targetPos.x, case.targetPos.y, pressed = false, previous = g1Move)

            // Gesture 2: Hold 450ms -> move outside grid (y = -200) -> release -> cancels without changing draft or committing.
            val g2Down = change(2L, 700L, 250f, 40f, pressed = true, previousPressed = false)
            val g2Move = change(2L, 1200L, 250f, -200f, pressed = true, previous = g2Down)
            val g2Up = change(2L, 1250L, 250f, -200f, pressed = false, previous = g2Move)

            // Gesture 3: Quick right tap (< 450ms) -> must NOT open grid; still steps +1 detent and commits.
            val g3Down = change(3L, 1400L, 450f, 40f, pressed = true, previousPressed = false)
            val g3Up = change(3L, 1450L, 450f, 40f, pressed = false, previous = g3Down)

            var gridOpenCount = 0
            runTrackArcDial(
                steps = listOf(
                    DialStep.Event(PointerEvent(listOf(g1Down))),
                    DialStep.Timeout,
                    DialStep.Event(PointerEvent(listOf(g1Move))),
                    DialStep.AwaitIdle { gridOpen && drafts.isEmpty() && committed.isEmpty() },
                    DialStep.Event(PointerEvent(listOf(g1Up))),
                    DialStep.Event(PointerEvent(listOf(g2Down))),
                    DialStep.Timeout,
                    DialStep.Event(PointerEvent(listOf(g2Move))),
                    DialStep.Event(PointerEvent(listOf(g2Up))),
                    DialStep.Event(PointerEvent(listOf(g3Down))),
                    DialStep.Event(PointerEvent(listOf(g3Up))),
                ),
                width = 500,
                height = 85,
            ) {
                trackArcDial(
                    canInteract = { true },
                    pass = PointerEventPass.Main,
                    slopMode = ArcDialSlopMode.AXIS_FULL_DELTA,
                    advance = { true },
                    onComplete = { committed += draft },
                    tapDeadZoneRadiusPx = { 24f },
                    onTap = { dir ->
                        dispatchPhotoEditBarInput(case.scale, key, key, true, { draft }, PhotoEditBarInput.DetentStep(dir)) {
                            draft = it
                            drafts += it
                        }
                    },
                    grid = ArcDialGridConfig(
                        enabled = true,
                        open = {
                            gridOpen = true
                            gridOpenCount++
                        },
                        hover = { pos, width, height ->
                            hovered = arcDialGridHit(pos, width, height, rowPx, gridIndices.size)
                        },
                        close = { apply ->
                            val target = hovered
                            hovered = null
                            gridOpen = false
                            if (apply) {
                                photoEditCommitGridSelection(
                                    scale = case.scale,
                                    gridIndices = gridIndices,
                                    target = target,
                                    expectedKey = key,
                                    currentKey = key,
                                    enabled = true,
                                    valueNow = { draft },
                                    onValueChange = {
                                        draft = it
                                        drafts += it
                                    },
                                    onFinished = { committed += draft },
                                )
                            }
                        },
                    ),
                )
            }

            assertFalse("Grid must be closed after gestures", gridOpen)
            assertEquals("Only the two long presses should open grid", 2, gridOpenCount)
            val expectedAfterTap = requireNotNull(case.scale.detentStep(case.expected, 1))
            assertEquals(listOf(case.expected, expectedAfterTap), drafts)
            assertEquals(listOf(case.expected, expectedAfterTap), committed)
            assertEquals(expectedAfterTap, draft, 1e-12)
        }
    }

    private sealed interface DialStep {
        data class Event(val event: PointerEvent) : DialStep
        data object Timeout : DialStep
        data class AwaitIdle(val done: () -> Boolean) : DialStep
    }

    private class SimulatedTimeoutException : Exception()

    private fun change(
        id: Long,
        millis: Long,
        x: Float,
        y: Float,
        pressed: Boolean,
        previous: PointerInputChange? = null,
        previousPressed: Boolean = previous?.pressed ?: false,
        consumed: Boolean = false,
    ): PointerInputChange = PointerInputChange(
        id = PointerId(id),
        uptimeMillis = millis,
        position = Offset(x, y),
        pressed = pressed,
        pressure = if (pressed) 1f else 0f,
        previousUptimeMillis = previous?.uptimeMillis ?: millis,
        previousPosition = previous?.position ?: Offset(x, y),
        previousPressed = previousPressed,
        isInitiallyConsumed = consumed,
    )

    private suspend fun runTrackArcDial(
        steps: List<DialStep>,
        width: Int = 400,
        height: Int = 85,
        touchSlopPx: Float = 8f,
        onFrameTick: (Int) -> Unit = {},
        block: suspend PointerInputScope.() -> Unit,
    ) {
        var frameNanos = 0L
        var frameCount = 0
        val clock = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                yield()
                frameNanos += 16_666_667L
                frameCount++
                onFrameTick(frameCount)
                return onFrame(frameNanos)
            }
        }
        val viewConfig = object : ViewConfiguration {
            override val longPressTimeoutMillis: Long = 400L
            override val doubleTapTimeoutMillis: Long = 300L
            override val doubleTapMinTimeMillis: Long = 40L
            override val touchSlop: Float = touchSlopPx
        }
        var lastEvent = PointerEvent(emptyList())
        var pendingAwait: Continuation<PointerEvent>? = null

        val scope = object : PointerInputScope {
            override val density: Float = 1f
            override val fontScale: Float = 1f
            override val size: IntSize = IntSize(width, height)
            override val viewConfiguration: ViewConfiguration = viewConfig
            override suspend fun <R> awaitPointerEventScope(
                block: suspend AwaitPointerEventScope.() -> R,
            ): R = suspendCancellableCoroutine { outer ->
                val handler = object : AwaitPointerEventScope, Continuation<R> {
                    override val context: CoroutineContext = EmptyCoroutineContext
                    override val density: Float = 1f
                    override val fontScale: Float = 1f
                    override val size: IntSize = IntSize(width, height)
                    override val currentEvent: PointerEvent get() = lastEvent
                    override val viewConfiguration: ViewConfiguration = viewConfig

                    override fun resumeWith(result: Result<R>) {
                        if (outer.isActive) outer.resumeWith(result)
                    }

                    override suspend fun awaitPointerEvent(pass: PointerEventPass): PointerEvent =
                        suspendCoroutine { cont ->
                            pendingAwait = cont
                        }

                    override suspend fun <T> withTimeoutOrNull(
                        timeMillis: Long,
                        block: suspend AwaitPointerEventScope.() -> T,
                    ): T? = try {
                        block()
                    } catch (_: SimulatedTimeoutException) {
                        null
                    }
                }
                outer.invokeOnCancellation { cause ->
                    val cont = pendingAwait
                    pendingAwait = null
                    cont?.resumeWithException(cause ?: CancellationException())
                }
                block.startCoroutine(receiver = handler, completion = handler)
            }
        }

        kotlinx.coroutines.coroutineScope {
            val job = launch(clock) { scope.block() }
            for (step in steps) {
                when (step) {
                    is DialStep.AwaitIdle -> {
                        var guard = 0
                        while (!step.done() && guard++ < 500) yield()
                        assertTrue("Timed out waiting for idle condition", step.done())
                    }
                    is DialStep.Timeout -> {
                        var guard = 0
                        while (pendingAwait == null && guard++ < 50) yield()
                        val cont = checkNotNull(pendingAwait) { "No awaiting pointer coroutine for Timeout" }
                        pendingAwait = null
                        cont.resumeWithException(SimulatedTimeoutException())
                        yield()
                    }
                    is DialStep.Event -> {
                        var guard = 0
                        while (pendingAwait == null && guard++ < 50) yield()
                        val cont = checkNotNull(pendingAwait) { "No awaiting pointer coroutine for Event" }
                        pendingAwait = null
                        lastEvent = step.event
                        cont.resume(step.event)
                        yield()
                    }
                }
            }
            repeat(5) { yield() }
            job.cancel()
        }
    }
}
