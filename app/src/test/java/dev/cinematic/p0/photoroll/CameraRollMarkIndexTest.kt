package dev.cinematic.p0.photoroll

import dev.cinematic.p0.photoedit.PhotoEditRecipeQueue
import dev.cinematic.p0.photoedit.PhotoEditRecipeStore
import dev.cinematic.p0.photoedit.PhotoEditValues
import dev.cinematic.p0.rawcapture.AtomicJournalStorage
import dev.cinematic.p0.rawcapture.JournalEnvelope
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.OriginalGrant
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class CameraRollMarkIndexTest {
    private val uriA = "content://media/external_primary/images/media/101"
    private val uriB = "content://media/external_primary/images/media/102"
    private val uriC = "content://media/external_primary/images/media/103"
    private val uriD = "content://media/external_primary/images/media/104"

    private class MemoryStorage : AtomicJournalStorage {
        var bytes: ByteArray? = null
        var writes = 0
        var failRead = false
        var failWrite = false
        var corruptReadback = false

        override fun read(maxBytes: Int): ByteArray? {
            if (failRead) throw IOException("injected read failure")
            return bytes?.copyOf()?.also { if (corruptReadback && it.isNotEmpty()) it[0] = (it[0].toInt() xor 0xFF).toByte() }
        }

        override fun replace(contents: ByteArray) {
            if (failWrite) throw IOException("injected write failure")
            writes++
            bytes = contents.copyOf()
        }
    }

    @Test fun absentIndexReturnsNoMarksWithoutWriting() {
        val storage = MemoryStorage()
        val store = CameraRollMarkStore(storage)
        assertTrue(store.readAll().isEmpty())
        assertEquals(CameraRollMarks.NONE, store.marksFor(uriA))
        assertEquals(0, storage.writes)
    }

    @Test fun distinguishesRecipeSavedPublishedBothAndNeither() {
        val storage = MemoryStorage()
        val store = CameraRollMarkStore(storage)

        store.markRecipeSaved(uriA)
        store.markJpegPublished(uriB)
        store.markRecipeSaved(uriC)
        store.markJpegPublished(uriC)

        // Fresh reader verifies durable persistence.
        val reader = CameraRollMarkStore(storage)
        assertEquals(CameraRollMarks(recipeSaved = true, jpegPublished = false), reader.marksFor(uriA))
        assertEquals(CameraRollMarks(recipeSaved = false, jpegPublished = true), reader.marksFor(uriB))
        assertEquals(CameraRollMarks(recipeSaved = true, jpegPublished = true), reader.marksFor(uriC))
        assertEquals(CameraRollMarks.NONE, reader.marksFor(uriD))
        assertEquals(3, reader.readAll().size)
    }

    @Test fun repeatedUpdatesAreIdempotentAndClearPreservesPublishedFlag() {
        val storage = MemoryStorage()
        val store = CameraRollMarkStore(storage)

        store.markRecipeSaved(uriA)
        assertEquals(1, storage.writes)
        store.markRecipeSaved(uriA)
        assertEquals(1, storage.writes)

        store.markJpegPublished(uriA)
        assertEquals(2, storage.writes)
        store.markJpegPublished(uriA)
        assertEquals(2, storage.writes)

        // Clearing recipe preserves published mark.
        store.clearRecipeSaved(uriA)
        assertEquals(3, storage.writes)
        assertEquals(CameraRollMarks(recipeSaved = false, jpegPublished = true), store.marksFor(uriA))

        // Clearing an already-absent recipe does not touch disk.
        store.clearRecipeSaved(uriA)
        store.clearRecipeSaved(uriB)
        assertEquals(3, storage.writes)

        // Clearing recipe-only entry removes it completely.
        store.markRecipeSaved(uriB)
        assertEquals(4, storage.writes)
        store.clearRecipeSaved(uriB)
        assertEquals(5, storage.writes)
        assertEquals(CameraRollMarks.NONE, store.marksFor(uriB))
        assertFalse(uriB in store.readAll())
    }

    @Test fun corruptIndexDegradesToNoMarksAcrossAllMalformedCases() {
        val storage = MemoryStorage()
        val store = CameraRollMarkStore(storage)
        store.markRecipeSaved(uriA)
        store.markJpegPublished(uriB)
        val valid = requireNotNull(storage.bytes).copyOf()

        fun assertCorruptDegrades(corrupt: ByteArray) {
            storage.bytes = corrupt
            assertTrue("Expected empty map on corrupt bytes (len=${corrupt.size})", store.readAll().isEmpty())
            assertEquals(CameraRollMarks.NONE, store.marksFor(uriA))
            assertEquals(CameraRollMarks.NONE, store.marksFor(uriB))
        }

        // Empty and every truncated prefix.
        assertCorruptDegrades(ByteArray(0))
        for (len in 1 until valid.size) {
            assertCorruptDegrades(valid.copyOf(len))
        }
        // Trailing garbage byte.
        assertCorruptDegrades(valid + byteArrayOf(0))
        // Bit flip in header, body, and checksum trailer.
        listOf(0, 7, valid.size / 2, valid.size - 1).forEach { pos ->
            val flipped = valid.copyOf().also { it[pos] = (it[pos].toInt() xor 0x01).toByte() }
            assertCorruptDegrades(flipped)
        }
        // Wrong magic with valid checksum.
        assertCorruptDegrades(sealRawPayload {
            JournalEnvelope.writeHeader(this, 0x43434544, 1) // CCED instead of CCRM
            writeInt(0)
        })
        // Unsupported version with valid checksum.
        assertCorruptDegrades(sealRawPayload {
            JournalEnvelope.writeHeader(this, 0x4343524d, 2)
            writeInt(0)
        })
        // Zero flags with valid checksum.
        assertCorruptDegrades(sealRawPayload {
            JournalEnvelope.writeHeader(this, 0x4343524d, 1)
            writeInt(1); writeUTF(uriA); writeByte(0); writeLong(1L)
        })
        // Unknown flag bit with valid checksum.
        assertCorruptDegrades(sealRawPayload {
            JournalEnvelope.writeHeader(this, 0x4343524d, 1)
            writeInt(1); writeUTF(uriA); writeByte(4); writeLong(1L)
        })
        // Duplicate URI with valid checksum.
        assertCorruptDegrades(sealRawPayload {
            JournalEnvelope.writeHeader(this, 0x4343524d, 1)
            writeInt(2)
            writeUTF(uriA); writeByte(1); writeLong(1L)
            writeUTF(uriA); writeByte(2); writeLong(2L)
        })
        // Negative order with valid checksum.
        assertCorruptDegrades(sealRawPayload {
            JournalEnvelope.writeHeader(this, 0x4343524d, 1)
            writeInt(1); writeUTF(uriA); writeByte(1); writeLong(-1L)
        })
        // Oversized payload.
        assertCorruptDegrades(ByteArray(CameraRollMarkIndexCodec.MAX_BYTES + 1))

        // Storage IOException on read also degrades to no marks.
        storage.bytes = valid
        storage.failRead = true
        assertTrue(store.readAll().isEmpty())
        assertEquals(CameraRollMarks.NONE, store.marksFor(uriA))
    }

    @Test fun writeAfterCorruptionRebuildsCleanlyWithoutFabricatingOldMarks() {
        val storage = MemoryStorage().apply { bytes = byteArrayOf(1, 2, 3, 4) }
        val store = CameraRollMarkStore(storage)
        assertTrue(store.readAll().isEmpty())

        store.markJpegPublished(uriC)
        assertEquals(mapOf(uriC to CameraRollMarks(recipeSaved = false, jpegPublished = true)), store.readAll())
        assertEquals(CameraRollMarks.NONE, store.marksFor(uriA))
    }

    @Test fun boundedCapacityEvictsOldestEntriesAndKeepsNewest() {
        val storage = MemoryStorage()
        val store = CameraRollMarkStore(storage, maxEntries = 2)
        store.markRecipeSaved(uriA)
        store.markRecipeSaved(uriB)
        store.markJpegPublished(uriC)

        val all = store.readAll()
        assertEquals(2, all.size)
        assertFalse(uriA in all)
        assertEquals(CameraRollMarks(recipeSaved = true), all[uriB])
        assertEquals(CameraRollMarks(jpegPublished = true), all[uriC])
    }

    @Test fun marksApplyOnlyToDngItemsAndProvideNonColorDistinctions() {
        val index = mapOf(
            uriA to CameraRollMarks(recipeSaved = true, jpegPublished = false),
            uriB to CameraRollMarks(recipeSaved = false, jpegPublished = true),
            uriC to CameraRollMarks(recipeSaved = true, jpegPublished = true),
        )
        val dngA = PhotoRollItem(uriA, "A.dng", CameraRollKind.DNG)
        val dngB = PhotoRollItem(uriB, "B.dng", CameraRollKind.DNG)
        val dngC = PhotoRollItem(uriC, "C.dng", CameraRollKind.DNG)
        val dngD = PhotoRollItem(uriD, "D.dng", CameraRollKind.DNG)
        val photoA = PhotoRollItem(uriA, "A.jpg", CameraRollKind.PHOTO, "image/jpeg")
        val rawB = PhotoRollItem(uriB, "B.arw", CameraRollKind.RAW, "image/x-sony-arw")
        val videoC = PhotoRollItem(uriC, "C.mp4", CameraRollKind.VIDEO, "video/mp4")

        assertEquals(CameraRollMarks(recipeSaved = true), cameraRollMarksForItem(dngA, index))
        assertEquals(CameraRollMarks(jpegPublished = true), cameraRollMarksForItem(dngB, index))
        assertEquals(CameraRollMarks(recipeSaved = true, jpegPublished = true), cameraRollMarksForItem(dngC, index))
        assertEquals(CameraRollMarks.NONE, cameraRollMarksForItem(dngD, index))
        assertEquals(CameraRollMarks.NONE, cameraRollMarksForItem(photoA, index))
        assertEquals(CameraRollMarks.NONE, cameraRollMarksForItem(rawB, index))
        assertEquals(CameraRollMarks.NONE, cameraRollMarksForItem(videoC, index))

        val none = cameraRollTileMarks(CameraRollMarks.NONE)
        assertTrue(none.badges.isEmpty())
        assertNull(none.stateDescription)

        val edited = cameraRollTileMarks(cameraRollMarksForItem(dngA, index))
        assertEquals(listOf(CameraRollMarkKind.RECIPE_SAVED), edited.badges)
        assertEquals("現像済み", edited.stateDescription)

        val published = cameraRollTileMarks(cameraRollMarksForItem(dngB, index))
        assertEquals(listOf(CameraRollMarkKind.JPEG_PUBLISHED), published.badges)
        assertEquals("公開済み", published.stateDescription)

        val both = cameraRollTileMarks(cameraRollMarksForItem(dngC, index))
        assertEquals(listOf(CameraRollMarkKind.RECIPE_SAVED, CameraRollMarkKind.JPEG_PUBLISHED), both.badges)
        assertEquals("現像済み・公開済み", both.stateDescription)

        // Distinct non-color symbols and labels.
        assertNotEquals(CameraRollMarkKind.RECIPE_SAVED.symbol, CameraRollMarkKind.JPEG_PUBLISHED.symbol)
        assertNotEquals(CameraRollMarkKind.RECIPE_SAVED.label, CameraRollMarkKind.JPEG_PUBLISHED.label)
    }

    @Test fun recipeQueueUpdatesMarksLazilyAndNeverFailsRecipeContractWhenMarkWriteFails() {
        val source = SharedOriginalReference(uriA, OriginalFingerprint(12, "a".repeat(64)), OriginalGrant.APP_OWNED)
        val values = PhotoEditValues(.7, 15.0, -.3)
        val recipeStorage = MemoryStorage()
        val markStorage = MemoryStorage()
        val markStore = CameraRollMarkStore(markStorage)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val queue = PhotoEditRecipeQueue(
                executor,
                storage = { recipeStorage },
                onRead = { ref, readValues ->
                    if (readValues != null) markStore.markRecipeSaved(ref.uri)
                    else markStore.clearRecipeSaved(ref.uri)
                },
                onSaved = { ref -> markStore.markRecipeSaved(ref.uri) },
            )

            // Failed recipe save does not add a mark.
            recipeStorage.failWrite = true
            try {
                queue.save(source, values).get(5, TimeUnit.SECONDS)
                fail("Expected recipe save failure")
            } catch (_: Exception) { }
            assertEquals(CameraRollMarks.NONE, markStore.marksFor(uriA))

            // Succeeding recipe save still succeeds even if mark index storage fails.
            recipeStorage.failWrite = false
            markStorage.failWrite = true
            queue.save(source, values).get(5, TimeUnit.SECONDS)
            assertEquals(values, PhotoEditRecipeStore(source, recipeStorage).read())
            assertEquals(CameraRollMarks.NONE, markStore.marksFor(uriA))

            // Lazy backfill on verified read for existing users without an index entry.
            markStorage.failWrite = false
            assertEquals(values, queue.read(source).get(5, TimeUnit.SECONDS))
            assertEquals(CameraRollMarks(recipeSaved = true), markStore.marksFor(uriA))

            // Confirmed absent recipe clears stale recipe mark while preserving published mark.
            markStore.markJpegPublished(uriA)
            recipeStorage.bytes = null
            assertNull(queue.read(source).get(5, TimeUnit.SECONDS))
            assertEquals(CameraRollMarks(recipeSaved = false, jpegPublished = true), markStore.marksFor(uriA))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun filesDocumentMarksMatchMediaStoreTileForRecipeAndPublication() {
        val docUriA = "content://com.android.externalstorage.documents/document/primary%3APictures%2FCinematic%20Camera%2FA.dng"
        val docUriB = "content://com.android.externalstorage.documents/document/primary%3ADCIM%2FCamera%2FB.dng"
        val tileA = PhotoRollItem(
            uri = uriA,
            name = "A.dng",
            kind = CameraRollKind.DNG,
            folderKey = "external_primary|Pictures/Cinematic Camera/",
        )
        val tileB = PhotoRollItem(
            uri = uriB,
            name = "B.dng",
            kind = CameraRollKind.DNG,
            folderKey = "external_primary|DCIM/Camera/",
        )
        val storage = MemoryStorage()
        val store = CameraRollMarkStore(storage)

        store.markRecipeSaved(docUriA)
        store.markJpegPublished(docUriB)

        val loaded = CameraRollMarkStore(storage).readAll()
        assertEquals(CameraRollMarks(recipeSaved = true, jpegPublished = false), cameraRollMarksForItem(tileA, loaded))
        assertEquals(CameraRollMarks(recipeSaved = false, jpegPublished = true), cameraRollMarksForItem(tileB, loaded))

        // Marks recorded across Files and MediaStore routes combine without clobbering each other.
        store.markJpegPublished(uriA)
        assertEquals(CameraRollMarks(recipeSaved = true, jpegPublished = true), cameraRollMarksForItem(tileA, store.readAll()))

        // Opening the MediaStore tile without a list-origin recipe does not erase the Files-origin recipe mark.
        store.clearRecipeSaved(uriA)
        assertEquals(CameraRollMarks(recipeSaved = true, jpegPublished = true), cameraRollMarksForItem(tileA, store.readAll()))

        // Clearing the Files-origin recipe removes only the recipe mark and preserves the published mark.
        store.clearRecipeSaved(docUriA)
        assertEquals(CameraRollMarks(recipeSaved = false, jpegPublished = true), cameraRollMarksForItem(tileA, store.readAll()))

        // Conversely, clearing an absent Files-origin recipe does not erase a MediaStore-origin recipe mark.
        store.markRecipeSaved(uriB)
        store.clearRecipeSaved(docUriB)
        assertEquals(CameraRollMarks(recipeSaved = true, jpegPublished = true), cameraRollMarksForItem(tileB, store.readAll()))
    }

    @Test fun filesDocumentCorrelationHandlesRootSpecialCharactersAndCanonicalEncodings() {
        val rootDoc = "content://com.android.externalstorage.documents/document/primary%3Aroot.dng"
        val specialDoc = "content://com.android.externalstorage.documents/document/primary%3APictures%2F%E3%82%AB%E3%83%A1%E3%83%A9%20%231%2FIMG%20%2B100%25%20(1).dng"
        val lowerHexDoc = "content://com.android.externalstorage.documents/document/primary%3aDCIM%2fCamera%2fC.dng"
        val treeDoc = "content://com.android.externalstorage.documents/tree/primary%3ADCIM/document/primary%3ADCIM%2FCamera%2FC.dng"

        val rootTileEmpty = PhotoRollItem(uriA, "root.dng", CameraRollKind.DNG, folderKey = "external_primary|")
        val rootTileSlash = PhotoRollItem(uriA, "root.dng", CameraRollKind.DNG, folderKey = "external_primary|/")
        val specialTile = PhotoRollItem(
            uriB,
            "IMG +100% (1).dng",
            CameraRollKind.DNG,
            folderKey = "external_primary|Pictures/カメラ #1/",
        )
        val tileC = PhotoRollItem(uriC, "C.dng", CameraRollKind.DNG, folderKey = "external_primary|DCIM/Camera/")

        val storage = MemoryStorage()
        val store = CameraRollMarkStore(storage)
        store.markRecipeSaved(rootDoc)
        store.markJpegPublished(specialDoc)
        store.markRecipeSaved(lowerHexDoc)
        store.markJpegPublished(treeDoc)

        val marks = CameraRollMarkStore(storage).readAll()
        assertEquals(CameraRollMarks(recipeSaved = true), cameraRollMarksForItem(rootTileEmpty, marks))
        assertEquals(CameraRollMarks(recipeSaved = true), cameraRollMarksForItem(rootTileSlash, marks))
        assertEquals(CameraRollMarks(jpegPublished = true), cameraRollMarksForItem(specialTile, marks))
        // Lowercase hex and tree document URI canonicalize to the same key and merge cleanly.
        assertEquals(CameraRollMarks(recipeSaved = true, jpegPublished = true), cameraRollMarksForItem(tileC, marks))
        assertEquals(CameraRollMarks(recipeSaved = true, jpegPublished = true), store.marksFor(lowerHexDoc))
        assertEquals(CameraRollMarks(recipeSaved = true, jpegPublished = true), store.marksFor(treeDoc))
    }

    @Test fun filesDocumentCorrelationDoesNotCrossMatchOtherFoldersVolumesOrKinds() {
        val docInPictures = "content://com.android.externalstorage.documents/document/primary%3APictures%2FCinematic%20Camera%2FA.dng"
        val docOnSd = "content://com.android.externalstorage.documents/document/ABCD-1234%3APictures%2FCinematic%20Camera%2FA.dng"
        val mediaDoc = "content://com.android.providers.media.documents/document/image%3A101"

        val storage = MemoryStorage()
        val store = CameraRollMarkStore(storage)
        store.markRecipeSaved(docInPictures)
        store.markJpegPublished(docOnSd)
        store.markJpegPublished(mediaDoc)
        val marks = store.readAll()

        val differentFolder = PhotoRollItem(uriA, "A.dng", CameraRollKind.DNG, folderKey = "external_primary|DCIM/Camera/")
        val sdCardItem = PhotoRollItem(
            "content://media/ABCD-1234/images/media/101",
            "A.dng",
            CameraRollKind.DNG,
            folderKey = "ABCD-1234|Pictures/Cinematic Camera/",
        )
        val nonDngItem = PhotoRollItem(
            uriB,
            "A.dng",
            CameraRollKind.PHOTO,
            "image/jpeg",
            folderKey = "external_primary|Pictures/Cinematic Camera/",
        )
        val traversalFolder = PhotoRollItem(uriC, "A.dng", CameraRollKind.DNG, folderKey = "external_primary|Pictures/../Cinematic Camera/")
        val noFolder = PhotoRollItem(uriD, "A.dng", CameraRollKind.DNG, folderKey = null)

        assertEquals(CameraRollMarks.NONE, cameraRollMarksForItem(differentFolder, marks))
        assertEquals(CameraRollMarks.NONE, cameraRollMarksForItem(sdCardItem, marks))
        assertEquals(CameraRollMarks.NONE, cameraRollMarksForItem(nonDngItem, marks))
        assertEquals(CameraRollMarks.NONE, cameraRollMarksForItem(traversalFolder, marks))
        assertEquals(CameraRollMarks.NONE, cameraRollMarksForItem(noFolder, marks))

        // Invalid/non-primary document URIs are left untouched without throwing.
        assertNull(primaryDocumentUriForItem(sdCardItem))
        assertNull(primaryDocumentUriForItem(traversalFolder))
        assertNull(primaryDocumentUriForItem(noFolder))
        assertEquals(
            "content://com.android.externalstorage.documents/document/primary%3A..%2FA.dng",
            canonicalCameraRollMarkKey("content://com.android.externalstorage.documents/document/primary%3A..%2FA.dng"),
        )
        assertEquals(
            "content://com.android.externalstorage.documents/document/primary%3A%ZZ",
            canonicalCameraRollMarkKey("content://com.android.externalstorage.documents/document/primary%3A%ZZ"),
        )
    }

    @Test fun recipeQueueWithFilesDocumentSourceShowsMarkOnMediaStoreTile() {
        val docUri = "content://com.android.externalstorage.documents/document/primary%3APictures%2FCinematic%20Camera%2FA.dng"
        val source = SharedOriginalReference(docUri, OriginalFingerprint(12, "a".repeat(64)), OriginalGrant.USER_SELECTED)
        val tile = PhotoRollItem(
            uri = uriA,
            name = "A.dng",
            kind = CameraRollKind.DNG,
            folderKey = "external_primary|Pictures/Cinematic Camera/",
        )
        val values = PhotoEditValues(.7, 15.0, -.3)
        val recipeStorage = MemoryStorage()
        val markStorage = MemoryStorage()
        val markStore = CameraRollMarkStore(markStorage)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val queue = PhotoEditRecipeQueue(
                executor,
                storage = { recipeStorage },
                onRead = { ref, readValues ->
                    if (readValues != null) markStore.markRecipeSaved(ref.uri)
                    else markStore.clearRecipeSaved(ref.uri)
                },
                onSaved = { ref -> markStore.markRecipeSaved(ref.uri) },
            )

            queue.save(source, values).get(5, TimeUnit.SECONDS)
            assertEquals(CameraRollMarks(recipeSaved = true), cameraRollMarksForItem(tile, markStore.readAll()))

            recipeStorage.bytes = null
            assertNull(queue.read(source).get(5, TimeUnit.SECONDS))
            assertEquals(CameraRollMarks.NONE, cameraRollMarksForItem(tile, markStore.readAll()))
        } finally {
            executor.shutdownNow()
        }
    }

    private fun sealRawPayload(writeBody: DataOutputStream.() -> Unit): ByteArray {
        val payload = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use(writeBody)
        }.toByteArray()
        return JournalEnvelope.seal(payload)
    }
}
