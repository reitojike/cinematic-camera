package dev.cinematic.p0.photoroll

import dev.cinematic.p0.rawcapture.AtomicJournalStorage
import dev.cinematic.p0.rawcapture.JournalEnvelope
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** Display-only hint for a DNG tile in the camera roll. Never authorizes edit, save, or verification. */
internal data class CameraRollMarks(
    val recipeSaved: Boolean = false,
    val jpegPublished: Boolean = false,
) {
    val isEmpty: Boolean get() = !recipeSaved && !jpegPublished

    companion object {
        val NONE = CameraRollMarks()
    }
}

internal enum class CameraRollMarkKind(val symbol: String, val label: String) {
    RECIPE_SAVED("◆", "現像済"),
    JPEG_PUBLISHED("✓", "公開済"),
}

internal data class CameraRollTileMarks(
    val badges: List<CameraRollMarkKind> = emptyList(),
    val stateDescription: String? = null,
)

internal fun cameraRollMarksForItem(
    item: PhotoRollItem,
    marksByUri: Map<String, CameraRollMarks>,
): CameraRollMarks = if (item.kind == CameraRollKind.DNG) {
    marksByUri[item.uri] ?: CameraRollMarks.NONE
} else {
    CameraRollMarks.NONE
}

internal fun cameraRollTileMarks(marks: CameraRollMarks): CameraRollTileMarks {
    if (marks.isEmpty) return CameraRollTileMarks()
    val badges = buildList {
        if (marks.recipeSaved) add(CameraRollMarkKind.RECIPE_SAVED)
        if (marks.jpegPublished) add(CameraRollMarkKind.JPEG_PUBLISHED)
    }
    val description = when {
        marks.recipeSaved && marks.jpegPublished -> "現像済み・公開済み"
        marks.recipeSaved -> "現像済み"
        marks.jpegPublished -> "公開済み"
        else -> null
    }
    return CameraRollTileMarks(badges, description)
}

internal data class CameraRollMarkEntry(
    val marks: CameraRollMarks,
    val order: Long,
) {
    init {
        require(!marks.isEmpty) { "Empty camera roll mark entry" }
        require(order >= 0) { "Negative camera roll mark order" }
    }
}

internal object CameraRollMarkIndexCodec {
    const val MAX_ENTRIES = 4096
    const val MAX_URI_BYTES = 1024
    const val MAX_BYTES = 512 * 1024
    private const val MAGIC = 0x4343524d // CCRM, separate from edit/capture/JPEG journals.
    private const val VERSION = 1
    private const val FLAG_RECIPE_SAVED = 1
    private const val FLAG_JPEG_PUBLISHED = 2
    private const val VALID_FLAGS = FLAG_RECIPE_SAVED or FLAG_JPEG_PUBLISHED

    fun encode(
        entries: Map<String, CameraRollMarkEntry>,
        maxEntries: Int = MAX_ENTRIES,
        maxBytes: Int = MAX_BYTES,
    ): ByteArray {
        require(maxEntries in 1..MAX_ENTRIES)
        require(maxBytes in 64..MAX_BYTES)
        require(entries.size <= maxEntries) { "Too many camera roll mark entries" }
        val ordered = entries.entries.sortedWith(compareBy<Map.Entry<String, CameraRollMarkEntry>> { it.value.order }.thenBy { it.key })
        val payload = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { out ->
                JournalEnvelope.writeHeader(out, MAGIC, VERSION)
                out.writeInt(ordered.size)
                ordered.forEach { (uri, entry) ->
                    requireValidUri(uri)
                    val flags = (if (entry.marks.recipeSaved) FLAG_RECIPE_SAVED else 0) or
                        (if (entry.marks.jpegPublished) FLAG_JPEG_PUBLISHED else 0)
                    require(flags in 1..VALID_FLAGS)
                    out.writeUTF(uri)
                    out.writeByte(flags)
                    out.writeLong(entry.order)
                }
            }
        }.toByteArray()
        return JournalEnvelope.seal(payload, maxBytes) { IOException("Camera roll mark index too large") }
    }

    fun decode(
        encoded: ByteArray,
        maxEntries: Int = MAX_ENTRIES,
        maxBytes: Int = MAX_BYTES,
    ): Map<String, CameraRollMarkEntry> {
        val payload = JournalEnvelope.open(
            encoded,
            maxBytes,
            invalidLength = "Invalid camera roll mark index length",
            checksumMismatch = "Camera roll mark index checksum mismatch",
        )
        try {
            return DataInputStream(ByteArrayInputStream(payload)).use { input ->
                JournalEnvelope.readHeader(input, MAGIC, VERSION..VERSION, "Unknown camera roll mark index schema")
                val count = input.readInt()
                if (count !in 0..maxEntries) throw IOException("Invalid camera roll mark entry count")
                val result = LinkedHashMap<String, CameraRollMarkEntry>(count)
                repeat(count) {
                    val uri = input.readUTF()
                    if (!isValidUri(uri) || uri in result) throw IOException("Invalid or duplicate camera roll mark URI")
                    val flags = input.readUnsignedByte()
                    if (flags == 0 || (flags and VALID_FLAGS.inv()) != 0) throw IOException("Invalid camera roll mark flags")
                    val order = input.readLong()
                    if (order < 0) throw IOException("Invalid camera roll mark order")
                    result[uri] = CameraRollMarkEntry(
                        CameraRollMarks(
                            recipeSaved = (flags and FLAG_RECIPE_SAVED) != 0,
                            jpegPublished = (flags and FLAG_JPEG_PUBLISHED) != 0,
                        ),
                        order,
                    )
                }
                if (input.available() != 0) throw IOException("Trailing camera roll mark index data")
                result
            }
        } catch (failure: IllegalArgumentException) {
            throw IOException("Invalid camera roll mark index", failure)
        }
    }

    fun isValidUri(uri: String): Boolean =
        uri.isNotBlank() && uri.toByteArray(Charsets.UTF_8).size in 1..MAX_URI_BYTES

    private fun requireValidUri(uri: String) {
        require(isValidUri(uri)) { "Invalid camera roll mark URI" }
    }
}

/**
 * Lightweight display-hint index keyed by source DNG URI.
 * Absence or any corruption degrades safely to an empty map (show no marks).
 */
internal class CameraRollMarkStore(
    private val storage: AtomicJournalStorage,
    private val maxEntries: Int = CameraRollMarkIndexCodec.MAX_ENTRIES,
    private val maxBytes: Int = CameraRollMarkIndexCodec.MAX_BYTES,
) {
    init {
        require(maxEntries in 1..CameraRollMarkIndexCodec.MAX_ENTRIES)
        require(maxBytes in 64..CameraRollMarkIndexCodec.MAX_BYTES)
    }

    /** Never throws on missing or corrupt index data; returns emptyMap() so no marks are shown. */
    fun readAll(): Map<String, CameraRollMarks> = readEntriesOrEmpty().mapValues { it.value.marks }

    fun marksFor(uri: String): CameraRollMarks = readAll()[uri] ?: CameraRollMarks.NONE

    fun markRecipeSaved(uri: String): Map<String, CameraRollMarks> =
        update(uri) { it.copy(recipeSaved = true) }

    fun clearRecipeSaved(uri: String): Map<String, CameraRollMarks> =
        update(uri) { it.copy(recipeSaved = false) }

    fun markJpegPublished(uri: String): Map<String, CameraRollMarks> =
        update(uri) { it.copy(jpegPublished = true) }

    private fun readEntriesOrEmpty(): Map<String, CameraRollMarkEntry> = try {
        storage.read(maxBytes)?.let { CameraRollMarkIndexCodec.decode(it, maxEntries, maxBytes) } ?: emptyMap()
    } catch (_: IOException) {
        emptyMap()
    } catch (_: IllegalArgumentException) {
        emptyMap()
    }

    private fun update(uri: String, transform: (CameraRollMarks) -> CameraRollMarks): Map<String, CameraRollMarks> {
        val currentEntries = readEntriesOrEmpty()
        if (!CameraRollMarkIndexCodec.isValidUri(uri)) return currentEntries.mapValues { it.value.marks }
        val existing = currentEntries[uri]?.marks ?: CameraRollMarks.NONE
        val nextMarks = transform(existing)
        if (nextMarks == existing) return currentEntries.mapValues { it.value.marks }

        val updated = LinkedHashMap(currentEntries)
        if (nextMarks.isEmpty) {
            updated.remove(uri)
        } else {
            val nextOrder = nextOrder(updated)
            updated[uri] = CameraRollMarkEntry(nextMarks, nextOrder)
        }

        val encoded = encodeBounded(updated, protectedUri = uri.takeUnless { nextMarks.isEmpty })
        storage.replace(encoded)
        if (storage.read(maxBytes)?.contentEquals(encoded) != true) {
            throw IOException("Camera roll mark index commit unconfirmed")
        }
        return updated.mapValues { it.value.marks }
    }

    private fun nextOrder(entries: Map<String, CameraRollMarkEntry>): Long {
        val maxOrder = entries.values.maxOfOrNull { it.order } ?: 0L
        return if (maxOrder == Long.MAX_VALUE) {
            // Re-compact monotonic orders deterministically if Long.MAX_VALUE were ever reached.
            var index = 0L
            entries.entries.sortedWith(compareBy<Map.Entry<String, CameraRollMarkEntry>> { it.value.order }.thenBy { it.key })
                .forEach { (key, entry) ->
                    (entries as MutableMap)[key] = entry.copy(order = index++)
                }
            index
        } else {
            maxOrder + 1L
        }
    }

    private fun encodeBounded(
        entries: MutableMap<String, CameraRollMarkEntry>,
        protectedUri: String?,
    ): ByteArray {
        fun evictOldest(): Boolean {
            val victim = entries.entries
                .asSequence()
                .filter { it.key != protectedUri }
                .minWithOrNull(compareBy<Map.Entry<String, CameraRollMarkEntry>> { it.value.order }.thenBy { it.key })
                ?: return false
            entries.remove(victim.key)
            return true
        }
        while (entries.size > maxEntries) {
            if (!evictOldest()) break
        }
        while (true) {
            try {
                return CameraRollMarkIndexCodec.encode(entries, maxEntries, maxBytes)
            } catch (tooLarge: IOException) {
                if (!evictOldest()) throw tooLarge
            }
        }
    }
}
