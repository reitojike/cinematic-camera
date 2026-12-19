package dev.cinematic.p0.photoroll

import org.junit.Assert.*
import org.junit.Test

class DevelopModePresentationTest {
    @Test fun manualDevelopNotesKeepLimitationsWithoutDenyingFaceProtection() {
        assertEquals("色は暫定で、24MP 以下の対応 DNG のみ読み込めます。", DevelopInfoLimitations)
        assertEquals("DNGは最大24MPの試験品質で現像します。診断露出・暫定色です。JPEG保存は手動のみで、原本は変更しません。", ManualDevelopDetails)
    }
}
