package dev.cinematic.p0.photoroll

import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * The order PhotoRollScreen produces on return from develop: the retained tiles are shown first, and the re-read
 * head is merged later. A JPEG saved during develop rewraps the 3 columns, so a DNG that was already visible on the
 * retained tiles can be pushed onto the next line; the reveal request must survive until the merged listing.
 */
class CameraRollRevealTest {
    private val zone = ZoneId.of("UTC")
    private val base = 1_796_000_000L
    private fun dng(id: Int) = PhotoRollItem("content://test/dng/$id", "DNG_$id.dng", addedSeconds = base - id)
    private val retained = (0 until 120).map(::dng)
    private val saved = PhotoRollItem("content://test/saved", "SAVED.jpg", CameraRollKind.PHOTO, "image/jpeg", base + 10)
    private val merged = mergeCameraRollReturn(PhotoRollListing(retained, hasMore = true),
        PhotoRollListing(listOf(saved) + retained.take(59), hasMore = true)).items

    @Test fun mergedJpegPushesTheRightEndDngOntoTheNextLine() {
        // Item lines start after the controls and the single date header (indices 0 and 1).
        val viewed = dng(80).uri
        val before = cameraRollGridIndex(retained, viewed, zone)!! - 2
        val after = cameraRollGridIndex(merged, viewed, zone)!! - 2
        assertEquals(2, before % 3)
        assertEquals(before / 3 + 1, after / 3)
        assertEquals(0, after % 3)
    }

    @Test fun requestSurvivesTheRetainedTilesUntilTheReturnListingIsCommitted() = runBlocking {
        val reveal = CameraRollReveal()
        val shown = mutableListOf<List<PhotoRollItem>>()
        val show: suspend (List<PhotoRollItem>, String) -> Boolean = { items, uri -> shown += items; items.any { it.uri == uri } }
        reveal.viewed(dng(80).uri)
        reveal.returned()
        assertTrue(reveal.awaitingListing)
        // Retained tiles: the DNG is found (and shown), but the head has not been merged yet.
        reveal.settle(retained, show)
        assertEquals(dng(80).uri, reveal.uri)
        // The screen commits the merged head; the effect checks the merged items again and only then clears.
        reveal.listingCommitted()
        reveal.settle(merged, show)
        assertEquals(listOf(retained, merged), shown)
        assertNull(reveal.uri)
        assertFalse(reveal.awaitingListing)
    }

    @Test fun failedReturnListingClearsTheRequest() = runBlocking {
        val reveal = CameraRollReveal()
        reveal.viewed(dng(3).uri)
        reveal.returned()
        reveal.listingCommitted()
        reveal.settle(emptyList()) { _, _ -> false }
        assertNull(reveal.uri)
    }

    @Test fun nothingViewedMeansNoRequestAndNoWait() = runBlocking {
        val reveal = CameraRollReveal()
        reveal.returned()
        assertNull(reveal.uri)
        assertFalse(reveal.awaitingListing)
        reveal.settle(retained) { _, _ -> fail("no request to show"); false }
    }

    // Narrow screen: the grid (as tall as the 900 px screen) starts 300 px down inside the outer scroll, so only its
    // 0..600 px is on screen although its own viewport is 0..900 px. Cells are 200 px with 2 px spacing.
    private val narrow = CameraRollClip(gridTop = 300, height = 900)

    @Test fun cellInsideTheGridViewportButBelowTheScreenIsNotShown() {
        // The line pushed down by the merged JPEG: fully inside the grid viewport, but at 704..904 px on screen.
        assertFalse(cameraRollItemShown(404, 604, 0, 900, narrow))
        // The line above it (the last one fully on screen before the merge) is shown.
        assertTrue(cameraRollItemShown(202, 402, 0, 900, narrow))
        assertEquals(4, cameraRollOuterShift(404, 604, narrow))
        assertEquals(0, cameraRollOuterShift(202, 402, narrow))
    }

    @Test fun cellAboveTheScreenAfterTheOuterScrollIsNotShown() {
        // Outer scrolled 500 px down: the grid top is 200 px above the screen top.
        val scrolled = CameraRollClip(gridTop = -200, height = 900)
        assertFalse(cameraRollItemShown(100, 300, 0, 900, scrolled))
        assertTrue(cameraRollItemShown(202, 402, 0, 900, scrolled))
        assertEquals(-100, cameraRollOuterShift(100, 300, scrolled))
        // Outside the grid viewport is still not shown, whatever the outer window.
        assertFalse(cameraRollItemShown(850, 1050, 0, 900, CameraRollClip(gridTop = -500, height = 900)))
    }

    @Test fun withoutAnOuterWindowOnlyTheGridViewportCounts() {
        assertTrue(cameraRollItemShown(404, 604, 0, 900, null))
        assertFalse(cameraRollItemShown(800, 1000, 0, 900, null))
        assertFalse(cameraRollItemShown(-10, 190, 0, 900, null))
    }

    @Test fun layoutOfTheRetainedTilesIsNotTakenForTheMergedListing() {
        val retainedKeys = cameraRollGridKeys(retained, zone)
        val mergedKeys = cameraRollGridKeys(merged, zone)
        val visible = { keys: List<Any> -> (80..100).map { it to keys[it] } }
        assertTrue(cameraRollLayoutShows(retainedKeys, retainedKeys.size, visible(retainedKeys)))
        // Stale layout measured before the merge: different count and keys shifted by the prepended JPEG.
        assertFalse(cameraRollLayoutShows(mergedKeys, retainedKeys.size, visible(retainedKeys)))
        // Same count but the visible keys still belong to the previous items.
        assertFalse(cameraRollLayoutShows(mergedKeys, mergedKeys.size, visible(retainedKeys)))
        assertTrue(cameraRollLayoutShows(mergedKeys, mergedKeys.size, visible(mergedKeys)))
    }
}
