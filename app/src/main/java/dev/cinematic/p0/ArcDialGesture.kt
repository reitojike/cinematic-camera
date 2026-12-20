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

    internal fun record(millis: Long, position: Offset) {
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

internal data class ArcDialFlingConfig(
    val enabled: Boolean = false,
    val touchGeneration: () -> Int = { 0 },
    val atEnd: (Float) -> Boolean = { false },
    val setFling: (Boolean) -> Unit = {},
)

internal data class ArcDialGridConfig(
    val enabled: Boolean = false,
    val open: () -> Unit = {},
    val hover: (Offset, Int, Int) -> Unit = { _, _, _ -> },
    val close: (Boolean) -> Unit = {},
    val scrollDirection: (Offset, Int, Int) -> Int = { _, _, _ -> 0 },
    val scroll: (Int) -> Unit = {},
)

internal suspend fun PointerInputScope.trackArcDial(
    canInteract: () -> Boolean,
    advance: (Float) -> Boolean,
    pass: PointerEventPass = PointerEventPass.Initial,
    slopMode: ArcDialSlopMode = ArcDialSlopMode.EUCLIDEAN_OVER_SLOP,
    onDown: (Offset, Int, Int) -> Boolean = { _, _, _ -> true },
    startDrag: () -> Unit = {},
    finishDrag: () -> Unit = {},
    onComplete: () -> Unit = {},
    tapDeadZoneRadiusPx: () -> Float = { Float.POSITIVE_INFINITY },
    onTap: ((Int) -> Unit)? = null,
    fling: ArcDialFlingConfig = ArcDialFlingConfig(),
    grid: ArcDialGridConfig = ArcDialGridConfig(),
    wrapEvent: (uptimeMillis: Long, released: Boolean, block: () -> Unit) -> Unit = { _, _, block -> block() },
) = coroutineScope {
    var flingJob: Job? = null

    fun startFling(velocity: Float) {
        val generation = fling.touchGeneration()
        flingJob = launch {
            fling.setFling(true)
            var completedNormally = false
            try {
                var speed = arcDialFlingInitialSpeed(velocity)
                var lastFrame = withFrameNanos { it }
                val stopSpeed = ArcDialSpec.FlingStopSpeedDpPerSecond * density
                val tau = ArcDialSpec.FlingTimeConstantSeconds
                while (canInteract() && abs(speed) >= stopSpeed && !fling.atEnd(speed)) {
                    val frame = withFrameNanos { it }
                    if (!canInteract() || fling.touchGeneration() != generation) break
                    val dt = (frame - lastFrame) / 1_000_000_000f
                    lastFrame = frame
                    val nextSpeed = speed * exp(-dt / tau)
                    val distance = arcDialFlingFrameDistance(speed, nextSpeed, stopSpeed)
                    speed = nextSpeed
                    if (!advance(distance)) break
                }
                completedNormally = canInteract() && fling.touchGeneration() == generation
            } finally {
                if (coroutineContext[Job] === flingJob) {
                    fling.setFling(false)
                    if (completedNormally) onComplete()
                    finishDrag()
                }
            }
        }
    }

    try {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = true, pass = pass)
            val previousFling = flingJob
            flingJob = null
            previousFling?.cancel()
            fling.setFling(false)
            finishDrag()
            if (!canInteract()) return@awaitEachGesture
            if (currentEvent.changes.any { it.id != down.id && it.pressed }) return@awaitEachGesture
            var position = down.position
            if (!onDown(position, size.width, size.height)) return@awaitEachGesture

            val touchSlop = viewConfiguration.touchSlop
            val motion = ArcDialMotion(down.uptimeMillis, position, touchSlop)

            if (slopMode == ArcDialSlopMode.AXIS_FULL_DELTA) {
                val tracker = ArcDialHorizontalTracker(
                    downX = position.x,
                    downY = position.y,
                    touchSlop = touchSlop,
                    centerX = size.width / 2f,
                    centerDeadZoneRadius = tapDeadZoneRadiusPx(),
                )
                var dragged = false
                try {
                    while (!tracker.ended) {
                        val event = awaitPointerEvent(pass)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        val allowed = canInteract() && !change.isConsumed &&
                            event.changes.none { it.id != down.id && it.pressed }
                        val step = tracker.update(change.position.x, change.position.y, change.pressed, allowed)
                        if (step.consume) change.consume()
                        if (allowed && change.position.x.isFinite() && change.position.y.isFinite()) {
                            motion.record(change)
                        }
                        wrapEvent(change.uptimeMillis, !change.pressed) {
                            if (step.dragStarted) {
                                dragged = true
                                startDrag()
                            }
                            var accepted = true
                            if (step.dragDistancePx != 0.0) {
                                accepted = advance(step.dragDistancePx.toFloat())
                            } else if (step.tapDirection != 0) {
                                onTap?.invoke(step.tapDirection)
                            }
                            if (step.completed) {
                                val velocity = if (fling.enabled && dragged && accepted) {
                                    motion.flickVelocity(change.uptimeMillis, density)
                                } else null
                                if (velocity != null && !fling.atEnd(velocity)) {
                                    startFling(velocity)
                                } else {
                                    onComplete()
                                }
                            }
                        }
                    }
                } finally {
                    if (flingJob == null) finishDrag()
                }
                return@awaitEachGesture
            }

            var gridOpen = false
            var gridMoved = false
            var scrollDirection = 0
            var scrollDeadline = TimeSource.Monotonic.markNow()
            try {
                val holdTimeout = if (grid.enabled) ArcDialSpec.LongPressMillis else Long.MAX_VALUE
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
                            val initialDistance = arcDialOverSlopDistance(
                                motion.slopOffset,
                                position,
                                down.position,
                                touchSlop,
                            ) ?: return@withTimeoutOrNull true
                            wrapEvent(change.uptimeMillis, false) {
                                startDrag()
                                advance(initialDistance)
                            }
                        }
                    }
                    false
                }
                if (endedBeforeHold == true || !canInteract()) return@awaitEachGesture
                if (endedBeforeHold == null) {
                    grid.open()
                    gridOpen = true
                    grid.hover(position, size.width, size.height)
                }
                while (canInteract()) {
                    val direction = if (gridOpen && gridMoved) grid.scrollDirection(position, size.width, size.height) else 0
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
                        grid.scroll(direction)
                        grid.hover(position, size.width, size.height)
                        scrollDeadline = TimeSource.Monotonic.markNow() + ArcDialSpec.GridScrollMillis.milliseconds
                        continue
                    }
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed || event.changes.any { it.id != down.id && it.pressed }) break
                    if (!canInteract()) break
                    change.consume()
                    if (gridOpen) {
                        if (scrollDirection != 0 && change.historical.any {
                            grid.scrollDirection(it.position, size.width, size.height) != scrollDirection
                        }) scrollDirection = 0
                        gridMoved = gridMoved || position != change.position
                        position = change.position
                        grid.hover(position, size.width, size.height)
                        if (!change.pressed) {
                            grid.close(true)
                            gridOpen = false
                            break
                        }
                    } else {
                        val delta = change.position.x - position.x
                        motion.record(change)
                        position = change.position
                        wrapEvent(change.uptimeMillis, !change.pressed) {
                            val accepted = delta == 0f || advance(-delta)
                            if (!change.pressed) {
                                val velocity = if (fling.enabled && accepted) {
                                    motion.flickVelocity(change.uptimeMillis, density)
                                } else null
                                if (velocity != null && !fling.atEnd(velocity)) {
                                    startFling(velocity)
                                } else {
                                    onComplete()
                                }
                            }
                        }
                        if (!change.pressed) break
                    }
                }
            } finally {
                if (gridOpen) grid.close(false)
                if (flingJob == null) finishDrag()
            }
        }
    } finally {
        flingJob?.cancel()
        grid.close(false)
        fling.setFling(false)
        finishDrag()
    }
}
