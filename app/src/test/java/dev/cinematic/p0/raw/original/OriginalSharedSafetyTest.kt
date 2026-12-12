package dev.cinematic.p0.raw.original

import org.junit.Assert.*
import org.junit.Test

/** Shared raster/owner contracts retained after CPU renderer retirement. */
class OriginalSharedSafetyTest {
    @Test fun failedCloseStaysOwnedAndDoesNotHidePrimaryFailure() {
        val owners = OriginalCloseOwners()
        var calls = 0
        val resource = java.io.Closeable { if (calls++ == 0) throw java.io.IOException("Synthetic close failure") }
        val failure = assertThrows(IllegalArgumentException::class.java) {
            owners.using(resource) { throw IllegalArgumentException("Synthetic processing failure") }
        }
        assertTrue(owners.hasPending)
        assertEquals(1, failure.suppressed.size)
        owners.releaseAll()
        assertFalse(owners.hasPending)
        assertEquals(2, calls)
    }
}
