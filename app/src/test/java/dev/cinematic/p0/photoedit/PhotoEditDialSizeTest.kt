package dev.cinematic.p0.photoedit

import androidx.compose.ui.unit.dp
import dev.cinematic.p0.ArcDialSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos

class PhotoEditDialSizeTest {
    @Test
    fun standardScaleKeepsTheOriginalFaceHeight() {
        val size = photoEditDialSize(1f, 30.dp, 12f)
        assertEquals(0.dp, size.topInset)
        assertEquals(71.dp, size.height)
    }

    @Test
    fun enlargedLabelsGetEnoughRoomAboveAndBelowTheSelectedDetent() {
        val center = ArcDialSpec.Radius - ArcDialSpec.ValueRadius
        val normalHalfHeight = 20.dp
        var previousHeight = ArcDialSpec.FaceHeight
        for (fontScale in listOf(1.1f, 1.3f, 2f, 3f)) {
            val measuredHalfHeight = normalHalfHeight * fontScale
            val size = photoEditDialSize(fontScale, measuredHalfHeight, 0f)
            assertTrue(size.height >= previousHeight)
            assertTrue(center + size.topInset >= measuredHalfHeight)
            assertTrue(size.height - (center + size.topInset) >= measuredHalfHeight)
            previousHeight = size.height
        }
        assertTrue(previousHeight > ArcDialSpec.FaceHeight)
    }

    @Test
    fun enlargedLabelFitsAsItMovesIntoTheCenter() {
        val halfHeight = 35.dp
        val degrees = 12f
        val size = photoEditDialSize(2f, halfHeight, degrees)
        val settled = photoEditDialSize(2f, halfHeight, 0f)
        val center = ArcDialSpec.Radius -
            ArcDialSpec.ValueRadius * cos(Math.toRadians(degrees.toDouble())).toFloat() + size.topInset
        assertEquals(settled.topInset, size.topInset)
        assertTrue(size.height > settled.height)
        assertTrue(center + halfHeight <= size.height)
    }
}
