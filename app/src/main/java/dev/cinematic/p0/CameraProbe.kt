package dev.cinematic.p0

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.SystemClock
import android.os.PowerManager
import android.net.Uri
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.core.AspectRatio
import androidx.camera.core.FocusMeteringAction
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.params.MeteringRectangle
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import dev.cinematic.p0.face.AndroidCaptureFaceRecords
import dev.cinematic.p0.rawcapture.AndroidRawCaptureQueue
import dev.cinematic.p0.rawcapture.DngPublicationRecord
import dev.cinematic.p0.rawcapture.RawCaptureObserver
import dev.cinematic.p0.rawcapture.RawCaptureTicket
import dev.cinematic.p0.rawcapture.RawCapturePresentation
import dev.cinematic.p0.photoroll.AndroidPhotoRollCameraObservations
import dev.cinematic.p0.photoroll.PhotoRollCameraSnapshot
import dev.cinematic.p0.photoroll.PhotoRollCameraPriority

@androidx.annotation.OptIn(markerClass = [androidx.camera.camera2.interop.ExperimentalCamera2Interop::class])
class CameraProbe(private val context: Context, private val owner: LifecycleOwner) {
    private val main = ContextCompat.getMainExecutor(context)
    private val rawQueue = AndroidRawCaptureQueue.get(context)
    internal val dngExports get() = rawQueue.dngExports
    internal val incompleteRawStorage get() = rawQueue.incompleteStorage
    private val rawCameraOwner = rawQueue.newCameraOwner()
    private var activeRawTicket: RawCaptureTicket? = null
    private val rawPresentation = RawCapturePresentation()
    private var rawObserver: RawCaptureObserver? = null
    private val deadlineParent = SupervisorJob()
    private val deadlineScope = CoroutineScope(deadlineParent + Dispatchers.Main.immediate)
    private class DeadlineSlot {
        var job: Job? = null

        fun cancel() {
            val previous = job
            job = null
            previous?.cancel()
        }
    }

    // All slot access is on Main. Start there after publishing ownership, without an extra dispatch.
    private fun DeadlineSlot.arm(budgetMs: Long, action: () -> Unit) {
        cancel()
        val generation = epoch
        val reservation = deadlineScope.launch(start = CoroutineStart.LAZY) {
            delay(budgetMs)
            if (job !== coroutineContext[Job]) return@launch
            job = null
            if (!closed && generation == epoch) action()
        }
        job = reservation
        reservation.start()
    }
    private val controlOperation = ControlOperation()
    private val liveControls = LatestLiveControlQueue()
    var stillExposure by mutableStateOf<StillExposureState?>(null); private set
    private enum class RuntimeTarget { GENERAL, PREVIEW, CAPTURE }
    private var runtimeTarget = RuntimeTarget.GENERAL
    private var runtimeRevision = 0L
    private var targetRevision = 0L
    private var receiptSequence = 0L
    private val recordingStartDeadline = DeadlineSlot()
    private val recordingStartGate = RecordingStartGate(SystemClock::elapsedRealtime, SystemClock::elapsedRealtimeNanos)
    private var microphoneRequestInFlight = false
    private var realtimeSensorClock = false
    private val previewWait = DeadlineSlot()
    private val photoDeadline = DeadlineSlot()
    private var previewSeeded = false
    private var pendingForegroundBind = false
    private val pendingBindControls = PendingBindControls()
    private val stillResumeIntent = StillResumeIntent()
    private var lastPreviewMinFrameNs: Long? = null
    private val operationReceipt get() = if (runtimeTarget == RuntimeTarget.CAPTURE) stillExposure?.captureReceipt ?: controlReceipt else controlReceipt
    private fun operationReceipt(value: ControlReceipt) {
        if (runtimeTarget == RuntimeTarget.CAPTURE) stillExposure = stillExposure?.captureReceipt(value)
        else {
            controlReceipt = value
            if (runtimeTarget == RuntimeTarget.PREVIEW) stillExposure = stillExposure?.previewReceipt(runtimeRevision, value)
        }
    }
    private val controlTimeout = DeadlineSlot()
    private val exposureFlush = DeadlineSlot()
    private val exposureDurations = ExposureDurations()
    @Volatile private var sampleBurstUntilMs = 0L
    var exposureOperationPending by mutableStateOf(false); private set
    var exposureQueued by mutableStateOf(false); private set
    var liveExposureTarget by mutableStateOf<ManualExposure?>(null); private set
    var liveControlIntent by mutableStateOf<ControlSnapshot?>(null); private set
    private var liveIntentKey: String? = null
    val liveControlsPending get() = exposureOperationPending
    private class CachedExposureChoices(val isoRange: IntRange?, val exposureRange: LongRange?, val maxFrameNs: Long?,
        val fps: Int?, val choices: ExposureChoices)
    // Immutable entry: a racing read only recomputes the same pure result.
    @Volatile private var exposureChoicesCache: CachedExposureChoices? = null
    val exposureChoices: ExposureChoices get() {
        val report = selectedReport
        val isoRange = report?.isoRange
        val exposureRange = report?.exposureRange
        val maxFrameNs = report?.maxFrameDurationNs
        val fps = if (mode == CaptureMode.CINE) activeVideoChoice?.fpsUpper else null
        exposureChoicesCache?.let {
            if (it.isoRange == isoRange && it.exposureRange == exposureRange && it.maxFrameNs == maxFrameNs && it.fps == fps) return it.choices
        }
        return ExposureStops.choices(isoRange, exposureRange, maxFrameNs, fps).also {
            exposureChoicesCache = CachedExposureChoices(isoRange, exposureRange, maxFrameNs, fps, it)
        }
    }
    val canSelectLiveControls get() = !closed && bound && !recordingBusy && activeCaptureToken == null &&
        owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) &&
        stillExposure?.ownsCapture != true && stillExposure?.phase != StillExposurePhase.UNKNOWN &&
        controlReceipt.phase !in setOf(ControlPhase.UNKNOWN, ControlPhase.UNBOUND) &&
        (!busy || liveControlsPending) && (controlReady || liveControlsPending ||
        (stillExposure?.phase == StillExposurePhase.PREVIEW_APPLYING && controlReceipt.phase == ControlPhase.ACCEPTED))
    val canSelectExposure get() = canSelectLiveControls
    private val controlRecovery get() = ControlRecoveryState(epoch, bound,
        owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED), closed,
        busy, recordingBusy, activeCaptureToken != null, stillExposure?.ownsCapture == true,
        controlReceipt.phase, stillExposure?.phase)
    val canRecoverControls get() = controlRecovery.canReconnect(epoch)
    private val editControls get() = liveControlIntent ?: selectedControls

    private val preferences = CapturePreferences(context)
    val log = ProbeLog(context)
    // Diagnostics text is published to Compose only while the debug diagnostics sheet is shown.
    // Written on the main thread; also read by the capture callback to skip RESULT formatting while closed.
    // Release builds never install the log tail or bump the revision.
    @Volatile private var diagnosticsShown = false
    private var diagnosticsRevision by mutableIntStateOf(0)
    private var diagnosticLog = ""
    private class LatestCaptureResult(val request: CaptureRequest, val result: TotalCaptureResult)
    private var latestCaptureResult: LatestCaptureResult? = null
    private var measuredFallback = "No CaptureResult yet"
    /** Read at composition: the newest tail even if lines arrived while the sheet was closed. */
    val lines: String get() = diagnosticsRevision.let { diagnosticLog }
    fun setDiagnosticsVisible(visible: Boolean) {
        if (CAPTURE_DIAGNOSTICS_AVAILABLE) diagnosticsShown = visible
    }
    private fun diagnosticsChanged() { if (diagnosticsShown) diagnosticsRevision++ }
    var reports by mutableStateOf(emptyList<CameraReport>()); private set
    var cameraXReports by mutableStateOf(""); private set
    var selectedId by mutableStateOf<String?>(null); private set
    /** Camera IDs CameraX reports as selectable; Camera2 [reports] may list more. Empty until the provider is ready. */
    var availableCameraIds by mutableStateOf(emptySet<String>()); private set
    var formats by mutableStateOf(emptySet<Int>()); private set
    var format by mutableIntStateOf(ImageCapture.OUTPUT_FORMAT_JPEG); private set
    var status by mutableStateOf("Permission required"); private set
    var desired by mutableStateOf("AUTO"); private set
    var exposurePolicyStatus by mutableStateOf(NormalExposurePolicy.DESCRIPTION); private set
    var exposureMigrationNotice by mutableStateOf<String?>(null); private set
    fun consumeExposureMigrationNotice(): String? = exposureMigrationNotice.also { exposureMigrationNotice = null }
    /** Formatted on read (diagnostics sheet, report export) from the newest sampled result. */
    val measured: String get() = diagnosticsRevision.let {
        latestCaptureResult?.let { formatCaptureResultSummary(it.request, it.result) } ?: measuredFallback
    }
    var bound by mutableStateOf(false); private set
    private var busyValue by mutableStateOf(false)
    var busy: Boolean
        get() = busyValue
        private set(value) {
            if (value) rawCameraOwner.update(true)
            busyValue = value
            if (!value) refreshRawAdmission()
        }
    private var controlReadyValue by mutableStateOf(false)
    var controlReady: Boolean
        get() = controlReadyValue
        private set(value) {
            if (!value) rawCameraOwner.update(true)
            controlReadyValue = value
            if (value) refreshRawAdmission()
        }
    var mode by mutableStateOf(preferences.mode()); private set
    var requestedIso by mutableStateOf("100"); private set
    var requestedMs by mutableStateOf("10"); private set
    var audioPermissionDenied by mutableStateOf(false); private set
    var audioWanted by mutableStateOf(preferences.flag("audio", true)); private set
    var highResolution by mutableStateOf(preferences.flag("highResolution", true)); private set
    /** Saved face focus preference; changing it never rebinds the camera. */
    var volumeShutter by mutableStateOf(preferences.volumeShutter()); private set
    fun chooseVolumeShutter(value: Boolean) {
        volumeShutter = value
        preferences.putVolumeShutter(value)
    }

    var faceFocus by mutableStateOf(preferences.faceFocus()); private set
    var compositionGrid by mutableStateOf(preferences.compositionGrid()); private set
    var previewCropAspect by mutableStateOf<Pair<Int, Int>?>(null); private set
    /** Latest preview faces and focus target while face focus applies (STILL, setting on); null otherwise. */
    internal var faceDetection by mutableStateOf<FaceDetectionState?>(null); private set
    var videoChoices by mutableStateOf(emptyList<VideoChoice>()); private set
    var videoSelection by mutableStateOf("Not selected; capabilities not queried"); private set
    var stillResolution by mutableStateOf("Highest available requested; actual resolution pending"); private set
    var manualExposure by mutableStateOf(false); private set
    var evStatus by mutableStateOf("No EV request"); private set
    var focusFeedback by mutableStateOf<FocusFeedback?>(null); private set
    var focusStatus by mutableStateOf("No focus/metering request"); private set
    var thermalStatus by mutableStateOf("OS thermal status unknown; not a temperature measurement"); private set
    var overrides by mutableStateOf(SensorOverrides()); private set
    var overrideStatus by mutableStateOf("CameraX defaults; no accepted overrides"); private set
    var autoLocks by mutableStateOf(AutoLocks()); private set
    var lockStatus by mutableStateOf("No requested locks; transient, not saved"); private set
    /** Debug-only verification switch: requests DISTORTION_CORRECTION_MODE_OFF when enabled. Never persisted. */
    internal var diagnosticDistortionOff by mutableStateOf(false); private set
    internal var diagnosticDistortionStatus by mutableStateOf("既定（未指定・確認用OFF未使用）"); private set
    internal val diagnosticFaceBasisSummary: String get() {
        val currentSample = sample?.takeIf {
            it.epoch == epoch && it.intent in setOf(CaptureSampleIntent.PREVIEW, CaptureSampleIntent.VIDEO_RECORD)
        }
        return DistortionCorrectionDiagnostic.basisLabel(
            distortionSupported,
            currentSample?.actual?.distortionCorrection,
            faceActiveArray,
            facePreCorrectionArray,
        )
    }
    var exportingReport by mutableStateOf(false); private set
    var appliedExposure by mutableStateOf<ManualExposure?>(null); private set
    var acceptedEv by mutableStateOf<Int?>(null); private set
    var controlReceipt by mutableStateOf(ControlReceipt()); private set
    var sample by mutableStateOf<CaptureSample?>(null); private set
    var previewExposureSamples by mutableStateOf(PreviewExposureSamples()); private set
    private var autofocusObservations by mutableStateOf(AutofocusObservations())
    val previewFocusSample get() = autofocusObservations.sample
    var photoStage by mutableStateOf(PhotoStage.IDLE); private set
    var lastFailure by mutableStateOf<String?>(null); private set
    var thermalSeverity by mutableIntStateOf(-1); private set
    var outputOrientation by mutableStateOf(OutputOrientation()); private set
    val currentEpoch get() = epoch
    /** Last selected still target is distinct from the runtime preview API receipt. */
    val selectedControls get() = ControlSnapshot(appliedExposure, acceptedEv, overrides, autoLocks)
    private val runtimeExposure get() = stillExposure?.target?.plan?.preview ?: appliedExposure
    private val runtimeBoost get() = stillExposure?.target?.boostPercent
    private val runtimeControls get() = selectedControls.copy(exposure = runtimeExposure)
    val activeVideoChoice get() = cineSession?.choice
    val exposureCompensationStep get() = camera?.cameraInfo?.exposureState?.exposureCompensationStep?.toDouble()
    val exposureCompensationRange get() = camera?.cameraInfo?.exposureState?.exposureCompensationRange?.let { it.lower..it.upper }
    val exposureCompensationSupported get() = camera?.cameraInfo?.exposureState?.isExposureCompensationSupported == true
    private var thermalCode = -1
    private var removeThermalListener: (() -> Unit)? = null
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var retainedInterop: Camera2CameraControl? = null
    private var imageCapture: ImageCapture? = null
    private var view: PreviewView? = null
    private var previewSdr = false
    private var requestedLook = FinderLook.STAGE_CLEAR
    private var requestedZebra = FinderZebra.OFF
    internal var finderLook by mutableStateOf<FinderLook?>(null)
        private set
    internal var finderZebra by mutableStateOf<FinderZebra?>(null)
        private set

    private fun applyFinderPreview(preview: PreviewView, still: Boolean, sdr: Boolean) {
        val state = StageClearCapturePreview.apply(preview, still, sdr, requestedLook, requestedZebra)
        finderLook = state.look
        finderZebra = state.zebra
    }

    internal fun toggleFinderLook() {
        val current = finderLook ?: return
        val preview = view ?: return
        if (closed || !bound || mode != CaptureMode.STILL || recordingBusy || stillExposure?.ownsCapture == true) return
        requestedLook = current.toggle()
        applyFinderPreview(preview, true, previewSdr)
    }

    internal fun toggleFinderZebra() {
        val current = finderZebra ?: return
        val preview = view ?: return
        if (closed || !bound || recordingBusy || stillExposure?.ownsCapture == true) return
        requestedZebra = current.toggle()
        applyFinderPreview(preview, mode == CaptureMode.STILL, previewSdr)
    }

    private var epoch by mutableIntStateOf(0)
    private var closed = false
    private var cineSession: PreparedCine? = null
    private var pendingStop = false
    private val cine = CineRecorder(context, { message ->
        if (!closed) event(message) else log.write("LATE $message")
    }, ::onCineChanged)
    val recordingBusy get() = cine.busy
    val recordingStage get() = cine.stage
    val recordingStats get() = cine.stats
    val recordingFailure get() = cine.failure
    val recordingSaveSucceeded get() = cine.saveSucceeded
    val recordingStartSequence get() = cine.startSequence
    /** Display-only event; the existing recording admission guard remains unchanged. */
    var thermalRecordingRejectionSequence by mutableLongStateOf(0L)
        private set
    val recordingDurationMs get() = cine.durationMs
    val recordingAudioAmplitude get() = cine.audioAmplitude
    val recordingAudioState get() = cine.audioState
    private var activeCaptureToken: String? = null
    private var photoRollHostMayStart = false
    private val photoRollPriority = PhotoRollCameraPriority()
    private var photoRollRebind: Boolean? = false
    private var photoRollProviderPending = false
    private var photoRollCloseAcknowledged = false
    private val photoRollCameraOwner = AndroidPhotoRollCameraObservations.register {
        PhotoRollCameraSnapshot(recordingBusy, photoRollRebind,
            photoRollHostMayStart || photoRollProviderPending,
            activeCaptureToken != null || activeRawTicket != null || stillExposure?.ownsCapture == true ||
                exposureOperationPending || controlOperation.token != null)
    }
    val selectedReport get() = reports.find { it.id == selectedId }
    init {
        if (CAPTURE_DIAGNOSTICS_AVAILABLE) log.onLine = { line -> main.execute {
            if (!closed) { diagnosticLog = (diagnosticLog + "\n" + line).takeLast(16000); diagnosticsChanged() }
        } }
        observeThermals()
    }

    fun setDeviceRotation(rotation: Int) {
        if (closed) return
        outputOrientation = outputOrientation.observe(rotation)
        applyOutputOrientation()
    }
    private fun applyOutputOrientation(): Boolean {
        if (closed) return false
        val target = outputOrientation.target(activeCaptureToken != null, recordingBusy) ?: return true
        if (imageCapture == null && cineSession == null) return false
        return try {
            // PreviewView owns preview orientation and metering coordinates. Rotate only output use cases.
            imageCapture?.targetRotation = target
            cineSession?.video?.targetRotation = target
            outputOrientation = outputOrientation.copy(applied = target)
            true
        } catch (failure: Exception) {
            lastFailure = "撮影の向きを適用できません: ${failure.message}"
            event("ERROR output rotation ${failure.javaClass.simpleName}: ${failure.message}")
            false
        }
    }

    private fun observeThermals() {
        try {
            val power = context.getSystemService(PowerManager::class.java)
            fun update(value: Int) {
                if (closed) return
                thermalCode = value; thermalSeverity = value
                thermalStatus = "OS ${ProbeControls.thermalName(value)} ($value); not temperature °C or a quality test"
                log.write("THERMAL $thermalStatus")
                if (ProbeControls.shouldStopRecording(value) && recordingBusy) cine.stop("OS thermal ${ProbeControls.thermalName(value)}")
            }
            val listener = PowerManager.OnThermalStatusChangedListener { update(it) }
            power.addThermalStatusListener(main, listener)
            removeThermalListener = { power.removeThermalStatusListener(listener) }
            update(power.currentThermalStatus)
        } catch (failure: Exception) { log.write("THERMAL_UNAVAILABLE ${failure.message}") }
    }

    private fun refreshRawAdmission() {
        if (closed) {
            if (photoRollCloseAcknowledged && !recordingBusy) photoRollCameraOwner.close()
            else if (!photoRollCloseAcknowledged) photoRollCameraOwner.holdUnknown()
        }
        if (closed && !recordingBusy && !bound) rawCameraOwner.close()
        else rawCameraOwner.update(busy || recordingBusy || exposureOperationPending || activeCaptureToken != null ||
            controlOperation.token != null || stillExposure?.ownsCapture == true || (bound && !controlReady))
    }
    private fun event(message: String) { refreshRawAdmission(); status = message; log.write(message) }
    private fun clearControlDeadline() {
        controlTimeout.cancel()
    }
    private fun clearLiveExposure(keepTarget: Boolean = false) {
        exposureFlush.cancel()
        val retained = liveControlIntent
        liveControls.cancel(keepTarget); exposureOperationPending = false; exposureQueued = false
        liveControlIntent = if (keepTarget) retained else null
        if (!keepTarget) liveIntentKey = null
        liveExposureTarget = liveControlIntent?.exposure
    }
    private fun invalidateControl() {
        clearControlDeadline(); controlOperation.invalidate()
    }
    private fun expireControl(token: ControlToken) {
        if (!controlOperation.expire(token, SystemClock.elapsedRealtime())) return
        autofocusObservations = autofocusObservations.suspend()
        clearControlDeadline(); clearLiveExposure(keepTarget = true)
        val capturePreparation = runtimeTarget == RuntimeTarget.CAPTURE
        busy = false; controlReady = false
        operationReceipt(operationReceipt.copy(phase = ControlPhase.UNKNOWN, acceptedAtMs = null,
            detail = "設定応答期限を超過・適用状態不明。センサー露光の継続とアプリ待ちを区別してください"))
        lastFailure = operationReceipt.detail
        desired = "CONTROL_TIMEOUT; sensor state unknown"
        event("CONTROL_TIMEOUT token=$token target=$runtimeTarget lastPreviewReceipt=[$controlReceipt]; API response unconfirmed, not proof of sensor freeze")
        if (capturePreparation) failCapturePreparation("撮影設定の受付期限を超過・撮影未開始")
    }
    private fun controlCurrent(token: ControlToken): Boolean {
        if (closed || token.epoch != epoch || !controlOperation.current(token)) return false
        if (SystemClock.elapsedRealtime() >= controlOperation.deadlineMs) { expireControl(token); return false }
        return true
    }
    private fun beginControl(target: ControlSnapshot, kind: RuntimeTarget = RuntimeTarget.GENERAL, startOnCameraStart: Boolean = false) {
        if (target.overrides.focusDistance != operationReceipt.accepted?.overrides?.focusDistance)
            autofocusObservations = autofocusObservations.suspend()
        invalidateControl()
        runtimeTarget = kind
        runtimeRevision = stillExposure?.target?.revision ?: 0L
        val previous = exposureDurations.previous(selectedId)
        val budget = controlBudgetMs(target.exposure?.exposureNs, previous, sample?.frameDurationNs)
        val token = controlOperation.begin(epoch, SystemClock.elapsedRealtime(), budget, startOnCameraStart)
        exposureDurations.submitted(selectedId, target.exposure?.exposureNs)
        operationReceipt(operationReceipt.copy(epoch = epoch, sequence = ++receiptSequence,
            phase = ControlPhase.PENDING, requested = target, acceptedAtMs = null,
            detail = "送信中・応答期限${budget}ms（前後露光/実測frame周期を考慮）"))
        controlTimeout.arm(budget) {
            if (controlOperation.current(token)) expireControl(token)
        }
        if (kind != RuntimeTarget.PREVIEW || stillExposure?.filesSaved != false) lastFailure = null
        sampleBurstUntilMs = SystemClock.elapsedRealtime() + 2500
        log.write("CONTROL_BEGIN token=$token kind=$kind revision=$runtimeRevision budgetMs=$budget requested=$target previousExposureNs=$previous observedFrameNs=${sample?.frameDurationNs} deadlineStart=${if (startOnCameraStart) "cameraStart" else "begin"}; budget is not shutter lag")
    }
    /** Bind restore only: the same budget starts once the bound camera is OPEN or returns its first result. */
    private fun controlCameraStarted(generation: Int, source: String) {
        if (closed || generation != epoch) return
        val token = controlOperation.token ?: return
        val now = SystemClock.elapsedRealtime()
        if (!controlOperation.cameraStarted(token, now)) return
        controlTimeout.arm(controlOperation.deadlineMs - now) {
            if (controlOperation.current(token)) expireControl(token)
        }
        log.write("CONTROL_DEADLINE_START token=$token source=$source remainingMs=${controlOperation.deadlineMs - now}; camera start is not control response")
    }
    private fun acceptedControl() {
        // The owning listener checked the deadline before any acceptance writes on the main thread.
        val token = controlOperation.token ?: return
        clearControlDeadline(); controlOperation.finish(token)
        sampleBurstUntilMs = SystemClock.elapsedRealtime() + 2500
        val accepted = operationReceipt.requested ?: return
        autofocusObservations = autofocusObservations.controlsAccepted(epoch, SystemClock.elapsedRealtime(),
            accepted.overrides.focusDistance, editControls.overrides.focusDistance,
            selectedReport?.autoFocusAvailable == true)
        exposureDurations.accepted(selectedId, accepted.exposure?.exposureNs)
        operationReceipt(operationReceipt.copy(epoch = epoch, phase = ControlPhase.ACCEPTED,
            accepted = accepted, acceptedAtMs = SystemClock.elapsedRealtime(), detail = when (runtimeTarget) {
                RuntimeTarget.PREVIEW -> "preview API受付・撮影targetの受付/画質一致とは別"
                RuntimeTarget.CAPTURE -> "撮影設定API受付・単発結果とは別"
                RuntimeTarget.GENERAL -> "受付済・実測待ち"
            }))
    }
    fun selectExposure(key: CaptureKey, index: Int) {
        if (!canSelectExposure || selectedReport?.manualBlockReason != null) return
        val target = liveExposureSelection(key, index, exposureChoices, editControls, previewExposureSamples,
            epoch, SystemClock.elapsedRealtime())
            ?: run { event("Exposure input unavailable: fresh AUTO preview values and supported candidates required"); return }
        offerLiveControls(target)
    }
    private fun offerLiveControls(target: ControlSnapshot) {
        if (!canSelectLiveControls || target == editControls) return
        if (target.overrides.focusDistance != editControls.overrides.focusDistance)
            autofocusObservations = autofocusObservations.suspend()
        stillResumeIntent.clear()
        cancelPreviewWait()
        liveControls.offer(epoch, target)
        liveControlIntent = target; liveExposureTarget = target.exposure; liveIntentKey = exposureKey()
        exposureOperationPending = true; exposureQueued = true
        busy = true
        scheduleLiveControls()
    }
    private fun scheduleLiveControls() {
        if (liveControls.active == null && liveControls.queued != null && exposureFlush.job == null) {
            exposureFlush.arm(32) {
                liveControls.take()?.let(::dispatchLiveControls)
            }
        }
    }
    private fun dispatchLiveControls(entry: LiveControlEntry) {
        if (closed || entry.epoch != epoch || liveControls.active != entry || recordingBusy) return
        val c = camera ?: return
        val target = entry.controls
        val manual = target.exposure != null
        val key = exposureKey()
        try {
            cancelPreviewWait()
            val request = if (manual && mode == CaptureMode.STILL)
                selectStillTarget(target.exposure, target.overrides, target.locks, target.evIndex)
                else target.also { stillExposure = null }
            val kind = if (manual && mode == CaptureMode.STILL) RuntimeTarget.PREVIEW else RuntimeTarget.GENERAL
            beginControl(request, kind)
            busy = true; controlReady = false; exposureQueued = liveControls.queued != null
            desired = "要求=$target; runtime=${request.exposure} 送信中"
            val finish = {
                // These are acceptance history only. A newer intent remains in the queue and UI.
                appliedExposure = target.exposure; overrides = target.overrides; manualExposure = manual
                acceptLocks(target.locks, "Live aggregate snapshot")
                acceptedControl()
                target.exposure?.let { preferences.saveExposure(key, it.iso.toString(),
                    java.math.BigDecimal.valueOf(it.exposureNs, 6).toPlainString()) }
                overrideStatus = "Accepted=${target.overrides}; actual results separate"
                if (manual) evStatus = "EV inactive while MANUAL exposure is requested"
                liveControls.complete(entry)
                liveControlIntent = liveControls.intent; liveExposureTarget = liveControlIntent?.exposure
                if (liveControlIntent == null) liveIntentKey = null
                exposureOperationPending = liveControls.hasWork; exposureQueued = liveControls.queued != null
                busy = liveControls.hasWork
                controlReady = !busy && (stillExposure?.canCapture ?: true)
                desired = "API受付=$target; 実測は別確認"
                if (liveControls.hasWork) scheduleLiveControls() else if (kind == RuntimeTarget.PREVIEW) armPreviewWait()
            }
            val applyEvOrFinish = {
                if (manual || target.evIndex == acceptedEv) finish()
                else applyEv(c, entry.epoch, key, target.evIndex ?: 0, persist = false, accepted = finish)
            }
            val acceptedRuntime = controlReceipt.accepted
            if (acceptedRuntime != null && acceptedRuntime.exposure == request.exposure &&
                acceptedRuntime.overrides == target.overrides && acceptedRuntime.locks == target.locks) {
                applyEvOrFinish()
            } else requestSnapshot(c, entry.epoch, request.exposure, target.overrides, target.locks,
                cancelFocus = (target.overrides.focusDistance == null) != (overrides.focusDistance == null),
                boostPercent = if (kind == RuntimeTarget.PREVIEW) runtimeBoost else null,
                accepted = applyEvOrFinish, failed = { failure -> error("live controls", failure) })
        } catch (failure: Exception) {
            operationReceipt(operationReceipt.copy(phase = ControlPhase.UNKNOWN, acceptedAtMs = null,
                detail = "Live control failed; latest intent retained, reset or rebind required"))
            error("live controls", failure)
            invalidateControl(); clearLiveExposure(keepTarget = true); busy = false; controlReady = false
        }
    }
    private fun error(operation: String, e: Exception) {
        lastFailure = "$operation: ${e.message}"
        operationReceipt(operationReceipt.failure(e.message ?: operation,
            operation.contains("validation") || operation.contains("input")))
        if (operationReceipt.phase == ControlPhase.UNKNOWN) {
            autofocusObservations = autofocusObservations.suspend()
            controlReady = false; busy = false; invalidateControl(); clearLiveExposure(keepTarget = true)
        }
        event("ERROR $operation ${e.javaClass.simpleName}: ${e.message}")
    }

    fun reportPickerFailure(failure: Exception) { error("verification report picker", failure) }
    fun reportPickerCancelled() { event("Verification report save cancelled; no document written") }
    fun exportVerificationReport(uri: Uri) {
        if (closed || exportingReport || recordingBusy) {
            if (!closed) event("Report save unavailable while recording/finalizing or another report is pending")
            return
        }
        val snapshotAt = java.time.Instant.now()
        val observationNowMs = SystemClock.elapsedRealtime()
        val displayTarget = logicalCaptureTarget(epoch, controlReceipt, liveExposureTarget, stillExposure?.target, appliedExposure)
        val displayDiagnostics = listOf(CaptureKey.ISO, CaptureKey.SHUTTER).joinToString("\n") {
            exposureDisplayDiagnostic(it, previewExposureSamples, epoch, observationNowMs, exposureChoices, bound, displayTarget)
        }
        val snapshot = buildProbeReportSnapshot(
            """
            cameraId=$selectedId mode=$mode bound=$bound ready=$controlReady operationPending=$busy
            state=$status
            desiredExposure=$desired
            requestedIsoDraft=$requestedIso requestedMsDraft=$requestedMs
            controlSnapshot=$overrideStatus
            autoLocks=$lockStatus
            diagnosticDistortion=$diagnosticDistortionStatus
            focus=$focusStatus EV=$evStatus thermal=$thermalStatus
            outputOrientation=$outputOrientation
            observedCaptureResult=$measured
            $displayDiagnostics
            latestLiveIntent=$liveControlIntent livePending=$liveControlsPending
            normalStillExposure=$stillExposure
            still=$stillResolution
            video=$videoSelection
            recordingStage=$recordingStage recordingStats=$recordingStats""",
            cameraXReports,
            reports.joinToString("\n\n") { it.text },
        )
        val resolver = context.applicationContext.contentResolver
        exportingReport = true
        mediaIo.execute {
            try {
                val bytes = writeProbeReport(resolver, uri, snapshotAt, snapshot, log)
                main.execute {
                    if (!closed) { exportingReport = false; event("REPORT_SAVED uri=$uri bytes=$bytes; review before sharing; no automatic upload") }
                    else log.write("LATE REPORT_SAVED uri=$uri bytes=$bytes")
                }
            } catch (failure: Exception) {
                main.execute {
                    if (!closed) { exportingReport = false; error("report save; selected document may be partial, original media unchanged", failure) }
                    else log.write("LATE REPORT_ERROR ${failure.javaClass.simpleName}; selected document may be partial")
                }
            }
        }
    }

    fun initialize(previewView: PreviewView) {
        view = previewView
        photoRollProviderPending = true
        photoRollRebind = true
        try {
            reports = CameraReports.read(context, log::write)
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                if (closed) { photoRollProviderPending = false; return@addListener }
                try {
                    provider = future.get()
                    val available = provider!!.availableCameraInfos
                    val entries = available.map { info ->
                        val id = Camera2CameraInfo.from(info).cameraId
                        val supported = try { ImageCapture.getImageCaptureCapabilities(info).supportedOutputFormats }
                        catch (e: Exception) { error("CameraX capabilities id=$id", e); emptySet() }
                        "CameraX id=$id formats=${supported.joinToString { formatName(it) }}"
                    }
                    cameraXReports = entries.joinToString("\n")
                    entries.forEach(log::write)
                    val ids = available.map { Camera2CameraInfo.from(it).cameraId }
                    availableCameraIds = ids.toSet()
                    reports.filter { it.id !in ids }.forEach {
                        log.write("CameraX id=${it.id} unavailable for selection; Camera2 report only")
                    }
                    val savedId = preferences.text("camera")
                    selectedId = savedId.takeIf { it in ids } ?: available.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_BACK }
                        ?.let { Camera2CameraInfo.from(it).cameraId } ?: ids.firstOrNull()
                    if (savedId.isNotEmpty() && savedId != selectedId) log.write("CAMERA_FALLBACK requested=$savedId unavailable; applied=$selectedId; saved request retained")
                    format = preferences.text("format/$selectedId", ImageCapture.OUTPUT_FORMAT_JPEG.toString()).toIntOrNull() ?: ImageCapture.OUTPUT_FORMAT_JPEG
                    bind()
                } catch (e: Exception) { photoRollRebind = null; error("initialize", e) }
                finally { photoRollProviderPending = false }
            }, main)
        } catch (e: Exception) { photoRollProviderPending = false; photoRollRebind = null; error("capability enumeration", e) }
    }

    private fun captureBlocksControl(): Boolean {
        if (activeCaptureToken == null && stillExposure?.let { it.ownsCapture && !it.filesTerminal } != true) return false
        event("撮影設定を専有中です。完了を待つかPreviewを停止して復旧してください")
        return true
    }
    private fun cancelPreviewWait() {
        previewWait.cancel()
    }
    private fun cancelPhotoDeadline() {
        photoDeadline.cancel()
    }
    private fun clearStillExposure() {
        cancelPreviewWait(); cancelPhotoDeadline()
        stillExposure = null; runtimeTarget = RuntimeTarget.GENERAL
    }
    private fun clearRetainedInterop() {
        // The clear targets held options on the old control; its Future tracks application.
        // An inactive/cancelled old Future is not evidence for the new session or exposure end.
        val previous = camera?.let { Camera2CameraControl.from(it.cameraControl) }?.also { retainedInterop = it } ?: retainedInterop ?: return
        try {
            val clear = previous.clearCaptureRequestOptions()
            clear.addListener({
                try { clear.get(); log.write("INTEROP_HELD_OPTIONS_CLEAR old control acknowledged") }
                catch (failure: Exception) { log.write("INTEROP_HELD_OPTIONS_CLEAR old result unavailable: " + failure.javaClass.simpleName) }
            }, main)
        } catch (failure: Exception) { log.write("INTEROP_HELD_OPTIONS_CLEAR_FAILED " + failure.message); throw failure }
    }
    private fun plannedStill(value: ManualExposure, extras: SensorOverrides, locks: AutoLocks, evIndex: Int? = acceptedEv): StillExposureTarget {
        NormalExposurePolicy.validate(value)
        val report = selectedReport ?: error("No Camera2 capability report")
        require(report.manualBlockReason == null) { report.manualBlockReason!! }
        val planning = ExposureSimulationPolicy.plan(value, report.isoRange, report.exposureRange,
            report.maxFrameDurationNs, maxOf(33_333_333L, lastPreviewMinFrameNs ?: 0L))
        require(planning is SimulationPlanning.Ready) { "明るさ近似previewを構成できません: " + (planning as SimulationPlanning.Blocked).reason }
        return StillExposureTarget(epoch, ++targetRevision, planning.plan,
            ControlSnapshot(value, evIndex, extras, locks), if (report.unityPostRawBoostSupported) 100 else null)
    }
    private fun selectStillTarget(value: ManualExposure, extras: SensorOverrides, locks: AutoLocks, evIndex: Int? = acceptedEv): ControlSnapshot {
        val target = plannedStill(value, extras, locks, evIndex)
        val previous = stillExposure
        stillExposure = if (previous == null || (previous.ownsCapture && previous.filesTerminal)) StillExposureState(target)
            else previous.retarget(target)
        check(stillExposure?.target == target) { "撮影中のtargetは変更できません" }
        return target.controls.copy(exposure = target.plan.preview)
    }
    private fun armPreviewWait() {
        if (liveControlsPending) return
        val state = stillExposure ?: return
        if (state.canCapture) { cancelPreviewWait(); return }
        if (state.phase !in setOf(StillExposurePhase.PREVIEW_APPLYING, StillExposurePhase.RESTORING) || previewWait.job != null) return
        val revision = state.target.revision
        val budget = controlBudgetMs(state.target.plan.preview.exposureNs, exposureDurations.previous(selectedId), sample?.frameDurationNs)
        previewWait.arm(budget) {
            val current = stillExposure
            if (current?.target?.revision == revision &&
                current.phase in setOf(StillExposurePhase.PREVIEW_APPLYING, StillExposurePhase.RESTORING)) {
                autofocusObservations = autofocusObservations.suspend()
                stillExposure = current.unknown("preview実測の確認期限を超過。保存結果とは別・AUTOまたは接続停止で復旧")
                invalidateControl(); clearLiveExposure(keepTarget = true)
                controlReady = false; busy = false; lastFailure = stillExposure?.detail
                event("PREVIEW_OBSERVATION_TIMEOUT revision=" + revision + "; sensor/CameraX timing unconfirmed, not a save failure")
            }
        }
    }
    private fun observeStill(frame: SimulationFrame) {
        val previous = stillExposure ?: return
        val next = previous.observe(frame)
        stillExposure = next
        if (activeCaptureToken == null) controlReady = next.canCapture
        if (next.canCapture) { cancelPreviewWait(); applyOutputOrientation() } else armPreviewWait()
        if (frame.intent == SimulationIntent.STILL || previous.phase != next.phase) {
            log.write("STILL_RUNTIME_RESULT revision=" + next.target.revision + " phase=" + next.phase +
                " intent=" + frame.intent + " requested=" + frame.requested + " actual=" + frame.actual +
                " frameNs=" + frame.frameDurationNs + "; brightness/output correspondence is a separate check")
        }
    }
    private fun restoreStillPreview() {
        val state = stillExposure ?: return
        val c = camera ?: return
        if (!owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            pendingForegroundBind = true; stillExposure = state.suspend(); controlReady = false; busy = false; return
        }
        val preview = state.target.controls.copy(exposure = state.target.plan.preview)
        beginControl(preview, RuntimeTarget.PREVIEW)
        busy = true; controlReady = false
        event("preview復帰待ち・保存結果と別。直前のセンサー長露光による待ちを含む場合があります")
        try { requestSnapshot(c, epoch, preview.exposure, preview.overrides, preview.locks, cancelFocus = false,
            boostPercent = state.target.boostPercent,
            accepted = {
                acceptedControl(); busy = false; controlReady = stillExposure?.canCapture == true
                log.write("PREVIEW_RESTORE_ACK receipt=" + controlReceipt.sequence + "; new PREVIEW observation still required")
                armPreviewWait()
            }, failed = { failure -> busy = false; controlReady = false; error("preview restoration (photo result separate)", failure) })
        } catch (failure: Exception) { busy = false; controlReady = false; error("preview restoration (photo result separate)", failure) }
    }
    private fun failCapturePreparation(reason: String) {
        val state = stillExposure ?: return
        if (state.singleIssued) return // No public per-shot cancel; never overwrite an outstanding single request.
        invalidateControl(); cancelPhotoDeadline()
        stillExposure = state.captureReceipt(state.captureReceipt.copy(phase = ControlPhase.UNKNOWN,
            acceptedAtMs = null, detail = reason)).preparationAborted(reason)
        activeCaptureToken = null; photoStage = PhotoStage.FAILED; busy = false; controlReady = false
        applyOutputOrientation()
        lastFailure = reason
        log.write("CAPTURE_PREPARATION_FAILED " + reason + "; takePicture not issued")
        restoreStillPreview()
    }
    private fun finishStillPhoto(saved: Boolean) {
        cancelPhotoDeadline()
        stillExposure = stillExposure?.filesFinished(saved)
        if (stillExposure != null) { controlReady = false; restoreStillPreview() }
    }
    /** Called before Activity lifecycle can restart CameraX. Deferred binds are not active work. */
    fun onHostStarting() {
        if (!closed) { photoRollPriority.starting(); photoRollHostMayStart = true }
    }

    fun onForeground() {
        onHostStarting()
        rawCameraOwner.foreground(true)
        rawQueue.onForeground()
        refreshRawAdmission()
        if (!closed && pendingForegroundBind) { pendingForegroundBind = false; busy = false; bind() }
        handleRecordingGate(recordingStartGate.foreground(previewExposureSamples.latestFrame))
    }

    fun selectCamera(id: String) {
        if (captureBlocksControl()) return
        // Same-lens taps must not rebind; RESTORING/UNKNOWN still own the capture even after files are terminal.
        if (id == selectedId && bound) return
        if (stillExposure?.ownsCapture == true) return
        if (availableCameraIds.isNotEmpty() && id !in availableCameraIds) { event("UNSUPPORTED camera id=$id by CameraX"); return }
        if (!busy && !recordingBusy) {
            stillResumeIntent.clear(); pendingForegroundBind = false
            selectedId = id; preferences.put("camera", id)
            format = preferences.text("format/$id", ImageCapture.OUTPUT_FORMAT_JPEG.toString()).toIntOrNull() ?: ImageCapture.OUTPUT_FORMAT_JPEG
            bind()
        }
    }
    private fun exposureKey() = "exposure/$selectedId/${mode.name}"
    fun editIso(value: String) { if (captureBlocksControl()) return; requestedIso = value; preferences.put(exposureKey() + "/iso", value) }
    fun editMs(value: String) { if (captureBlocksControl()) return; requestedMs = value; preferences.put(exposureKey() + "/ms", value) }
    fun selectMode(value: CaptureMode) {
        if (busy || recordingBusy || mode == value) return
        stillResumeIntent.clear(); pendingForegroundBind = false
        clearStillExposure(); mode = value; preferences.put("mode", value.name); bind()
    }
    fun selectVideo(key: String) {
        if (busy || recordingBusy || mode != CaptureMode.CINE || videoChoices.none { it.key == key }) return
        preferences.put("video/$selectedId", key); bind()
    }
    fun setAudio(value: Boolean) { if (activeCaptureToken == null && !recordingBusy) { audioWanted = value; if (!value) { cancelPendingRecording(); audioPermissionDenied = false }; preferences.put("audio", value) } }
    fun chooseCompositionGrid(value: Boolean) {
        compositionGrid = value
        preferences.putCompositionGrid(value)
    }

    fun chooseFaceFocus(value: Boolean) {
        faceFocus = value; preferences.putFaceFocus(value)
        // Detection follows on the next preview result (refreshFaceDetection); no rebind.
        if (!value) { faceFocusTarget.reset(); faceDetection = null }
    }
    fun chooseHighResolution(value: Boolean) {
        if (captureBlocksControl()) return
        if (busy || recordingBusy) return
        highResolution = value; preferences.put("highResolution", value); if (mode == CaptureMode.STILL) bind()
    }
    fun requestRecordingPermission(): Boolean {
        if (microphoneRequestInFlight || closed || mode != CaptureMode.CINE || !bound) return false
        microphoneRequestInFlight = true
        recordingStartGate.request(epoch)
        return true
    }

    fun onRecordingPermissionResult(granted: Boolean) {
        microphoneRequestInFlight = false
        reportAudioPermission(granted)
        handleRecordingGate(recordingStartGate.permission(granted, realtimeSensorClock, previewExposureSamples.latestFrame))
    }

    fun cancelPendingRecording() {
        microphoneRequestInFlight = false
        handleRecordingGate(recordingStartGate.cancel())
    }

    private fun handleRecordingGate(result: RecordingStartGate.Result) {
        when (result) {
            RecordingStartGate.Result.NONE -> Unit
            RecordingStartGate.Result.WAIT -> recordingStartDeadline.arm(RecordingStartGate.WAIT_MS) {
                handleRecordingGate(recordingStartGate.expire())
            }
            RecordingStartGate.Result.RETRY -> {
                recordingStartDeadline.cancel()
                event("Recording not started; retry Record when the camera is ready")
            }
            RecordingStartGate.Result.START -> {
                recordingStartDeadline.cancel()
                startRecording()
            }
        }
    }

    fun startRecording() {
        val pending = recordingStartGate.cancel()
        if (pending != RecordingStartGate.Result.NONE || microphoneRequestInFlight) {
            handleRecordingGate(RecordingStartGate.Result.RETRY)
            return
        }
        if (mode != CaptureMode.CINE || !bound || !controlReady || busy || recordingBusy) return
        val session = cineSession ?: return
        if (ProbeControls.shouldStopRecording(thermalCode)) {
            thermalRecordingRejectionSequence++
            event("Recording blocked by OS thermal ${ProbeControls.thermalName(thermalCode)}; wait for cooling")
            return
        }
        if (!owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            event("Recording requires a visible activity; retry Record after resume"); return
        }
        if (!applyOutputOrientation()) return
        rawCameraOwner.update(true)
        log.write("VIDEO_ORIENTATION startRotation=${outputOrientation.applied}; fixed until completion")
        cine.start(session.recorder, audioWanted, "${session.choice.label} exposure=[$desired] overrides=[$overrides] requestedLocks=[$autoLocks]")
    }
    fun stopRecording() { cancelPendingRecording(); cine.stop("user") }
    fun reportAudioPermission(granted: Boolean) {
        audioPermissionDenied = !granted
        event("MICROPHONE permission=$granted${if (granted) "" else "; recording not started; grant permission or explicitly select audio off"}")
    }
    fun onBackground() {
        handleRecordingGate(recordingStartGate.background())
        photoRollHostMayStart = false
        photoRollPriority.background()
        rawCameraOwner.foreground(false)
        cine.stop("activity background; no background recording")
        if (mode == CaptureMode.STILL && (bound || stillExposure != null || exposureOperationPending)) {
            val pendingAuto = if (runtimeTarget == RuntimeTarget.GENERAL) autoResumeTarget(operationReceipt) else null
            stillResumeIntent.remember(exposureKey(), null, null,
                liveControlIntent ?: pendingAuto, liveControlIntent ?: stillExposure?.target?.controls ?: selectedControls)
            // Invalidate the old session while keeping only its logical target for the next bind.
            pendingForegroundBind = true
            stopPreview()
            log.write("STILL_BACKGROUND session invalidated; safe preview rebind deferred to foreground")
            return
        }
        if (controlOperation.token != null || exposureOperationPending) {
            autofocusObservations = autofocusObservations.suspend()
            invalidateControl(); clearLiveExposure(keepTarget = true); busy = false
            controlReady = false
            controlReceipt = controlReceipt.copy(phase = ControlPhase.UNKNOWN, acceptedAtMs = null, detail = "背景化により送信/応答待ちを終了・AUTOまたは再接続で復旧")
        }
    }
    private fun onCineChanged() {
        if (!closed && pendingStop && !recordingBusy) { pendingStop = false; stop() }
        else if (!closed && !recordingBusy) applyOutputOrientation()
        refreshRawAdmission()
    }

    fun focusCenter() {
        val previewView = view ?: return
        focusAt(previewView.width / 2f, previewView.height / 2f, "center")
    }

    fun focusAt(x: Float, y: Float, source: String = "tap") {
        if (captureBlocksControl()) return
        if (busy || recordingBusy || !bound || !controlReady) return
        val c = camera ?: return
        val previewView = view ?: return
        try {
            val requestedPoint = ProbeControls.normalizedPreviewPoint(x, y, previewView.width, previewView.height)
            check(previewView.previewStreamState.value == PreviewView.StreamState.STREAMING) { "Preview not streaming; wait for the visible image before metering" }
            var flags = if (selectedReport?.autoFocusAvailable == true && overrides.focusDistance == null) FocusMeteringAction.FLAG_AF else 0
            if (!manualExposure) flags = flags or FocusMeteringAction.FLAG_AE
            check(flags != 0) { "AF unavailable or MF selected, and AE is manual; use AF/default or AUTO reset" }
            val point = previewView.meteringPointFactory.createPoint(x, y)
            val action = FocusMeteringAction.Builder(point, flags).setAutoCancelDuration(5, TimeUnit.SECONDS).build()
            // Public support check validates the full-sensor point, not every displayed-image/letterbox boundary.
            check(c.cameraInfo.isFocusMeteringSupported(action)) { "CameraX cannot meter this point: unsupported/invalid point or preview transform not ready" }
            val generation = epoch
            val includesAf = flags and FocusMeteringAction.FLAG_AF != 0
            val kinds = if (includesAf) { if (flags and FocusMeteringAction.FLAG_AE != 0) "AF+AE" else "AF only" } else "AE only"
            val target = "$source requested=$kinds at viewNormalized=$requestedPoint (not sensor coordinates)"
            busy = true; focusStatus = "$target PENDING"
            focusFeedback = FocusFeedback(requestedPoint, FocusPhase.PENDING)
            log.write("FOCUS_DESIRED $target flags=$flags; actual sensor mapping is observed separately in request/result regions")
            val priorFaceAe = faceAe?.submitted != null
            val priorFaceAf = faceAf?.submitted != null
            val includesAe = flags and FocusMeteringAction.FLAG_AE != 0
            fun startMetering() {
                if (includesAe) tapAeUntil = SystemClock.elapsedRealtime() + 5_000
                // Face AF stays off while the action (auto-cancelled after 5 s) owns AF, then resumes.
                if (includesAf) tapAfUntil = SystemClock.elapsedRealtime() + 5_000
                val future = c.cameraControl.startFocusAndMetering(action)
                future.addListener({
                    if (generation != epoch || closed) return@addListener
                    busy = false
                    try {
                        val result = future.get()
                        focusFeedback = FocusFeedback(requestedPoint, FocusPhase.COMPLETED, if (includesAf) result.isFocusSuccessful else null)
                        focusStatus = if (includesAf) "$target AF API result=${result.isFocusSuccessful}; supported portions only, inspect actual regions/quality"
                            else "$target AE metering API completed; no AF requested; inspect actual region"
                        event("FOCUS $focusStatus")
                    } catch (failure: Exception) { focusFeedback = FocusFeedback(requestedPoint, FocusPhase.FAILED); focusStatus = "Focus request failed"; error("focus", failure) }
                }, main)
            }
            // Held face AE/AF regions are cleared first so they cannot compete with the action's regions.
            if ((includesAe && priorFaceAe) || (includesAf && priorFaceAf)) {
                if (includesAe && priorFaceAe) tapAeUntil = Long.MAX_VALUE
                if (includesAf && priorFaceAf) tapAfUntil = Long.MAX_VALUE
                fun preparationFailed(failure: Exception) {
                    tapAePreparation.cancel()
                    tapAeUntil = 0L
                    tapAfUntil = 0L
                    busy = false
                    focusFeedback = FocusFeedback(requestedPoint, FocusPhase.FAILED)
                    focusStatus = "Focus request failed"
                    error("tap AE preparation", failure)
                }
                tapAePreparation.arm(controlBudgetMs(null, exposureDurations.previous(selectedId), sample?.frameDurationNs)) {
                    ++snapshotSequence
                    preparationFailed(java.util.concurrent.TimeoutException("Tap AE snapshot timed out"))
                }
                requestSnapshot(c, generation, runtimeExposure, overrides, autoLocks,
                    cancelFocus = false, boostPercent = runtimeBoost, auxiliary = true,
                    accepted = { tapAePreparation.cancel(); startMetering() }, failed = ::preparationFailed)
            } else startMetering()
        } catch (failure: Exception) {
            tapAePreparation.cancel()
            tapAeUntil = 0L
            tapAfUntil = 0L
            busy = false; focusFeedback = null; focusStatus = "Focus/metering request rejected: ${failure.message}"
            error("focus validation", failure)
        }
    }

    fun selectEv(index: Int) {
        if (!canSelectLiveControls) return
        val c = camera ?: return
        try {
            val state = c.cameraInfo.exposureState
            val range = state.exposureCompensationRange
            val target = ProbeControls.evTarget(index, 0, range.lower..range.upper,
                state.isExposureCompensationSupported, editControls.exposure == null)
            offerLiveControls(editControls.copy(evIndex = target))
            // A saved user request is distinct from acceptedEv and CaptureResult evidence.
            preferences.put("${exposureKey()}/ev", target.toString())
        } catch (failure: Exception) { rejectLiveInput("EV", failure) }
    }

    private fun rejectLiveInput(name: String, failure: Exception) {
        lastFailure = "$name: ${failure.message}"
        event("LIVE_INPUT_REJECTED $name ${failure.message}; active snapshot unchanged")
    }

    private fun applyEv(c: Camera, generation: Int, key: String, requested: Int, persist: Boolean, accepted: () -> Unit) {
        val token = controlOperation.token ?: return
        if (!controlCurrent(token)) return
        try {
            val state = c.cameraInfo.exposureState
            if (!state.isExposureCompensationSupported) {
                acceptedEv = null
                operationReceipt(operationReceipt.copy(requested = operationReceipt.requested?.copy(evIndex = null)))
                evStatus = "CameraX EV unsupported; requested index=$requested not applied"
                log.write("EV_UNSUPPORTED $evStatus")
                accepted(); return
            }
            val range = state.exposureCompensationRange
            val target = if (range.contains(requested)) requested else 0
            require(range.contains(target)) { "No neutral EV fallback available in $range" }
            val fallback = if (requested != target) "; request outside current $range, neutral fallback, saved request retained" else ""
            evStatus = "Requested index=$requested step=${state.exposureCompensationStep}; target=$target PENDING$fallback"
            busy = true; controlReady = false
            val future = c.cameraControl.setExposureCompensationIndex(target)
            future.addListener({
                if (generation != epoch || !controlCurrent(token)) return@addListener
                try {
                    val value = future.get()
                    acceptedEv = value
                    operationReceipt(operationReceipt.copy(requested = operationReceipt.requested?.copy(evIndex = value)))
                    if (persist) preferences.put("$key/ev", requested.toString())
                    evStatus = "Requested index=$requested, CameraX accepted=$value step=${state.exposureCompensationStep}$fallback; check actual CaptureResult"
                    log.write("EV $evStatus")
                    accepted()
                } catch (failure: Exception) {
                    busy = false; controlReady = false; lockStatus = "State unknown after EV/control failure; use AUTO reset"
                    error("EV control", failure)
                }
            }, main)
        } catch (failure: Exception) {
            busy = false; controlReady = false; lockStatus = "State unknown after EV/control failure; use AUTO reset"
            error("EV control", failure)
        }
    }
    fun selectFormat(value: Int) {
        if (captureBlocksControl()) return
        if (busy || recordingBusy || mode != CaptureMode.STILL) return
        if (value !in formats) { event("UNSUPPORTED ${formatName(value)} by CameraX id=$selectedId"); return }
        format = value; preferences.put("format/$selectedId", value.toString()); bind()
    }

    fun selectWhiteBalance(value: Int?) = changeOverrides(editControls.overrides.copy(whiteBalance = value), OverrideField.WHITE_BALANCE)
    fun selectAntiBanding(value: Int?) = changeOverrides(editControls.overrides.copy(antiBanding = value), OverrideField.ANTI_BANDING)
    fun restoreAutofocus() = changeOverrides(editControls.overrides.copy(focusDistance = null), OverrideField.FOCUS)
    fun selectManualFocus(value: Float) = changeOverrides(editControls.overrides.copy(focusDistance = value), OverrideField.FOCUS)

    private fun saveOverrides(key: String, value: SensorOverrides) {
        saveProbeOverrides(preferences, key, value)
    }

    private fun savedOverrides(key: String): SensorOverrides =
        restoreProbeOverrides(preferences, log, key) {
            selectedReport?.overrides ?: OverrideCapabilities()
        }

    private fun changeOverrides(candidate: SensorOverrides, edited: OverrideField) {
        if (!canSelectLiveControls) return
        try {
            candidate.validate(selectedReport?.overrides ?: OverrideCapabilities())
            val current = editControls
            val targetLocks = current.locks.forControls(current.exposure != null, candidate.whiteBalance)
            offerLiveControls(current.copy(overrides = candidate, locks = targetLocks))
            // Persist the explicitly edited preference, never fallback values from another group.
            candidate.persistencePatch(edited).forEach { (name, saved) -> preferences.put("${exposureKey()}/$name", saved) }
        } catch (failure: Exception) { rejectLiveInput("override", failure) }
    }

    fun toggleExposureLock() = setLocks(autoLocks.copy(exposure = !autoLocks.exposure))
    fun toggleWhiteBalanceLock() = setLocks(autoLocks.copy(whiteBalance = !autoLocks.whiteBalance))

    private fun acceptLocks(value: AutoLocks, reason: String) {
        autoLocks = value
        lockStatus = "Requested=$value ACCEPTED; $reason; not persisted, inspect actual CaptureResult"
        log.write("AUTO_LOCKS $lockStatus")
    }

    private fun setLocks(candidate: AutoLocks) {
        if (captureBlocksControl()) return
        if (busy || recordingBusy || !bound || !controlReady) return
        val c = camera ?: return
        var started = false
        try {
            candidate.validate(selectedReport?.locks ?: LockCapabilities(), manualExposure, overrides.whiteBalance)
            val generation = epoch
            val request = if (stillExposure != null && appliedExposure != null) selectStillTarget(appliedExposure!!, overrides, candidate)
                else runtimeControls.copy(locks = candidate)
            beginControl(request, if (stillExposure != null) RuntimeTarget.PREVIEW else RuntimeTarget.GENERAL)
            busy = true; controlReady = false; started = true
            lockStatus = "Requested=$candidate PENDING; current binding only"
            log.write("AUTO_LOCKS $lockStatus")
            requestSnapshot(c, generation, request.exposure, overrides, candidate, cancelFocus = false, boostPercent = runtimeBoost,
                accepted = {
                    acceptLocks(candidate, "User lock/unlock"); busy = false; acceptedControl()
                    controlReady = stillExposure?.canCapture ?: true
                    if (stillExposure != null) armPreviewWait()
                },
                failed = { failure ->
                    busy = false; controlReady = false; lockStatus = "FAILED; sensor state unknown, use AUTO reset"
                    error("AE/AWB lock", failure)
                })
        } catch (failure: Exception) {
            if (started) { busy = false; controlReady = false; lockStatus = "FAILED; use AUTO reset" }
            error("AE/AWB lock validation/control", failure)
        }
    }

    /** Debug-only verification switch to request DISTORTION_CORRECTION_MODE_OFF or return to device default. */
    internal fun setDiagnosticDistortionOff(off: Boolean) {
        if (!CAPTURE_DIAGNOSTICS_AVAILABLE || closed) return
        if (captureBlocksControl()) return
        val supported = selectedReport?.distortionOffSupported == true
        if (!DistortionCorrectionDiagnostic.canToggle(
                targetOff = off,
                currentOff = diagnosticDistortionOff,
                supported = supported,
                bound = bound,
                controlReady = controlReady,
                busy = busy,
                recordingBusy = recordingBusy,
                ownsCapture = stillExposure?.ownsCapture == true,
            )
        ) return
        val c = camera ?: return
        var started = false
        try {
            val generation = epoch
            val request = if (stillExposure != null && appliedExposure != null) selectStillTarget(appliedExposure!!, overrides, autoLocks)
                else runtimeControls
            beginControl(request, if (stillExposure != null) RuntimeTarget.PREVIEW else RuntimeTarget.GENERAL)
            busy = true; controlReady = false; started = true
            val label = if (off) "OFF（確認用）" else "既定（未指定）"
            diagnosticDistortionStatus = "要求=$label PENDING; CaptureResult実測は別確認"
            log.write("DIAGNOSTIC_DISTORTION requested=$label")
            // Drop held face selection and AE/AF regions from the previous distortion coordinate basis.
            val now = SystemClock.elapsedRealtime()
            faceFocusTarget.clearSelection()
            faceAe?.forgetFace()
            faceAe?.submitted(now, null)
            faceAf?.forget()
            faceAf?.submitted(now, null)
            requestSnapshot(c, generation, request.exposure, overrides, autoLocks, cancelFocus = false,
                boostPercent = runtimeBoost, distortionOff = off,
                accepted = {
                    diagnosticDistortionOff = off
                    diagnosticDistortionStatus = "API受付=$label; CaptureResult実測は別確認"
                    log.write("DIAGNOSTIC_DISTORTION accepted=$label")
                    busy = false; acceptedControl()
                    controlReady = stillExposure?.canCapture ?: true
                    if (stillExposure != null) armPreviewWait()
                },
                failed = { failure ->
                    busy = false; controlReady = false
                    diagnosticDistortionStatus = "FAILED; CaptureResult実測を確認・再接続で復旧"
                    error("diagnostic distortion correction", failure)
                })
        } catch (failure: Exception) {
            if (started) {
                busy = false; controlReady = false
                diagnosticDistortionStatus = "FAILED; 再接続で復旧"
            }
            error("diagnostic distortion correction", failure)
        }
    }

    private var faceAe: FaceAeMetering? = null
    /** Face AF region state (STILL only); maxRegions is CONTROL_MAX_REGIONS_AF and 0 disables face AF. */
    private var faceAf: FaceAfRegion? = null
    /** Until this elapsedRealtime a tap focus (FocusMeteringAction with AF) owns AF; Long.MAX_VALUE while it is being prepared. */
    private var tapAfUntil = 0L
    private var faceDetectionMode: Int? = null
    /** Whether the last built snapshot carried STATISTICS_FACE_DETECT_MODE. */
    private var faceDetectionSent = false
    private var faceActiveArray: AeRectangle? = null
    private var facePreCorrectionArray: AeRectangle? = null
    private val faceFocusTarget = FaceFocusTarget()
    private var lastFaceFrame: FaceFrame? = null

    private data class FaceFrame(val now: Long, val basis: AeRectangle?, val crop: AeRectangle?, val faces: List<DetectedFace>,
        val sensorTimestampNs: Long? = null, val distortionMode: Int? = null) {
        fun sample() = CaptureFaceSample(now, sensorTimestampNs, faces, basis, crop, distortionMode)
    }
    /** STILL_CAPTURE results and RAW tickets for capture-time face records (main thread only). */
    private val captureFaces = CaptureFaceTracker()
    private var distortionSupported = false
    private var lastFaceDistortionOff: Boolean? = null
    private var loggedUnknownDistortion = false
    private val tapAePreparation = DeadlineSlot()
    private var tapAeUntil = 0L
    private var snapshotSequence = 0L
    private var faceAePending = false

    private fun Rect.aeRectangle() = AeRectangle(left, top, right, bottom)

    private fun configureFaceAe(info: CameraInfo) {
        faceAe = null
        faceAf = null
        tapAfUntil = 0L
        faceDetectionMode = null
        faceDetectionSent = false
        faceActiveArray = null
        facePreCorrectionArray = null
        distortionSupported = false
        lastFaceDistortionOff = null
        faceFocusTarget.reset()
        lastFaceFrame = null
        faceDetection = null
        tapAePreparation.cancel()
        tapAeUntil = 0L
        faceAePending = false
        loggedUnknownDistortion = false
        if (mode != CaptureMode.STILL) return
        try {
            val camera2 = Camera2CameraInfo.from(info)
            // Detection capability is read independently of AE regions: face focus may use it without them.
            distortionSupported = camera2.getCameraCharacteristic(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)
                ?.any { it != CaptureRequest.DISTORTION_CORRECTION_MODE_OFF } == true
            faceActiveArray = camera2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.aeRectangle()
            facePreCorrectionArray = camera2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)?.aeRectangle()
            // A failed face-mode read leaves detection off but must not prevent center AE metering.
            faceDetectionMode = try {
                val modes = camera2.getCameraCharacteristic(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
                listOf(CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL,
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE).firstOrNull { modes?.contains(it) == true }
            } catch (failure: Exception) {
                log.write("FACE_AE face detect modes unavailable: ${failure.javaClass.simpleName}")
                null
            }
            // AF regions are read independently of AE regions; 0 keeps the camera's own continuous AF area.
            val maxRegionsAf = try {
                camera2.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            } catch (failure: Exception) {
                log.write("FACE_AF maxRegionsAF unavailable: ${failure.javaClass.simpleName}")
                0
            }
            faceAf = FaceAfRegion(maxRegionsAf)
            if (maxRegionsAf == 0) log.write("FACE_AF maxRegionsAF=0; no face AF")
            val maxRegions = camera2.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            if (maxRegions == 0) {
                log.write("FACE_AE maxRegionsAE=0; camera default metering")
                return
            }
            faceAe = FaceAeMetering(maxRegions, faceActiveArray, facePreCorrectionArray, distortionSupported)
        } catch (failure: Exception) {
            log.write("FACE_AE capability read failed: ${failure.javaClass.simpleName}")
        }
    }

    /** Detection mode for a snapshot with these controls, or null when no preview request should detect faces. */
    private fun faceDetectionModeFor(exposure: ManualExposure?, locks: AutoLocks): Int? {
        val autoMetering = exposure == null && runtimeTarget == RuntimeTarget.GENERAL && !locks.exposure
        return faceDetectionMode?.takeIf {
            FaceDetectionPolicy.enabled(still = mode == CaptureMode.STILL, faceFocus = faceFocus,
                autoFocusAvailable = selectedReport?.autoFocusAvailable == true,
                aeRegionsAvailable = faceAe != null, autoMetering = autoMetering)
        }
    }

    /** Face AF conditions for a snapshot whose manual focus state is [manualFocus]. */
    private fun faceAfConditions(manualFocus: Boolean, now: Long = SystemClock.elapsedRealtime()) = FaceAfConditions(
        still = mode == CaptureMode.STILL, faceFocus = faceFocus, maxRegionsAf = faceAf?.maxRegions ?: 0,
        autoFocusAvailable = selectedReport?.autoFocusAvailable == true, manualFocus = manualFocus,
        tapFocusActive = now < tapAfUntil)

    /**
     * Preview tap: with face AF usable, a tap inside a detected face selects it as the AF target;
     * any other tap (outside faces, setting off, MF, no AF) is the usual tap focus (5 s, then face AF resumes).
     */
    fun tapPreview(x: Float, y: Float) {
        val face = faceAtView(x, y)
        if (face == null) {
            focusAt(x, y)
            return
        }
        log.write("FACE_AF select tapped face id=${face.id ?: "-"}")
        // A running tap focus would hold AF away from the face for up to 5 s; release it now.
        if (tapAfUntil > SystemClock.elapsedRealtime()) releaseTapFocus()
    }

    /** The face selected by a tap at view (x, y), or null when the tap should be a tap focus. */
    private fun faceAtView(x: Float, y: Float): DetectedFace? {
        val state = faceDetection ?: return null
        if (!FaceAfPolicy.usable(faceAfConditions(overrides.focusDistance != null))) return null
        val previewView = view ?: return null
        // PreviewView maps sensor (active array) coordinates to the view; invert it for the tapped point,
        // then subtract the basis origin so it aligns with Face.getBounds() (inverse of FaceFrameMapping.boxes).
        val sensorToView = try { previewView.sensorToViewTransform } catch (failure: Exception) { null } ?: return null
        val viewToSensor = android.graphics.Matrix()
        if (!sensorToView.invert(viewToSensor)) return null
        val point = floatArrayOf(x, y)
        viewToSensor.mapPoints(point)
        val (basisX, basisY) = FaceFrameMapping.sensorPointToBasis(point[0], point[1], state.basis) ?: return null
        val hit = selectFaceAt(basisX, basisY)
        return hit.takeIf { FaceAfPolicy.tapSelectsFace(faceAfConditions(overrides.focusDistance != null), it != null) }
    }

    /** Cancels the CameraX tap focus so face AF can resume at once (auxiliary snapshot, same gates as face AE). */
    private fun releaseTapFocus() {
        val c = camera ?: return
        if (!controlReady || busy || activeCaptureToken != null || stillExposure?.ownsCapture == true || faceAePending) return
        faceAePending = true
        fun releaseFailed(failure: Exception) {
            faceAePending = false
            log.write("FACE_AF tap focus release failed: ${failure.javaClass.simpleName}")
        }
        try {
            focusFeedback = null
            requestSnapshot(c, epoch, runtimeExposure, overrides, autoLocks, cancelFocus = true,
                boostPercent = runtimeBoost, auxiliary = true,
                accepted = {
                    faceAePending = false
                    log.write("FACE_AF tap focus released for the selected face")
                },
                failed = ::releaseFailed)
        } catch (failure: Exception) {
            releaseFailed(failure)
        }
    }

    private fun faceBasis(distortionOff: Boolean?): AeRectangle? =
        if (distortionSupported && distortionOff == true) facePreCorrectionArray ?: faceActiveArray else faceActiveArray

    /** Publishes faces and the focus target for the UI; content-identical results are not republished. */
    private fun publishFaceDetection(frame: FaceFrame?) {
        if (frame == null || !faceFocus || mode != CaptureMode.STILL || !faceDetectionSent) {
            if (faceDetection != null) faceDetection = null
            if (frame == null || !faceFocus) faceFocusTarget.reset()
            return
        }
        val bounds = frame.crop?.takeIf { it.valid } ?: frame.basis?.takeIf { it.valid }
        val choice = faceFocusTarget.observe(frame.now, frame.basis, bounds, frame.faces)
        val next = FaceDetectionState(frame.faces, choice.target, choice.userSelected, frame.basis, frame.crop,
            frame.now, epoch, targetHeld = choice.held)
        if (!next.sameContentAs(faceDetection)) faceDetection = next
    }

    /** Selects a face from [faceDetection] (for example a tapped frame) as the focus target. */
    internal fun selectFace(face: DetectedFace) {
        if (faceDetection == null) return
        if (faceFocusTarget.select(SystemClock.elapsedRealtime(), face)) publishFaceDetection(lastFaceFrame)
    }

    /** Selects the face containing the sensor point; returns null when no face contains it. */
    internal fun selectFaceAt(sensorX: Int, sensorY: Int): DetectedFace? {
        if (faceDetection == null) return null
        return faceFocusTarget.selectAt(SystemClock.elapsedRealtime(), sensorX, sensorY)
            ?.also { publishFaceDetection(lastFaceFrame) }
    }

    /** Reads this result's faces in sensor coordinates, or null if the result cannot be read. */
    private fun readFaceFrame(result: TotalCaptureResult, now: Long): Pair<FaceFrame, Boolean?>? = try {
        val distortion = result.get(CaptureResult.DISTORTION_CORRECTION_MODE)
        if (distortionSupported && distortion == null && !loggedUnknownDistortion) {
            loggedUnknownDistortion = true
            log.write("FACE_AE distortion mode unavailable; active array basis")
        }
        val distortionOff = distortion?.let { it == CaptureResult.DISTORTION_CORRECTION_MODE_OFF }
        val crop = result.get(CaptureResult.SCALER_CROP_REGION)?.aeRectangle()
        val full = faceDetectionMode == CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL
        val faces = try {
            if (faceDetectionMode != null) result.get(CaptureResult.STATISTICS_FACES)?.map { face ->
                DetectedFace(face.bounds.aeRectangle(), face.id.takeIf { full && it != android.hardware.camera2.params.Face.ID_UNSUPPORTED })
            }.orEmpty() else emptyList()
        } catch (failure: Exception) {
            log.write("FACE_AE face statistics unavailable: ${failure.javaClass.simpleName}")
            emptyList()
        }
        val timestamp = try { result.get(CaptureResult.SENSOR_TIMESTAMP) } catch (_: Exception) { null }
        FaceFrame(now, faceBasis(distortionOff), crop, faces, timestamp, distortion) to distortionOff
    } catch (failure: Exception) {
        log.write("FACE_AE result unavailable: ${failure.javaClass.simpleName}")
        null
    }

    /** Sends one auxiliary snapshot when the wanted detection mode differs from the held options (e.g. the setting changed). */
    private fun refreshFaceDetection() {
        val c = camera ?: return
        if (!controlReady || busy || activeCaptureToken != null || stillExposure?.ownsCapture == true || faceAePending) return
        if ((faceDetectionModeFor(runtimeExposure, autoLocks) != null) == faceDetectionSent) return
        faceAePending = true
        fun refreshFailed(failure: Exception) {
            faceAePending = false
            log.write("FACE_DETECT refresh failed: ${failure.javaClass.simpleName}")
        }
        try {
            requestSnapshot(c, epoch, runtimeExposure, overrides, autoLocks, cancelFocus = false,
                boostPercent = runtimeBoost, auxiliary = true,
                accepted = {
                    faceAePending = false
                    log.write("FACE_DETECT accepted=${if (faceDetectionSent) "on" else "off"}")
                },
                failed = ::refreshFailed)
        } catch (failure: Exception) {
            refreshFailed(failure)
        }
    }

    /**
     * Keeps every STILL_CAPTURE result (faces may be empty) so a RAW ticket is matched only when its
     * window holds exactly one STILL result. An unreadable result is kept without a timestamp so the
     * window becomes unmatchable rather than silently matching another result.
     */
    private fun observeStillFaces(result: TotalCaptureResult, now: Long) {
        if (mode != CaptureMode.STILL) return
        val sample = readFaceFrame(result, now)?.first?.sample() ?: CaptureFaceSample(now, null, emptyList(), null, null, null)
        captureFaces.still(sample)
    }

    /** Latest preview faces read with detection requested; freshness is judged when the ticket resolves. */
    private fun previewFaceSample(): CaptureFaceSample? =
        lastFaceFrame?.takeIf { faceDetectionSent && it.faces.isNotEmpty() }?.sample()

    private fun captureFacesIssued(token: String) {
        captureFaces.issued(token, SystemClock.elapsedRealtime(), realtimeSensorClock, previewFaceSample())
    }

    /** After DNG publication: resolve this ticket and persist its faces keyed by the original fingerprint. */
    private fun captureFacesPublished(token: String, record: DngPublicationRecord) {
        val faces = captureFaces.resolve(token, SystemClock.elapsedRealtime(), record.fingerprint)
        if (faces == null) {
            log.write("CAPTURE_FACES none token=$token; no matched STILL result or no faces")
            return
        }
        AndroidCaptureFaceRecords.save(context, faces).whenComplete { _, failure ->
            main.execute {
                log.write(if (failure == null) "CAPTURE_FACES saved token=$token source=${faces.source} count=${faces.faces.size}"
                    else "CAPTURE_FACES save failed token=$token ${(failure.cause ?: failure).javaClass.simpleName}")
            }
        }
    }

    private fun observeFaceAe(result: TotalCaptureResult, now: Long) {
        val dispatchTime = SystemClock.elapsedRealtime()
        if (dispatchTime - now >= 1_000) return
        // Faces for focus and the UI are read regardless of the exposure mode; AE regions keep their own gate below.
        val faceRead = faceDetectionMode != null && (faceAe != null || faceFocus)
        val faceFrame = if (faceRead) readFaceFrame(result, now) else null
        val observedDistortionOff = faceFrame?.second
        if (observedDistortionOff != lastFaceDistortionOff) {
            if (lastFaceDistortionOff != null) {
                faceAf?.forget()
                faceFocusTarget.clearSelection()
            }
            lastFaceDistortionOff = observedDistortionOff
        }
        lastFaceFrame = faceFrame?.first
        publishFaceDetection(faceFrame?.first)
        refreshFaceDetection()
        // AF and AE updates share one auxiliary snapshot; each snapshot carries both held regions.
        val afMetering = faceAf
        val afUpdate = faceAfUpdate(dispatchTime)
        val metering = faceAe
        val aeRegion = faceAeUpdate(result, now, faceRead, faceFrame, dispatchTime)
        if (afUpdate == null && aeRegion == null) return
        val c = camera ?: return
        if (busy || activeCaptureToken != null || stillExposure?.ownsCapture == true || faceAePending) return
        faceAePending = true
        if (afUpdate != null) afMetering?.submitted(dispatchTime, afUpdate.region)
        if (aeRegion != null) metering?.submitted(dispatchTime, aeRegion)
        val reason = if (aeRegion == null) null else if (aeRegion.face) "face" else "center; no fresh usable face"
        fun updateFailed(failure: Exception) {
            faceAePending = false
            if (afUpdate != null) afMetering?.submitted(dispatchTime, null)
            if (aeRegion != null) metering?.submitted(dispatchTime, null)
            log.write("${if (aeRegion != null) "FACE_AE" else "FACE_AF"} update failed: ${failure.javaClass.simpleName}")
        }
        try {
            requestSnapshot(c, epoch, runtimeExposure, overrides, autoLocks, cancelFocus = false,
                boostPercent = runtimeBoost, auxiliary = true,
                accepted = {
                    faceAePending = false
                    if (reason != null && metering?.submitted == aeRegion) log.write("FACE_AE accepted=$reason")
                    if (afUpdate != null && afMetering?.submitted == afUpdate.region)
                        log.write("FACE_AF accepted=${if (afUpdate.region == null) "cleared" else "face"}")
                },
                failed = ::updateFailed)
        } catch (failure: Exception) {
            updateFailed(failure)
        }
    }

    /** The face AF region change to send for the current focus target, or null when nothing changes. */
    private fun faceAfUpdate(now: Long): FaceAfRegion.Update? {
        val af = faceAf ?: return null
        if (!controlReady) return null
        val conditions = faceAfConditions(overrides.focusDistance != null, now)
        val state = faceDetection
        val wanted = FaceAfPolicy.region(conditions, state?.target?.bounds, state?.crop ?: state?.basis)
        return af.update(now, FaceAfPolicy.allowed(conditions), wanted, held = state?.targetHeld == true)
    }

    /** The face AE region to send (existing face AE behaviour), or null when nothing changes. */
    private fun faceAeUpdate(result: TotalCaptureResult, now: Long, faceRead: Boolean,
        faceFrame: Pair<FaceFrame, Boolean?>?, dispatchTime: Long): FaceAeMetering.Region? {
        val metering = faceAe ?: return null
        if (!controlReady || manualExposure || autoLocks.exposure || now < tapAeUntil) return null
        if (camera == null) return null
        val region = try {
            if (result.get(CaptureResult.CONTROL_AE_MODE) == CaptureResult.CONTROL_AE_MODE_OFF ||
                result.get(CaptureResult.CONTROL_AE_LOCK) == true) return null
            val (frame, distortionOff) = (if (faceRead) faceFrame else readFaceFrame(result, now)) ?: return null
            metering.observe(now, distortionOff, frame.crop, frame.faces.map { it.bounds })
        } catch (failure: Exception) {
            log.write("FACE_AE result unavailable: ${failure.javaClass.simpleName}")
            return null
        } ?: return null
        return region.takeIf { metering.shouldSubmit(dispatchTime, it) }
    }

    /**
     * One replacement snapshot prevents independent controls from silently erasing each other.
     * CameraX setCaptureRequestOptions replaces the held Interop options with the new bundle,
     * so no separate clear precedes it; an empty snapshot is one clear.
     */
    private fun requestSnapshot(c: Camera, generation: Int, exposure: ManualExposure?, extras: SensorOverrides,
        locks: AutoLocks, cancelFocus: Boolean, accepted: () -> Unit, failed: (Exception) -> Unit, boostPercent: Int? = null, auxiliary: Boolean = false,
        distortionOff: Boolean = diagnosticDistortionOff) {
        val token = controlOperation.token
        if (!auxiliary && (token == null || !controlCurrent(token))) return
        val sequence = ++snapshotSequence
        if (!auxiliary || tapAeUntil == Long.MAX_VALUE || tapAfUntil == Long.MAX_VALUE) faceAePending = false
        fun current() = generation == epoch && !closed && snapshotSequence == sequence &&
            (auxiliary || token?.let(::controlCurrent) == true)
        val metering = faceAe
        if (cancelFocus) { tapAeUntil = 0L; tapAfUntil = 0L }
        val autoMetering = exposure == null && runtimeTarget == RuntimeTarget.GENERAL && !locks.exposure
        val detectionMode = faceDetectionModeFor(exposure, locks)
        faceDetectionSent = detectionMode != null
        val region = metering?.submitted?.takeIf {
            autoMetering && SystemClock.elapsedRealtime() >= tapAeUntil
        }
        if (region == null && metering?.submitted != null) {
            metering.forgetFace()
            metering.submitted(SystemClock.elapsedRealtime(), null)
        }
        // Face AF follows the snapshot's own focus mode: MF (focus distance), tap focus or the setting drop it.
        val afMetering = faceAf
        val afRegion = afMetering?.submitted?.takeIf {
            FaceAfPolicy.allowed(faceAfConditions(extras.focusDistance != null))
        }
        if (afRegion == null && afMetering?.submitted != null) {
            afMetering.forget()
            afMetering.submitted(SystemClock.elapsedRealtime(), null)
        }
        val control = Camera2CameraControl.from(c.cameraControl)
        val builder = CaptureRequestOptions.Builder()
        exposure?.let {
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                .setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, it.iso)
                .setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, it.exposureNs)
        }
        boostPercent?.let { builder.setCaptureRequestOption(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, it) }
        extras.whiteBalance?.let { builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, it) }
        if (locks.exposure) builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
        if (locks.whiteBalance) builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
        extras.antiBanding?.let { builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, it) }
        extras.focusDistance?.let {
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                .setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
        val distortionMode = DistortionCorrectionDiagnostic.requestedMode(
            offRequested = distortionOff,
            supported = selectedReport?.distortionOffSupported == true,
        )
        distortionMode?.let { builder.setCaptureRequestOption(CaptureRequest.DISTORTION_CORRECTION_MODE, it) }
        val base = builder.build()
        detectionMode?.let { builder.setCaptureRequestOption(CaptureRequest.STATISTICS_FACE_DETECT_MODE, it) }
        region?.rectangle?.let {
            val rect = Rect(it.left, it.top, it.right, it.bottom)
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_REGIONS,
                arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)))
        }
        // AF mode is left to CameraX (CONTINUOUS_PICTURE in STILL); only the region follows the face.
        afRegion?.let {
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_REGIONS,
                arrayOf(MeteringRectangle(Rect(it.left, it.top, it.right, it.bottom), MeteringRectangle.METERING_WEIGHT_MAX)))
        }
        val baseEmpty = exposure == null && extras.isEmpty && locks.isEmpty && boostPercent == null && distortionMode == null
        fun await(future: com.google.common.util.concurrent.ListenableFuture<*>, next: () -> Unit, onFailure: (Exception) -> Unit = failed) {
            future.addListener({
                if (!current()) return@addListener
                try { future.get() } catch (failure: Exception) {
                    onFailure(failure)
                    return@addListener
                }
                try { next() } catch (failure: Exception) { failed(failure) }
            }, main)
        }
        fun applyBase() {
            if (baseEmpty) await(control.clearCaptureRequestOptions(), accepted)
            else await(control.setCaptureRequestOptions(base), accepted)
        }
        fun apply() {
            if (!current()) return
            if (detectionMode == null && region == null && afRegion == null) {
                applyBase()
                return
            }
            val recover: (Exception) -> Unit = { failure ->
                log.write("FACE_AE options rejected; restoring exposure controls: ${failure.javaClass.simpleName}")
                faceDetectionMode = null
                faceDetectionSent = false
                metering?.forgetFace()
                metering?.submitted(SystemClock.elapsedRealtime(), null)
                afMetering?.forget()
                afMetering?.submitted(SystemClock.elapsedRealtime(), null)
                if (region?.face == false && detectionMode == null) faceAe = null
                try { applyBase() } catch (retryFailure: Exception) { failed(retryFailure) }
            }
            try { await(control.setCaptureRequestOptions(builder.build()), accepted, recover) }
            catch (failure: Exception) { recover(failure) }
        }
        if (cancelFocus) await(c.cameraControl.cancelFocusAndMetering(), ::apply) else apply()
    }

    /** Revalidate a rendered action; a new session must earn its own API receipt and preview readiness. */
    fun recoverControls(expectedEpoch: Int) {
        if (!controlRecovery.canReconnect(expectedEpoch)) return
        event("CONTROL_RECOVERY requested; reconnecting current camera/mode, confirmation still required")
        bind()
    }

    fun bind() {
        if (busy || recordingBusy || closed) return
        cancelPendingRecording()
        realtimeSensorClock = false
        if (!photoRollHostMayStart) { pendingForegroundBind = true; photoRollRebind = false; return }
        val p = provider ?: return
        val id = selectedId ?: run { event("UNSUPPORTED no CameraX camera"); return }
        val previewView = view ?: return
        val retryIntent = liveControlIntent.takeIf { liveIntentKey == exposureKey() }
        photoRollRebind = true
        rawCameraOwner.update(true)
        try { clearRetainedInterop() } catch (failure: Exception) { photoRollRebind = null; error("bind: held Interop clear", failure); return }
        val generation = resetSessionStateForBind(previewView)
        val settingsKey = exposureKey()
        val resumeForThisBind = stillResumeIntent.peek(settingsKey)
        val restoreForThisBind = resolveBindRestoreControls(settingsKey, generation, resumeForThisBind, retryIntent)
        try {
            val info = resolveCameraInfoForBind(p, id) ?: return
            configureFaceAe(info)
            val selector = cameraSelectorFor(id)
            val resultCallback = createBindCaptureCallback(id, generation)
            val preview = buildBindPreview(previewView, generation, settingsKey, restoreForThisBind, resultCallback)
            if (mode == CaptureMode.STILL) {
                bindStillUseCases(p, info, selector, preview, resultCallback)
            } else {
                bindCineUseCases(p, id, info, selector, preview)
            }
            check(applyOutputOrientation()) { "Output orientation unavailable" }
            recordBoundSessionTiming(info, preview)
            bound = true
            observeBoundCameraState(id, generation)
            event("BOUND id=$id mode=$mode format=${formatName(format)}; clearing Interop before capture")
            // The provider may reuse a CameraControl whose Interop options survive unbind/rebind.
            // clearRetainedInterop() cleared them before unbind; the restore snapshot below replaces
            // (set) or clears (empty) them again and waits for acceptance before enabling capture.
            setExposure(remember = restoreForThisBind != null, restoreSaved = true, bindRestore = restoreForThisBind,
                bindResume = resumeForThisBind)
            photoRollRebind = false
        } catch (e: Exception) { photoRollRebind = null; stillExposure = stillExposure?.unknown("bind failed: ${e.message}"); error("bind id=$id mode=$mode format=${formatName(format)} (see selection/fallback log)", e) }
    }

    private fun resetSessionStateForBind(previewView: PreviewView): Int {
        previewCropAspect = null
        clearStillExposure(); invalidateControl(); clearLiveExposure()
        lastPreviewMinFrameNs = null
        val generation = ++epoch
        finderLook = null
        finderZebra = null
        StageClearCapturePreview.clear(previewView)
        autofocusObservations = AutofocusObservations(epoch = epoch)
        previewExposureSamples = PreviewExposureSamples(epoch = epoch)
        sample = null; acceptedEv = null; photoStage = PhotoStage.IDLE; focusFeedback = null
        outputOrientation = outputOrientation.copy(applied = null)
        controlReceipt = ControlReceipt(epoch = epoch, sequence = controlReceipt.sequence)
        camera?.cameraInfo?.cameraState?.removeObservers(owner)
        bound = false; controlReady = false; formats = emptySet()
        videoSelection = "No applied video profile for this session; requested preference retained"
        stillResolution = "No applied image resolution for this session; requested preference retained"
        manualExposure = false; evStatus = "No accepted EV for this session"; focusStatus = "No focus request for this session"
        overrides = SensorOverrides(); appliedExposure = null; overrideStatus = "No accepted overrides for this session"
        autoLocks = AutoLocks(); lockStatus = "New binding; lock requests cleared and not restored"
        diagnosticDistortionStatus = if (diagnosticDistortionOff) {
            if (selectedReport?.distortionOffSupported == true) "再接続中・確認用OFFを再適用待ち"
            else "確認用OFF非対応（このカメラは既定を使用）"
        } else "既定（未指定・確認用OFF未使用）"
        camera = null; imageCapture = null; cineSession = null; videoChoices = emptyList()
        desired = "AUTO reset required"; latestCaptureResult = null; measuredFallback = "Awaiting new session result"
        diagnosticsChanged()
        return generation
    }

    private fun resolveBindRestoreControls(
        settingsKey: String,
        generation: Int,
        resumeForThisBind: StillResumeRequest?,
        retryIntent: ControlSnapshot?,
    ): ControlSnapshot? {
        val pendingForThisBind = pendingBindControls.take(settingsKey, generation)
        val restoreForThisBind = resumeForThisBind?.controls ?: pendingForThisBind ?: retryIntent?.copy(locks = AutoLocks())
        liveControlIntent = restoreForThisBind; liveExposureTarget = restoreForThisBind?.exposure
        liveIntentKey = settingsKey.takeIf { restoreForThisBind != null }
        requestedIso = preferences.text("$settingsKey/iso", "100")
        requestedMs = preferences.text("$settingsKey/ms", "10")
        return restoreForThisBind
    }

    private fun resolveCameraInfoForBind(cameraProvider: ProcessCameraProvider, id: String): CameraInfo? {
        cameraProvider.unbindAll()
        val info = cameraProvider.availableCameraInfos.firstOrNull { Camera2CameraInfo.from(it).cameraId == id }
            ?: run { event("UNSUPPORTED CameraX unavailable id=$id; Camera2 report only"); return null }
        realtimeSensorClock = runCatching {
            Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
        }.getOrNull() == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        formats = ImageCapture.getImageCaptureCapabilities(info).supportedOutputFormats
        // Never construct RAW ImageCapture until CameraX has advertised that exact output format.
        if (mode == CaptureMode.STILL) require(format in formats) { "CameraX ${formatName(format)} unsupported id=$id" }
        return info
    }

    private fun cameraSelectorFor(id: String): CameraSelector = CameraSelector.Builder().addCameraFilter { list ->
        list.filter { Camera2CameraInfo.from(it).cameraId == id }
    }.build()

    private fun createBindCaptureCallback(id: String, generation: Int): CameraCaptureSession.CaptureCallback {
        var lastSample = 0L
        var lastOtherSample = 0L
        var lastResultLog = 0L
        val exposureMailbox = PreviewExposureMailbox()
        val focusMaximum = selectedReport?.overrides?.manualFocusMaximum
        val focusMailbox = AutofocusObservationMailbox(focusMaximum)
        var firstResultSignalled = false
        return object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                // Observe only: never operate CameraX's CameraDevice / session.
                if (!firstResultSignalled) {
                    firstResultSignalled = true
                    main.execute { controlCameraStarted(generation, "firstResult") }
                }
                val captureIntent = request.get(CaptureRequest.CONTROL_CAPTURE_INTENT)
                val still = captureIntent == CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE
                val previewIntent = captureIntent == CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW ||
                    captureIntent == CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
                val now = SystemClock.elapsedRealtime()
                val observation = buildCaptureSample(generation, now, request, result)
                // Preserve every valid axis before diagnostic sampling can discard its frame.
                // The mailbox owns at most one pending UI runnable and retains source timestamps.
                if (previewIntent && exposureMailbox.offer(observation)) main.execute {
                    val pending = exposureMailbox.drain()
                    if (generation == epoch && !closed && pending != null) {
                        listOfNotNull(pending.iso, pending.shutter).distinctBy { it.frame }.sortedBy { it.frame }.forEach {
                            val previousFrame = previewExposureSamples.latestFrame
                            previewExposureSamples = previewExposureSamples.observe(it, epoch)
                            if (previewExposureSamples.latestFrame > previousFrame &&
                                (previewExposureSamples.iso === it || previewExposureSamples.shutter === it)) {
                                handleRecordingGate(recordingStartGate.sample(it) {
                                    owner.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED &&
                                        mode == CaptureMode.CINE && audioWanted &&
                                        context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                                            android.content.pm.PackageManager.PERMISSION_GRANTED
                                })
                            }
                        }
                    }
                }
                if (previewIntent && focusMailbox.offer(observation)) main.execute {
                    val pending = focusMailbox.drain()
                    if (generation == epoch && !closed && pending != null) {
                        autofocusObservations = autofocusObservations.observe(pending, epoch,
                            SystemClock.elapsedRealtime(), focusMaximum)
                    }
                }
                // Diagnostics and acceptance observations have their own sampling budget.
                val sampleIntervalMs = if (now < sampleBurstUntilMs || stillExposure != null) 200L else 500L
                if (!still && now - (if (previewIntent) lastSample else lastOtherSample) < sampleIntervalMs) return
                if (previewIntent) lastSample = now else lastOtherSample = now
                // The RESULT log line feeds the debug diagnostics log tail; release builds and a closed
                // diagnostics sheet skip the summary text (measured is formatted on read instead).
                val resultLogDue = CAPTURE_DIAGNOSTICS_AVAILABLE && diagnosticsShown &&
                    (still || now - lastResultLog >= 1000)
                if (resultLogDue) lastResultLog = now
                val actual = if (resultLogDue) formatCaptureResultSummary(request, result) else null
                main.execute {
                    if (generation == epoch && !closed) {
                        if (previewIntent) observeFaceAe(result, now)
                        if (still) observeStillFaces(result, now)
                        latestCaptureResult = LatestCaptureResult(request, result)
                        diagnosticsChanged()
                        if (stillExposure != null) {
                            val kind = when (captureIntent) {
                                CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW -> SimulationIntent.PREVIEW
                                CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE -> SimulationIntent.STILL
                                else -> SimulationIntent.OTHER
                            }
                            observeStill(SimulationFrame(generation, result.frameNumber, now, kind, observation.request, observation.actual,
                                observation.frameDurationNs, result.get(CaptureResult.SENSOR_TIMESTAMP),
                                request.get(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST), result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)))
                            if (kind == SimulationIntent.PREVIEW) sample = newerSample(sample, observation, epoch)
                        } else sample = newerSample(sample, observation, epoch)
                        if (actual != null) log.write("RESULT id=$id desired=[$desired] $actual")
                    }
                }
            }
        }
    }

    private fun buildCaptureSample(
        generation: Int,
        now: Long,
        request: CaptureRequest,
        result: TotalCaptureResult,
    ): CaptureSample = CaptureSample(
        generation, result.frameNumber, now,
        SensorValues(request.get(CaptureRequest.SENSOR_SENSITIVITY), request.get(CaptureRequest.SENSOR_EXPOSURE_TIME), request.get(CaptureRequest.CONTROL_AE_MODE),
            request.get(CaptureRequest.LENS_FOCUS_DISTANCE), request.get(CaptureRequest.CONTROL_AF_MODE), request.get(CaptureRequest.CONTROL_AWB_MODE),
            request.get(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION), request.get(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE),
            request.get(CaptureRequest.CONTROL_AE_LOCK), request.get(CaptureRequest.CONTROL_AWB_LOCK),
            request.get(CaptureRequest.DISTORTION_CORRECTION_MODE)),
        SensorValues(result.get(CaptureResult.SENSOR_SENSITIVITY), result.get(CaptureResult.SENSOR_EXPOSURE_TIME), result.get(CaptureResult.CONTROL_AE_MODE),
            result.get(CaptureResult.LENS_FOCUS_DISTANCE), result.get(CaptureResult.CONTROL_AF_MODE), result.get(CaptureResult.CONTROL_AWB_MODE),
            result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION), result.get(CaptureResult.CONTROL_AE_ANTIBANDING_MODE),
            result.get(CaptureResult.CONTROL_AE_LOCK), result.get(CaptureResult.CONTROL_AWB_LOCK),
            result.get(CaptureResult.DISTORTION_CORRECTION_MODE)),
        frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION),
        sensorTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP),
        intent = when (request.get(CaptureRequest.CONTROL_CAPTURE_INTENT)) {
            CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW -> CaptureSampleIntent.PREVIEW
            CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD -> CaptureSampleIntent.VIDEO_RECORD
            CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE -> CaptureSampleIntent.STILL_CAPTURE
            else -> CaptureSampleIntent.UNKNOWN
        },
    )

    private fun formatCaptureResultSummary(request: CaptureRequest, result: TotalCaptureResult): String {
        val periodRate = Exposure.sensorPeriodFps(result.get(CaptureResult.SENSOR_FRAME_DURATION))
            ?.let { String.format(java.util.Locale.ROOT, "%.2f", it) } ?: "unknown"
        val locks = "requestAELock=${request.get(CaptureRequest.CONTROL_AE_LOCK)} actualAELock=${result.get(CaptureResult.CONTROL_AE_LOCK)} aeState=${result.get(CaptureResult.CONTROL_AE_STATE)} requestAWBLock=${request.get(CaptureRequest.CONTROL_AWB_LOCK)} actualAWBLock=${result.get(CaptureResult.CONTROL_AWB_LOCK)}"
        val regions = "requestAFRegions=${request.get(CaptureRequest.CONTROL_AF_REGIONS)?.contentToString()} actualAFRegions=${result.get(CaptureResult.CONTROL_AF_REGIONS)?.contentToString()} requestAERegions=${request.get(CaptureRequest.CONTROL_AE_REGIONS)?.contentToString()} actualAERegions=${result.get(CaptureResult.CONTROL_AE_REGIONS)?.contentToString()}"
        val distortion = "requestDistortion=${DistortionCorrectionDiagnostic.modeLabel(request.get(CaptureRequest.DISTORTION_CORRECTION_MODE))} actualDistortion=${DistortionCorrectionDiagnostic.modeLabel(result.get(CaptureResult.DISTORTION_CORRECTION_MODE))}"
        return "sensorPeriodFps=$periodRate (period sample; not preview/encoded FPS) $locks $regions $distortion frame=${result.frameNumber} sensorTimestamp=${result.get(CaptureResult.SENSOR_TIMESTAMP)} intent=${request.get(CaptureRequest.CONTROL_CAPTURE_INTENT)} requestAE=${request.get(CaptureRequest.CONTROL_AE_MODE)} requestISO=${request.get(CaptureRequest.SENSOR_SENSITIVITY)} requestNs=${request.get(CaptureRequest.SENSOR_EXPOSURE_TIME)} actualAE=${result.get(CaptureResult.CONTROL_AE_MODE)} actualISO=${result.get(CaptureResult.SENSOR_SENSITIVITY)} actualNs=${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)} frameDurationNs=${result.get(CaptureResult.SENSOR_FRAME_DURATION)} requestAF=${request.get(CaptureRequest.CONTROL_AF_MODE)} actualAF=${result.get(CaptureResult.CONTROL_AF_MODE)} afState=${result.get(CaptureResult.CONTROL_AF_STATE)} requestFocusLensUnits=${request.get(CaptureRequest.LENS_FOCUS_DISTANCE)} actualFocusLensUnits=${result.get(CaptureResult.LENS_FOCUS_DISTANCE)} requestAWB=${request.get(CaptureRequest.CONTROL_AWB_MODE)} actualAWB=${result.get(CaptureResult.CONTROL_AWB_MODE)} awbState=${result.get(CaptureResult.CONTROL_AWB_STATE)} requestEV=${request.get(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION)} actualEV=${result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)} requestAntiBanding=${request.get(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE)} actualAntiBanding=${result.get(CaptureResult.CONTROL_AE_ANTIBANDING_MODE)} sceneFlicker=${result.get(CaptureResult.STATISTICS_SCENE_FLICKER)}"
    }

    private fun buildBindPreview(
        previewView: PreviewView,
        generation: Int,
        settingsKey: String,
        restoreForThisBind: ControlSnapshot?,
        resultCallback: CameraCaptureSession.CaptureCallback,
    ): Preview {
        val builder = Preview.Builder()
        previewSeeded = false
        val restoredCaptureBeforeLimit = if (restoreForThisBind != null) restoreForThisBind.exposure
            else if (mode == CaptureMode.STILL && preferences.flag("$settingsKey/manual")) {
            val report = selectedReport
            NormalExposurePolicy.restoreSaved(preferences.text("$settingsKey/appliedIso"), preferences.text("$settingsKey/appliedMs"),
                report?.isoRange, report?.exposureRange, exposureChoices).target
        } else null
        val restoredCapture = restoredCaptureBeforeLimit?.let {
            if (mode == CaptureMode.STILL) NormalExposurePolicy.restore(it, exposureChoices).target else it
        }
        if (mode == CaptureMode.STILL && restoredCapture != null) {
            val safe = plannedStill(restoredCapture, restoreForThisBind?.overrides ?: savedOverrides(settingsKey), AutoLocks())
            Camera2Interop.Extender(builder)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                .setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, safe.plan.preview.iso)
                .setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, safe.plan.preview.exposureNs)
                .also { extender -> safe.boostPercent?.let { extender.setCaptureRequestOption(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, it) } }
            previewSeeded = true
            log.write("PREVIEW_SAFE_SEED captureTarget=${safe.plan.capture} preview=${safe.plan.preview} stage=${safe.plan.stage}; no still-target options in ImageCapture Builder")
        }
        if (mode == CaptureMode.CINE) builder.setResolutionSelector(ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY).build())
        Camera2Interop.Extender(builder).setSessionCaptureCallback(resultCallback)
        val stillPreview = mode == CaptureMode.STILL
        return builder.build().also {
            val surfaceProvider = previewView.surfaceProvider
            it.setSurfaceProvider { request ->
                if (generation == epoch && view === previewView) {
                    previewSdr = request.dynamicRange == androidx.camera.core.DynamicRange.SDR
                    applyFinderPreview(previewView, stillPreview, previewSdr)
                }
                surfaceProvider.onSurfaceRequested(request)
            }
        }
    }

    private fun bindStillUseCases(
        cameraProvider: ProcessCameraProvider,
        info: CameraInfo,
        selector: CameraSelector,
        preview: Preview,
        resultCallback: CameraCaptureSession.CaptureCallback,
    ) {
        val captureBuilder = ImageCapture.Builder().setOutputFormat(format)
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
        if (highResolution) {
            val active = Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val ratio = active?.let { it.width().toDouble() / it.height() }
            val preferredRatio = if (ratio != null && kotlin.math.abs(ratio - 16.0 / 9) < kotlin.math.abs(ratio - 4.0 / 3)) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3
            captureBuilder.setResolutionSelector(ResolutionSelector.Builder()
                .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                .setAspectRatioStrategy(AspectRatioStrategy(preferredRatio, AspectRatioStrategy.FALLBACK_RULE_AUTO))
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY).build())
        }
        Camera2Interop.Extender(captureBuilder).setSessionCaptureCallback(resultCallback)
        var capture = captureBuilder.build().also { it.flashMode = ImageCapture.FLASH_MODE_OFF }
        var fallbackReason: String? = null
        camera = try { cameraProvider.bindToLifecycle(owner, selector, preview, capture) }
        catch (failure: Exception) {
            if (!highResolution) throw failure
            fallbackReason = "Highest-resolution bind failed: ${failure.message}; CameraX default requested instead"
            log.write("STILL_RESOLUTION_FALLBACK $fallbackReason")
            cameraProvider.unbindAll()
            val fallbackBuilder = ImageCapture.Builder().setOutputFormat(format)
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            Camera2Interop.Extender(fallbackBuilder).setSessionCaptureCallback(resultCallback)
            capture = fallbackBuilder.build().also { it.flashMode = ImageCapture.FLASH_MODE_OFF }
            cameraProvider.bindToLifecycle(owner, selector, preview, capture)
        }
        imageCapture = capture
        stillResolution = "Requested=${if (highResolution) "highest API available, sensor aspect preferred" else "CameraX default"}; bound=${capture.resolutionInfo?.resolution ?: "pending"}; 48MP not guaranteed. ${fallbackReason ?: "No explicit fallback"}"
        log.write("STILL_RESOLUTION $stillResolution")
    }

    private fun bindCineUseCases(
        cameraProvider: ProcessCameraProvider,
        id: String,
        info: CameraInfo,
        selector: CameraSelector,
        preview: Preview,
    ) {
        val prepared = CineSessions.query(info, preview, log::write)
        videoChoices = prepared.map { it.choice }.distinctBy { it.key }
        val requested = preferences.text("video/$id").ifBlank { null }
        val ordered = VideoPolicy.ordered(videoChoices, requested)
        var lastFailure: Exception? = null
        val bindFailures = mutableListOf<String>()
        for (choice in ordered) {
            val option = prepared.first { it.choice.key == choice.key }
            try {
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(owner, selector, option.session)
                cineSession = option
                val hdr = if (videoChoices.any { it.dynamicRange != "SDR" }) "HDR choices listed; device validation pending" else "No usable HDR combination advertised by CameraX"
                videoSelection = "Requested=${requested ?: "highest supported SDR"}; applied=${choice.label}; bound=${option.video.resolutionInfo?.resolution ?: "pending"}. ${VideoPolicy.fallbackReason(requested, choice.key)}. $hdr. ${bindFailures.joinToString()} Device validation pending."
                log.write("VIDEO_SELECTION $videoSelection")
                break
            } catch (failure: Exception) {
                lastFailure = failure
                bindFailures += "${choice.label} failed: ${failure.message}"
                log.write("VIDEO_BIND_FALLBACK requested=$requested candidate=${choice.key} ${failure.message}")
            }
        }
        check(cineSession != null) { "No supported CINE combination: ${lastFailure?.message ?: "CameraX returned no combination-specific fps/session support"}" }
    }

    private fun recordBoundSessionTiming(info: CameraInfo, preview: Preview) {
        val previewInfo = preview.resolutionInfo
        previewCropAspect = previewInfo?.let {
            val crop = it.cropRect
            CompositionGridMapping.aspect(crop.width(), crop.height(), it.rotationDegrees)
        }
        if (mode == CaptureMode.CINE) {
            val videoInfo = cineSession?.video?.resolutionInfo
            log.write("VIDEO_FRAMING viewport=9:16@ROTATION_0/FILL_CENTER recorderAspect=16:9 previewResolution=${previewInfo?.resolution} previewCropRect=${previewInfo?.cropRect} previewRotationDegrees=${previewInfo?.rotationDegrees} videoResolution=${videoInfo?.resolution} videoCropRect=${videoInfo?.cropRect} videoRotationDegrees=${videoInfo?.rotationDegrees}; bound session geometry, actual MP4 metadata logged separately; frameMatch=UNVERIFIED")
        }
        val previewSize = previewInfo?.resolution
        val minimumPreviewFrameNs = runCatching {
            val configurations = Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            previewSize?.let { configurations?.getOutputMinFrameDuration(android.graphics.SurfaceTexture::class.java, it) }
        }.getOrNull()
        lastPreviewMinFrameNs = minimumPreviewFrameNs?.takeIf { it > 0 }
        log.write("FRAME_TIMING previewSize=$previewSize minimumPreviewFrameNs=$minimumPreviewFrameNs maxSensorFrameNs=${selectedReport?.maxFrameDurationNs} selectedVideo=${cineSession?.choice}; minimum stream period is not maximum exposure; inspect actual SENSOR_FRAME_DURATION separately")
    }

    private fun observeBoundCameraState(id: String, generation: Int) {
        camera!!.cameraInfo.cameraState.observe(owner) { state ->
            if (generation == epoch && !closed) {
                log.write("CAMERA_STATE id=$id type=${state.type} error=${state.error?.code}")
                if (state.type == androidx.camera.core.CameraState.Type.OPEN && state.error == null)
                    controlCameraStarted(generation, "cameraOpen")
                state.error?.let {
                    autofocusObservations = autofocusObservations.suspend()
                    if (controlOperation.token != null || exposureOperationPending) {
                        invalidateControl(); clearLiveExposure(keepTarget = true); busy = false
                    }
                    controlReady = false
                    operationReceipt(operationReceipt.copy(phase = ControlPhase.UNKNOWN, acceptedAtMs = null, detail = "CameraX camera error ${it.code}"))
                    stillExposure = stillExposure?.unknown("CameraX camera error ${it.code}")
                    lastFailure = "CameraX camera error ${it.code}"
                    event("ERROR CameraX camera state code=${it.code}")
                }
            }
        }
    }

    fun stop() {
        stillResumeIntent.clear(); pendingForegroundBind = false
        stopPreview()
    }
    private fun stopPreview() {
        cancelPendingRecording()
        photoRollRebind = true
        rawPresentation.invalidate()
        activeRawTicket?.let { rawQueue.interrupt(it) }; activeRawTicket = null
        pendingBindControls.clear()
        clearStillExposure()
        if (recordingBusy) { pendingStop = true; cine.stop("preview Stop"); return }
        invalidateControl(); clearLiveExposure()
        ++epoch
        finderLook = null
        finderZebra = null
        view?.let(StageClearCapturePreview::clear)
        autofocusObservations = AutofocusObservations(epoch = epoch)
        previewExposureSamples = PreviewExposureSamples(epoch = epoch)
        sample = null; acceptedEv = null; photoStage = PhotoStage.IDLE; focusFeedback = null
        outputOrientation = outputOrientation.copy(applied = null)
        controlReceipt = ControlReceipt(epoch = epoch, sequence = controlReceipt.sequence)
        busy = false
        controlReady = false
        activeCaptureToken = null
        videoSelection = "Unbound; no applied video profile"
        stillResolution = "Unbound; no applied image resolution"
        focusStatus = "Unbound; no active focus request"; evStatus = "Unbound; no accepted EV"; manualExposure = false
        overrides = SensorOverrides(); appliedExposure = null; overrideStatus = "Unbound; no accepted overrides"
        autoLocks = AutoLocks(); lockStatus = "Unbound; no lock request"
        diagnosticDistortionStatus = if (diagnosticDistortionOff) "Unbound; 確認用OFFは再接続時に再適用"
            else "既定（未指定・確認用OFF未使用）"
        try { clearRetainedInterop() } catch (failure: Exception) { log.write("STOP_INTEROP_CLEAR_FAILED " + failure.message) }
        try {
            camera?.cameraInfo?.cameraState?.removeObservers(owner)
            provider?.unbindAll(); camera = null; imageCapture = null; cineSession = null; bound = false
            photoRollRebind = false
            desired = "AUTO (unbound)"; event("Preview stopped")
        } catch (e: Exception) { photoRollRebind = null; error("stop", e) }
    }

    fun setExposureAuto() = switchToAuto(false)
    fun resetAllControls() = switchToAuto(true)
    private fun switchToAuto(reset: Boolean) {
        if (closed || recordingBusy || captureBlocksControl()) return
        if (exposureOperationPending) { invalidateControl(); busy = false }
        if (busy) return
        val previous = editControls
        // AUTO supersedes retained failed/UNKNOWN manual input even after its pending flag cleared.
        clearLiveExposure()
        stillResumeIntent.clear(); pendingForegroundBind = false
        exposurePolicyStatus = NormalExposurePolicy.DESCRIPTION + "; AUTOは手動露出解除・実測露光は別確認"
        exposureMigrationNotice = null
        val key = exposureKey()
        // These are explicit reset preferences, not API acceptance or measured sensor state.
        if (reset) { saveOverrides(key, SensorOverrides()); preferences.put("$key/ev", "0") }
        // A static manual Preview seed would reappear after clear; replace that use case once.
        if (mode == CaptureMode.STILL && (previewSeeded || camera == null)) {
            pendingBindControls.offer(key, epoch + 1,
                autoControlSnapshot(previous, preferences.text("$key/ev", "0").toIntOrNull() ?: 0, reset))
            preferences.saveExposure(key, null, null)
            clearStillExposure(); bind()
        } else setExposure(reset = reset, autoBase = previous)
    }
    fun setExposure(iso: String? = null, ms: String? = null, remember: Boolean = true, restoreSaved: Boolean = false, reset: Boolean = false, bindRestore: ControlSnapshot? = null, bindResume: StillResumeRequest? = null, autoBase: ControlSnapshot? = null) {
        if (captureBlocksControl() || busy || recordingBusy) return
        val c = camera ?: return
        try {
            val report = selectedReport
            val key = exposureKey()
            val input = if (restoreSaved && bindRestore != null) bindRestore.exposure?.let {
                ManualExposureInput(it.iso.toString(), java.math.BigDecimal.valueOf(it.exposureNs, 6).toPlainString())
            } else if (restoreSaved && preferences.flag("$key/manual"))
                if (mode == CaptureMode.STILL) ManualExposureInput(preferences.text("$key/appliedIso"), preferences.text("$key/appliedMs"))
                else Exposure.savedManual(preferences.text("$key/appliedIso"), preferences.text("$key/appliedMs"), report?.isoRange, report?.exposureRange)
                else if (iso != null && ms != null) ManualExposureInput(iso, ms) else null
            var restoration: NormalExposureRestoration? = null
            val value = input?.let {
                require(report != null) { "No Camera2 report" }
                require(report.manualBlockReason == null) { report.manualBlockReason!! }
                val normalized = if (restoreSaved && mode == CaptureMode.STILL) {
                    NormalExposurePolicy.restoreSaved(it.iso, it.milliseconds, report.isoRange, report.exposureRange,
                        exposureChoices).also { restoration = it }.target
                } else NormalExposurePolicy.validate(Exposure.parse(it.iso, it.milliseconds, report.isoRange, report.exposureRange))
                normalized.also { pair ->
                    require(report.maxFrameDurationNs == null || pair.exposureNs <= report.maxFrameDurationNs) { "Exposure exceeds device maximum frame duration" }
                    if (mode == CaptureMode.CINE) {
                        val maxFps = cineSession?.choice?.fpsUpper ?: error("Video fps unavailable")
                        require(pair.exposureNs <= 1_000_000_000L / maxFps) { "Exposure exceeds requested video frame period; lower fps or shorten exposure" }
                    }
                }
            }
            val migration = restoration?.takeIf { it.migrated }
            val migrationScope = "移行履歴 camera ID=${selectedId ?: "—"} mode=$mode epoch=$epoch: "
            migration?.let {
                exposurePolicyStatus = migrationScope + "旧保存/復帰target ${ExposureStops.label(it.original.exposureNs)} → ${ExposureStops.label(it.target.exposureNs)}へ移行要求（ISO ${it.target.iso}保持）。API受付・実測は未確認"
                exposureMigrationNotice = exposurePolicyStatus
                event(exposurePolicyStatus)
            }
            val manual = value != null
            val restored = if (restoreSaved) bindRestore else null
            val logical = exposureOperationIntent(value, autoBase ?: selectedControls,
                preferences.text("$key/ev", "0").toIntOrNull() ?: 0, reset, restored,
                if (restoreSaved && restored == null) savedOverrides(key) else null)
            val extras = logical.overrides
            val targetLocks = logical.locks
            // Legacy AUTO/reset shares the same scoped intent owner as live inputs. A failed request
            // must remain AUTO on explicit rebind even while saved exposure still says MANUAL.
            liveControlIntent = logical; liveExposureTarget = logical.exposure; liveIntentKey = key
            cancelPreviewWait()
            val request = if (manual && mode == CaptureMode.STILL) selectStillTarget(value, extras, targetLocks, logical.evIndex)
                else logical.also { stillExposure = null }
            val kind = if (manual && mode == CaptureMode.STILL) RuntimeTarget.PREVIEW else RuntimeTarget.GENERAL
            val generation = epoch
            val label = if (manual) "撮影target ISO=" + value.iso + " ns=" + value.exposureNs
                else if (reset) "AUTO reset: 全制御解除" else "AUTO露出: 独立制御を保持"
            desired = label + "; runtime=" + request.exposure + " PENDING"
            // Bind restore runs on a session whose deadline should not spend camera opening time.
            beginControl(request, kind, startOnCameraStart = restoreSaved)
            busy = true; controlReady = false
            log.write("EXPOSURE_DISPATCH captureTarget=" + value + " runtime=" + request.exposure + " kind=" + kind + "; no editing rebind")
            // Bind restore does not wait on cancelFocusAndMetering: bind() first unbinds all use cases, and
            // the new session has no app focus request from the previous binding. Live AUTO reset / AF<->MF switches still cancel first.
            requestSnapshot(c, generation, request.exposure, extras, targetLocks,
                cancelFocus = !restoreSaved && (reset || (extras.focusDistance == null) != (overrides.focusDistance == null)),
                boostPercent = if (kind == RuntimeTarget.PREVIEW) runtimeBoost else null,
                accepted = {
                    val finish = {
                        appliedExposure = value; overrides = extras; manualExposure = manual
                        acceptLocks(targetLocks, if (manual) "MANUAL releases AE lock" else "AUTO/reset control snapshot")
                        overrideStatus = "Accepted runtime controls=" + extras + "; actual results separate"
                        if (diagnosticDistortionOff && selectedReport?.distortionOffSupported == true) {
                            diagnosticDistortionStatus = "API受付=OFF（確認用）; CaptureResult実測は別確認"
                        }
                        acceptedControl()
                        clearLiveExposure()
                        busy = false; controlReady = if (kind == RuntimeTarget.PREVIEW) stillExposure?.canCapture == true else true
                        desired = label + "; " + if (kind == RuntimeTarget.PREVIEW) "preview API受付・撮影API受付はシャッター時" else "API受付・実測は別確認"
                        event(desired)
                        if (remember || migration != null) {
                            val persisted = restoration?.input ?: input
                            preferences.saveExposure(key, persisted?.iso, persisted?.milliseconds)
                            if (!manual && reset) { saveOverrides(key, SensorOverrides()); preferences.put("$key/ev", "0") }
                        }
                        migration?.let {
                            requestedIso = it.target.iso.toString(); requestedMs = it.input.milliseconds
                            preferences.put("$key/iso", requestedIso); preferences.put("$key/ms", requestedMs)
                            exposurePolicyStatus = migrationScope + "旧target ${ExposureStops.label(it.original.exposureNs)} → ${ExposureStops.label(it.target.exposureNs)}へ移行・preview API受付済み。撮影API受付/実測は別確認"
                            event(exposurePolicyStatus)
                        }
                        bindResume?.let { stillResumeIntent.accepted(key, it) }
                        if (manual) evStatus = "EV inactive while MANUAL exposure is requested"
                        if (kind == RuntimeTarget.PREVIEW) armPreviewWait()
                    }
                    if (manual) finish() else applyEv(c, generation, key, logical.evIndex ?: 0,
                        persist = false, accepted = finish)
                }, failed = { failure ->
                    busy = false; controlReady = false
                    desired = label + " FAILED; runtime state unknown"
                    error("exposure runtime", failure)
                })
        } catch (failure: Exception) {
            busy = false; controlReady = false
            error("exposure validation/control", failure)
        }
    }

    private var photoRequestedAtMs = 0L
    fun capture() {
        if (busy || recordingBusy || mode != CaptureMode.STILL || !controlReady) return
        val state = stillExposure
        if (state == null) { rawPresentation.invalidate(); captureFiles(); return }
        if (!state.canCapture) { event("previewの新しい受付・実測を待ってください"); return }
        val c = camera ?: return
        val token = UUID.randomUUID().toString()
        rawPresentation.invalidate()
        if (format == ImageCapture.OUTPUT_FORMAT_RAW || format == ImageCapture.OUTPUT_FORMAT_RAW_JPEG) rawPresentation.begin(token, true)
        photoRequestedAtMs = SystemClock.elapsedRealtime()
        stillExposure = state.beginCapture()
        val fixed = stillExposure?.captureTarget ?: return
        activeCaptureToken = token; photoStage = PhotoStage.CAPTURING
        busy = true; controlReady = false
        try {
        beginControl(fixed.controls, RuntimeTarget.CAPTURE)
        event("撮影設定の受付待ち・長露光ではセンサーの結果待ちが発生します")
        requestSnapshot(c, epoch, fixed.plan.capture, fixed.controls.overrides, fixed.controls.locks,
            cancelFocus = false, boostPercent = fixed.boostPercent,
            accepted = {
                acceptedControl()
                if (stillExposure?.canIssueCapture != true || activeCaptureToken != token) return@requestSnapshot
                log.write("CAPTURE_PREPARATION_ACK token=" + token + " elapsedMs=" + (SystemClock.elapsedRealtime() - photoRequestedAtMs) +
                    "; runtime ACK includes repeating result wait, not only app queue")
                captureFiles(token)
            }, failed = { failure -> failCapturePreparation("撮影設定を反映できません・撮影未開始: " + failure.message) })
        } catch (failure: Exception) { failCapturePreparation("撮影設定を送信できません・撮影未開始: " + failure.message) }
    }
    private fun captureFiles(preparedToken: String? = null) {
        if (preparedToken == null && (busy || recordingBusy || mode != CaptureMode.STILL)) return
        if (preparedToken != null && (activeCaptureToken != preparedToken || stillExposure?.canIssueCapture != true)) return
        if (preparedToken == null && !controlReady) { event("Capture disabled: runtime preview not ready; use AUTO or stop/restart"); return }
        val capture = imageCapture ?: run {
            if (preparedToken != null) failCapturePreparation("ImageCaptureが未接続・撮影未開始")
            return
        }
        if (!applyOutputOrientation()) {
            if (preparedToken != null) failCapturePreparation("撮影の向きを反映できません・撮影未開始")
            return
        }
        val captureRotation = outputOrientation.applied
        val token = preparedToken ?: UUID.randomUUID().toString()
        val session = CaptureSaveSession(token, epoch, main, mediaIo, { closed }, { epoch }, { activeCaptureToken })
        val captureSettings = stillExposure?.captureTarget
        val prepared = preparedToken != null
        fun singleStarted(): Boolean {
            stillExposure = stillExposure?.singleStarted()
            return stillExposure?.singleIssued == true
        }
        fun begin() {
            busy = true; activeCaptureToken = token; photoStage = PhotoStage.CAPTURING
            lastFailure = null
        }
        if (format == ImageCapture.OUTPUT_FORMAT_RAW || format == ImageCapture.OUTPUT_FORMAT_RAW_JPEG) {
            val queue = rawQueue
            val pair = format == ImageCapture.OUTPUT_FORMAT_RAW_JPEG
            session.captureRaw(
                capture, queue, pair, prepared, captureSettings != null, rawPresentation,
                log, { outputOrientation.applied }, ::begin, ::singleStarted, ::cancelPhotoDeadline,
                armDeadline = { action ->
                    val budget = controlBudgetMs(captureSettings?.plan?.capture?.exposureNs,
                        exposureDurations.previous(selectedId), sample?.frameDurationNs)
                    photoDeadline.arm(budget, action)
                },
                observe = { rawObserver = it }, // Queue stores a weak observer.
                activeTicket = { activeRawTicket },
                trackTicket = { activeRawTicket = it },
                failedCurrent = { issued ->
                    cancelPhotoDeadline()
                    activeRawTicket = null
                    busy = false; activeCaptureToken = null; photoStage = PhotoStage.FAILED
                    lastFailure = "RAW撮影・受領を完了できません。残ったデータは保持しています"
                    event(lastFailure!!)
                    if (captureSettings != null) {
                        if (issued) finishStillPhoto(false) else failCapturePreparation("RAW出力を準備できません・撮影未開始")
                    } else { controlReady = true; applyOutputOrientation() }
                },
                unknown = {
                    // Unknown sensor/request completion retains control ownership until callback or Stop.
                    stillExposure = stillExposure?.unknown("RAW撮影結果が不明です。接続停止で復旧できます")
                    busy = false; controlReady = false; photoStage = PhotoStage.FAILED
                    event("RAW撮影結果を確認できません。保存済みデータを保持し、接続停止で復旧できます")
                },
                received = { completion ->
                    cancelPhotoDeadline()
                    activeRawTicket = null
                    busy = false; activeCaptureToken = null
                    val interrupted = completion.interrupted
                    photoStage = if (interrupted) PhotoStage.FAILED else PhotoStage.SAVING
                    event(if (interrupted) "中断した撮影の受領データを保全しました。DNG共有保存は別途確認します"
                        else "RAWを受領しました。DNGを共有保存しています")
                    finishStillPhoto(!interrupted)
                    if (completion.restoreAutoPreview) { controlReady = true; applyOutputOrientation() }
                },
                shared = { photoStage = if (it) PhotoStage.SAVED else PhotoStage.FAILED },
                event = ::event,
                stillIssued = { captureFacesIssued(token) },
                published = { captureFacesPublished(token, it) },
            )
            return
        }

        val appCaptureStart = if (prepared) photoRequestedAtMs else SystemClock.elapsedRealtime()
        session.captureJpeg(
            context, capture, format, captureRotation, selectedId, { desired }, appCaptureStart,
            captureSettings, prepared, log, ::begin,
            reaffirm = { busy = true; activeCaptureToken = token },
            singleStarted = ::singleStarted,
            armDeadline = {
                stillExposure?.let { state ->
                    val budget = controlBudgetMs(state.captureTarget?.plan?.capture?.exposureNs,
                        exposureDurations.previous(selectedId), sample?.frameDurationNs)
                    session.armJpegDeadline({ photoDeadline.arm(budget, it) }, { stillExposure }) {
                        stillExposure = it
                        lastFailure = it.detail; controlReady = false
                        event("CAPTURE_RESULT_UNKNOWN; no terminal callback; target retained, not a fabricated save failure")
                    }
                }
            },
            saving = {
                cancelPhotoDeadline()
                photoStage = PhotoStage.SAVING
                stillExposure = stillExposure?.copy(detail = "CameraX全ファイル受領・共有フォルダー保存待ち（露光待ちとは別）")
            },
            saved = { busy = false; activeCaptureToken = null; photoStage = PhotoStage.SAVED; applyOutputOrientation() },
            event = ::event,
            finish = { finishStillPhoto(true) },
            failedCurrent = { failure, issued ->
                busy = false; activeCaptureToken = null; photoStage = PhotoStage.FAILED
                applyOutputOrientation()
                error("capture/shared save token=$token", failure)
                if (captureSettings != null) {
                    if (issued) finishStillPhoto(false) else failCapturePreparation("撮影要求を開始できません: " + failure.message)
                }
            },
        )
    }

    fun close() {
        cancelPendingRecording()
        photoRollHostMayStart = false
        photoRollPriority.background()
        photoRollRebind = true
        photoRollCloseAcknowledged = false
        rawPresentation.invalidate()
        activeRawTicket?.let { rawQueue.interrupt(it) }; activeRawTicket = null
        rawObserver = null
        stillResumeIntent.clear(); pendingForegroundBind = false
        pendingBindControls.clear()
        clearStillExposure()
        invalidateControl(); clearLiveExposure()
        closed = true; controlReady = false; activeCaptureToken = null; ++epoch
        deadlineParent.cancel()
        autofocusObservations = AutofocusObservations(epoch = epoch)
        cine.stop("activity destroyed")
        try { removeThermalListener?.invoke(); removeThermalListener = null }
        catch (failure: Exception) { log.write("THERMAL_REMOVE_ERROR ${failure.message}") }
        try { clearRetainedInterop() } catch (failure: Exception) { log.write("CLOSE_INTEROP_CLEAR_FAILED " + failure.message) }
        try { camera?.cameraInfo?.cameraState?.removeObservers(owner); provider?.unbindAll(); photoRollCloseAcknowledged = true }
        catch (e: Exception) { photoRollRebind = null; log.write("ERROR close ${e.javaClass.simpleName}: ${e.message}") }
        bound = false
        refreshRawAdmission()
    }

    companion object {
        // Process-scoped IO: late CameraX callbacks remain valid after an Activity closes.
        // No Activity or ContentResolver is retained by the executor itself.
        private val mediaIo = Executors.newSingleThreadExecutor { work ->
            Thread(work, "p0-media-save").apply { isDaemon = true }
        }
        fun formatName(value: Int): String = when (value) {
            ImageCapture.OUTPUT_FORMAT_JPEG -> "JPEG"
            ImageCapture.OUTPUT_FORMAT_RAW -> "RAW"
            ImageCapture.OUTPUT_FORMAT_RAW_JPEG -> "RAW+JPEG"
            else -> "OTHER($value)"
        }
    }
}
