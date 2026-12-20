package dev.cinematic.p0

import androidx.compose.ui.unit.IntSize
import org.junit.Assert.*
import org.junit.Test

class LensSwitchTest {
    private fun camera(id: String, facing: CameraFacing, degrees: Int? = null) =
        CameraReport(id, "", null, null, null, facing = facing,
            diagonalAngleRadians = degrees?.let { Math.toRadians(it.toDouble()) })

    private val twoRear = listOf(camera("0", CameraFacing.BACK, 80), camera("1", CameraFacing.FRONT, 90),
        camera("2", CameraFacing.BACK, 110))

    // --- rearQuickLensChoices ---

    @Test fun twoRearLensesAreOrderedUltraWideThenWide() {
        assertEquals(listOf(RearLensChoice("2", "超広角"), RearLensChoice("0", "広角")),
            rearQuickLensChoices(twoRear, setOf("0", "1", "2")))
    }

    @Test fun singleRearLensHidesTheSwitch() {
        assertEquals(emptyList<RearLensChoice>(), rearQuickLensChoices(
            listOf(camera("0", CameraFacing.BACK, 80), camera("1", CameraFacing.FRONT, 90)), setOf("0", "1")))
    }

    @Test fun threeRearLensesOfferTheTopTwoByAngle() {
        val reports = listOf(camera("0", CameraFacing.BACK, 80), camera("2", CameraFacing.BACK, 110),
            camera("3", CameraFacing.BACK, 30))
        assertEquals(listOf(RearLensChoice("2", "超広角"), RearLensChoice("0", "広角")),
            rearQuickLensChoices(reports, setOf("0", "2", "3")))
    }

    @Test fun missingOrTiedAnglesHideTheSwitch() {
        assertTrue(rearQuickLensChoices(listOf(camera("0", CameraFacing.BACK, 80), camera("2", CameraFacing.BACK)),
            setOf("0", "2")).isEmpty())
        assertTrue(rearQuickLensChoices(listOf(camera("0", CameraFacing.BACK, 80), camera("2", CameraFacing.BACK, 80)),
            setOf("0", "2")).isEmpty())
        // Second rank tied with the third: "広角" is not unique.
        assertTrue(rearQuickLensChoices(listOf(camera("0", CameraFacing.BACK, 110), camera("1", CameraFacing.BACK, 80),
            camera("2", CameraFacing.BACK, 80)), setOf("0", "1", "2")).isEmpty())
    }

    @Test fun lensesCameraXCannotSelectAreExcluded() {
        assertTrue(rearQuickLensChoices(twoRear, setOf("0", "1")).isEmpty())
        assertTrue(rearQuickLensChoices(twoRear, setOf("1", "2")).isEmpty())
        assertTrue(rearQuickLensChoices(twoRear, emptySet()).isEmpty())
    }

    @Test fun frontAndExternalCamerasAreNeverChoices() {
        val reports = listOf(camera("1", CameraFacing.FRONT, 120), camera("4", CameraFacing.EXTERNAL, 130),
            camera("0", CameraFacing.BACK, 80), camera("2", CameraFacing.BACK, 110))
        assertEquals(listOf("2", "0"), rearQuickLensChoices(reports, setOf("0", "1", "2", "4")).map { it.id })
    }

    @Test fun frontOrThirdCameraSelectsNeitherChoice() {
        val choices = rearQuickLensChoices(twoRear, setOf("0", "1", "2"))
        assertEquals(0, rearQuickLensSelection(choices, "2"))
        assertEquals(1, rearQuickLensSelection(choices, "0"))
        assertEquals(-1, rearQuickLensSelection(choices, "1"))
        assertEquals(-1, rearQuickLensSelection(choices, "3"))
        assertEquals(-1, rearQuickLensSelection(choices, null))
    }

    @Test fun visibleOnlyOverTheBareFinder() {
        val choices = rearQuickLensChoices(twoRear, setOf("0", "1", "2"))
        assertTrue(lensSwitchVisible(true, choices, CapturePanel.NONE, dialOpen = false))
        assertFalse(lensSwitchVisible(true, choices, CapturePanel.NONE, dialOpen = true))
        assertFalse(lensSwitchVisible(true, choices, CapturePanel.SETTINGS, dialOpen = false))
        assertFalse(lensSwitchVisible(true, choices, CapturePanel.DIAGNOSTICS, dialOpen = false))
        assertFalse(lensSwitchVisible(false, choices, CapturePanel.NONE, dialOpen = false))
        assertFalse(lensSwitchVisible(true, emptyList(), CapturePanel.NONE, dialOpen = false))
    }

    // --- lensSwitchAvailability ---

    private val ready = LensSwitchAccess(bound = true, busy = false, recordingStage = RecordingStage.IDLE,
        ownsCapture = false, photoStage = PhotoStage.IDLE, photosPending = false, recoveryRequired = false,
        panel = CapturePanel.NONE)

    private fun reason(access: LensSwitchAccess, diagnostics: Boolean = false) =
        lensSwitchAvailability(access, diagnostics).also { assertEquals(it.reason == null, it.enabled) }.reason

    @Test fun readyFinderAllowsSwitching() {
        assertEquals(ControlAvailability(true, null), lensSwitchAvailability(ready, false))
        assertNull(reason(ready.copy(photoStage = PhotoStage.SAVED)))
        assertNull(reason(ready.copy(photoStage = PhotoStage.FAILED)))
    }

    @Test fun everyRecordingStageDisables() {
        for (stage in listOf(RecordingStage.STARTING, RecordingStage.RECORDING, RecordingStage.STOPPING, RecordingStage.FINALIZING)) {
            assertEquals("録画・停止処理中はカメラを切り替えられません", reason(ready.copy(recordingStage = stage)))
        }
        assertEquals("録画・停止処理中はカメラを切り替えられません", reason(ready.copy(recordingBusy = true)))
    }

    @Test fun captureOwnershipAndAutoCaptureDisable() {
        val wait = "撮影・保存・プレビュー復帰の完了を待ってください"
        assertEquals(wait, reason(ready.copy(ownsCapture = true)))
        assertEquals(wait, reason(ready.copy(photoStage = PhotoStage.CAPTURING)))
        assertEquals(wait, reason(ready.copy(photoStage = PhotoStage.SAVING)))
    }

    @Test fun connectionBusyPhotosRecoveryAndPanelDisable() {
        assertEquals("カメラの接続を待ってください", reason(ready.copy(bound = false)))
        assertEquals("カメラの接続を待つか、設定の診断からPreviewを開始してください", reason(ready.copy(bound = false), diagnostics = true))
        assertEquals("設定処理中です・完了を待ってください", reason(ready.copy(busy = true)))
        assertEquals("写真一覧の表示を待ってください", reason(ready.copy(photosPending = true)))
        assertEquals("設定状態が未確認です", reason(ready.copy(recoveryRequired = true)))
        assertEquals("設定状態が未確認です・診断で確認または復旧してください", reason(ready.copy(recoveryRequired = true), diagnostics = true))
        assertEquals("設定・診断を閉じてください", reason(ready.copy(panel = CapturePanel.SETTINGS)))
        assertEquals("設定・診断を閉じてください", reason(ready.copy(panel = CapturePanel.DIAGNOSTICS)))
    }

    @Test fun recordingReasonWinsOverOtherBlocks() {
        assertEquals("録画・停止処理中はカメラを切り替えられません",
            reason(ready.copy(recordingStage = RecordingStage.RECORDING, busy = true, bound = false, ownsCapture = true)))
    }

    // --- LensSwitchPending ---

    private val wide = RearLensChoice("0", "広角")

    @Test fun pendingIsRecordedOnlyWhenABindStarted() {
        assertEquals(LensSwitchPending(5, "超広角", "広角", "0"), lensSwitchStarted(4, 5, busy = true, "超広角", wide))
        assertNull(lensSwitchStarted(4, 4, busy = true, "超広角", wide))
        assertNull(lensSwitchStarted(4, 5, busy = false, "超広角", wide))
    }

    @Test fun pendingClearsOnEpochChangeOrWhenNotBusy() {
        val pending = LensSwitchPending(5, "超広角", "広角", "0")
        assertEquals(pending, pending.current(5, busy = true))
        assertNull(pending.current(6, busy = true))
        assertNull(pending.current(5, busy = false))
        assertNull((null as LensSwitchPending?).current(5, busy = true))
    }

    @Test fun bannerExplainsBeforeAndTargetAndConnectionPhase() {
        val pending = LensSwitchPending(5, "前面", "超広角", "2")
        assertEquals("カメラを切り替えています（前面 → 超広角）。再接続しています。", lensSwitchPendingNotice(pending, bound = false))
        assertEquals("カメラを切り替えています（前面 → 超広角）。接続後の設定を確認しています。", lensSwitchPendingNotice(pending, bound = true))
        val shown = captureMessages(phase = lensSwitchPendingNotice(pending, bound = false)).banner
        assertNotNull(shown)
        assertEquals(CaptureChromeTone.WARNING, shown!!.tone)
        assertTrue(shown.inProgress)
    }

    @Test fun spokenStateCarriesCurrentPendingAndReasonNotOnlyColour() {
        assertEquals("現在", lensSwitchChoiceState(selected = true, pending = false, reason = null))
        assertEquals("適用中", lensSwitchChoiceState(selected = false, pending = true, reason = null))
        assertEquals("適用中。設定処理中です・完了を待ってください",
            lensSwitchChoiceState(selected = false, pending = true, reason = "設定処理中です・完了を待ってください"))
        assertEquals("現在。録画・停止処理中はカメラを切り替えられません",
            lensSwitchChoiceState(selected = true, pending = false, reason = "録画・停止処理中はカメラを切り替えられません"))
        assertEquals("", lensSwitchChoiceState(selected = false, pending = false, reason = null))
        assertEquals("背面レンズ、超広角、ID 2。現在のカメラ 前面", lensSwitchDescription(RearLensChoice("2", "超広角"), "前面"))
    }

    // --- Text room under fontScale (a budget model; real rendering is checked by the synthetic screenshot test) ---

    @Test fun labelRoomFollowsQuarterTurn() {
        val cell = IntSize(64, 48)
        assertEquals(IntSize(56, 44), lensSwitchLabelRoom(cell, 4, 4, horizontal = false))
        assertEquals(IntSize(48, 52), lensSwitchLabelRoom(cell, 4, 4, horizontal = true))
        assertEquals(IntSize(48, 0), lensSwitchLabelRoom(IntSize(2, 48), 4, 4, horizontal = true))
        assertEquals(IntSize(0, 44), lensSwitchLabelRoom(IntSize(6, 48), 4, 4, horizontal = false))
    }

    /** Square CJK glyph model: advance = size, line height ≈ 1.2 × size, both scaled by fontScale. */
    private fun shrunkGlyphDp(label: String, room: IntSize, fontScale: Float): Float {
        val sp = controlValueFontSize(CaptureTextSwitchSpec.LabelSize.value) { candidate ->
            val glyph = candidate * fontScale
            label.length * glyph <= room.width && glyph * 1.2f <= room.height
        }
        return sp * fontScale
    }

    @Test fun fontScaleTwoShrinksUltraWideWithoutDroppingBelowNominalSize() {
        val cell = IntSize(LensSwitchSpec.SegmentWidth.value.toInt(), LensSwitchSpec.Height.value.toInt())
        val underline = (CaptureTextSwitchSpec.UnderlineHeight + CaptureTextSwitchSpec.UnderlineGap).value.toInt()
        val inset = LensSwitchSpec.LabelInset.value.toInt()
        val portrait = lensSwitchLabelRoom(cell, underline, inset, horizontal = false)
        val landscape = lensSwitchLabelRoom(cell, underline, inset, horizontal = true)
        // fontScale 1.0 keeps the 15sp label in both orientations.
        assertEquals(15f, shrunkGlyphDp("超広角", portrait, 1f), .01f)
        assertEquals(15f, shrunkGlyphDp("超広角", landscape, 1f), .01f)
        for (scale in listOf(1f, 1.3f, 2f)) for (room in listOf(portrait, landscape)) for (label in listOf("超広角", "広角")) {
            val glyph = shrunkGlyphDp(label, room, scale)
            assertTrue("$label $scale $room", label.length * glyph <= room.width + .01f && glyph * 1.2f <= room.height + .01f)
            assertTrue("$label $scale $room shrank to $glyph", glyph >= 15f - .01f)
        }
        // Landscape at 2.0 is the tightest case: three glyphs across the 48dp segment height.
        assertEquals(16f, shrunkGlyphDp("超広角", landscape, 2f), .05f)
        // Portrait at 2.0: three glyphs across the 56dp left after the boundary insets.
        assertEquals(56f / 3f, shrunkGlyphDp("超広角", portrait, 2f), .05f)
    }
}
