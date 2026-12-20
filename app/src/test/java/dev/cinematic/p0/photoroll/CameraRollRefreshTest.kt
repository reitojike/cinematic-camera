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
        val retained = page(10, 9, more = true)
        val head = page(11, 10, more = true)
        assertSame(head, mergeCameraRollReturn(retained, head))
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
