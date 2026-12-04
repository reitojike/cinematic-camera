package dev.cinematic.p0

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.HistoricalChange
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.exp

class ArcDialFlickTest {
    @Test fun acceptsAllInclusiveBoundariesInEitherDirection() {
        assertTrue(isArcDialFlick(1100f, 250L, 50L))
        assertTrue(isArcDialFlick(-1100f, 250L, 50L))
    }

    @Test fun rejectsSpeedBelowThresholdEvenForShortDrag() {
        assertFalse(isArcDialFlick(1099.9f, 100L, 10L))
        assertFalse(isArcDialFlick(Float.POSITIVE_INFINITY, 100L, 10L))
    }

    @Test fun rejectsLongDragEvenWithFastRelease() {
        assertFalse(isArcDialFlick(2000f, 251L, 10L))
        assertFalse(isArcDialFlick(2000f, 500L, 10L))
    }

    @Test fun rejectsReleaseAfterFingerHasStopped() {
        assertFalse(isArcDialFlick(2000f, 100L, 51L))
    }

    @Test fun flingReducesPeakSpeedAndTravelAtThresholdAndStrongRelease() {
        assertFling(1100f, 550f, 56.4f)
        assertFling(-1100f, -550f, -56.4f)
        assertFling(2000f, 1000f, 110.4f)
        assertFling(-2000f, -1000f, -110.4f)
    }

    private fun assertFling(releaseSpeed: Float, expectedPeak: Float, expectedDistance: Float) {
        val peak = arcDialFlingInitialSpeed(releaseSpeed)
        val stopSpeed = ArcDialSpec.FlingStopSpeedDpPerSecond
        val decayPerFrame = exp(-(1f / 60f) / ArcDialSpec.FlingTimeConstantSeconds)
        var speed = peak
        var distance = 0f

        repeat(60) {
            if (abs(speed) > stopSpeed) {
                val nextSpeed = speed * decayPerFrame
                distance += arcDialFlingFrameDistance(speed, nextSpeed, stopSpeed)
                speed = nextSpeed
            }
        }

        assertEquals(expectedPeak, peak, 0f)
        assertEquals(expectedDistance, distance, 0.001f)
    }

    @Test fun historicalSlopCrossingStartsTheFlickClock() {
        val motion = ArcDialMotion(0L, Offset.Zero, touchSlop = 10f)
        val move = touch(100L, 30f, history = listOf(HistoricalChange(40L, Offset(10f, 0f))))
        motion.record(move)
        motion.record(touch(310L, 150f, previous = move, pressed = false,
            history = listOf(HistoricalChange(260L, Offset(50f, 0f)))))

        assertEquals(40L, motion.slopMillis)
        assertNull(motion.flickVelocity(310L, density = 1f))
    }

    @Test fun historyContributesToReleaseVelocityAtTheDurationBoundary() {
        val motion = ArcDialMotion(0L, Offset.Zero, touchSlop = 10f)
        val move = touch(100L, 30f, history = listOf(HistoricalChange(60L, Offset(10f, 0f))))
        motion.record(move)
        motion.record(touch(310L, 150f, previous = move, pressed = false,
            history = listOf(HistoricalChange(260L, Offset(50f, 0f)))))

        assertEquals(-2000f, checkNotNull(motion.flickVelocity(310L, density = 1f)), 0f)
    }

    @Test fun returningInsideSlopInTheSameEventStillCancelsTheHold() {
        val motion = ArcDialMotion(0L, Offset.Zero, touchSlop = 10f)
        val move = touch(100L, 0f, history = listOf(
            HistoricalChange(20L, Offset(4f, 0f)),
            HistoricalChange(40L, Offset(0f, 12f)),
            HistoricalChange(60L, Offset(14f, 0f)),
        ))
        motion.record(move)
        motion.record(touch(449L, 0f, previous = move))

        assertEquals(40L, motion.slopMillis)
        assertEquals(Offset(0f, 12f), motion.slopOffset)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun touch(
        millis: Long,
        x: Float,
        previous: PointerInputChange? = null,
        pressed: Boolean = true,
        history: List<HistoricalChange> = emptyList(),
    ): PointerInputChange = PointerInputChange(
        id = PointerId(0L),
        uptimeMillis = millis,
        position = Offset(x, 0f),
        pressed = pressed,
        pressure = if (pressed) 1f else 0f,
        previousUptimeMillis = previous?.uptimeMillis ?: 0L,
        previousPosition = previous?.position ?: Offset.Zero,
        previousPressed = true,
        isInitiallyConsumed = false,
    ).copy(historical = history)
}
