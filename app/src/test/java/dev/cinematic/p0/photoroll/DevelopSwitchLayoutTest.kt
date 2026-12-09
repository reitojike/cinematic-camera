package dev.cinematic.p0.photoroll

import org.junit.Assert.*
import org.junit.Test

class DevelopSwitchLayoutTest {
    @Test fun inlineSwitchFitsBesideCenteredSave() {
        assertEquals(96, developInlineSwitchWidthPx(304, 18, 76, 96))
        assertEquals(95, developInlineSwitchWidthPx(303, 18, 76, 96))
        assertEquals(96, developInlineSwitchWidthPx(400, 18, 76, 96))
        assertEquals(0, developInlineSwitchWidthPx(100, 18, 76, 96))
    }

    @Test fun fallbackUsesBothTouchTargetAndMeasuredLabelWidth() {
        assertFalse(developSwitchNeedsTwoRows(47, 96, 48))
        assertFalse(developSwitchNeedsTwoRows(48, 96, 48))
        assertTrue(developSwitchNeedsTwoRows(40, 95, 48))
        assertTrue(developSwitchNeedsTwoRows(49, 96, 48))
        assertTrue(developSwitchNeedsTwoRows(49, 97, 48))
    }
}
