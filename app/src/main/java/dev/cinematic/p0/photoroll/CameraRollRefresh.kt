package dev.cinematic.p0.photoroll

/** Retain only tiles from the same authorized collection while refreshing its first page. */
internal fun canKeepCameraRollTiles(previous: PhotoRollQuery?, previousAccessEpoch: Int,
    next: PhotoRollQuery, accessEpoch: Int): Boolean = previous != null && previousAccessEpoch == accessEpoch &&
    previous.copy(after = null, includeFolders = true) == next.copy(after = null, includeFolders = true)

/**
 * Returning from develop keeps the loaded range only when it is a successful listing of the current grant.
 * Background, folder, filter and permission changes already cleared the listing before this is asked.
 */
internal fun canRetainCameraRollOnReturn(listing: PhotoRollListing, listedAccessEpoch: Int, accessEpoch: Int): Boolean =
    listedAccessEpoch == accessEpoch && listing.message == null && listing.items.isNotEmpty()

/**
 * Re-read first page [head] wins; [retained] contributes only items strictly after the head's last item,
 * so newly added items appear and the later pages loaded before develop stay without duplicates.
 * This is decided by order, not by count: when items saved during develop push loaded items (for example
 * the DNG at the end of a head-only listing) out of an equally sized head, those items are kept too.
 */
internal fun mergeCameraRollReturn(retained: PhotoRollListing, head: PhotoRollListing): PhotoRollListing {
    if (head.items.isEmpty() || !head.hasMore) return head
    val boundary = head.items.last()
    val later = retained.items.filter { cameraRollOrder.compare(it, boundary) > 0 }
    if (later.isEmpty()) return head
    return head.copy(items = (head.items + later).distinctBy { it.uri },
        hasMore = retained.hasMore, nextCursor = retained.nextCursor)
}
