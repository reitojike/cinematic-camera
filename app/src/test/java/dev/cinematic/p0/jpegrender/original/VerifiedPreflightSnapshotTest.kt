package dev.cinematic.p0.jpegrender.original

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VerifiedPreflightSnapshotTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun preflightOwnsAndDeletesSnapshotOnCancelFailureOrSupersedeBeforeHandoff() {
        val file = temporary.newFile("preflight-before-handoff.dng")
        val handle = VerifiedPreflightSnapshot(file)
        assertTrue(handle.heldByPreflight)
        assertFalse(handle.heldBySession)
        assertFalse(handle.deleted)

        // Session cannot delete before ownership transfers.
        handle.deleteBySession()
        assertTrue(file.exists())
        assertTrue(handle.heldByPreflight)

        // Preflight owner deletes on cancel/failure/supersede before handoff.
        handle.deleteByPreflight()
        assertFalse(file.exists())
        assertFalse(handle.heldByPreflight)
        assertFalse(handle.heldBySession)
        assertTrue(handle.deleted)
    }

    @Test fun preflightRetainsDeletionResponsibilityWhenSessionConstructionFails() {
        val file = temporary.newFile("preflight-ctor-fail.dng")
        val handle = VerifiedPreflightSnapshot(file)
        assertThrows(IllegalArgumentException::class.java) {
            // Simulates Original24PreviewSession init failing before markTransferredToSession().
            require(false) { "Oversized original rejected before transfer" }
            handle.markTransferredToSession()
        }
        assertTrue(handle.heldByPreflight)
        assertFalse(handle.heldBySession)
        assertTrue(file.exists())

        handle.deleteByPreflight()
        assertFalse(file.exists())
        assertTrue(handle.deleted)
    }

    @Test fun sessionExclusivelyOwnsAndDeletesSnapshotAfterHandoffOnCancelFailureOrSupersede() {
        val file = temporary.newFile("preflight-after-handoff.dng")
        val handle = VerifiedPreflightSnapshot(file)
        handle.markTransferredToSession()
        assertFalse(handle.heldByPreflight)
        assertTrue(handle.heldBySession)
        assertFalse(handle.deleted)

        // Preflight owner must no longer touch or delete the transferred snapshot.
        handle.deleteByPreflight()
        assertTrue(file.exists())
        assertTrue(handle.heldBySession)

        // Session deletes on normal completion, cancel, failure, or supersede.
        handle.deleteBySession()
        assertFalse(file.exists())
        assertFalse(handle.heldBySession)
        assertTrue(handle.deleted)
    }

    @Test fun failedDeleteRetainsOwnershipUntilRetrySucceeds() {
        val file = temporary.newFile("preflight-delete-retry.dng")
        var failDelete = true
        val handle = VerifiedPreflightSnapshot(file) { target ->
            if (failDelete) throw IOException("Injected delete failure")
            Files.deleteIfExists(target.toPath())
        }
        handle.markTransferredToSession()
        assertThrows(IOException::class.java) { handle.deleteBySession() }
        assertTrue("Ownership must stay held until deletion succeeds", handle.heldBySession)
        assertFalse(handle.deleted)
        assertTrue(file.exists())

        failDelete = false
        handle.deleteBySession()
        assertFalse(handle.heldBySession)
        assertTrue(handle.deleted)
        assertFalse(file.exists())
    }

    @Test fun snapshotCannotBeTransferredTwiceOrAfterDeletion() {
        val transferred = VerifiedPreflightSnapshot(temporary.newFile("twice.dng"))
        transferred.markTransferredToSession()
        assertThrows(IllegalStateException::class.java) { transferred.markTransferredToSession() }

        val deleted = VerifiedPreflightSnapshot(temporary.newFile("deleted.dng"))
        deleted.deleteByPreflight()
        assertThrows(IllegalStateException::class.java) { deleted.markTransferredToSession() }
    }
}
