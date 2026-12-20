package dev.cinematic.p0.photoroll

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.IntSize
import dev.cinematic.p0.CaptureChromeTone
import dev.cinematic.p0.MessageAction
import dev.cinematic.p0.MessageControl
import dev.cinematic.p0.MessageSlot
import dev.cinematic.p0.ScreenMessages
import dev.cinematic.p0.UiMessage
import dev.cinematic.p0.photoedit.PhotoEditInputToken
import dev.cinematic.p0.photoedit.PhotoEditParameter
import dev.cinematic.p0.photoedit.PhotoEditSession
import dev.cinematic.p0.photoedit.PhotoEditValues

/** View-chrome state hoisted out of PhotoRollDevelopView. */
@Immutable
internal data class DevelopChromeState(
    val showInfo: Boolean = false,
    val selectedParameter: PhotoEditParameter = PhotoEditParameter.STRENGTH,
    val comparing: Boolean = false,
) {
    fun toggleInfo(): DevelopChromeState = copy(showInfo = !showInfo)
    fun dismissInfo(): DevelopChromeState = if (showInfo) copy(showInfo = false) else this
    fun selectParameter(parameter: PhotoEditParameter): DevelopChromeState =
        if (selectedParameter == parameter) this else copy(selectedParameter = parameter)
    fun setComparing(value: Boolean): DevelopChromeState =
        if (comparing == value) this else copy(comparing = value)
    fun clearComparing(): DevelopChromeState = if (comparing) copy(comparing = false) else this
}

@Immutable
internal data class DevelopSaveUiState(
    val savePhase: PhotoRollSavePhase? = null,
    val savePending: Boolean = false,
    val saveEnabled: Boolean = false,
    val beginEnabled: Boolean = false,
    val presentation: DevelopSavePresentation? = null,
)

internal data class DevelopPreviewUiState(
    val gpuSession: GpuPhotoRollSession? = null,
    val gpuReady: Boolean = false,
    val gpuPresentedValues: PhotoEditValues? = null,
    val initialGuide: InitialPreviewFrame? = null,
    val faceFrames: DevelopFaceFrames? = null,
    val faceRedetect: MessageControl? = null,
    /** Presented (GPU input) image size; magnification needs it. */
    val imageSize: IntSize? = null,
    val zoom: DevelopPreviewZoom = DevelopPreviewZoom.Identity,
)

internal data class DevelopMessagesUiState(
    val productMessages: ScreenMessages = ScreenMessages(),
    val productFailureFallback: UiMessage? = null,
)

/** A deliberately paused/failed preview is not an update in progress. */
internal fun developCaptionUpdating(
    hasGpuSession: Boolean,
    phase: PhotoRollPhase,
    gpuPresentedValues: PhotoEditValues?,
    requestedValues: PhotoEditValues,
): Boolean = hasGpuSession &&
    phase != PhotoRollPhase.BLOCKED &&
    phase != PhotoRollPhase.PAUSED &&
    gpuPresentedValues != requestedValues

internal data class DevelopScreenState(
    val name: String,
    val mode: PhotoRollPreviewMode,
    val editor: DevelopStrengthEditor,
    val phase: PhotoRollPhase,
    val foreground: Boolean,
    val save: DevelopSaveUiState = DevelopSaveUiState(),
    val preview: DevelopPreviewUiState = DevelopPreviewUiState(gpuPresentedValues = editor.displayedValues),
    val messages: DevelopMessagesUiState = DevelopMessagesUiState(),
    val chrome: DevelopChromeState = DevelopChromeState(),
    val comparingScopeMatches: Boolean = true,
    /** Header previous/next buttons; null hides them (screens not opened from the camera roll screen). */
    val step: DevelopStepUiState? = null,
) {
    val session: PhotoEditSession? get() = editor.session
    val adjustments: Boolean get() = mode == PhotoRollPreviewMode.MANUAL_DEVELOP
    val compareEnabled: Boolean get() = foreground && phase == PhotoRollPhase.DISPLAYED && preview.gpuReady
    val requestedValues: PhotoEditValues get() = session?.draft ?: editor.requestedValues
    val captionUpdating: Boolean
        get() = developCaptionUpdating(preview.gpuSession != null, phase, preview.gpuPresentedValues, requestedValues)
    val effectiveComparing: Boolean get() = chrome.comparing && comparingScopeMatches
    val selectedEditingParameter: PhotoEditParameter? get() = chrome.selectedParameter.takeIf { session != null }
    val saveLabel: String
        get() = save.presentation?.label ?: developSaveLabel(mode, save.savePhase, save.savePending, session != null)
    val saveTone: CaptureChromeTone
        get() = save.presentation?.tone ?: when {
            save.savePending || save.savePhase == PhotoRollSavePhase.SAVING -> CaptureChromeTone.WARNING
            save.savePhase == PhotoRollSavePhase.PUBLISHED -> CaptureChromeTone.ACCEPTED
            save.savePhase in setOf(
                PhotoRollSavePhase.UNCONFIRMED,
                PhotoRollSavePhase.GPU_FAILED,
                PhotoRollSavePhase.CANCELLED,
                PhotoRollSavePhase.HOLD,
            ) -> CaptureChromeTone.FAILURE
            save.saveEnabled -> CaptureChromeTone.READY
            else -> CaptureChromeTone.DISABLED
        }
    val problemInEmptyViewport: Boolean
        get() = messages.productMessages.center?.slot == MessageSlot.PROBLEM && preview.gpuSession == null
}

internal data class DevelopActions(
    val readEditor: () -> DevelopStrengthEditor,
    val onBack: () -> Unit = {},
    val onSave: () -> Unit = {},
    val onBeginEdit: () -> Unit = {},
    val onChange: (PhotoEditInputToken, PhotoEditParameter, Double) -> Unit = { _, _, _ -> },
    val onReset: (PhotoEditInputToken) -> Unit = {},
    val onApply: (PhotoEditInputToken) -> Unit = {},
    val onCancel: (PhotoEditInputToken) -> Unit = {},
    val onCloseEdit: (PhotoEditInputToken) -> Unit = {},
    val onProductAction: (MessageAction) -> Unit = {},
    val onToggleInfo: () -> Unit = {},
    val onDismissInfo: () -> Unit = {},
    val onSelectParameter: (PhotoEditParameter) -> Unit = {},
    val onSetComparing: (Boolean) -> Unit = {},
    val onZoomChange: (DevelopPreviewZoom) -> Unit = {},
    val onPrevious: () -> Unit = {},
    val onNext: () -> Unit = {},
)
