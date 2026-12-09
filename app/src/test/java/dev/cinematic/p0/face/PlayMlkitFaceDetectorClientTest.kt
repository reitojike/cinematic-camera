package dev.cinematic.p0.face

import com.google.android.gms.common.moduleinstall.ModuleAvailabilityResponse
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.mlkit.vision.face.Face
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayMlkitFaceDetectorClientTest {
    @Test fun interruptedModuleCheckThatTimesOutIsCancelled() {
        val pending = TaskCompletionSource<ModuleAvailabilityResponse>()
        var waits = 0

        try {
            val outcome = PlayMlkitFaceDetectorClient.checkModuleAvailability(
                shouldStop = { false },
                startCheck = { pending.task },
                await = { _, _ ->
                    if (++waits == 1) {
                        Thread.currentThread().interrupt()
                        CountDownLatch(1).await()
                    }
                    throw TimeoutException()
                },
            )

            assertEquals(2, waits)
            assertTrue(Thread.currentThread().isInterrupted)
            assertSame(FaceBackendOutcome.CancelledAfterTimeout, outcome)
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun moduleCheckThatTimesOutAfterStopIsCancelled() {
        val pending = TaskCompletionSource<ModuleAvailabilityResponse>()
        var stopped = false

        val outcome = PlayMlkitFaceDetectorClient.checkModuleAvailability(
            shouldStop = { stopped },
            startCheck = { pending.task },
            await = { _, _ ->
                stopped = true
                throw TimeoutException()
            },
        )

        assertSame(FaceBackendOutcome.CancelledAfterTimeout, outcome)
    }

    @Test fun moduleCheckThatTimesOutWithoutCancellationIsFailed() {
        val pending = TaskCompletionSource<ModuleAvailabilityResponse>()
        val timeout = TimeoutException()

        val outcome = PlayMlkitFaceDetectorClient.checkModuleAvailability(
            shouldStop = { false },
            startCheck = { pending.task },
            await = { _, _ -> throw timeout },
        )

        assertEquals(FaceBackendOutcome.Failed(timeout), outcome)
    }

    @Test fun moduleCheckExceptionsAfterStopAreCancelled() {
        val pending = TaskCompletionSource<ModuleAvailabilityResponse>()
        val failure = IllegalStateException()
        for (error in listOf(failure, ExecutionException(failure))) {
            var stopped = false
            val outcome = PlayMlkitFaceDetectorClient.checkModuleAvailability(
                shouldStop = { stopped },
                startCheck = { pending.task },
                await = { _, _ ->
                    stopped = true
                    throw error
                },
            )

            assertSame(FaceBackendOutcome.Cancelled, outcome)
        }
    }

    @Test fun cancelledModuleTaskIsCancelledEvenWithoutStopSignal() {
        val pending = TaskCompletionSource<ModuleAvailabilityResponse>()
        val cancellation = CancellationException()
        for (error in listOf(cancellation, ExecutionException(cancellation))) {
            val outcome = PlayMlkitFaceDetectorClient.checkModuleAvailability(
                shouldStop = { false },
                startCheck = { pending.task },
                await = { _, _ -> throw error },
            )

            assertSame(FaceBackendOutcome.Cancelled, outcome)
        }
    }

    @Test fun interruptedInferenceThatTimesOutIsCancelled() {
        val pending = TaskCompletionSource<List<Face>>()
        val timeout = TimeoutException()
        var waits = 0

        try {
            val outcome = PlayMlkitFaceDetectorClient.detect(
                shouldStop = { false },
                startProcess = { pending.task },
                releaseInput = {},
                await = { _, _ ->
                    if (++waits == 1) {
                        Thread.currentThread().interrupt()
                        CountDownLatch(1).await()
                    }
                    throw timeout
                },
            )

            assertEquals(2, waits)
            assertTrue(Thread.currentThread().isInterrupted)
            assertSame(FaceBackendOutcome.CancelledAfterTimeout, outcome)
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun inferenceThatTimesOutWithoutInterruptionIsFailed() {
        val pending = TaskCompletionSource<List<Face>>()
        val timeout = TimeoutException()

        val outcome = PlayMlkitFaceDetectorClient.detect(
            shouldStop = { false },
            startProcess = { pending.task },
            releaseInput = {},
            await = { _, _ -> throw timeout },
        )

        assertFalse(Thread.currentThread().isInterrupted)
        assertEquals(FaceBackendOutcome.Failed(timeout), outcome)
    }
}
