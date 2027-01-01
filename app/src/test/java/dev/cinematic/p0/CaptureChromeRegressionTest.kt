package dev.cinematic.p0

import androidx.camera.video.AudioStats
import org.junit.Assert.*
import org.junit.Test

class CaptureChromeRegressionTest {
    @Test fun retainedActiveAudioDoesNotClaimRecordingAfterFinalize() {
        val input = CaptureChromeInput(CaptureMode.CINE, audioWanted = true, audioState = AudioStats.AUDIO_STATE_ACTIVE)
        for (stage in listOf(RecordingStage.IDLE, RecordingStage.STARTING, RecordingStage.STOPPING, RecordingStage.FINALIZING)) {
            val audio = captureStatusChips(input.copy(recordingStage = stage)).first { it.id == "audio" }
            assertFalse(audio.text.contains("収録中"))
        }
        assertTrue(captureStatusChips(input.copy(recordingStage = RecordingStage.RECORDING)).first { it.id == "audio" }.text.contains("収録中"))
    }

    @Test fun preparationAndActualCaptureFailureRemainDistinctAfterRealPreviewRestoration() {
        val capture = ManualExposure(100, 1_000_000_000)
        val preview = ManualExposure(1000, 100_000_000)
        val target = StillExposureTarget(3, 1,
            SimulationPlan(capture, preview, SimulationStage.LONGER_PREVIEW, 33_333_333, 0.0),
            ControlSnapshot(capture), null)
        fun receipt(pair: ManualExposure, sequence: Long, at: Long, phase: ControlPhase = ControlPhase.ACCEPTED) =
            ControlReceipt(3, sequence, phase, ControlSnapshot(pair),
                if (phase == ControlPhase.ACCEPTED) ControlSnapshot(pair) else null,
                if (phase == ControlPhase.ACCEPTED) at else null)
        fun frame(number: Long, time: Long) = SimulationFrame(3, number, time, SimulationIntent.PREVIEW,
            SensorValues(preview.iso, preview.exposureNs, 0), SensorValues(990, 99_000_000, 0),
            100_000_000, time, null, null)
        val ready = StillExposureState(target).previewReceipt(1, receipt(preview, 1, 10)).observe(frame(1, 11))
        assertTrue(ready.canCapture)
        val aborted = ready.beginCapture().captureReceipt(receipt(capture, 2, 12, ControlPhase.UNKNOWN)).preparationAborted("API timeout")
        val shotFailed = ready.beginCapture().captureReceipt(receipt(capture, 2, 12)).singleStarted().filesFinished(false)
        for ((state, expected) in listOf(aborted to "撮影未開始", shotFailed to "撮影/保存失敗")) {
            val restored = state.previewReceipt(1, receipt(preview, 3, 20)).observe(frame(2, 21))
            assertTrue(restored.canCapture)
            assertFalse(restored.singleIssued) // Transient ownership alone cannot classify failure history.
            val input = CaptureChromeInput(CaptureMode.STILL, bound = true, captureReady = true,
                photoStage = PhotoStage.FAILED, stillPhase = restored.phase,
                stillFilesTerminal = restored.filesTerminal, stillFilesSaved = restored.filesSaved,
                stillCapturePhase = restored.captureReceipt.phase)
            assertEquals(expected, captureShutterModel(input).caption)
            assertFalse(captureStatusChips(input).any { it.id == "save" || it.id == "failure" })
        }
    }

    @Test fun stillSavingKeepsTheNewWhiteShapeAndDoesNotBecomeInteractive() {
        val input = CaptureChromeInput(CaptureMode.STILL, bound = true, photoStage = PhotoStage.SAVING,
            ownsStill = true, stillPhase = StillExposurePhase.CAPTURING)
        val shown = captureShutterModel(input)
        assertEquals(58, shown.innerDp)
        assertEquals(ShutterColor.CONTROL, shown.inner)
        assertFalse(shown.enabled)
        assertEquals("保存中", shown.caption)
    }

    @Test fun activeOperationPrecedesScrollableConfigurationAndUnknownExposureIsNotAuto() {
        val chips = captureStatusChips(CaptureChromeInput(CaptureMode.CINE, recordingStage = RecordingStage.RECORDING))
        assertEquals("operation", chips[1].id)
        assertEquals("—", chips.first { it.id == "exposure" }.text)
    }
    @Test fun autoEditorKeepsItsStartingChoiceAcrossLiveObservations() {
        val initial = ManualExposure(100, 10_000_000)
        val next = ManualExposure(400, 20_000_000)
        val seed = captureAutoRulerSeed(null, initial)
        assertEquals(initial, captureAutoRulerSeed(seed, next))
        assertEquals(initial, captureAutoRulerSeed(seed, null))
        // A new editor/session starts without the previous session's seed.
        assertNull(captureAutoRulerSeed(null, null))
        assertEquals(next, captureAutoRulerSeed(null, next))
    }

    @Test fun autoCurrentChoiceCanEnterManualButManualDuplicateIsIgnored() {
        val received = mutableListOf<Int>()
        assertNull(dispatchControlScaleSelection(5, 2, 2, true, { true }) { received.add(it) })
        assertEquals(2, dispatchControlScaleSelection(5, 2, 2, true, { true }, allowCurrent = true) { received.add(it) })
        assertNull(dispatchControlScaleSelection(5, 2, 2, true, { false }, allowCurrent = true) { received.add(it) })
        assertEquals(listOf(2), received)
    }

    @Test fun exposureLineKeepsFourValuesInFixedOrderAndInfoRowTakesFocusAndLook() {
        // PR-H4: the order is fixed at every orientation; landscape reads it reversed (WB, EV, ISO, SS from the top).
        assertEquals(listOf(CaptureKey.SHUTTER, CaptureKey.ISO, CaptureKey.EV, CaptureKey.WB), captureExposureLineKeys())
        assertEquals(listOf(CaptureKey.FOCUS, CaptureKey.LOOK), captureInfoRowKeys())
        assertEquals(CaptureKey.entries.toSet(), (captureExposureLineKeys() + captureInfoRowKeys()).toSet())
        assertEquals(6, (captureExposureLineKeys() + captureInfoRowKeys()).size)
        assertEquals(listOf("SS", "ISO", "EV", "WB"), captureExposureLineKeys().map(::captureKeyVisualLabel))
        assertEquals("SHUTTER", CaptureKey.SHUTTER.name)
    }

    @Test fun exposureLineDimensionsMatchTheInstructions() {
        assertEquals(64f, ExposureLineSpec.Height.value, 0f)
        assertTrue(ExposureLineSpec.ValueSize.value in 30f..32f)
        assertEquals(14f, ExposureLineSpec.InfoTextSize.value, 0f)
        assertEquals(48f, ExposureLineSpec.InfoTarget.value, 0f)
        assertEquals(129f, ArcDialSpec.Height.value, 0f)
        assertEquals(36f, ArcDialSpec.HeadingHeight.value, 0f)
        assertEquals(44f, ArcDialSpec.HeadingTarget.value, 0f)
        assertEquals(85f, ArcDialSpec.FaceHeight.value, 0f)
        assertEquals(ArcDialSpec.Height, ArcDialSpec.HeadingTarget + ArcDialSpec.FaceHeight)
        assertEquals(11, ArcDialSpec.Labels.WhiteBalance.detentDegrees)
        assertEquals(1, ArcDialSpec.Labels.WhiteBalance.neighbors)
        assertTrue(ArcDialSpec.GridUnderlineWidth <= ArcDialSpec.GridRowHeight - ArcDialSpec.GridCellPadding * 2)
    }

    @Test fun arcDialGridCellRoomSwapsAxesAndReservesPaddingAndUnderlineSpace() {
        val cell = androidx.compose.ui.unit.IntSize(82, 50)
        assertEquals(
            androidx.compose.ui.unit.IntSize(74, 46),
            arcDialGridCellRoom(cell, horizontal = false, sidePaddingPx = 8, underlineSpacePx = 4),
        )
        assertEquals(
            androidx.compose.ui.unit.IntSize(42, 78),
            arcDialGridCellRoom(cell, horizontal = true, sidePaddingPx = 8, underlineSpacePx = 4),
        )
        assertEquals(
            androidx.compose.ui.unit.IntSize(0, 0),
            arcDialGridCellRoom(androidx.compose.ui.unit.IntSize(2, 2), horizontal = true, sidePaddingPx = 8, underlineSpacePx = 4),
        )
    }

    @Test fun arcDialFaceHeightProvidesUnifiedRotatedLabelBudget() {
        val centerY = (ArcDialSpec.Radius - ArcDialSpec.ValueRadius).value
        assertEquals(48f, centerY, 0f)
        assertEquals(70, arcDialRotatedLabelHeightPx(ArcDialSpec.FaceHeight.value.toInt(), centerY))
    }

    @Test fun exposureLineValueKeeps32spAtDefaultScaleAndShrinksToFitHeightWhenEnlarged() {
        // Line heights follow sp, so a linear model at 1px/dp is enough to check the budget arithmetic.
        val cell = ExposureLineSpec.Height.value.toInt()
        val fixed = (ExposureLineSpec.LabelGap.value + ExposureLineSpec.UnderlineGap.value +
            ExposureLineSpec.UnderlineHeight.value).toInt()
        fun valueSp(fontScale: Float, roomHeight: Int): Float {
            val label = (ExposureLineSpec.LabelLine.value * fontScale).toInt()
            val budget = exposureLineValueHeightBudget(roomHeight, label, fixed)
            return controlValueFontSize(ExposureLineSpec.ValueSize.value) { size -> size * fontScale <= budget }
        }
        assertEquals(32f, valueSp(1f, cell), 0f)
        assertEquals(32f, valueSp(1f, 100), 0f)
        val enlarged = valueSp(2f, cell)
        assertTrue(enlarged < 32f)
        val stack = ExposureLineSpec.LabelLine.value * 2f + fixed + enlarged * 2f
        assertTrue("stack $stack must fit in $cell", stack <= cell)
        assertEquals(0, exposureLineValueHeightBudget(10, 14, 6))
    }

    @Test fun informationRowKeepsFocusModeAndApproximationVisible() {
        assertEquals("AF", captureInfoFocusText(SensorControlValue("AF", modeTag = "AF")))
        assertEquals("AF 近似 1.2", captureInfoFocusText(SensorControlValue("1.2", "LU", "AF 近似")))
        assertEquals("AF 待機", captureInfoFocusText(SensorControlValue("?", modeTag = "AF 待機")))
        assertEquals("MF ∞", captureInfoFocusText(SensorControlValue("∞", modeTag = "MF")))
        assertEquals("FOCUS —", captureInfoFocusText(SensorControlValue("—", stateTag = "不明")))
    }

    @Test fun focusInfoWidthSamplesCoverFixedTagsInfinityAndAllStops() {
        val maximum = 9.97f
        val samples = captureInfoFocusWidthSamples(maximum)
        val expectedFixed = listOf("AF", "AF 待機", "AF 候補なし", "FOCUS", "FOCUS —")
        for (fixed in expectedFixed) assertTrue("missing $fixed", fixed in samples)
        assertTrue("AF 近似 ∞" in samples)
        assertTrue("MF ∞" in samples)
        assertTrue("AF 近似 9.97" in samples)
        assertTrue("MF 9.97" in samples)
        for (label in focusDialLabels(focusControlOptions(maximum, null))) {
            assertTrue("missing AF 近似 $label", "AF 近似 $label" in samples)
            assertTrue("missing MF $label", "MF $label" in samples)
        }
        val afBase = SensorControlValue("AF", modeTag = "AF")
        for (observed in listOf(null, 0f, 4.98f, maximum)) {
            val rendered = captureInfoFocusText(focusAutoPresentation(afBase, observed, maximum))
            assertTrue("rendered '$rendered' must be in samples", rendered in samples)
        }
        for (invalid in listOf(null, 0f, -1f, Float.NaN)) {
            assertEquals(expectedFixed, captureInfoFocusWidthSamples(invalid))
        }
    }

    @Test fun exposureLineValueColorDimsWhenAnotherDialIsOpenAndKeepsExistingRulesOtherwise() {
        for (affected in listOf(false, true)) {
            for (tone in SensorControlTone.entries) {
                val feedback = ExposureKeyFeedback(affected, tone = tone)
                for (freshness in ExposureValueFreshness.entries) {
                    for (source in ExposureValueSource.entries) {
                        val shown = ExposureValuePresentation("100", "", "", freshness, source)
                        assertEquals(CaptureDesign.Dim, exposureLineValueColor(true, feedback, shown))
                        val expectedWhenClosed = when {
                            affected -> sensorControlColor(tone)
                            freshness != ExposureValueFreshness.FRESH -> CaptureDesign.Dim
                            source == ExposureValueSource.PREVIEW_ACTUAL -> CaptureDesign.Muted
                            else -> CaptureDesign.Text
                        }
                        assertEquals(expectedWhenClosed, exposureLineValueColor(false, feedback, shown))
                    }
                }
            }
        }
    }

    @Test fun exposureLineDescriptionKeepsTheKeyAccessibilityFormat() {
        assertEquals("ISO 100  AUTO", exposureLineDescription("ISO", "100 ", "AUTO", "", true, null))
        assertEquals("EV +0.3   最新の指定 受付済 無効: 撮影中", exposureLineDescription("EV", "+0.3 ", "", "最新の指定 受付済", false, "撮影中"))
        assertEquals("ISO 近似実測", exposureLineLabelText("ISO", "近似実測"))
        assertEquals("WB", exposureLineLabelText("WB", ""))
    }
    @Test fun modeSwitchAccessibilityReportsCurrentMode() {
        assertEquals("STILL", captureModeSwitchState(CaptureMode.STILL))
        assertEquals("CINE", captureModeSwitchState(CaptureMode.CINE))
    }

    @Test fun shutterAccessibilityRetainsSecondsForFractionAndLongExposure() {
        assertEquals("1/125 秒", captureShutterDescription("1/125"))
        assertEquals("1 秒", captureShutterDescription("1"))
        assertEquals("30 秒", captureShutterDescription("30"))
    }

    @Test fun switchLabelRoomTracksQuarterTurnAndNarrowSegments() {
        val segment = androidx.compose.ui.unit.IntSize(42, 80)
        assertEquals(segment, captureModeLabelRoom(segment, false))
        assertEquals(androidx.compose.ui.unit.IntSize(80, 42), captureModeLabelRoom(segment, true))
        assertEquals(androidx.compose.ui.unit.IntSize(48, 20),
            captureModeLabelRoom(androidx.compose.ui.unit.IntSize(20, 48), true))
    }

    @Test fun rulerTitlesUseTheSameCompactPolicyAndKeepFreshnessWarning() {
        for (key in listOf(CaptureKey.ISO, CaptureKey.SHUTTER, CaptureKey.EV, CaptureKey.FOCUS, CaptureKey.WB)) {
            val label = captureKeyVisualLabel(key)
            assertEquals("", captureRulerTitle(label, false))
            assertEquals("$label 待機", captureRulerTitle(label, true))
            assertEquals(label, captureRulerDescription(label, false))
            assertEquals("$label AUTO実測待ち、選択一時停止", captureRulerDescription(label, true))
        }
        assertEquals("SS 待機", captureRulerTitle(captureKeyVisualLabel(CaptureKey.SHUTTER), true))
    }
}
