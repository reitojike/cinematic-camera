package dev.cinematic.p0

import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureSaveSessionTest {
    @Test fun deadlineReportsUnknownOnceAndDelayedCallbackCompletesCurrentSave() {
        val epoch = 3
        val token = "capture"
        var activeToken: String? = token
        val exposure = ManualExposure(100, 1_000_000_000)
        val plan = SimulationPlan(exposure, exposure, SimulationStage.LONGER_PREVIEW, 33_333_333, 0.0)
        val target = StillExposureTarget(epoch, 1, plan, ControlSnapshot(exposure), null)
        var state = StillExposureState(target, phase = StillExposurePhase.CAPTURING,
            captureTarget = target, singleIssued = true)
        val main = ManualExecutor()
        val media = ManualExecutor()
        val deadline = ManualExecutor()
        val session = CaptureSaveSession(token, epoch, main, media, { false }, { epoch }, { activeToken })
        val format = android.graphics.ImageFormat.JPEG
        val callbacks = PhotoCallbackGate(setOf(format))
        val events = mutableListOf<String>()

        session.armJpegDeadline({ action -> deadline.execute { action() } }, { state }) {
            state = it
            events += state.phase.name
        }
        deadline.runNext()
        assertTrue(deadline.isEmpty())
        assertEquals(listOf("UNKNOWN"), events)
        assertFalse(state.filesTerminal)
        assertEquals(token, activeToken)
        assertTrue(session.isCurrent())

        main.execute {
            session.onJpegFileSaved(
                callbacks, format,
                ignored = { throw AssertionError("Late file callback was ignored") },
                received = { events += "received" },
                allReceived = {
                    session.publishJpeg(
                        saving = { events += "saving" },
                        beforePublish = {},
                        publish = {
                            events += "published"
                            val notify: (Boolean) -> Unit = { current ->
                                assertTrue(current)
                                activeToken = null
                                state = state.filesFinished(true)
                                events += "saved"
                            }
                            notify
                        },
                        failed = { throw AssertionError(it) },
                        cleanup = { events += "cleaned" },
                    )
                },
            )
        }
        main.runNext()
        assertEquals(listOf("UNKNOWN", "received", "saving"), events)
        media.runNext()
        assertFalse(state.filesTerminal)
        assertTrue(session.isCurrent())
        main.runNext()

        assertEquals(listOf("UNKNOWN", "received", "saving", "published", "cleaned", "saved"), events)
        assertTrue(state.filesTerminal)
        assertEquals(true, state.filesSaved)
        assertEquals(StillExposurePhase.RESTORING, state.phase)
        assertTrue(main.isEmpty())
        assertTrue(media.isEmpty())
    }

    private class ManualExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun runNext() = tasks.removeFirst().run()
        fun isEmpty() = tasks.isEmpty()
    }
}
