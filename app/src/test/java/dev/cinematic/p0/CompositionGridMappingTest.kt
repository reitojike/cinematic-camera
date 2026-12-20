package dev.cinematic.p0

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CompositionGridMappingTest {
    private val grid = CompositionGridMapping

    @Test fun onlyPermissionSettingConnectionAndPanelGateVisibility() {
        val flags = listOf(false, true)
        for (permission in flags) for (enabled in flags) for (bound in flags) for (panel in CapturePanel.entries) {
            assertEquals(listOf(permission, enabled, bound).all { it } && panel == CapturePanel.NONE,
                grid.visible(permission, enabled, bound, panel))
        }
    }

    @Test fun stillCentersBelowMeasuredHeader() {
        assertEquals(Rect(0f, 144f, 400f, 444f), grid.bounds(400f, 500f, 4 to 3, 44f))
    }

    @Test fun cineExcludesSideBars() {
        assertEquals(Rect(30f, 0f, 210f, 320f), grid.bounds(240f, 320f, 9 to 16, 0f))
    }

    @Test fun quarterTurnsSwapCropAxes() {
        for (angle in listOf(90, 270)) {
            assertEquals(Rect(0f, 50f, 300f, 450f), grid.bounds(300f, 500f, grid.aspect(4, 3, angle), 0f))
        }
        for (angle in listOf(0, 180)) assertEquals(4 to 3, grid.aspect(4, 3, angle))
    }

    @Test fun invalidGeometryHasNoFallback() {
        assertNull(grid.bounds(300f, 500f, null, 0f))
        assertNull(grid.aspect(4, 3, 45))
        for (bad in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertNull(grid.bounds(bad, 500f, 4 to 3, 0f))
            assertNull(grid.bounds(300f, bad, 4 to 3, 0f))
            if (bad != 0f) assertNull(grid.bounds(300f, 500f, 4 to 3, bad))
        }
        for (crop in listOf(0 to 3, 4 to -1)) assertNull(grid.bounds(300f, 500f, crop, 0f))
    }

    @Test fun innerLinesRetainFractionalPixels() {
        val rect = Rect(10f, 20f, 110f, 220f)
        val first = grid.division(rect, 1)
        val second = grid.division(rect, 2)
        assertEquals(43.33333f, first.x, .0001f)
        assertEquals(86.66667f, first.y, .0001f)
        assertEquals(76.66667f, second.x, .0001f)
        assertEquals(153.33333f, second.y, .0001f)
    }
}
