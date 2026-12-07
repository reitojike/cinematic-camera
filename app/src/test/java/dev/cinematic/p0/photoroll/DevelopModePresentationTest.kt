package dev.cinematic.p0.photoroll

import org.junit.Assert.*
import org.junit.Test

class DevelopModePresentationTest {
    @Test fun stageClearHidesFaceWarning() {
        assertTrue(developShowsFaceWarning(PhotoRollPreviewMode.MANUAL_DEVELOP))
        assertFalse(developShowsFaceWarning(PhotoRollPreviewMode.STAGE_CLEAR))
    }
}
