package dev.cinematic.p0

import org.junit.Assert.*
import org.junit.Test

class CaptureFeedbackTest {
    private val ready = CaptureAccess(true, false, false, false, true, false, false, evSupported = true, focusSupported = true)

    @Test fun backendGuardDoesNotAdoptThePreviousAcceptanceOrDiscardTheDraft() {
        val editor = CaptureEditor(epoch = 2).select(CaptureKey.FOCUS).copy(focus = "1.5")
        val history = ControlReceipt(epoch = 2, sequence = 7, phase = ControlPhase.ACCEPTED)
        val unchanged = beginEditorReceipt(editor, history, history)
        assertEquals(editor, unchanged.editor)
        assertNull(unchanged.editor.submitting)
        assertFalse(unchanged.notice!!.text.contains("受付完了"))
        assertEquals(editor, beginEditorReceipt(editor, history, history.copy(epoch = 3, sequence = 8)).editor)
    }

    @Test fun onlyANewSameSessionReceiptCanStartAndImmediatelyCompleteSubmission() {
        val editor = CaptureEditor(epoch = 2).select(CaptureKey.FOCUS).copy(focus = "1.5")
        val history = ControlReceipt(epoch = 2, sequence = 7, phase = ControlPhase.ACCEPTED)
        for ((hasDiagnostics, expected) in listOf(true to "設定を受け付けました。実測値は診断で確認できます。",
            false to "設定を受け付けました。")) {
            val result = beginEditorReceipt(editor, history, history.copy(sequence = 8), hasDiagnostics)
            assertNull(result.editor.focus)
            assertNull(result.editor.submitting)
            assertNotNull(result.notice)
            assertEquals(expected, result.notice!!.text)
            assertEquals(CaptureChromeTone.ACCEPTED, result.notice.tone)
        }
        assertEquals(beginEditorReceipt(editor, history, history.copy(sequence = 8), CAPTURE_DIAGNOSTICS_AVAILABLE),
            beginEditorReceipt(editor, history, history.copy(sequence = 8)))
    }

    @Test fun mfAcceptanceAnnouncesCompletionOnceWithoutClaimingMeasurement() {
        val editor = CaptureEditor(epoch = 2).select(CaptureKey.FOCUS).copy(focus = "1").sent(7)
        val receipt = ControlReceipt(epoch = 2, sequence = 7, phase = ControlPhase.ACCEPTED)
        for ((hasDiagnostics, expected) in listOf(true to "設定を受け付けました。実測値は診断で確認できます。",
            false to "設定を受け付けました。")) {
            val completed = completeEditorReceipt(editor, receipt, hasDiagnostics)
            assertNotNull(completed.notice)
            assertEquals(expected, completed.notice!!.text)
            assertEquals(CaptureChromeTone.ACCEPTED, completed.notice.tone)
            assertNull(completed.editor.submitting)
            assertNull(completed.editor.note)
            assertNull(completeEditorReceipt(completed.editor, receipt, hasDiagnostics).notice)
        }
    }

    @Test fun pendingAndStaleReceiptsCannotAnnounceMfCompletion() {
        val editor = CaptureEditor(epoch = 2).select(CaptureKey.FOCUS).sent(7)
        for (receipt in listOf(ControlReceipt(epoch = 2, sequence = 7, phase = ControlPhase.PENDING),
            ControlReceipt(epoch = 1, sequence = 7, phase = ControlPhase.ACCEPTED),
            ControlReceipt(epoch = 2, sequence = 6, phase = ControlPhase.ACCEPTED))) {
            assertNull(completeEditorReceipt(editor, receipt).notice)
            assertNotNull(completeEditorReceipt(editor, receipt).editor.submitting)
        }
    }

    @Test fun recordingFailureHasFailureToneWithoutAnotherProbeFailure() {
        assertEquals(CaptureChromeTone.FAILURE, captureMessages(recordingFailed = true).banner!!.tone)
    }

    @Test fun failureNowPrecedesWarningPerMessageContract() {
        val result = captureMessages(thermalWarning = true, captureFailed = true)
        assertEquals("capture.failure", result.banner!!.fact)
        assertEquals(CaptureChromeTone.FAILURE, result.banner.tone)
        assertEquals(ScreenMessages(), captureMessages())
    }

    @Test fun pendingLiveInputsRemainAvailableButCaptureRecordingAndUnknownDoNot() {
        val pending = ready.copy(busy = true, ready = false, exposurePending = true)
        assertTrue(controlAvailability(CaptureKey.SHUTTER, pending).enabled)
        assertFalse(controlAvailability(CaptureKey.WB, pending).enabled)
        val live = pending.copy(liveSelectable = true)
        for (key in listOf(CaptureKey.EV, CaptureKey.WB, CaptureKey.FOCUS)) {
            assertTrue(controlAvailability(key, live).enabled)
            assertFalse(controlAvailability(key, live.copy(ownsCapture = true)).enabled)
            assertFalse(controlAvailability(key, live.copy(recording = true)).enabled)
            assertFalse(controlAvailability(key, live.copy(bound = false)).enabled)
            assertFalse(controlAvailability(key, live.copy(busy = false, liveSelectable = false)).enabled)
        }
        assertFalse(controlAvailability(CaptureKey.ISO, live.copy(exposureSelectable = false)).enabled)
        assertFalse(controlAvailability(CaptureKey.ISO, pending.copy(ownsCapture = true)).enabled)
        assertFalse(controlAvailability(CaptureKey.ISO, pending.copy(recording = true)).enabled)
    }

    @Test fun finderLookCyclesBetweenTwoMatchingLabelsAndEffects() {
        assertEquals(2, FinderLook.entries.size)
        val supported = ready.copy(finderLookSupported = true)
        assertTrue(controlAvailability(CaptureKey.LOOK, supported).enabled)
        assertFalse(controlAvailability(CaptureKey.LOOK, supported.copy(recording = true)).enabled)
        val plain = FinderLook.STAGE_CLEAR.toggle()
        assertEquals("LOOK STD 素表示", plain.text)
        assertEquals("LOOK、素表示、色処理なし", plain.description)
        assertEquals(0f, plain.strength, 0f)
        val stage = plain.toggle()
        assertEquals(FinderLook.STAGE_CLEAR, stage)
        assertEquals("LOOK SC 近似", stage.text)
        assertEquals("LOOK、Stage Clear 近似、強さ0.25", stage.description)
        assertEquals(0.25f, stage.strength, 0f)
    }

    @Test fun finderZebraCyclesBetweenOffAndOnAndFollowsAvailabilityRules() {
        assertEquals(2, FinderZebra.entries.size)
        assertEquals("ZEBRA OFF", FinderZebra.OFF.text)
        assertEquals("ゼブラ、オフ、白飛び警告なし", FinderZebra.OFF.description)
        assertFalse(FinderZebra.OFF.enabled)
        val on = FinderZebra.OFF.toggle()
        assertEquals(FinderZebra.ON, on)
        assertEquals("ZEBRA ON", on.text)
        assertEquals("ゼブラ、オン、白飛び警告表示", on.description)
        assertTrue(on.enabled)
        assertEquals(FinderZebra.OFF, on.toggle())

        val supported = ready.copy(finderZebraSupported = true)
        assertTrue(finderZebraAvailability(supported).enabled)
        assertNull(finderZebraAvailability(supported).reason)
        assertTrue(finderZebraAvailability(supported.copy(busy = true, ready = false, liveSelectable = true)).enabled)
        for (blocked in listOf(
            ready,
            supported.copy(recording = true),
            supported.copy(ownsCapture = true),
            supported.copy(bound = false),
            supported.copy(busy = true),
            supported.copy(ready = false),
        )) {
            val withDiagnostics = finderZebraAvailability(blocked, hasDiagnostics = true)
            val withoutDiagnostics = finderZebraAvailability(blocked, hasDiagnostics = false)
            assertFalse(withDiagnostics.enabled)
            assertFalse(withoutDiagnostics.enabled)
            assertFalse(withDiagnostics.reason.isNullOrBlank())
            assertFalse(withoutDiagnostics.reason.isNullOrBlank())
            assertFalse(withoutDiagnostics.reason!!.contains("診断"))
        }
    }

    @Test fun unsupportedAndUnavailableControlsCarryAnExplicitReason() {
        for ((key, state) in listOf(CaptureKey.EV to ready.copy(manualExposure = true),
            CaptureKey.FOCUS to ready.copy(focusSupported = false), CaptureKey.ISO to ready.copy(bound = false),
            CaptureKey.LOOK to ready, CaptureKey.ISO to ready.copy(manualBlockReason = "MANUAL_SENSORなし"))) {
            val value = controlAvailability(key, state)
            assertFalse(value.enabled)
            assertFalse(value.reason.isNullOrBlank())
        }
    }

    @Test fun unavailableReasonsMentionDiagnosticsOnlyWhenDiagnosticsExist() {
        val cases = listOf(
            Triple(CaptureKey.ISO, ready.copy(bound = false),
                "カメラの接続を待つか、設定の診断からPreviewを開始してください" to "カメラの接続を待ってください"),
            Triple(CaptureKey.ISO, ready.copy(exposureSelectable = false),
                "設定状態が未確認です・診断で確認または復旧してください" to "設定状態が未確認です"),
            Triple(CaptureKey.WB, ready.copy(ready = false),
                "設定状態が未確認です・診断で確認または復旧してください" to "設定状態が未確認です"),
        )
        for ((key, state, texts) in cases) {
            val withDiagnostics = controlAvailability(key, state, hasDiagnostics = true)
            val withoutDiagnostics = controlAvailability(key, state, hasDiagnostics = false)
            assertFalse(withDiagnostics.enabled)
            assertFalse(withoutDiagnostics.enabled)
            assertEquals(texts.first, withDiagnostics.reason)
            assertEquals(texts.second, withoutDiagnostics.reason)
            assertFalse(withoutDiagnostics.reason!!.contains("診断"))
            assertEquals(controlAvailability(key, state, CAPTURE_DIAGNOSTICS_AVAILABLE), controlAvailability(key, state))
        }
        // Availability itself never depends on the diagnostics gate; only the wording does.
        for (key in CaptureKey.entries) for (state in listOf(ready, ready.copy(bound = false), ready.copy(ready = false),
            ready.copy(exposureSelectable = false), ready.copy(busy = true), ready.copy(recording = true)))
            assertEquals(controlAvailability(key, state, true).enabled, controlAvailability(key, state, false).enabled)
    }

    @Test fun diagnosticHistoryAndUnknownMeasurementNeverBecomeTheNewRequest() {
        val old = ControlSnapshot(ManualExposure(100, 8_000_000))
        val requested = ControlSnapshot(ManualExposure(800, 1_000_000_000))
        val receipt = ControlReceipt(epoch = 2, phase = ControlPhase.PENDING, requested = requested, accepted = old)
        val table = controlDiagnosticTable(receipt, null, 2)
        val iso = table.rows.first { it.label == "ISO" }
        assertEquals("800", iso.requested)
        assertEquals("100", iso.acceptedHistory)
        assertEquals("—", iso.observed)
        assertFalse(table.corresponds)
    }

    @Test fun diagnosticRowsExcludeOldEpochReceiptsAndFrames() {
        val receipt = ControlReceipt(epoch = 1, requested = ControlSnapshot(ManualExposure(100, 8_000_000)))
        val sample = CaptureSample(1, 5, 10, SensorValues(iso = 100), SensorValues(iso = 90))
        val table = controlDiagnosticTable(receipt, sample, 2)
        assertFalse(table.sampleCurrent)
        assertFalse(table.receiptCurrent)
        assertTrue(table.rows.all { it.requested == "—" && it.acceptedHistory == "—" && it.observed == "—" })
    }

    @Test fun stillCaptureMetadataCannotMasqueradeAsTheCurrentPreviewMeasurement() {
        val sample = CaptureSample(2, 6, 11, SensorValues(iso = 200), SensorValues(iso = 190),
            intent = CaptureSampleIntent.STILL_CAPTURE)
        val receipt = ControlReceipt(epoch = 2)
        assertFalse(controlDiagnosticTable(receipt, sample, 2).sampleCurrent)
        assertTrue(controlDiagnosticTable(receipt, sample.copy(intent = CaptureSampleIntent.VIDEO_RECORD), 2).sampleCurrent)
    }
}
