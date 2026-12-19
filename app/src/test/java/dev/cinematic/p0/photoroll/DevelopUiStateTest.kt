package dev.cinematic.p0.photoroll

import dev.cinematic.p0.CaptureChromeTone
import dev.cinematic.p0.MessageSlot
import dev.cinematic.p0.ScreenMessages
import dev.cinematic.p0.UiMessage
import dev.cinematic.p0.photoedit.PhotoEditParameter
import dev.cinematic.p0.photoedit.PhotoEditValues
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.OriginalGrant
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DevelopUiStateTest {
    private val original = SharedOriginalReference(
        uri = "content://example.test/dng/1",
        fingerprint = OriginalFingerprint(1024L, "a".repeat(64)),
        grant = OriginalGrant.USER_SELECTED,
    )

    private fun displayedEditor(values: PhotoEditValues = PhotoEditValues(.5, 0.0, 0.0)): DevelopStrengthEditor {
        val bound = checkNotNull(DevelopStrengthEditor.empty(values).bind(original))
        return bound.shown(bound.ticket, values)
    }

    @Test fun chromeStateTransitionsPreserveUnrelatedFields() {
        val initial = DevelopChromeState()
        assertFalse(initial.showInfo)
        assertEquals(PhotoEditParameter.STRENGTH, initial.selectedParameter)
        assertFalse(initial.comparing)

        val opened = initial.toggleInfo()
        assertTrue(opened.showInfo)
        assertSame(initial, initial.dismissInfo())
        assertFalse(opened.dismissInfo().showInfo)

        val warmth = opened.selectParameter(PhotoEditParameter.TEMPERATURE)
        assertEquals(PhotoEditParameter.TEMPERATURE, warmth.selectedParameter)
        assertTrue(warmth.showInfo)
        assertSame(warmth, warmth.selectParameter(PhotoEditParameter.TEMPERATURE))

        val comparing = warmth.setComparing(true)
        assertTrue(comparing.comparing)
        assertSame(comparing, comparing.setComparing(true))
        val cleared = comparing.clearComparing()
        assertFalse(cleared.comparing)
        assertEquals(PhotoEditParameter.TEMPERATURE, cleared.selectedParameter)
        assertTrue(cleared.showInfo)
        assertSame(cleared, cleared.clearComparing())
    }

    @Test fun effectiveComparingTurnsOffSynchronouslyWhenScopeTokenDiffers() {
        val editor = displayedEditor()
        val state = DevelopScreenState(
            name = "sample.dng",
            mode = PhotoRollPreviewMode.MANUAL_DEVELOP,
            editor = editor,
            phase = PhotoRollPhase.DISPLAYED,
            foreground = true,
            preview = DevelopPreviewUiState(gpuReady = true, gpuPresentedValues = editor.displayedValues),
            chrome = DevelopChromeState(comparing = true),
            comparingScopeMatches = true,
        )
        assertTrue(state.effectiveComparing)
        assertFalse(state.copy(comparingScopeMatches = false).effectiveComparing)
        assertFalse(state.copy(chrome = DevelopChromeState(comparing = false), comparingScopeMatches = true).effectiveComparing)
    }

    @Test fun compareEnabledRequiresForegroundDisplayedAndGpuReady() {
        val editor = displayedEditor()
        val base = DevelopScreenState(
            name = "sample.dng",
            mode = PhotoRollPreviewMode.MANUAL_DEVELOP,
            editor = editor,
            phase = PhotoRollPhase.DISPLAYED,
            foreground = true,
            preview = DevelopPreviewUiState(gpuReady = true, gpuPresentedValues = editor.displayedValues),
        )
        assertTrue(base.compareEnabled)
        assertFalse(base.copy(foreground = false).compareEnabled)
        assertFalse(base.copy(phase = PhotoRollPhase.CHECKING).compareEnabled)
        assertFalse(base.copy(phase = PhotoRollPhase.PAUSED).compareEnabled)
        assertFalse(base.copy(phase = PhotoRollPhase.BLOCKED).compareEnabled)
        assertFalse(base.copy(preview = base.preview.copy(gpuReady = false)).compareEnabled)
    }

    @Test fun requestedValuesAndSelectedEditingParameterFollowActiveSession() {
        val baseValues = PhotoEditValues(.5, 0.0, 0.0)
        val idle = displayedEditor(baseValues)
        val idleState = DevelopScreenState(
            name = "sample.dng",
            mode = PhotoRollPreviewMode.MANUAL_DEVELOP,
            editor = idle,
            phase = PhotoRollPhase.DISPLAYED,
            foreground = true,
            chrome = DevelopChromeState(selectedParameter = PhotoEditParameter.BRIGHTNESS),
        )
        assertEquals(baseValues, idleState.requestedValues)
        assertNull(idleState.selectedEditingParameter)

        val editing = idle.begin(.01, adjustments = true)
        val token = checkNotNull(editing.session).inputToken
        val drafted = editing.change(token, PhotoEditParameter.BRIGHTNESS, 0.5)
        val editingState = idleState.copy(editor = drafted)
        assertEquals(PhotoEditValues(.5, 0.0, 0.5), editingState.requestedValues)
        assertEquals(PhotoEditParameter.BRIGHTNESS, editingState.selectedEditingParameter)
    }

    @Test fun captionUpdatingIgnoresPausedBlockedAndNoSessionStates() {
        val requested = PhotoEditValues(.7, 0.0, 0.0)
        val presented = PhotoEditValues(.5, 0.0, 0.0)
        assertTrue(developCaptionUpdating(true, PhotoRollPhase.DISPLAYED, presented, requested))
        assertTrue(developCaptionUpdating(true, PhotoRollPhase.CHECKING, null, requested))
        assertFalse(developCaptionUpdating(true, PhotoRollPhase.DISPLAYED, requested, requested))
        assertFalse(developCaptionUpdating(false, PhotoRollPhase.DISPLAYED, presented, requested))
        assertFalse(developCaptionUpdating(true, PhotoRollPhase.PAUSED, presented, requested))
        assertFalse(developCaptionUpdating(true, PhotoRollPhase.BLOCKED, presented, requested))
    }

    @Test fun saveLabelAndTonePreferProductPresentationAndFallbackMatchesLegacyRules() {
        val editor = displayedEditor()
        val productPresentation = DevelopSavePresentation(
            label = "未保存",
            tone = CaptureChromeTone.READY,
            icon = "↓",
            description = "JPEGを保存",
            actionLabel = "保存",
        )
        val withPresentation = DevelopScreenState(
            name = "sample.dng",
            mode = PhotoRollPreviewMode.MANUAL_DEVELOP,
            editor = editor,
            phase = PhotoRollPhase.DISPLAYED,
            foreground = true,
            save = DevelopSaveUiState(
                savePhase = PhotoRollSavePhase.HOLD,
                savePending = true,
                saveEnabled = false,
                presentation = productPresentation,
            ),
        )
        assertEquals("未保存", withPresentation.saveLabel)
        assertEquals(CaptureChromeTone.READY, withPresentation.saveTone)

        val fallbackBase = withPresentation.copy(save = DevelopSaveUiState())
        assertEquals("保存準備未確認", fallbackBase.saveLabel)
        assertEquals(CaptureChromeTone.DISABLED, fallbackBase.saveTone)
        assertEquals(
            CaptureChromeTone.READY,
            fallbackBase.copy(save = DevelopSaveUiState(savePhase = PhotoRollSavePhase.READY, saveEnabled = true)).saveTone,
        )
        assertEquals(
            CaptureChromeTone.WARNING,
            fallbackBase.copy(save = DevelopSaveUiState(savePhase = PhotoRollSavePhase.READY, savePending = true)).saveTone,
        )
        assertEquals(
            CaptureChromeTone.WARNING,
            fallbackBase.copy(save = DevelopSaveUiState(savePhase = PhotoRollSavePhase.SAVING)).saveTone,
        )
        assertEquals(
            CaptureChromeTone.ACCEPTED,
            fallbackBase.copy(save = DevelopSaveUiState(savePhase = PhotoRollSavePhase.PUBLISHED)).saveTone,
        )
        for (failurePhase in listOf(
            PhotoRollSavePhase.UNCONFIRMED,
            PhotoRollSavePhase.GPU_FAILED,
            PhotoRollSavePhase.CANCELLED,
            PhotoRollSavePhase.HOLD,
        )) {
            assertEquals(
                failurePhase.name,
                CaptureChromeTone.FAILURE,
                fallbackBase.copy(save = DevelopSaveUiState(savePhase = failurePhase, saveEnabled = true)).saveTone,
            )
        }
    }

    @Test fun problemInEmptyViewportRequiresCenterProblemAndNoGpuSession() {
        val editor = displayedEditor()
        val problem = UiMessage(
            MessageSlot.PROBLEM,
            CaptureChromeTone.FAILURE,
            "画像を表示できません。再試行してください。",
            "develop.failure",
            title = "画像を表示できません",
        )
        val center = UiMessage(MessageSlot.CENTER, CaptureChromeTone.NORMAL, "準備中", "preview.preparing")
        val withProblem = DevelopScreenState(
            name = "sample.dng",
            mode = PhotoRollPreviewMode.MANUAL_DEVELOP,
            editor = editor,
            phase = PhotoRollPhase.BLOCKED,
            foreground = true,
            messages = DevelopMessagesUiState(productMessages = ScreenMessages(center = problem)),
        )
        assertTrue(withProblem.problemInEmptyViewport)
        assertFalse(withProblem.copy(messages = DevelopMessagesUiState(ScreenMessages(center = center))).problemInEmptyViewport)
        assertFalse(withProblem.copy(messages = DevelopMessagesUiState()).problemInEmptyViewport)
    }

    @Test fun adjustmentsFlagReflectsPreviewMode() {
        val editor = displayedEditor()
        val manual = DevelopScreenState("a.dng", PhotoRollPreviewMode.MANUAL_DEVELOP, editor, PhotoRollPhase.DISPLAYED, true)
        val stageClear = manual.copy(mode = PhotoRollPreviewMode.STAGE_CLEAR)
        assertTrue(manual.adjustments)
        assertFalse(stageClear.adjustments)
    }
}
