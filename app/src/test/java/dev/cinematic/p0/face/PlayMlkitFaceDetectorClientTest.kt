package dev.cinematic.p0.face

import com.google.android.gms.tasks.TaskCompletionSource
import com.google.mlkit.vision.face.Face
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayMlkitFaceDetectorClientTest {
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
