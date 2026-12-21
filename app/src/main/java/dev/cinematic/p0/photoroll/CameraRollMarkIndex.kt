package dev.cinematic.p0.photoroll

import dev.cinematic.p0.rawcapture.AtomicJournalStorage
import dev.cinematic.p0.rawcapture.JournalEnvelope
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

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

private const val EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY = "com.android.externalstorage.documents"
private const val PRIMARY_DOCUMENT_PREFIX = "primary:"
private const val PRIMARY_MEDIA_VOLUME = "external_primary"
private const val URI_HEX_DIGITS = "0123456789ABCDEF"

/**
 * Matches display-only marks for a DNG tile across both its MediaStore row URI and its
 * primary external-storage Files document URI without altering recipe or publication identity.
 */
internal fun cameraRollMarksForItem(
    item: PhotoRollItem,
    marksByUri: Map<String, CameraRollMarks>,
): CameraRollMarks {
    if (item.kind != CameraRollKind.DNG) return CameraRollMarks.NONE
    val direct = marksByUri[item.uri]
    val document = primaryDocumentUriForItem(item)?.let { marksByUri[it] }
    return mergeCameraRollMarks(direct, document)
}

internal fun canonicalCameraRollMarkKey(uri: String): String =
    extractPrimaryDocumentPath(uri)?.let(::canonicalPrimaryDocumentUri) ?: uri

internal fun primaryDocumentUriForItem(item: PhotoRollItem): String? {
    if (item.kind != CameraRollKind.DNG) return null
    val folderKey = item.folderKey ?: return null
    val split = folderKey.indexOf('|')
    if (split <= 0) return null
    if (folderKey.substring(0, split) != PRIMARY_MEDIA_VOLUME) return null
    val name = item.name
    if (name.isBlank() || !isValidPathSegment(name)) return null
    val normalizedDir = normalizeRelativeDirectory(folderKey.substring(split + 1)) ?: return null
    val fullPath = if (normalizedDir.isEmpty()) name else "$normalizedDir/$name"
    return canonicalPrimaryDocumentUri(fullPath)
}

private fun mergeCameraRollMarks(
    first: CameraRollMarks?,
    second: CameraRollMarks?,
): CameraRollMarks = when {
    first == null && second == null -> CameraRollMarks.NONE
    first == null -> second!!
    second == null -> first
    else -> CameraRollMarks(
        recipeSaved = first.recipeSaved || second.recipeSaved,
        jpegPublished = first.jpegPublished || second.jpegPublished,
    )
}

private fun extractPrimaryDocumentPath(uri: String): String? {
    val parsed = try {
        URI(uri)
    } catch (_: Exception) {
        return null
    }
    if (parsed.scheme != "content" ||
        parsed.rawAuthority != EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY ||
        parsed.rawUserInfo != null ||
        parsed.rawQuery != null ||
        parsed.rawFragment != null
    ) {
        return null
    }
    val rawPath = parsed.rawPath ?: return null
    if (!rawPath.startsWith("/")) return null
    val segments = rawPath.substring(1).split('/')
    val encodedDocId = when {
        segments.size == 2 && segments[0] == "document" -> segments[1]
        segments.size == 4 && segments[0] == "tree" && segments[2] == "document" -> segments[3]
        else -> return null
    }
    val docId = percentDecodeUtf8(encodedDocId) ?: return null
    if (!isLocalDngDocument(EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY, docId)) return null
    return normalizePrimaryDocumentPath(docId.removePrefix(PRIMARY_DOCUMENT_PREFIX))
}

private fun normalizeRelativeDirectory(rawDir: String): String? {
    val trimmed = rawDir.trim('/')
    if (trimmed.isEmpty()) return ""
    val segments = trimmed.split('/')
    if (segments.any { !isValidPathSegment(it) }) return null
    return segments.joinToString("/")
}

private fun normalizePrimaryDocumentPath(relative: String): String? {
    if (relative.isEmpty() || relative.endsWith("/")) return null
    val trimmed = relative.trimStart('/')
    if (trimmed.isEmpty()) return null
    val segments = trimmed.split('/')
    if (segments.any { !isValidPathSegment(it) } || segments.last().isBlank()) return null
    return segments.joinToString("/")
}

private fun isValidPathSegment(segment: String): Boolean =
    segment.isNotEmpty() &&
        segment != "." &&
        segment != ".." &&
        '/' !in segment &&
        '\u0000' !in segment

private fun canonicalPrimaryDocumentUri(normalizedPath: String): String =
    "content://$EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY/document/${percentEncodeUriSegment(PRIMARY_DOCUMENT_PREFIX + normalizedPath)}"

private fun percentDecodeUtf8(encoded: String): String? {
    val out = ByteArrayOutputStream(encoded.length)
    var index = 0
    while (index < encoded.length) {
        if (encoded[index] == '%') {
            if (index + 2 >= encoded.length) return null
            val high = hexDigit(encoded[index + 1])
            val low = hexDigit(encoded[index + 2])
            if (high < 0 || low < 0) return null
            out.write((high shl 4) or low)
            index += 3
        } else {
            val start = index
            while (index < encoded.length && encoded[index] != '%') index++
            out.write(encoded.substring(start, index).toByteArray(Charsets.UTF_8))
        }
    }
    return try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(out.toByteArray()))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }
}

private fun hexDigit(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> -1
}

private fun percentEncodeUriSegment(value: String): String {
    val bytes = value.toByteArray(Charsets.UTF_8)
    val out = StringBuilder(bytes.size)
    for (byte in bytes) {
        val code = byte.toInt() and 0xFF
        if (isAndroidUriUnreserved(code)) {
            out.append(code.toChar())
        } else {
            out.append('%')
            out.append(URI_HEX_DIGITS[code ushr 4])
            out.append(URI_HEX_DIGITS[code and 0x0F])
        }
    }
    return out.toString()
}

// Matches android.net.Uri.encode(segment) so DocumentsContract.buildDocumentUri keys match directly.
private fun isAndroidUriUnreserved(code: Int): Boolean =
    (code in 'A'.code..'Z'.code) ||
        (code in 'a'.code..'z'.code) ||
        (code in '0'.code..'9'.code) ||
        code == '_'.code ||
        code == '-'.code ||
        code == '!'.code ||
        code == '.'.code ||
        code == '~'.code ||
        code == '\''.code ||
        code == '('.code ||
        code == ')'.code ||
        code == '*'.code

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

    fun marksFor(uri: String): CameraRollMarks =
        readAll()[canonicalCameraRollMarkKey(uri)] ?: CameraRollMarks.NONE

    fun markRecipeSaved(uri: String): Map<String, CameraRollMarks> =
        update(uri) { it.copy(recipeSaved = true) }

    fun clearRecipeSaved(uri: String): Map<String, CameraRollMarks> =
        update(uri) { it.copy(recipeSaved = false) }

    fun markJpegPublished(uri: String): Map<String, CameraRollMarks> =
        update(uri) { it.copy(jpegPublished = true) }

    private fun readEntriesOrEmpty(): Map<String, CameraRollMarkEntry> = try {
        storage.read(maxBytes)?.let { decoded ->
            normalizeEntries(CameraRollMarkIndexCodec.decode(decoded, maxEntries, maxBytes))
        } ?: emptyMap()
    } catch (_: IOException) {
        emptyMap()
    } catch (_: IllegalArgumentException) {
        emptyMap()
    }

    private fun normalizeEntries(entries: Map<String, CameraRollMarkEntry>): Map<String, CameraRollMarkEntry> {
        val normalized = LinkedHashMap<String, CameraRollMarkEntry>(entries.size)
        entries.forEach { (uri, entry) ->
            val key = canonicalCameraRollMarkKey(uri).takeIf(CameraRollMarkIndexCodec::isValidUri) ?: uri
            val existing = normalized[key]
            normalized[key] = if (existing == null) {
                entry
            } else {
                CameraRollMarkEntry(
                    marks = mergeCameraRollMarks(existing.marks, entry.marks),
                    order = maxOf(existing.order, entry.order),
                )
            }
        }
        return normalized
    }

    private fun update(uri: String, transform: (CameraRollMarks) -> CameraRollMarks): Map<String, CameraRollMarks> {
        val currentEntries = readEntriesOrEmpty()
        val key = canonicalCameraRollMarkKey(uri)
        if (!CameraRollMarkIndexCodec.isValidUri(key)) return currentEntries.mapValues { it.value.marks }
        val existing = currentEntries[key]?.marks ?: CameraRollMarks.NONE
        val nextMarks = transform(existing)
        if (nextMarks == existing) return currentEntries.mapValues { it.value.marks }

        val updated = LinkedHashMap(currentEntries)
        if (nextMarks.isEmpty) {
            updated.remove(key)
        } else {
            val nextOrder = nextOrder(updated)
            updated[key] = CameraRollMarkEntry(nextMarks, nextOrder)
        }

        val encoded = encodeBounded(updated, protectedUri = key.takeUnless { nextMarks.isEmpty })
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
