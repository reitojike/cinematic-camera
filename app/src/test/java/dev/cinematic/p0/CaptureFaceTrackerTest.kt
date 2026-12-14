package dev.cinematic.p0

import dev.cinematic.p0.face.CaptureFaceSource
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import org.junit.Assert.*
import org.junit.Test

class CaptureFaceTrackerTest {
    private val original = OriginalFingerprint(100L, "c".repeat(64))
    private val active = AeRectangle(0, 0, 4000, 3000)
    private val crop = AeRectangle(0, 375, 4000, 2625)
    private val face = DetectedFace(AeRectangle(1000, 1000, 1400, 1400), 3)
    private val previewFace = DetectedFace(AeRectangle(900, 900, 1300, 1300), 3)

    private fun ns(ms: Long) = ms * 1_000_000L
    private fun still(atMs: Long, timestampNs: Long? = ns(atMs - 30), faces: List<DetectedFace> = listOf(face)) =
        CaptureFaceSample(atMs, timestampNs, faces, active, crop, 0)
    private fun preview(atMs: Long, faces: List<DetectedFace> = listOf(previewFace)) =
        CaptureFaceSample(atMs, ns(atMs - 20), faces, active, crop, 1)

    // --- Matching a ticket's window to one STILL result ---

    @Test fun uniqueStillInWindowMatches() {
        val result = still(1_100)
        assertSame(result, CaptureFaceMatching.matchStill(1_000, 2_000, listOf(still(900), result, still(2_100)), true))
    }

    @Test fun noStillInWindowDoesNotMatch() {
        assertNull(CaptureFaceMatching.matchStill(1_000, 2_000, listOf(still(900), still(2_001)), true))
        assertNull(CaptureFaceMatching.matchStill(1_000, 2_000, emptyList(), false))
    }

    @Test fun twoDistinctStillResultsAreAmbiguous() {
        assertNull(CaptureFaceMatching.matchStill(1_000, 2_000, listOf(still(1_100), still(1_200)), true))
    }

    @Test fun duplicateDeliveryOfTheSameResultStillMatches() {
        val a = still(1_100, ns(1_050))
        val b = still(1_101, ns(1_050))
        assertSame(a, CaptureFaceMatching.matchStill(1_000, 2_000, listOf(a, b), true))
    }

    @Test fun aStillWithoutTimestampMakesTheWindowUnmatchable() {
        assertNull(CaptureFaceMatching.matchStill(1_000, 2_000, listOf(still(1_100, null)), false))
        assertNull(CaptureFaceMatching.matchStill(1_000, 2_000, listOf(still(1_100), still(1_150, null)), false))
    }

    @Test fun realtimeClockRequiresTheSensorTimestampInsideTheWindow() {
        // Exposure start before the request was issued cannot belong to this ticket.
        val early = still(1_100, ns(999))
        assertNull(CaptureFaceMatching.matchStill(1_000, 2_000, listOf(early), true))
        // A different (non-realtime) clock base cannot be compared, so only uniqueness applies.
        assertSame(early, CaptureFaceMatching.matchStill(1_000, 2_000, listOf(early), false))
        assertNotNull(CaptureFaceMatching.matchStill(1_000, 2_000, listOf(still(1_100, ns(1_000))), true))
        assertNotNull(CaptureFaceMatching.matchStill(1_000, 2_000, listOf(still(2_000, ns(2_000) + 999_999)), true))
        assertNull(CaptureFaceMatching.matchStill(1_000, 2_000, listOf(still(2_000, ns(2_001))), true))
        assertNull(CaptureFaceMatching.matchStill(1_000, 2_000, listOf(still(1_100, -1)), false))
    }

    // --- Resolution: STILL faces first, then a fresh preview, otherwise no record ---

    @Test fun stillFacesAreRecordedWithTheirOwnTimestamp() {
        val record = CaptureFaceMatching.resolve(original, 1_000, 2_000, listOf(still(1_100)), true, preview(990))!!
        assertEquals(CaptureFaceSource.STILL_CAPTURE, record.source)
        assertEquals(listOf(face), record.faces)
        assertEquals(ns(1_070), record.captureTimestampNs)
        assertEquals(ns(1_070), record.facesTimestampNs)
        assertEquals(active, record.basis)
        assertEquals(crop, record.crop)
        assertEquals(0, record.distortionMode)
        assertEquals(original, record.original)
    }

    @Test fun faceLessStillUsesAFreshPreviewAndRecordsTheSource() {
        val record = CaptureFaceMatching.resolve(original, 1_000, 2_000, listOf(still(1_100, faces = emptyList())), true,
            preview(500))!!
        assertEquals(CaptureFaceSource.PREVIEW_FALLBACK, record.source)
        assertEquals(listOf(previewFace), record.faces)
        assertEquals(ns(1_070), record.captureTimestampNs) // The matched STILL result.
        assertEquals(ns(480), record.facesTimestampNs) // The preview result the faces came from.
        assertEquals(1, record.distortionMode)
    }

    @Test fun previewFreshnessMatchesTheOneSecondLossThreshold() {
        val stills = listOf(still(2_100, faces = emptyList()))
        assertNotNull(CaptureFaceMatching.resolve(original, 2_000, 3_000, stills, true, preview(1_001)))
        assertNull(CaptureFaceMatching.resolve(original, 2_000, 3_000, stills, true, preview(1_000)))
        assertNull(CaptureFaceMatching.resolve(original, 2_000, 3_000, stills, true, preview(500)))
        // A preview observed after the shutter is not "before the shutter".
        assertNull(CaptureFaceMatching.resolve(original, 2_000, 3_000, stills, true, preview(2_001)))
        assertNull(CaptureFaceMatching.resolve(original, 2_000, 3_000, stills, true, preview(1_900, emptyList())))
        assertNull(CaptureFaceMatching.resolve(original, 2_000, 3_000, stills, true, null))
    }

    @Test fun noMatchedStillMeansNoRecordEvenWithPreviewFaces() {
        assertNull(CaptureFaceMatching.resolve(original, 1_000, 2_000, emptyList(), true, preview(990)))
        assertNull(CaptureFaceMatching.resolve(original, 1_000, 2_000, listOf(still(1_100), still(1_200)), true, preview(990)))
    }

    @Test fun excessFacesAreTruncatedToTheRecordLimit() {
        val many = List(40) { DetectedFace(AeRectangle(it, it, it + 5, it + 5)) }
        val record = CaptureFaceMatching.resolve(original, 1_000, 2_000, listOf(still(1_100, faces = many)), true, null)!!
        assertEquals(32, record.faces.size)
    }

    // --- Tracker: windows between consecutive tickets ---

    @Test fun nextIssueClosesThePreviousWindow() {
        val tracker = CaptureFaceTracker()
        tracker.issued("a", 1_000, true, null)
        tracker.still(still(1_100))
        tracker.issued("b", 3_000, true, null)
        tracker.still(still(3_100, faces = listOf(previewFace)))
        val a = tracker.resolve("a", 5_000, original)!!
        assertEquals(listOf(face), a.faces)
        val b = tracker.resolve("b", 5_100, original)!!
        assertEquals(listOf(previewFace), b.faces)
        assertEquals(0, tracker.pendingCount)
    }

    @Test fun lateStillForAnEarlierTicketStaysInItsWindow() {
        val tracker = CaptureFaceTracker()
        tracker.issued("a", 1_000, true, null)
        tracker.issued("b", 1_500, true, null)
        // Observed (camera thread) before b was issued, delivered to the tracker afterwards.
        tracker.still(still(1_400))
        assertNotNull(tracker.resolve("a", 4_000, original))
        assertNull(tracker.resolve("b", 4_000, original))
    }

    @Test fun unknownOrRepeatedResolveReturnsNull() {
        val tracker = CaptureFaceTracker()
        tracker.issued("a", 1_000, true, null)
        tracker.still(still(1_100))
        assertNull(tracker.resolve("x", 2_000, original))
        assertNotNull(tracker.resolve("a", 2_000, original))
        assertNull(tracker.resolve("a", 2_000, original))
    }

    @Test fun stillsWithoutPendingTicketsAreIgnored() {
        val tracker = CaptureFaceTracker()
        tracker.still(still(900))
        tracker.issued("a", 1_000, false, null)
        assertNull(tracker.resolve("a", 2_000, original))
    }

    @Test fun trimmingAResultInsideAPendingWindowMakesThatTicketUnresolvable() {
        val tracker = CaptureFaceTracker(maxStills = 2)
        tracker.issued("a", 1_000, true, null)
        tracker.still(still(1_100))
        tracker.still(still(1_200))
        tracker.still(still(1_300)) // Drops 1_100: the window was ambiguous and must not become a single match.
        assertNull(tracker.resolve("a", 2_000, original))
    }

    @Test fun pendingTicketsAreBounded() {
        val tracker = CaptureFaceTracker(maxPending = 2)
        tracker.issued("a", 1_000, true, null)
        tracker.still(still(1_100))
        tracker.issued("b", 2_000, true, null)
        tracker.issued("c", 3_000, true, null)
        assertEquals(2, tracker.pendingCount)
        assertNull(tracker.resolve("a", 4_000, original))
    }

    @Test fun issueSnapshotsThePreviewUsedForTheFallback() {
        val tracker = CaptureFaceTracker()
        tracker.issued("a", 1_000, true, preview(950))
        tracker.still(still(1_100, faces = emptyList()))
        val record = tracker.resolve("a", 2_000, original)!!
        assertEquals(CaptureFaceSource.PREVIEW_FALLBACK, record.source)
    }
}
