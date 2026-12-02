package dev.cinematic.p0.jpegrender.original

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.cinematic.p0.gpu.*
import dev.cinematic.p0.rawcapture.*
import dev.cinematic.p0.saveprogress.SaveProgressPhase
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** #289/#469: exact GPU-band cancellation -> real same-generation JPEG retry.
 * Synthetic 512x770 and 4000x3000 (12MP) DNGs, not 24MP acceptance, physical trim or a performance/quality gate.
 * Complements #346's JPEG-entry negative control without replacing or duplicating that case.
 */
@RunWith(AndroidJUnit4::class)
class Original24GpuBoundaryCancellationAndroidTest {
    @Test fun cancelInsideSecondFinalBandRetriesSameGenerationAndReleasesTextures() = cancelAndRetry(insideBand = true)
    @Test fun cancelAfterSecondB1BandRetriesSameGenerationAndReleasesTextures() = cancelAndRetry(insideBand = false)

    @Test fun cancelInsideSecondFinalBand12MpRetriesSameGenerationAndReleasesTextures() =
        cancelAndRetry(insideBand = true, width = WIDTH_12MP, height = HEIGHT_12MP)

    @Test fun cancelAfterSecondB1Band12MpRetriesSameGenerationAndReleasesTextures() =
        cancelAndRetry(insideBand = false, width = WIDTH_12MP, height = HEIGHT_12MP)

    private fun cancelAndRetry(
        insideBand: Boolean,
        width: Int = GpuExportBoundaryFixture.WIDTH,
        height: Int = GpuExportBoundaryFixture.HEIGHT,
    ) = GpuExportBoundaryFixture.run(width = width, height = height) { fixture ->
        val saveTimeoutSeconds = if (width.toLong() * height > GpuExportBoundaryFixture.WIDTH.toLong() * GpuExportBoundaryFixture.HEIGHT) {
            600L
        } else {
            180L
        }
        val expectedFinalBands = (0 until height step BAND_HEIGHT).map { origin -> origin to minOf(BAND_HEIGHT, height - origin) }
        val save = fixture.prepare()
        val request = save.request
        val stopEvent = AtomicReference<GpuExportBoundaryWitness.Event>()
        val cancelledWitness = GpuExportBoundaryWitness { event ->
            val target = event.origin == BAND_HEIGHT && event.rows == BAND_HEIGHT &&
                if (insideBand) !event.complete && event.stage == "MIST" else event.complete && event.stage == "B1"
            if (target && stopEvent.compareAndSet(null, event)) {
                fixture.assertWorkingSource(save)
                assertEquals(SaveProgressPhase.DEVELOPING, save.progress.value.phase)
                assertTrue(save.progress.value.running)
                assertTrue(requireNotNull(save.progress.value.developedFraction) < 1f)
                // Use the real save owner's cancellation signal, never an injected exception.
                save.requestStop()
            }
        }
        val cancelled = Original24GpuOutput.observeForDiagnostics(cancelledWitness).use {
            save.advance(GpuExportBoundaryFixture.ALLOWED) { false }.get(saveTimeoutSeconds, TimeUnit.SECONDS)
        }
        assertNotNull("Requested named band must be reached", stopEvent.get())
        assertSame("No later GPU band callback after the requested stop", stopEvent.get(), cancelledWitness.events.last())
        assertEquals(ManualOriginal24SavePhase.CANCELLED, cancelled.phase)
        assertEquals(ManualOriginal24SaveReason.STOPPED, cancelled.reason)
        assertNull(cancelled.uri); assertNull(cancelled.gpuFailure)
        assertFalse(save.progress.value.running)
        assertNull(save.progress.value.developedFraction)
        cancelledWitness.assertReleased()
        fixture.assertClosed(save, unpublished = true)
        fixture.verifyOriginals()
        fixture.assertNoGpuFailureRecorded()
        val intent = requireNotNull(fixture.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
        assertArrayEquals(ManualOriginal24RequestCodec.encode(request), intent)
        if (insideBand) {
            assertTrue("First FINAL band was delivered before cancelling inside the second",
                cancelledWitness.events.any { it.complete && it.stage == "FINAL" && it.origin == 0 && it.rows == BAND_HEIGHT })
            assertFalse(cancelledWitness.events.any { it.complete && it.stage == "FINAL" && it.origin == BAND_HEIGHT })
        } else {
            assertFalse("B1 cancellation precedes final readback", cancelledWitness.events.any { it.stage == "MIST" })
        }

        val idleWitness = GpuExportBoundaryWitness()
        Original24GpuOutput.observeForDiagnostics(idleWitness).use {
            assertEquals(cancelled, save.advance(GpuExportBoundaryFixture.ALLOWED) { false }.get(30, TimeUnit.SECONDS))
            assertSame(save, AndroidManualOriginal24Saves.prepare(fixture.app, request.source, request.strength,
                GpuExportBoundaryFixture.ALLOWED, request.adjustments).get(30, TimeUnit.SECONDS))
        }
        assertTrue("Normal advance/prepare cannot restart GPU", idleWitness.events.isEmpty() && idleWitness.released.isEmpty())
        assertNull(fixture.journal(save).read())
        assertArrayEquals(intent, fixture.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))

        val retryWitness = GpuExportBoundaryWitness()
        Original24GpuOutput.observeForDiagnostics(retryWitness).use {
            save.advance(GpuExportBoundaryFixture.ALLOWED, retryCancellation = true) { false }
                .get(saveTimeoutSeconds, TimeUnit.SECONDS)
        }
        retryWitness.assertReleased()
        assertEquals(expectedFinalBands,
            retryWitness.events.filter { it.complete && it.stage == "FINAL" }.map { it.origin to it.rows })
        assertEquals(request, save.request)
        assertArrayEquals(intent, fixture.intent(save).read(ManualOriginal24RequestCodec.MAX_BYTES))
        fixture.verifyPublication(save)
        fixture.assertNoGpuFailureRecorded()
        assertFalse(save.progress.value.running)
        assertNull(save.progress.value.developedFraction)
        assertNull(save.state.value.gpuFailure)
        val published = save.state.value
        val record = fixture.journal(save).read()
        val reconcileWitness = GpuExportBoundaryWitness()
        Original24GpuOutput.observeForDiagnostics(reconcileWitness).use {
            assertEquals(published, save.advance(GpuExportBoundaryFixture.ALLOWED) { false }.get(30, TimeUnit.SECONDS))
        }
        assertTrue(reconcileWitness.events.isEmpty() && reconcileWitness.released.isEmpty())
        assertEquals(record, fixture.journal(save).read())
        Log.i("GpuExportBoundaries", "case=${if (insideBand) "inside_final_band" else "after_b1_band"} " +
            "size=${width}x${height} origin=$BAND_HEIGHT rows=$BAND_HEIGHT sameGeneration=true explicitRetry=published " +
            "textureBytes=0 textures=0")
    }

    private companion object {
        const val BAND_HEIGHT = 256
        const val WIDTH_12MP = 4000
        const val HEIGHT_12MP = 3000
    }
}
