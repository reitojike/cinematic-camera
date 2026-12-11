package dev.cinematic.p0

import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.atan

class CaptureSettingsSheetTest {
    @Test fun namesSingleRearFrontExternalAndUnknown() {
        val reports = listOf(
            camera("0", CameraFacing.BACK), camera("1", CameraFacing.FRONT),
            camera("2", CameraFacing.EXTERNAL), camera("3", CameraFacing.UNKNOWN),
        )
        assertEquals(mapOf("0" to "背面", "1" to "前面", "2" to "外部", "3" to "ID 3"), cameraSettingNames(reports))
    }

    @Test fun namesTwoRearCamerasByAngle() {
        assertEquals(mapOf("0" to "広角", "1" to "超広角"), rearNames(80, 110))
    }

    @Test fun namesFirstTwoEvenWhenLowerAnglesTie() {
        assertEquals(
            mapOf("0" to "背面 1", "1" to "広角", "2" to "背面 3", "3" to "超広角"),
            rearNames(60, 80, 60, 110),
        )
    }

    @Test fun namesFirstWhenSecondTies() {
        assertEquals(mapOf("0" to "超広角", "1" to "背面 2", "2" to "背面 3"), rearNames(110, 80, 80))
    }

    @Test fun numbersRearCamerasWhenFirstTiesOrAnAngleIsMissing() {
        val numbered = mapOf("0" to "背面 1", "1" to "背面 2", "2" to "背面 3")
        assertEquals(numbered, rearNames(110, 110, 80))
        assertEquals(numbered, rearNames(110, 80, null))
    }

    @Test fun usesShortestValidFocalLengthAndSensorDiagonal() {
        val focalLengths = floatArrayOf(8f, Float.NaN, 0f, 2f, -1f, Float.POSITIVE_INFINITY)
        val angle = diagonalCameraAngleRadians(3f, 4f, focalLengths)
        assertEquals(2 * atan(5.0 / 4.0), requireNotNull(angle), 1e-12)
        assertNull(diagonalCameraAngleRadians(3f, 4f, floatArrayOf(0f, Float.NaN)))
        assertNull(diagonalCameraAngleRadians(null, 4f, focalLengths))
    }

    @Test fun noteSemanticsRetainFullText() {
        val expectedNotes = mapOf(
            true to "実際の解像度とフレームレートは診断で確認できます。",
            false to "実際の解像度とフレームレートは保存した動画ファイルで確認できます。",
        )
        expectedNotes.forEach { (hasDiagnostics, expected) ->
            val semantics = SemanticsConfiguration().apply { describeSettingNote(videoSettingsNote(hasDiagnostics)) }
            assertEquals(listOf(expected), semantics[SemanticsProperties.ContentDescription])
        }
    }

    @Test fun unsupportedReasonsIncludeCameraXAndMissingLockCapability() {
        assertEquals("非対応（CameraX能力）", formatUnsupportedReason(true))
        assertNull(formatUnsupportedReason(false))
        assertEquals("非対応、または能力未取得", lockUnsupportedReason(false))
        assertEquals("非対応、または能力未取得", lockUnsupportedReason(null))
        assertNull(lockUnsupportedReason(true))
    }

    @Test fun resetDialogListsWbAsAwbInsteadOfStandard() {
        assertEquals(listOf("露出 AUTO", "EV 0.0", "FOCUS AF", "WB AWB", "照明対策 既定", "ロック 解除"), captureResetDialogItems)
    }

    private fun rearNames(vararg degrees: Int?): Map<String, String> =
        cameraSettingNames(degrees.mapIndexed { index, angle ->
            camera(index.toString(), CameraFacing.BACK, angle?.let { Math.toRadians(it.toDouble()) })
        })

    private fun camera(id: String, facing: CameraFacing, angle: Double? = null) =
        CameraReport(id, "", null, null, null, facing = facing, diagonalAngleRadians = angle)
}
