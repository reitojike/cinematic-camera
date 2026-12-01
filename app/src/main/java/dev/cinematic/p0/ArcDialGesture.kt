package dev.cinematic.p0

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp

internal fun isArcDialFlick(speedDpPerSecond: Float, dragMillis: Long, idleMillis: Long): Boolean =
    speedDpPerSecond.isFinite() && abs(speedDpPerSecond) >= ArcDialSpec.FlickSpeedDpPerSecond &&
        dragMillis in 0..ArcDialSpec.FlickDurationMillis && idleMillis in 0..ArcDialSpec.VelocityWindowMillis

private data class MotionSample(val millis: Long, val x: Float)

private class ArcDialMotion(downMillis: Long, downX: Float) {
    private val samples = ArrayDeque<MotionSample>().apply { add(MotionSample(downMillis, downX)) }
    var lastMoveMillis = downMillis
        private set

    fun record(millis: Long, x: Float) {
        if (x != samples.last().x) lastMoveMillis = millis
        if (millis == samples.last().millis) samples.removeLast()
        samples.addLast(MotionSample(millis, x))
        prune(millis)
    }

    private fun prune(millis: Long) {
        val cutoff = millis - ArcDialSpec.VelocityWindowMillis
        while (samples.size > 2 && samples[1].millis <= cutoff) samples.removeFirst()
    }

    fun velocity(millis: Long): Float {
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
            var dragStart: Long? = null
            var grid = false
            var gridMoved = false
            val motion = ArcDialMotion(down.uptimeMillis, position.x)
            try {
                val holdTimeout = if (hasGrid) ArcDialSpec.LongPressMillis else Long.MAX_VALUE
                val endedBeforeHold = withTimeoutOrNull(holdTimeout) {
                    while (dragStart == null) {
                        val event = awaitPointerEvent(pass)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                        if (!change.pressed || change.isConsumed || event.changes.any { it.id != down.id && it.pressed }) {
                            return@withTimeoutOrNull true
                        }
                        position = change.position
                        change.historical.forEach { motion.record(it.uptimeMillis, it.position.x) }
                        motion.record(change.uptimeMillis, position.x)
                        val offset = position - down.position
                        if (offset.getDistance() >= viewConfiguration.touchSlop) {
                            change.consume()
                            // A vertical gesture cancels the hold without changing the value.
                            if (abs(offset.x) < abs(offset.y)) return@withTimeoutOrNull true
                            dragStart = change.uptimeMillis
                            startDrag()
                            val overSlop = offset.x - viewConfiguration.touchSlop * offset.x / offset.getDistance()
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
                    val event = if (direction == 0) awaitPointerEvent(pass)
                        else withTimeoutOrNull(ArcDialSpec.GridScrollMillis) { awaitPointerEvent(pass) }
                    if (event == null) {
                        scrollGrid(direction)
                        hoverGrid(position, size.width, size.height)
                        continue
                    }
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed || event.changes.any { it.id != down.id && it.pressed }) break
                    if (!canInteract()) break
                    change.consume()
                    if (grid) {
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
                        change.historical.forEach { motion.record(it.uptimeMillis, it.position.x) }
                        motion.record(change.uptimeMillis, change.position.x)
                        position = change.position
                        val accepted = delta == 0f || advance(-delta)
                        if (!change.pressed) {
                            val velocity = -motion.velocity(change.uptimeMillis)
                            if (accepted && isArcDialFlick(velocity / density, change.uptimeMillis - checkNotNull(dragStart),
                                    change.uptimeMillis - motion.lastMoveMillis) && !atEnd(velocity)) {
                                val generation = touchGeneration()
                                fling = launch {
                                    setFling(true)
                                    try {
                                        var speed = velocity
                                        var lastFrame = withFrameNanos { it }
                                        val stopSpeed = ArcDialSpec.FlingStopSpeedDpPerSecond * density
                                        val tau = ArcDialSpec.FlingTimeConstantSeconds
                                        while (canInteract() && abs(speed) >= stopSpeed && !atEnd(speed)) {
                                            val frame = withFrameNanos { it }
                                            if (!canInteract() || touchGeneration() != generation) break
                                            val dt = (frame - lastFrame) / 1_000_000_000f
                                            lastFrame = frame
                                            val nextSpeed = speed * exp(-dt / tau)
                                            val distance = (speed - maxOf(abs(nextSpeed), stopSpeed) * kotlin.math.sign(speed)) * tau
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
