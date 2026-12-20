package dev.cinematic.p0

import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle

private fun Modifier.blockPanelBackground(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
}

@Composable fun CaptureTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(primary = CaptureDesign.Text, background = CaptureDesign.Black, surface = CaptureDesign.Panel,
        onSurface = CaptureDesign.Text, onBackground = CaptureDesign.Text, error = CaptureDesign.Failed), content = content)
}

@Composable
internal fun CaptureScreen(probe: CameraProbe, permission: Boolean, orientation: CaptureOrientation, volumeShutter: VolumeShutter, requestPermission: () -> Unit,
    record: () -> Unit, export: () -> Unit, reportPending: Boolean, exit: () -> Unit,
    openPhotos: () -> Unit, photosPending: Boolean, capture: () -> Unit) {
    val hapticView = LocalView.current
    var editor by remember { mutableStateOf(CaptureEditor(epoch = probe.currentEpoch)) }
    var panel by rememberSaveable(stateSaver = Saver<CapturePanel, Boolean>(
        save = { it == CapturePanel.SETTINGS },
        restore = { if (it) CapturePanel.SETTINGS else CapturePanel.NONE },
    )) { mutableStateOf(CapturePanel.NONE) }
    var confirmReset by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<CaptureNotice?>(null) }
    LaunchedEffect(probe.exposureMigrationNotice) {
        probe.consumeExposureMigrationNotice()?.let { notice = CaptureNotice(it) }
    }
    var backAt by remember { mutableLongStateOf(0L) }
    val lifecycleOwner = LocalLifecycleOwner.current
    // Read only inside the measurement displays (focus chip, exposure line, ruler, diagnostics) so a tick
    // recomposes those scopes instead of the whole screen.
    val measurementTick = remember { mutableLongStateOf(0L) }
    LaunchedEffect(lifecycleOwner, probe.bound) {
        if (probe.bound) lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) { measurementTick.longValue++; kotlinx.coroutines.delay(500) }
        }
    }
    // Live-control gates read the lifecycle directly (not snapshot state); the screen-wide tick used to refresh them.
    lifecycleOwner.lifecycle.currentStateAsState().value
    val diagnosticsShown = CAPTURE_DIAGNOSTICS_AVAILABLE && panel == CapturePanel.DIAGNOSTICS
    SideEffect { probe.setDiagnosticsVisible(diagnosticsShown) }
    DisposableEffect(probe) { onDispose { probe.setDiagnosticsVisible(false) } }
    val stillExposure = probe.stillExposure
    val stillPresentation = stillExposure?.presentation()
    val ownsCapture = stillExposure?.ownsCapture == true
    val recoveryRequired = stillPresentation?.recoveryRequired == true
    val unlocked = !photosPending && !probe.busy && !probe.recordingBusy && !ownsCapture
    val exposureEditable = !photosPending && probe.canSelectExposure
    val animatedAngle by animateFloatAsState(orientation.uiAngle, tween(250), label = "capture-elements")
    val captureReady = unlocked && probe.bound && probe.controlReady && (stillExposure == null || stillExposure.canCapture)
    val interactable = panel != CapturePanel.DIAGNOSTICS && !ownsCapture
    val shutter: () -> Unit = shutter@{
        if (panel == CapturePanel.DIAGNOSTICS) return@shutter
        val before = ShutterPressState(probe.mode, probe.photoStage, probe.recordingStage)
        if (probe.recordingStage in setOf(RecordingStage.STARTING, RecordingStage.RECORDING)) probe.stopRecording()
        else if (probe.mode == CaptureMode.STILL) { if (editor.dirty) notice = CaptureNotice("受付済みの値で撮影しました。編集中の値は保持しています。"); capture() }
        else record()
        val after = ShutterPressState(probe.mode, probe.photoStage, probe.recordingStage)
        if (shutterPressAccepted(before, after)) hapticView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY, 0)
    }
    SideEffect {
        volumeShutter.press = {
            val input = chromeInput(probe, captureReady, interactable)
            val allowed = permission && !reportPending &&
                canUseVolumeShutter(input, probe.volumeShutter, panel, confirmReset)
            if (allowed) shutter()
            allowed
        }
    }
    DisposableEffect(volumeShutter) { onDispose { volumeShutter.press = null } }
    val receipt = probe.controlReceipt
    val liveIntent = probe.liveControlIntent
    val exposurePhase = if (probe.exposureOperationPending) ControlPhase.PENDING else receipt.phase
    val requestedCapture = logicalCaptureTarget(probe.currentEpoch, receipt, probe.liveExposureTarget,
        probe.stillExposure?.target, probe.appliedExposure)
    val exposureFeedback = listOf(CaptureKey.ISO, CaptureKey.SHUTTER).associateWith {
        exposureKeyFeedback(it, requestedCapture, probe.appliedExposure, exposurePhase)
    }
    val focusFeedback = liveFocusPresentation(probe.overrides.focusDistance, liveIntent, receipt, probe.liveControlsPending)
    val wbFeedback = liveWhiteBalancePresentation(probe.overrides.whiteBalance, liveIntent, receipt, probe.liveControlsPending)
    val evFeedback = liveEvPresentation(probe.acceptedEv, probe.exposureCompensationStep, liveIntent, receipt, probe.liveControlsPending)
    val changingKeys = buildList {
        exposureFeedback.filterValues { it.affected && it.tone == SensorControlTone.PENDING }.keys.forEach { add(it.name) }
        if (focusFeedback.affected && focusFeedback.tone == SensorControlTone.PENDING) add("FOCUS")
        if (wbFeedback.affected && wbFeedback.tone == SensorControlTone.PENDING) add("WB")
        if (evFeedback.affected && evFeedback.tone == SensorControlTone.PENDING) add("EV")
    }
    // Rear quick lens switch: the in-flight explanation lives only for the bind it started (same rule as the settings sheet).
    val lensChoices = remember(probe.reports, probe.availableCameraIds) { rearQuickLensChoices(probe.reports, probe.availableCameraIds) }
    var lensSwitchState by remember { mutableStateOf<LensSwitchPending?>(null) }
    val lensPending = lensSwitchState.current(probe.currentEpoch, probe.busy)
    LaunchedEffect(probe.currentEpoch, probe.busy) {
        if (lensSwitchState.current(probe.currentEpoch, probe.busy) == null) lensSwitchState = null
    }
    val pendingNotice = lensPending?.let { lensSwitchPendingNotice(it, probe.bound) }
        ?: if (receipt.phase == ControlPhase.PENDING || probe.exposureOperationPending || probe.liveControlsPending)
            captureChangingMessage(changingKeys) else null
    val focusAllowed by rememberUpdatedState(panel == CapturePanel.NONE && editor.submitting == null && !ownsCapture && !probe.busy)
    val previewTap by rememberUpdatedState<(Float?, Float?) -> Unit>({ x, y ->
        when (previewTapAction(panel, editor.selected, focusAllowed)) {
            PreviewTapAction.DISMISS_RULER -> editor = editor.close()
            PreviewTapAction.FOCUS -> if (x == null || y == null) probe.focusCenter() else probe.tapPreview(x, y)

            PreviewTapAction.IGNORE -> Unit
        }
    })
    LaunchedEffect(probe.currentEpoch) { editor = editor.session(probe.currentEpoch) }
    LaunchedEffect(receipt) {
        val feedback = completeEditorReceipt(editor, receipt)
        editor = feedback.editor
        feedback.notice?.let { notice = it }
    }
    LaunchedEffect(panel, probe.recordingStage) { panel = recordingPanel(panel, probe.recordingStage) }
    var seenRecording by remember { mutableLongStateOf(probe.recordingStartSequence) }
    LaunchedEffect(probe.recordingStartSequence) {
        if (seenRecording != probe.recordingStartSequence) {
            editor = editor.recording(RecordingStage.STARTING); panel = CapturePanel.NONE
            seenRecording = probe.recordingStartSequence
        }
    }
    var seenThermalRejection by remember { mutableLongStateOf(probe.thermalRecordingRejectionSequence) }
    var thermalRejected by remember { mutableStateOf(false) }
    LaunchedEffect(probe.thermalRecordingRejectionSequence) {
        if (seenThermalRejection != probe.thermalRecordingRejectionSequence) {
            seenThermalRejection = probe.thermalRecordingRejectionSequence
            thermalRejected = true
            kotlinx.coroutines.delay(4000)
            thermalRejected = false
        }
    }
    var seenOrientation by remember { mutableIntStateOf(orientation.sensorQuarter) }
    LaunchedEffect(orientation.sensorQuarter) {
        if (seenOrientation != orientation.sensorQuarter) {
            notice = captureRotationNotice(probe.recordingBusy)
            seenOrientation = orientation.sensorQuarter
        }
    }
    LaunchedEffect(editor.note, editor.submitting) {
        if (editor.submitting == null) editor.note?.let { notice = CaptureNotice(it) }
    }
    var seenSave by remember { mutableStateOf(probe.photoStage to probe.recordingSaveSucceeded) }
    LaunchedEffect(probe.photoStage, probe.recordingSaveSucceeded) {
        val current = probe.photoStage to probe.recordingSaveSucceeded
        if ((probe.mode == CaptureMode.STILL && current.first == PhotoStage.SAVED && seenSave.first != PhotoStage.SAVED) ||
            (probe.mode == CaptureMode.CINE && current.second == true && seenSave.second != true)) notice = CaptureNotice("保存しました", CaptureChromeTone.ACCEPTED)
        seenSave = current
    }
    LaunchedEffect(notice) { if (notice != null) { kotlinx.coroutines.delay(4000); notice = null } }
    BackHandler {
        if (ownsCapture) {
            notice = captureWaitingNotice(recoveryRequired)
            return@BackHandler
        }
        val decision = captureBack(panel, editor.selected != null, editor.submitting != null, probe.recordingBusy,
            SystemClock.elapsedRealtime() - backAt < 2000)
        panel = decision.panel
        if (decision.closeRuler) editor = editor.close()
        if (decision.exit) exit()
        decision.note?.let { notice = CaptureNotice(it) }
        if (decision.armExit) backAt = SystemClock.elapsedRealtime()
        if (panel == CapturePanel.NONE) confirmReset = false
    }

    if (confirmReset) CaptureResetDialog(dismiss = { confirmReset = false }, reset = {
        confirmReset = false
        if (unlocked) { editor = editor.close(); probe.resetAllControls() }
    })

    val statusDensity = LocalDensity.current
    var statusBarHeight by remember { mutableStateOf(44.dp) }
    // The mounted PreviewView, kept for its sensor-to-view transform (face frames).
    val previewViewRef = remember { mutableStateOf<PreviewView?>(null) }
    val dialOverlay = remember(editor.selected, probe.currentEpoch) { ArcDialOverlayState() }
    CompositionLocalProvider(LocalCaptureAngle provides animatedAngle, LocalCaptureHorizontal provides orientation.horizontal,
        LocalArcDialOverlay provides dialOverlay) {
    BoxWithConstraints(Modifier.fillMaxSize().background(CaptureDesign.Black).safeDrawingPadding()
        .pointerInput(dialOverlay) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.any { it.changedToDownIgnoreConsumed() }) dialOverlay.touchGeneration++
                }
            }
        }) {
        val dimensions = CaptureLayout.measure(maxHeight.value, panel)
        Column(Modifier.fillMaxSize()
            .onGloballyPositioned { dialOverlay.safeTopInRoot = it.positionInRoot().y }) {
            BoxWithConstraints(Modifier.height(dimensions.previewHeight.dp).fillMaxWidth().background(CaptureDesign.Black)) {
                // Keep the same PreviewView mounted while panels/rulers change: no UI-induced camera rebind.
                val previewTop = if (probe.mode == CaptureMode.STILL) statusBarHeight else CaptureLayout.previewTop(probe.mode).dp
                if (permission) AndroidView(factory = { context ->
                    PreviewView(context).also {
                        previewViewRef.value = it
                        it.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        it.scaleType = PreviewView.ScaleType.FIT_CENTER
                        it.installFocusTap(onCenter = { previewTap(null, null) }) { x, y ->
                            previewTap(x, y)
                        }
                        probe.initialize(it)
                    }
                }, update = {
                    it.importantForAccessibility = if (previewAccessibilityVisible(panel, editor.selected)) android.view.View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                        else android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                },
                    modifier = Modifier.fillMaxSize().padding(top = previewTop))
                if (CompositionGridMapping.visible(permission, probe.compositionGrid, probe.bound, panel)) {
                    CompositionGridOverlay(probe.previewCropAspect, previewTop, Modifier.matchParentSize())
                }
                if (panel == CapturePanel.NONE && editor.selected != null) {
                    val interaction = remember { MutableInteractionSource() }
                    Box(Modifier.matchParentSize().clickable(interactionSource = interaction, indication = null,
                        role = Role.Button, onClick = { previewTap(null, null) })
                        .semantics { contentDescription = "目盛りを閉じる" })
                }
                if (probe.recordingStage == RecordingStage.RECORDING) Box(Modifier.fillMaxSize().border(1.dp, CaptureDesign.Recording))
                // Face frames hide under the same conditions as the tap focus frame and are never rotated.
                val faces = probe.faceDetection
                val previewView = previewViewRef.value
                if (permission && faces != null && faces.epoch == probe.currentEpoch && previewView != null &&
                    FaceFrameMapping.visible(probe.mode, probe.faceFocus, probe.bound, panel, probe.recordingBusy)) {
                    val values = previewView.sensorToViewTransform?.let { matrix -> FloatArray(9).also(matrix::getValues) }
                    val boxes = FaceFrameMapping.boxes(faces, values, previewView.width.toFloat(), previewView.height.toFloat(),
                        with(statusDensity) { previewTop.toPx() })
                    if (boxes.isNotEmpty()) FaceFrameOverlay(boxes, Modifier.matchParentSize())
                }
                val feedback = probe.focusFeedback
                if (feedback != null && panel == CapturePanel.NONE && !probe.recordingBusy) {
                    val focusColor = when (feedback.phase) { FocusPhase.PENDING -> CaptureDesign.Amber; FocusPhase.FAILED -> CaptureDesign.Failed; FocusPhase.COMPLETED -> if (feedback.afSucceeded == true) CaptureDesign.Accepted else CaptureDesign.Muted }
                    Column(Modifier.offset(x = (maxWidth * feedback.point.first - 24.dp).coerceIn(0.dp, (maxWidth - 48.dp).coerceAtLeast(0.dp)),
                        y = (previewTop + (maxHeight - previewTop) * feedback.point.second - 24.dp).coerceIn(0.dp, (maxHeight - 48.dp).coerceAtLeast(0.dp))).size(48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(32.dp).border(1.dp, focusColor))
                        FocusStatusLabel(if (feedback.phase == FocusPhase.PENDING) "要求" else if (feedback.phase == FocusPhase.FAILED) "失敗" else "API完了", focusColor)
                    }
                }
                if (panel != CapturePanel.DIAGNOSTICS) {
                    val access = CaptureAccess(probe.bound, probe.busy, probe.recordingBusy, ownsCapture,
                        probe.controlReady, probe.exposureOperationPending, requestedExposureMode(probe) == true, probe.selectedReport?.manualBlockReason,
                        probe.exposureCompensationSupported, probe.selectedReport?.overrides?.manualFocusMaximum?.let { it > 0f } == true,
                        liveSelectable = probe.canSelectLiveControls, exposureSelectable = probe.canSelectExposure,
                        finderLookSupported = probe.finderLook != null,
                        finderZebraSupported = probe.finderZebra != null)
                    fun availability(key: CaptureKey) = controlAvailability(key, access)
                    val focusMaximum = probe.selectedReport?.overrides?.manualFocusMaximum
                    val focusWidthSamples = remember(focusMaximum) { captureInfoFocusWidthSamples(focusMaximum) }
                    CaptureStatusBar(chromeInput(probe, captureReady),
                        settingsEnabled = unlocked || recoveryRequired, settingsSelected = panel == CapturePanel.SETTINGS,
                        onSettings = { if (unlocked || recoveryRequired) { editor = editor.close(); panel = if (panel == CapturePanel.SETTINGS) CapturePanel.NONE else CapturePanel.SETTINGS } },
                        rotation = animatedAngle,
                        modifier = Modifier.onSizeChanged { size ->
                            statusBarHeight = with(statusDensity) { size.height.toDp() }
                        }) {
                        captureInfoRowKeys().forEach { key ->
                            val available = availability(key)
                            val enabled = available.enabled && panel == CapturePanel.NONE
                            if (key == CaptureKey.LOOK) {
                                val look = probe.finderLook ?: FinderLook.PLAIN
                                CaptureInfoControl(look.text, open = false, enabled = enabled,
                                    onClick = probe::toggleFinderLook,
                                    description = listOfNotNull(look.description, available.reason).joinToString("。"),
                                    color = CaptureDesign.Muted,
                                    onUnavailable = available.reason?.let { reason -> { notice = CaptureNotice(reason) } },
                                    widthSamples = FinderLook.entries.map { it.text })
                                return@forEach
                            }
                            val field = focusAutoPresentation(focusFeedback,
                                autofocusObservation(probe, measurementTick.longValue), focusMaximum)
                            val status = when {
                                field.modeTag == "AF 近似" -> "AFプレビュー実測の近似。${field.stateTag}。撮影設定値ではありません"
                                field.modeTag == "AF 待機" -> "AF実測待ち、現在値未確認。${field.stateTag}"
                                field.modeTag == "AF 候補なし" -> "手動フォーカス候補なし。${field.stateTag}"
                                else -> captureLatestRequestStatus(field.stateTag)
                            }
                            val text = captureInfoFocusText(field)
                            CaptureInfoControl(text,
                                open = editor.selected == key, enabled = enabled, onClick = { editor = editor.select(key) },
                                description = exposureLineDescription(key.name, "${field.value} ${field.unit}", field.modeTag, status,
                                    available.enabled, available.reason),
                                color = if (field.tone == SensorControlTone.NORMAL) CaptureDesign.Muted else sensorControlColor(field.tone),
                                onUnavailable = if (available.enabled) null else ({ notice = available.reason?.let(::CaptureNotice) }),
                                widthSamples = focusWidthSamples)
                        }
                        val zebraAvailable = finderZebraAvailability(access)
                        val zebra = probe.finderZebra ?: FinderZebra.OFF
                        CaptureInfoControl(zebra.text, open = false, enabled = zebraAvailable.enabled && panel == CapturePanel.NONE,
                            onClick = probe::toggleFinderZebra,
                            description = listOfNotNull(zebra.description, zebraAvailable.reason).joinToString("。"),
                            color = if (zebra == FinderZebra.ON) CaptureDesign.Text else CaptureDesign.Muted,
                            onUnavailable = zebraAvailable.reason?.let { reason -> { notice = CaptureNotice(reason) } },
                            widthSamples = FinderZebra.entries.map { it.text })
                    }
                    val recoveryEpoch = probe.currentEpoch
                    val diagnosticsEnabled = unlocked || recoveryRequired
                    val displayFailureFallback = captureFailureFallback(diagnosticsEnabled)
                    val messages = captureMessages(
                        waitingForConnection = !probe.bound && permission,
                        cameraPermissionMissing = !permission,
                        controlRecovery = probe.bound && !probe.controlReady && !probe.busy && !recoveryRequired,
                        captureRecovery = recoveryRequired,
                        canReconnect = probe.canRecoverControls,
                        diagnosticsEnabled = diagnosticsEnabled,
                        thermalWarning = ProbeControls.shouldStopRecording(probe.thermalSeverity),
                        thermalRejected = thermalRejected,
                        microphoneWarning = probe.mode == CaptureMode.CINE && probe.audioWanted && probe.audioPermissionDenied,
                        captureFailed = probe.lastFailure != null,
                        recordingFailed = probe.mode == CaptureMode.CINE && probe.recordingFailure != null,
                        notice = notice,
                        phase = pendingNotice,
                    )
                    val messageAction: (MessageAction) -> Unit = { action ->
                        when (action) {
                            MessageAction.GRANT_ACCESS -> requestPermission()
                            MessageAction.RECONNECT -> probe.recoverControls(recoveryEpoch)
                            MessageAction.STOP_AND_RECOVER -> probe.stop()
                            MessageAction.OPEN_DIAGNOSTICS -> { if (CAPTURE_DIAGNOSTICS_AVAILABLE && diagnosticsEnabled) panel = CapturePanel.DIAGNOSTICS }
                            else -> Unit
                        }
                    }
                    CaptureMessageOverlay(messages, recoveryRequired,
                        messageAction, failureFallback = displayFailureFallback,
                        statusBarHeight = statusBarHeight)
                    if (lensSwitchVisible(permission, lensChoices, panel, editor.selected != null)) {
                        val lensNames = cameraSettingNames(probe.reports)
                        CaptureLensSwitch(lensChoices, probe.selectedId, lensPending?.targetId,
                            availability = lensSwitchAvailability(LensSwitchAccess(probe.bound, probe.busy, probe.recordingStage,
                                ownsCapture, probe.photoStage, photosPending, recoveryRequired, panel, probe.recordingBusy)),
                            currentLabel = probe.selectedId?.let { lensNames[it] },
                            onSelect = { choice ->
                                val oldEpoch = probe.currentEpoch
                                val before = lensNames[probe.selectedId] ?: "未接続"
                                editor = editor.close()
                                probe.selectCamera(choice.id)
                                lensSwitchState = lensSwitchStarted(oldEpoch, probe.currentEpoch, probe.busy, before, choice)
                            },
                            onUnavailable = { notice = CaptureNotice(it) },
                            modifier = Modifier.align(Alignment.BottomCenter)
                                .padding(bottom = ExposureLineSpec.Height + LensSwitchSpec.BottomGap))
                    }
                    if (panel == CapturePanel.NONE) Column(Modifier.align(Alignment.BottomCenter)) {
                        if (editor.selected != null) Box(Modifier.weight(1f, fill = false)
                            .height(ArcDialSpec.Height).background(CaptureDesign.Ruler)) {
                            Box(Modifier.matchParentSize().blockPanelBackground())
                            Ruler(probe, editor, probe.canSelectLiveControls, exposureEditable,
                                change = { editor = it }, auto = { editor = editor.cancel(); probe.setExposureAuto() }, refreshGeneration = measurementTick)
                        }
                        // PR-H4 exposure line: SS, ISO, EV, WB stay resident; a tap opens that item's dial above the line,
                        // overlaid on the finder's bottom edge. The line itself never moves or reorders.
                        RecomposeBoundary { Box(Modifier.fillMaxWidth().background(if (editor.selected == null) CaptureDesign.Black.copy(alpha = .5f) else CaptureDesign.Ruler)) {
                            Box(Modifier.matchParentSize().blockPanelBackground())
                            val items = captureExposureLineKeys().map { key ->
                                val anotherOpen = editor.selected != null && editor.selected != key
                                val available = availability(key)
                                if (key.group == CaptureKey.ISO) {
                                    val shown = exposureKeyValue(key, probe, measurementTick.longValue)
                                    val feedback = exposureFeedback.getValue(key)
                                    ControlValueItem(key, captureKeyVisualLabel(key), shown.value,
                                        enabled = available.enabled,
                                        valueColor = exposureLineValueColor(anotherOpen, feedback, shown),
                                        description = exposureLineDescription(
                                            if (key == CaptureKey.SHUTTER) "シャッタースピード" else key.name,
                                            if (key == CaptureKey.SHUTTER) captureShutterDescription(shown.value) else "${shown.value} ${shown.unit}",
                                            shown.qualifier.ifEmpty { "実測未確認" }, shown.contentDescription,
                                            available.enabled, available.reason),
                                        unavailableAction = { notice = available.reason?.let(::CaptureNotice) },
                                        widthSamples = if (key == CaptureKey.ISO) probe.exposureChoices.iso.map { it.toString() }
                                            else probe.exposureChoices.shutter.map { it.label.removeSuffix(" s") })
                                } else {
                                    val field = when (key) {
                                        CaptureKey.WB -> SensorControlValue(if (wbFeedback.hasSelection) wbFeedback.selectedLabel else "—",
                                            stateTag = wbFeedback.stateTag, tone = wbFeedback.tone, affected = wbFeedback.affected)
                                        else -> if (requestedExposureMode(probe) == true) SensorControlValue("—", stateTag = "AUTO専用") else evFeedback
                                    }
                                    ControlValueItem(key, key.name, field.value, enabled = available.enabled,
                                        valueColor = if (anotherOpen) CaptureDesign.Dim else sensorControlColor(field.tone),
                                        description = exposureLineDescription(key.name, "${field.value} ${field.unit}", "",
                                            captureLatestRequestStatus(field.stateTag),
                                            available.enabled, available.reason),
                                        unavailableAction = { notice = available.reason?.let(::CaptureNotice) },
                                        widthSamples = if (key == CaptureKey.WB) whiteBalanceOptions(probe.selectedReport?.overrides?.whiteBalanceModes ?: emptySet()).map { it.shortLabel }
                                            else listOf(field.value))
                                }
                            }
                            ControlValueLine(items, editor.selected, { editor = editor.select(it) },
                                rotation = animatedAngle, horizontal = orientation.horizontal)
                        } }
                    }
                }
                if (panel == CapturePanel.SETTINGS) Box(Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth().height(dimensions.settingsHeight.dp).background(CaptureDesign.Panel)) {
                    // Sibling shield consumes blank space without cancelling child scroll gestures.
                    Box(Modifier.matchParentSize().blockPanelBackground())
                    CaptureSettingsSheet(probe, unlocked,
                        close = { panel = CapturePanel.NONE; confirmReset = false },
                        diagnostics = if (CAPTURE_DIAGNOSTICS_AVAILABLE) {
                            { panel = CapturePanel.DIAGNOSTICS }
                        } else null,
                        export = export, reportPending = reportPending,
                        reset = { confirmReset = true })
                }
            }
            CaptureBar(probe, captureReady, interactable = interactable,
                shutter = shutter, mode = { if (panel != CapturePanel.DIAGNOSTICS && unlocked) { editor = editor.close(); probe.selectMode(if (probe.mode == CaptureMode.STILL) CaptureMode.CINE else CaptureMode.STILL) } },
                photosEnabled = !photosPending && dev.cinematic.p0.photoroll.canOpenPhotoRoll(probe.busy, probe.recordingBusy,
                    ownsCapture, recoveryRequired || probe.controlReceipt.phase == ControlPhase.UNKNOWN),
                openPhotos = { if (panel != CapturePanel.DIAGNOSTICS) { editor = editor.close(); openPhotos() } })
        }
        if (CAPTURE_DIAGNOSTICS_AVAILABLE && panel == CapturePanel.DIAGNOSTICS) Box(Modifier.fillMaxSize().background(CaptureDesign.Black)) {
            Box(Modifier.matchParentSize().blockPanelBackground())
            // Tick invalidates stale values, but the actual clock is read after a new frame has arrived.
            RecomposeBoundary {
                CaptureDiagnosticsSheet(probe, unlocked && !reportPending, measurementTick.longValue.let { SystemClock.elapsedRealtime() },
                    settings = { panel = CapturePanel.SETTINGS })
            }
        }
    }
    }
}

/** Restart boundary: state read inside [content] recomposes only this group, not the caller's scope. */
@Composable private fun RecomposeBoundary(content: @Composable () -> Unit) = content()

@Composable private fun Ruler(probe: CameraProbe, editor: CaptureEditor, enabled: Boolean, exposureEnabled: Boolean,
    change: (CaptureEditor) -> Unit, auto: () -> Unit, refreshGeneration: LongState) {
    val key = editor.selected ?: return
    if (key.group != CaptureKey.ISO) {
        OtherControlRuler(probe, editor, enabled, change, refreshGeneration)
        return
    }
    val choices = probe.exposureChoices
    fun canRestoreAuto() = probe.bound && (!probe.busy || probe.exposureOperationPending) &&
        !probe.recordingBusy && probe.stillExposure?.ownsCapture != true
    val rulerEpoch = probe.currentEpoch
    // The AUTO observation starts the editor; subsequent frames do not move the selection.
    val samples = probe.previewExposureSamples
    val fresh = freshPreviewExposurePair(samples, rulerEpoch, refreshGeneration.longValue.let { SystemClock.elapsedRealtime() })
    var autoSeed by remember(rulerEpoch, key) { mutableStateOf<ManualExposure?>(null) }
    if (autoSeed == null && fresh != null) autoSeed = captureAutoRulerSeed(autoSeed, fresh)
    val source = probe.liveExposureTarget ?: probe.appliedExposure ?: autoSeed
    val pair = source?.let { choices.pair(it.iso, it.exposureNs) }
    val waitingForFresh = probe.liveExposureTarget == null && probe.appliedExposure == null && fresh == null
    Box(Modifier.fillMaxWidth().background(CaptureDesign.Ruler)) {
        // Shield only the ISO/SS ruler; children retain their drag gestures.
        Box(Modifier.matchParentSize().blockPanelBackground())
        ArcDialPanel(
            heading = {
                CaptureRulerHeading(captureKeyVisualLabel(key), onClose = { change(editor.close()) },
                    closeEnabled = editor.submitting == null, rotation = LocalCaptureAngle.current,
                    waiting = waitingForFresh) {
                    TextButton(onClick = auto,
                        enabled = canRestoreAuto(),
                        modifier = Modifier.height(44.dp), contentPadding = PaddingValues(horizontal = 8.dp)) {
                        SensorShortcutText("AUTO", Modifier, LocalCaptureHorizontal.current, rotation = LocalCaptureAngle.current)
                    }
                }
            },
            face = {
                val count = if (key == CaptureKey.ISO) choices.iso.size else choices.shutter.size
                if (pair == null || count == 0 || probe.selectedReport?.manualBlockReason != null) {
                    Box(Modifier.fillMaxWidth().height(ArcDialSpec.FaceHeight), contentAlignment = Alignment.Center) {
                        Text(probe.selectedReport?.manualBlockReason ?: if (count == 0) "端末/session範囲内に標準段階なし" else "AUTO実測待ち・値は未推定",
                            Modifier.padding(horizontal = 14.dp), color = CaptureDesign.Muted, style = CaptureDesign.Explanation)
                    }
                } else {
                    val index = if (key == CaptureKey.ISO) choices.iso.indexOf(pair.iso) else choices.shutter.indexOfFirst { it.exposureNs == pair.exposureNs }
                    ExposureSelectionScale(if (key == CaptureKey.SHUTTER) "シャッタースピード" else key.name,
                        if (key == CaptureKey.ISO) choices.iso.map { it.toString() } else choices.shutter.map { it.label.removeSuffix(" s") },
                        index, exposureEnabled && !waitingForFresh, { probe.selectExposure(key, it) }, rotation = LocalCaptureAngle.current,
                        horizontal = LocalCaptureHorizontal.current, valueColor = if (probe.exposureOperationPending) CaptureDesign.Amber else CaptureDesign.Text,
                        descriptions = if (key == CaptureKey.ISO) choices.iso.map { it.toString() }
                            else choices.shutter.map { captureShutterDescription(it.label.removeSuffix(" s")) },
                        isMajor = { key == CaptureKey.ISO || isMajorShutterStop(choices.shutter[it]) },
                        majorGridOnly = true, autoLabel = "AUTO",
                        autoSelected = !probe.manualExposure && probe.liveExposureTarget == null && probe.appliedExposure == null,
                        onAuto = { if (probe.currentEpoch == rulerEpoch && canRestoreAuto()) auto() },
                        allowCurrentSelection = !probe.manualExposure && probe.liveExposureTarget == null && probe.appliedExposure == null,
                        canSelect = { probe.currentEpoch == rulerEpoch && probe.canSelectExposure && probe.selectedReport?.manualBlockReason == null &&
                            (probe.liveExposureTarget != null || probe.appliedExposure != null ||
                                freshPreviewExposurePair(probe.previewExposureSamples, probe.currentEpoch, SystemClock.elapsedRealtime()) != null) })
                }
            },
            modifier = Modifier.height(ArcDialSpec.Height),
        )
    }
}
@Composable private fun OtherControlRuler(probe: CameraProbe, editor: CaptureEditor, enabled: Boolean,
    change: (CaptureEditor) -> Unit, refreshGeneration: LongState) {
    val key = editor.selected ?: return
    val rulerEpoch = probe.currentEpoch
    val intent = probe.liveControlIntent
    val focus = if (intent != null) intent.overrides.focusDistance else probe.overrides.focusDistance
    val observedFocus = if (key == CaptureKey.FOCUS && focus == null) autofocusObservation(probe, refreshGeneration.longValue) else null
    fun canUseAutofocus() = probe.currentEpoch == rulerEpoch && probe.canSelectLiveControls &&
        probe.selectedReport?.autoFocusAvailable == true
    fun manualFocusNow() = probe.liveControlIntent?.let { it.overrides.focusDistance != null }
        ?: (probe.selectedControls.overrides.focusDistance != null)
    ArcDialPanel(
        heading = {
            CaptureRulerHeading(key.name, onClose = { change(editor.close()) }, closeEnabled = editor.submitting == null,
                rotation = LocalCaptureAngle.current,
                waiting = key == CaptureKey.FOCUS && focus == null && observedFocus == null &&
                    probe.selectedReport?.overrides?.manualFocusMaximum?.let { it.isFinite() && it > 0f } == true) {
                if (key == CaptureKey.EV) ExposureZeroAction(intent?.evIndex ?: probe.acceptedEv,
                    probe.exposureCompensationRange, probe.exposureCompensationStep,
                    enabled && requestedExposureMode(probe) != true && probe.exposureCompensationSupported,
                    probe::selectEv, horizontal = LocalCaptureHorizontal.current, rotation = LocalCaptureAngle.current,
                    canSelect = { probe.currentEpoch == rulerEpoch && probe.canSelectLiveControls && requestedExposureMode(probe) != true && probe.exposureCompensationSupported })
                if (key == CaptureKey.WB) TextButton(
                    onClick = {
                        dispatchSensorShortcut(enabled, { probe.currentEpoch == rulerEpoch && probe.canSelectLiveControls }) {
                            probe.selectWhiteBalance(null)
                        }
                    },
                    enabled = enabled,
                    modifier = Modifier.heightIn(min = ArcDialSpec.HeadingTarget).semantics {
                        contentDescription = "ホワイトバランスをCameraX標準に戻す"
                    },
                    contentPadding = PaddingValues(horizontal = ArcDialSpec.DescriptionInset),
                ) {
                    SensorShortcutText("AWB", Modifier, LocalCaptureHorizontal.current, rotation = LocalCaptureAngle.current)
                }
                if (key == CaptureKey.FOCUS) FocusAutofocusAction(
                    if (intent != null) intent.overrides.focusDistance else focus,
                    probe.selectedReport?.autoFocusAvailable == true, enabled, probe::restoreAutofocus,
                    horizontal = LocalCaptureHorizontal.current, rotation = LocalCaptureAngle.current,
                    canSelect = ::canUseAutofocus, manualNow = ::manualFocusNow)
            }
        },
        face = {
            when (key.group) {
                CaptureKey.FOCUS -> FocusControlEditor(focus,
                    probe.selectedReport?.overrides?.manualFocusMaximum, enabled,
                    observedAutoFocus = observedFocus, onSelect = probe::selectManualFocus,
                    rotation = LocalCaptureAngle.current, horizontal = LocalCaptureHorizontal.current,
                    epoch = probe.currentEpoch, canSelect = { probe.currentEpoch == rulerEpoch && probe.canSelectLiveControls },
                    autoCanSelect = { focusDialInputAllowed(probe.liveControlIntent, probe.overrides.focusDistance,
                        autofocusObservation(probe, refreshGeneration.longValue) != null) },
                    autoStillActive = { focusDialAutoActive(probe.liveControlIntent, probe.overrides.focusDistance) },
                    onAutofocus = if (probe.selectedReport?.autoFocusAvailable == true) {
                        { dispatchFocusAuto(enabled, ::canUseAutofocus, ::manualFocusNow, probe::restoreAutofocus) }
                    } else null)
                CaptureKey.EV -> ExposureCompensationControlEditor(intent?.evIndex ?: probe.acceptedEv, probe.exposureCompensationRange,
                    probe.exposureCompensationStep, enabled && requestedExposureMode(probe) != true && probe.exposureCompensationSupported,
                    onSelect = probe::selectEv, rotation = LocalCaptureAngle.current, horizontal = LocalCaptureHorizontal.current,
                    canSelect = { probe.currentEpoch == rulerEpoch && probe.canSelectLiveControls && requestedExposureMode(probe) != true && probe.exposureCompensationSupported })
                CaptureKey.WB -> WhiteBalanceControlEditor(probe.selectedReport?.overrides?.whiteBalanceModes ?: emptySet(),
                    liveWhiteBalancePresentation(probe.overrides.whiteBalance, intent, probe.controlReceipt, probe.liveControlsPending), enabled, probe::selectWhiteBalance,
                    rotation = LocalCaptureAngle.current, horizontal = LocalCaptureHorizontal.current,
                    canSelect = { probe.currentEpoch == rulerEpoch && probe.canSelectLiveControls })
                else -> Box(Modifier.fillMaxWidth().height(ArcDialSpec.FaceHeight))
            }
        },
        modifier = Modifier.height(ArcDialSpec.Height).background(CaptureDesign.Ruler),
    )
}

/** Read the sample before the clock; the generation also expires values when frames stop. */
private fun autofocusObservation(probe: CameraProbe, refreshGeneration: Long): Float? {
    val sample = probe.previewFocusSample
    val now = refreshGeneration.let { SystemClock.elapsedRealtime() }
    return freshAutofocusSample(sample, probe.currentEpoch, now,
        probe.selectedReport?.overrides?.manualFocusMaximum)?.actual?.focus?.takeIf { probe.bound }
}

private fun exposureKeyValue(key: CaptureKey, probe: CameraProbe, refreshGeneration: Long): ExposureValuePresentation =
    exposureValuePresentation(key, probe.previewExposureSamples.sample(key).takeIf { probe.bound }, probe.currentEpoch,
        refreshGeneration.let { SystemClock.elapsedRealtime() }, probe.exposureChoices, captureTarget = if (probe.bound) logicalCaptureTarget(probe.currentEpoch,
            probe.controlReceipt, probe.liveExposureTarget, probe.stillExposure?.target, probe.appliedExposure) else null)

@Composable private fun CaptureBar(probe: CameraProbe, ready: Boolean, interactable: Boolean, shutter: () -> Unit, mode: () -> Unit,
    photosEnabled: Boolean, openPhotos: () -> Unit) {
    ActionRail(
        left = {
            Box(Modifier.size(52.dp).alpha(if (photosEnabled) 1f else .4f).border(1.dp, CaptureDesign.Muted, RoundedCornerShape(6.dp))
                .clickable(enabled = interactable && photosEnabled, role = Role.Button, onClick = openPhotos), contentAlignment = Alignment.Center) {
                Icon(androidx.compose.ui.res.painterResource(android.R.drawable.ic_menu_gallery), "写真一覧を開く",
                    Modifier.captureRotateInPlace(LocalCaptureAngle.current, horizontal = false).size(28.dp), tint = CaptureDesign.Muted)
            }
        },
        center = { CaptureShutter(chromeInput(probe, ready, interactable), shutter, rotation = LocalCaptureAngle.current) },
        right = { CaptureModeSwitch(probe.mode, interactable && !probe.busy && !probe.recordingBusy, mode) },
    )
}

@Composable private fun CaptureModeSwitch(mode: CaptureMode, enabled: Boolean, onToggle: () -> Unit) {
    CaptureTextSwitch(
        firstLabel = CaptureMode.STILL.name,
        secondLabel = CaptureMode.CINE.name,
        secondSelected = mode == CaptureMode.CINE,
        enabled = enabled,
        modifier = Modifier
            .toggleable(value = mode == CaptureMode.CINE, enabled = enabled, role = Role.Switch, onValueChange = { onToggle() })
            .semantics { contentDescription = "撮影モード"; stateDescription = captureModeSwitchState(mode) },
        horizontal = LocalCaptureHorizontal.current,
        contentRotation = LocalCaptureAngle.current,
    )
}

internal fun chromeInput(probe: CameraProbe, ready: Boolean = false, interactable: Boolean = true) = CaptureChromeInput(
    mode = probe.mode, bound = probe.bound, cameraId = probe.selectedId, photoFormat = CameraProbe.formatName(probe.format),
    boundVideoChoice = probe.activeVideoChoice,
    manualExposure = requestedExposureMode(probe), exposureModePhase = exposureModeFeedback(probe),
    recordingStage = probe.recordingStage, recordingDurationMs = probe.recordingDurationMs,
    photoStage = probe.photoStage, stillPhase = probe.stillExposure?.phase, ownsStill = probe.stillExposure?.ownsCapture == true,
    stillFilesTerminal = probe.stillExposure?.filesTerminal == true, stillFilesSaved = probe.stillExposure?.filesSaved,
    stillCapturePhase = probe.stillExposure?.captureReceipt?.phase,
    busy = probe.busy, captureReady = ready, interactable = interactable,
    thermalSeverity = probe.thermalSeverity.takeIf { it >= 0 }, audioWanted = probe.audioWanted,
    audioPermissionDenied = probe.audioPermissionDenied, audioState = probe.recordingAudioState,
    audioAmplitude = probe.recordingAudioAmplitude, recordingFailure = probe.recordingFailure,
    recordingSaveSucceeded = probe.recordingSaveSucceeded,
)

private fun requestedExposureMode(probe: CameraProbe): Boolean? = when {
    !probe.bound -> null
    probe.liveExposureTarget != null || probe.stillExposure != null -> true
    probe.controlReceipt.requested != null -> probe.controlReceipt.requested!!.exposure != null
    else -> null
}
private fun exposureModeFeedback(probe: CameraProbe): ControlPhase {
    if (!probe.bound) return ControlPhase.UNBOUND
    val phase = if (probe.exposureOperationPending) ControlPhase.PENDING else probe.controlReceipt.phase
    // A WB/MF snapshot does not change the already chosen exposure mode.
    return if (requestedExposureMode(probe) != probe.manualExposure || probe.controlReceipt.accepted == null) phase
        else ControlPhase.ACCEPTED
}

@Composable private fun FocusStatusLabel(text: String, color: Color, modifier: Modifier = Modifier, size: Int = 11) {
    Text(text, modifier, color = color, style = CaptureDesign.Label, fontWeight = FontWeight.Normal, fontSize = size.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, textAlign = TextAlign.Center)
}
