package dev.cinematic.p0

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

internal fun isArcDialFlick(speedDpPerSecond: Float, dragMillis: Long, idleMillis: Long): Boolean =
    speedDpPerSecond.isFinite() && abs(speedDpPerSecond) >= ArcDialSpec.FlickSpeedDpPerSecond &&
        dragMillis in 0..ArcDialSpec.FlickDurationMillis && idleMillis in 0..ArcDialSpec.VelocityWindowMillis

internal fun arcDialFlingInitialSpeed(releaseSpeed: Float): Float =
    releaseSpeed * ArcDialSpec.FlingInitialSpeedScale

internal fun arcDialFlingFrameDistance(speed: Float, nextSpeed: Float, stopSpeed: Float): Float =
    (speed - maxOf(abs(nextSpeed), stopSpeed) * sign(speed)) * ArcDialSpec.FlingTimeConstantSeconds

private data class MotionSample(val millis: Long, val x: Float)

internal class ArcDialMotion(downMillis: Long, private val down: Offset, private val touchSlop: Float) {
    private val samples = ArrayDeque<MotionSample>().apply { add(MotionSample(downMillis, down.x)) }
    var slopMillis: Long? = null
        private set
    var slopOffset = Offset.Zero
        private set
    private var lastMoveMillis = downMillis

    fun record(change: PointerInputChange) {
        change.historical.forEach { record(it.uptimeMillis, it.position) }
        record(change.uptimeMillis, change.position)
    }

    private fun record(millis: Long, position: Offset) {
        val offset = position - down
        if (slopMillis == null && offset.getDistance() >= touchSlop) {
            slopMillis = millis
            slopOffset = offset
        }
        val x = position.x
        if (x != samples.last().x) lastMoveMillis = millis
        if (millis == samples.last().millis) samples.removeLast()
        samples.addLast(MotionSample(millis, x))
        prune(millis)
    }

    private fun prune(millis: Long) {
        val cutoff = millis - ArcDialSpec.VelocityWindowMillis
        while (samples.size > 2 && samples[1].millis <= cutoff) samples.removeFirst()
    }

    fun flickVelocity(millis: Long, density: Float): Float? {
        val start = slopMillis ?: return null
        val speed = -velocity(millis)
        return speed.takeIf { isArcDialFlick(it / density, millis - start, millis - lastMoveMillis) }
    }

    private fun velocity(millis: Long): Float {
        prune(millis)
        val first = samples.first()
        val last = samples.last()
        val start = maxOf(first.millis, millis - ArcDialSpec.VelocityWindowMillis)
        if (millis <= start) return 0f
        val x = when {
            start >= last.millis -> last.x
            start == first.millis -> first.x
            else -> {
                val next = samples[1]
                first.x + (next.x - first.x) * (start - first.millis) / (next.millis - first.millis)
            }
        }
        return (last.x - x) * 1000f / (millis - start)
    }
}

internal suspend fun PointerInputScope.trackArcDial(
    canInteract: () -> Boolean,
    touchGeneration: () -> Int,
    startDrag: () -> Unit,
    advance: (Float) -> Boolean,
    atEnd: (Float) -> Boolean,
    finishDrag: () -> Unit,
    setFling: (Boolean) -> Unit,
    hasGrid: Boolean,
    openGrid: () -> Unit,
    hoverGrid: (Offset, Int, Int) -> Unit,
    closeGrid: (Boolean) -> Unit,
    gridScrollDirection: (Offset, Int, Int) -> Int,
    scrollGrid: (Int) -> Unit,
) = coroutineScope {
    var fling: Job? = null
    val pass = PointerEventPass.Initial
    try {
        awaitEachGesture {
            val down = awaitFirstDown(pass = pass)
            val previousFling = fling
            fling = null
            previousFling?.cancel()
            setFling(false)
            finishDrag()
            if (!canInteract()) return@awaitEachGesture

            var position = down.position
            var grid = false
            var gridMoved = false
            var scrollDirection = 0
            var scrollDeadline = TimeSource.Monotonic.markNow()
            val touchSlop = viewConfiguration.touchSlop
            val motion = ArcDialMotion(down.uptimeMillis, position, touchSlop)
            try {
                val holdTimeout = if (hasGrid) ArcDialSpec.LongPressMillis else Long.MAX_VALUE
                val endedBeforeHold = withTimeoutOrNull(holdTimeout) {
                    while (motion.slopMillis == null) {
                        val event = awaitPointerEvent(pass)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                        if (!change.pressed || change.isConsumed || event.changes.any { it.id != down.id && it.pressed }) {
                            return@withTimeoutOrNull true
                        }
                        position = change.position
                        motion.record(change)
                        if (motion.slopMillis != null) {
                            change.consume()
                            val crossing = motion.slopOffset
                            // A vertical gesture cancels the hold without changing the value.
                            if (abs(crossing.x) < abs(crossing.y)) return@withTimeoutOrNull true
                            startDrag()
                            val horizontalSlop = touchSlop * crossing.x / crossing.getDistance()
                            val horizontal = position.x - down.position.x
                            val overSlop = if (horizontalSlop > 0f) (horizontal - horizontalSlop).coerceAtLeast(0f)
                                else (horizontal - horizontalSlop).coerceAtMost(0f)
                            advance(-overSlop)
                        }
                    }
                    false
                }
                if (endedBeforeHold == true || !canInteract()) return@awaitEachGesture
                if (endedBeforeHold == null) {
                    openGrid()
                    grid = true
                    hoverGrid(position, size.width, size.height)
                }
                while (canInteract()) {
                    val direction = if (grid && gridMoved) gridScrollDirection(position, size.width, size.height) else 0
                    if (direction != scrollDirection) {
                        scrollDirection = direction
                        scrollDeadline = TimeSource.Monotonic.markNow() + ArcDialSpec.GridScrollMillis.milliseconds
                    }
                    val event = if (direction == 0) awaitPointerEvent(pass) else {
                        val remaining = -scrollDeadline.elapsedNow()
                        if (remaining.isPositive()) {
                            withTimeoutOrNull(remaining.inWholeMilliseconds.coerceAtLeast(1L)) { awaitPointerEvent(pass) }
                        } else null
                    }
                    if (event == null) {
                        if (!canInteract()) break
                        scrollGrid(direction)
                        hoverGrid(position, size.width, size.height)
                        scrollDeadline = TimeSource.Monotonic.markNow() + ArcDialSpec.GridScrollMillis.milliseconds
                        continue
                    }
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed || event.changes.any { it.id != down.id && it.pressed }) break
                    if (!canInteract()) break
                    change.consume()
                    if (grid) {
                        if (scrollDirection != 0 && change.historical.any {
                            gridScrollDirection(it.position, size.width, size.height) != scrollDirection
                        }) scrollDirection = 0
                        gridMoved = gridMoved || position != change.position
                        position = change.position
                        hoverGrid(position, size.width, size.height)
                        if (!change.pressed) {
                            closeGrid(true)
                            grid = false
                            break
                        }
                    } else {
                        val delta = change.position.x - position.x
                        motion.record(change)
                        position = change.position
                        val accepted = delta == 0f || advance(-delta)
                        if (!change.pressed) {
                            val velocity = motion.flickVelocity(change.uptimeMillis, density)
                            if (accepted && velocity != null && !atEnd(velocity)) {
                                val generation = touchGeneration()
                                fling = launch {
                                    setFling(true)
                                    try {
                                        var speed = arcDialFlingInitialSpeed(velocity)
                                        var lastFrame = withFrameNanos { it }
                                        val stopSpeed = ArcDialSpec.FlingStopSpeedDpPerSecond * density
                                        val tau = ArcDialSpec.FlingTimeConstantSeconds
                                        while (canInteract() && abs(speed) >= stopSpeed && !atEnd(speed)) {
                                            val frame = withFrameNanos { it }
                                            if (!canInteract() || touchGeneration() != generation) break
                                            val dt = (frame - lastFrame) / 1_000_000_000f
                                            lastFrame = frame
                                            val nextSpeed = speed * exp(-dt / tau)
                                            val distance = arcDialFlingFrameDistance(speed, nextSpeed, stopSpeed)
                                            speed = nextSpeed
                                            if (!advance(distance)) break
                                        }
                                    } finally {
                                        if (coroutineContext[Job] === fling) {
                                            setFling(false)
                                            finishDrag()
                                        }
                                    }
                                }
                            }
                            break
                        }
                    }
                }
            } finally {
                if (grid) closeGrid(false)
                if (fling == null) finishDrag()
            }
        }
    } finally {
        fling?.cancel()
        closeGrid(false)
        setFling(false)
        finishDrag()
    }
}
