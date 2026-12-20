package dev.cinematic.p0.photoroll

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class CameraRollDateGroup(val label: String, val items: List<PhotoRollItem>)

/** Keep repository order; counts describe only loaded items, not the whole provider. */
internal fun cameraRollDateGroups(items: List<PhotoRollItem>, zone: ZoneId = ZoneId.systemDefault()): List<CameraRollDateGroup> {
    val format = DateTimeFormatter.ofPattern("yyyy-MM-dd EEE", Locale.US)
    return items.groupBy { item ->
        if (item.addedSeconds <= 0) "日付不明"
        else runCatching { format.format(Instant.ofEpochSecond(item.addedSeconds).atZone(zone)).uppercase(Locale.US) }.getOrDefault("日付不明")
    }.map { (label, values) -> CameraRollDateGroup(label, values) }
}

/** Index in [CameraRollGrid]: the controls header, then each date header before its items. */
internal fun cameraRollGridIndex(items: List<PhotoRollItem>, uri: String, zone: ZoneId = ZoneId.systemDefault()): Int? {
    var index = 1
    for (group in cameraRollDateGroups(items, zone)) {
        index++
        val at = group.items.indexOfFirst { it.uri == uri }
        if (at >= 0) return index + at
        index += group.items.size
    }
    return null
}

/** Item keys of [CameraRollGrid] in order: controls, each date header before its items, then the footer. */
internal fun cameraRollGridKeys(items: List<PhotoRollItem>, zone: ZoneId = ZoneId.systemDefault()): List<Any> = buildList {
    add("controls")
    cameraRollDateGroups(items, zone).forEach { group -> add("date:${group.label}"); group.items.forEach { add(it.uri) } }
    add("more")
}
