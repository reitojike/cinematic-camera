package dev.cinematic.p0.rawcapture

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class GpuSaveFailureTest {
    @Test fun failureCountMustBePositiveAndSupportsTheSaturatedValue() {
        for (count in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {
                GpuSaveFailure(GpuSaveFailureReason.RENDER_FAILED, count)
            }
        }
        val saturated = GpuSaveFailure(GpuSaveFailureReason.RENDER_FAILED, Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE, saturated.count)
        assertTrue(saturated.description.contains(Long.MAX_VALUE.toString()))
    }

    @Test fun everyReasonHasAUniqueFixedCodeAndTheDisplayDisclosesNoCpuFallback() {
        assertEquals(setOf("gpu_unavailable", "gpu_context_lost", "gpu_memory_budget", "gpu_save_failed", "gpu_render_failed"),
            GpuSaveFailureReason.entries.map { it.code }.toSet())
        assertEquals(GpuSaveFailureReason.entries.size, GpuSaveFailureReason.entries.map { it.code }.toSet().size)
        for (reason in GpuSaveFailureReason.entries) {
            val failure = GpuSaveFailure(reason, 3)
            assertTrue(failure.description.contains("3回"))
            assertTrue(failure.description.contains(reason.code))
            assertTrue(failure.description.contains(reason.description))
            assertTrue(failure.description.contains("CPU には切り替えていません"))
        }
    }

    @Test fun publicFailureDescriptionDoesNotIncludeCauseMessagesOrSourceIdentity() {
        val privateDetails = "content://test/private/original.dng?capture=private-name"
        val cause = IOException(privateDetails)
        for (cleanupConfirmed in listOf(false, true)) {
            val failure = GpuSaveRenderException(GpuSaveFailureReason.CONTEXT_LOST, cleanupConfirmed, cause)
            assertSame(cause, failure.cause)
            assertEquals(cleanupConfirmed, failure.cleanupConfirmed)
            assertEquals("gpu_context_lost", failure.message)
            val display = GpuSaveFailure(failure.reason, 1).description
            assertFalse(display.contains(privateDetails))
            assertFalse(display.contains("content://"))
            assertFalse(display.contains("original.dng"))
        }
    }

    @Test fun publicationIoExceptionsAreNotCountedAsGpuSaveFailures() {
        val failures = listOf(
            IOException("JPEG publication stopped or superseded"),
            IOException("Save authority no longer current"),
            IOException("JPEG publication unconfirmed"),
            DngContentChanged(),
            DngVerificationStopped(),
            CaptureJournalConflict(),
        )
        for (failure in failures) {
            val recorded = mutableListOf<GpuSaveFailureReason>()
            val classified = classifyGpuSaveFailure(failure, gpuFailureReportingEnabled = true, inPublication = true) {
                recorded += it
            }
            assertSame(failure, classified)
            assertFalse(classified is GpuSaveRenderException)
            assertTrue(recorded.isEmpty())
        }
    }

    @Test fun nonPublicationFailuresAndNonIoPublicationFailuresKeepExistingClassification() {
        val renderIo = IOException("Original JPEG codec failed")
        val recordedRenderIo = mutableListOf<GpuSaveFailureReason>()
        val wrappedRenderIo = classifyGpuSaveFailure(renderIo, gpuFailureReportingEnabled = true, inPublication = false) {
            recordedRenderIo += it
        }
        assertTrue(wrappedRenderIo is GpuSaveRenderException)
        wrappedRenderIo as GpuSaveRenderException
        assertEquals(GpuSaveFailureReason.SAVE_FAILED, wrappedRenderIo.reason)
        assertFalse(wrappedRenderIo.cleanupConfirmed)
        assertSame(renderIo, wrappedRenderIo.cause)
        assertEquals(listOf(GpuSaveFailureReason.SAVE_FAILED), recordedRenderIo)

        val renderGpu = GpuSaveRenderException(GpuSaveFailureReason.CONTEXT_LOST, true, IOException("context lost"))
        val recordedRenderGpu = mutableListOf<GpuSaveFailureReason>()
        val passedRenderGpu = classifyGpuSaveFailure(renderGpu, gpuFailureReportingEnabled = true, inPublication = false) {
            recordedRenderGpu += it
        }
        assertSame(renderGpu, passedRenderGpu)
        assertEquals(listOf(GpuSaveFailureReason.CONTEXT_LOST), recordedRenderGpu)

        val excluded = listOf(
            java.util.concurrent.CancellationException("stopped"),
            DngVerificationStopped(),
            CaptureJournalConflict(),
        )
        for (failure in excluded) {
            val recorded = mutableListOf<GpuSaveFailureReason>()
            assertSame(failure, classifyGpuSaveFailure(failure, gpuFailureReportingEnabled = true, inPublication = false) {
                recorded += it
            })
            assertTrue(recorded.isEmpty())
        }

        val disabledRecorded = mutableListOf<GpuSaveFailureReason>()
        assertSame(renderIo, classifyGpuSaveFailure(renderIo, gpuFailureReportingEnabled = false, inPublication = false) {
            disabledRecorded += it
        })
        assertTrue(disabledRecorded.isEmpty())

        val publicationRuntime = IllegalStateException("unexpected publisher state")
        val recordedPublicationRuntime = mutableListOf<GpuSaveFailureReason>()
        val wrappedPublicationRuntime = classifyGpuSaveFailure(
            publicationRuntime,
            gpuFailureReportingEnabled = true,
            inPublication = true,
        ) { recordedPublicationRuntime += it }
        assertTrue(wrappedPublicationRuntime is GpuSaveRenderException)
        wrappedPublicationRuntime as GpuSaveRenderException
        assertEquals(GpuSaveFailureReason.SAVE_FAILED, wrappedPublicationRuntime.reason)
        assertFalse(wrappedPublicationRuntime.cleanupConfirmed)
        assertSame(publicationRuntime, wrappedPublicationRuntime.cause)
        assertEquals(listOf(GpuSaveFailureReason.SAVE_FAILED), recordedPublicationRuntime)
    }
}
