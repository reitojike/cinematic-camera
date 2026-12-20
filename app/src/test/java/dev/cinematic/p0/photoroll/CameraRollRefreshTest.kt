package dev.cinematic.p0.photoroll

import org.junit.Assert.*
import org.junit.Test

class CameraRollRefreshTest {
    @Test fun refreshKeepsSameAuthorizedCollectionEvenAfterPagination() {
        val first = PhotoRollQuery(folderKey = "folder")
        val paged = first.copy(after = PhotoRollPageCursor(1, 2, "external_primary", false), includeFolders = false)
        assertTrue(canKeepCameraRollTiles(first, 3, first, 3))
        assertTrue(canKeepCameraRollTiles(paged, 3, first, 3))
    }

    @Test fun changedCollectionOrGrantCannotKeepOldTiles() {
        val first = PhotoRollQuery()
        assertFalse(canKeepCameraRollTiles(null, 3, first, 3))
        assertFalse(canKeepCameraRollTiles(first, 3, first, 4))
        assertFalse(canKeepCameraRollTiles(first, 3, first.copy(folderKey = "new"), 3))
        assertFalse(canKeepCameraRollTiles(first, 3, first.copy(kindFilter = PhotoRollKindFilter.VIDEOS), 3))
    }

    private fun item(id: Long, added: Long = id) = PhotoRollItem("content://media/external/images/media/$id", "n$id", addedSeconds = added)
    private fun page(vararg ids: Long, more: Boolean = false) = PhotoRollListing(ids.map { item(it) },
        folders = listOf(PhotoRollFolder("f", "F")), hasMore = more,
        nextCursor = if (more) PhotoRollPageCursor(ids.last(), ids.last(), "external_primary", false) else null)

    @Test fun returnRetainsOnlySuccessfulListingOfTheSameGrant() {
        assertTrue(canRetainCameraRollOnReturn(page(3, 2), 4, 4))
        assertFalse(canRetainCameraRollOnReturn(page(3, 2), 3, 4))
        assertFalse(canRetainCameraRollOnReturn(PhotoRollListing(emptyList()), 4, 4))
        assertFalse(canRetainCameraRollOnReturn(page(3).copy(message = "failed"), 4, 4))
    }

    @Test fun headOnlyListingIsReplacedByTheReReadHead() {
        // Nothing loaded lies after the re-read head, so the head and its own cursor are used as is.
        val retained = page(10, 9, more = true)
        val unchanged = page(10, 9, more = true)
        assertSame(unchanged, mergeCameraRollReturn(retained, unchanged))
        val grown = page(11, 10, 9, more = true)
        assertSame(grown, mergeCameraRollReturn(retained, grown))
    }

    @Test fun lastDngOfHeadOnlyListingSurvivesWhenSavedJpegPushesItOut() {
        // "All" with only the first page loaded; the last DNG of that page was developed and a JPEG saved.
        val dng = PhotoRollItem("content://media/external/images/media/7", "IMG_7.dng", addedSeconds = 7)
        val retained = PhotoRollListing(listOf(item(10), item(9), item(8), dng), hasMore = true,
            nextCursor = PhotoRollPageCursor(7, 7, "external_primary", false))
        val saved = PhotoRollItem("content://media/external/images/media/11", "IMG_7.jpg", CameraRollKind.PHOTO,
            "image/jpeg", addedSeconds = 11)
        // The re-read head has the same size, so the developed DNG is pushed out to the next page.
        val head = PhotoRollListing(listOf(saved, item(10), item(9), item(8)), hasMore = true,
            nextCursor = PhotoRollPageCursor(8, 8, "external_primary", false))
        val merged = mergeCameraRollReturn(retained, head)
        assertEquals(listOf(saved, item(10), item(9), item(8), dng), merged.items)
        // Continue after the retained range so the next page neither repeats nor skips the DNG.
        assertEquals(retained.nextCursor, merged.nextCursor)
        assertTrue(merged.hasMore)
        // revealCameraRollItem can only scroll to items present in the grid.
        assertNotNull(cameraRollGridIndex(merged.items, dng.uri))
    }

    @Test fun laterPagesSurviveAfterTheReReadHead() {
        val retained = page(10, 9, 8, 7, 6, more = true)
        val head = page(10, 9, more = true).copy(folders = listOf(PhotoRollFolder("g", "G")))
        val merged = mergeCameraRollReturn(retained, head)
        assertEquals(listOf(10L, 9, 8, 7, 6).map { item(it) }, merged.items)
        assertEquals(retained.nextCursor, merged.nextCursor)
        assertTrue(merged.hasMore)
        assertEquals(head.folders, merged.folders)
    }

    @Test fun newHeadItemsAppearAndShiftedItemsAreNotDuplicated() {
        // A JPEG saved during develop pushes item 9 out of the re-read head into the retained second page.
        val retained = page(10, 9, 8, 7)
        val head = page(12, 10, more = true)
        val merged = mergeCameraRollReturn(retained, head)
        assertEquals(listOf(12L, 10, 9, 8, 7).map { item(it) }, merged.items)
        assertFalse(merged.hasMore)
        assertNull(merged.nextCursor)
    }

    @Test fun emptyOrCompleteHeadEndsTheRetainedRange() {
        val retained = page(10, 9, 8, 7, more = true)
        val empty = PhotoRollListing(emptyList(), hasMore = false)
        assertSame(empty, mergeCameraRollReturn(retained, empty))
        val complete = page(10, 9)
        assertSame(complete, mergeCameraRollReturn(retained, complete))
    }

    @Test fun duplicateUrisAreKeptOnce() {
        val shared = item(8)
        val retained = PhotoRollListing(listOf(item(10), item(9), shared, shared.copy(name = "again"), item(7)))
        val head = page(10, 9, more = true)
        val merged = mergeCameraRollReturn(retained, head)
        assertEquals(merged.items.map { it.uri }.distinct(), merged.items.map { it.uri })
        assertEquals(listOf(10L, 9, 8, 7).map { item(it).uri }, merged.items.map { it.uri })
    }
}
