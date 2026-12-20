package dev.cinematic.p0.photoroll

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class CameraRollDateGroupsTest {
    @Test fun groupsAtLocalMidnightWithoutChangingItemOrder() {
        val first = PhotoRollItem("content://test/2", "two", addedSeconds = Instant.parse("2026-11-05T15:01:00Z").epochSecond)
        val second = PhotoRollItem("content://test/1", "one", addedSeconds = Instant.parse("2026-11-05T14:59:00Z").epochSecond)
        val groups = cameraRollDateGroups(listOf(first, second), ZoneId.of("Asia/Tokyo"))
        assertEquals(listOf("2026-11-06 FRI", "2026-11-05 THU"), groups.map { it.label })
        assertEquals(listOf(first, second), groups.flatMap { it.items })
    }
    @Test fun absentAndInvalidTimesNeverInventADate() {
        val items = listOf(0L, -1L, Long.MAX_VALUE).mapIndexed { index, time -> PhotoRollItem("content://test/$index", "image", addedSeconds = time) }
        val groups = cameraRollDateGroups(items, ZoneId.of("UTC"))
        assertEquals("日付不明", groups.single().label)
        assertEquals(items, groups.single().items)
        assertTrue(cameraRollDateGroups(emptyList()).isEmpty())
    }

    @Test fun gridIndexCountsControlsAndDateHeaders() {
        val zone = ZoneId.of("UTC")
        val day1 = Instant.parse("2026-11-06T10:00:00Z").epochSecond
        val day2 = Instant.parse("2026-11-05T10:00:00Z").epochSecond
        val items = listOf(PhotoRollItem("content://test/a", "a", addedSeconds = day1),
            PhotoRollItem("content://test/b", "b", addedSeconds = day1 - 1),
            PhotoRollItem("content://test/c", "c", addedSeconds = day2))
        // 0 controls, 1 header day1, 2 a, 3 b, 4 header day2, 5 c
        assertEquals(2, cameraRollGridIndex(items, "content://test/a", zone))
        assertEquals(3, cameraRollGridIndex(items, "content://test/b", zone))
        assertEquals(5, cameraRollGridIndex(items, "content://test/c", zone))
    }
    @Test fun gridIndexIsNullForAbsentUri() {
        assertNull(cameraRollGridIndex(listOf(PhotoRollItem("content://test/a", "a")), "content://test/z"))
        assertNull(cameraRollGridIndex(emptyList(), "content://test/a"))
    }

    @Test fun gridKeysFollowTheGridOrderAndMatchTheIndex() {
        val zone = ZoneId.of("UTC")
        val day1 = Instant.parse("2026-11-06T10:00:00Z").epochSecond
        val day2 = Instant.parse("2026-11-05T10:00:00Z").epochSecond
        val items = listOf(PhotoRollItem("content://test/a", "a", addedSeconds = day1),
            PhotoRollItem("content://test/c", "c", addedSeconds = day2))
        val keys = cameraRollGridKeys(items, zone)
        assertEquals(listOf("controls", "date:2026-11-06 FRI", "content://test/a", "date:2026-11-05 THU", "content://test/c", "more"), keys)
        items.forEach { assertEquals(cameraRollGridIndex(items, it.uri, zone), keys.indexOf(it.uri)) }
        assertEquals(listOf("controls", "more"), cameraRollGridKeys(emptyList(), zone))
    }
}
