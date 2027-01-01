package dev.cinematic.p0.face

import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.Face
import android.hardware.camera2.params.MeteringRectangle
import android.os.SystemClock
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.CameraInfo
import androidx.camera.view.PreviewView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.cinematic.p0.AeRectangle
import dev.cinematic.p0.CaptureFaceSample
import dev.cinematic.p0.CaptureFaceTracker
import dev.cinematic.p0.DetectedFace
import dev.cinematic.p0.DistortionCorrectionDiagnostic
import dev.cinematic.p0.FaceAeMetering
import dev.cinematic.p0.FaceAfConditions
import dev.cinematic.p0.FaceAfPolicy
import dev.cinematic.p0.FaceAfRegion
import dev.cinematic.p0.FaceDetectionPolicy
import dev.cinematic.p0.FaceDetectionState
import dev.cinematic.p0.FaceFocusTarget
import dev.cinematic.p0.FaceFrameMapping
import dev.cinematic.p0.rawcapture.OriginalFingerprint

/** Camera2 face capabilities for one bound STILL session. */
internal data class FaceSessionCapabilities(
    val distortionSupported: Boolean,
    val activeArray: AeRectangle?,
    val preCorrectionArray: AeRectangle?,
    val detectionMode: Int?,
    val maxRegionsAf: Int,
    val maxRegionsAe: Int,
)

/** One capture result's face statistics in sensor coordinates of [basis]. */
internal data class FaceFrame(
    val now: Long,
    val basis: AeRectangle?,
    val crop: AeRectangle?,
    val faces: List<DetectedFace>,
    val sensorTimestampNs: Long? = null,
    val distortionMode: Int? = null,
) {
    fun sample() = CaptureFaceSample(now, sensorTimestampNs, faces, basis, crop, distortionMode)
}

internal data class FaceFrameObservation(
    val frame: FaceFrame,
    val distortionOff: Boolean?,
)

/** Current camera/session state supplied by CameraProbe on the main thread. */
internal data class FaceRuntimeState(
    val epoch: Int,
    val still: Boolean,
    val faceFocus: Boolean,
    val autoFocusAvailable: Boolean,
    val manualExposure: Boolean,
    val autoMetering: Boolean,
    val manualFocus: Boolean,
    val exposureLocked: Boolean,
    val controlReady: Boolean,
    val cameraAvailable: Boolean,
    val snapshotBlocked: Boolean,
)

/** Face-related Camera2 capture request options resolved for one CameraProbe control snapshot. */
internal data class SnapshotFaceOptions(
    val detectionMode: Int?,
    val aeRegion: FaceAeMetering.Region?,
    val afRegion: AeRectangle?,
    internal val metering: FaceAeMetering?,
    internal val afMetering: FaceAfRegion?,
) {
    val hasOptions: Boolean get() = detectionMode != null || aeRegion != null || afRegion != null
}

/**
 * Main-thread owner of CameraProbe's face pipeline:
 * - face AE metering state & throttling ([FaceAeMetering])
 * - face AF region state & throttling ([FaceAfRegion])
 * - face detection UI state & tap face selection ([FaceFocusTarget])
 * - tap focus hold coordination with face AE/AF
 * - capture-time face tracking & record persistence ([CaptureFaceTracker])
 *
 * Threading & lifecycle contract:
 * - All methods are called on the main thread by [dev.cinematic.p0.CameraProbe].
 * - Auxiliary control snapshots are submitted back through [submitAuxiliarySnapshot], preserving
 *   CameraProbe's epoch invalidation, snapshotSequence serialization, and control-queue precedence.
 * - [saveCaptureFaces] executes persistence asynchronously and invokes its completion callback on
 *   the main thread.
 */
@androidx.annotation.OptIn(markerClass = [androidx.camera.camera2.interop.ExperimentalCamera2Interop::class])
internal class CameraFacePipeline(
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val log: (String) -> Unit,
    private val onCancelTapPreparation: () -> Unit,
    private val onClearFocusFeedback: () -> Unit,
    private val submitAuxiliarySnapshot: (cancelFocus: Boolean, accepted: () -> Unit, failed: (Exception) -> Unit) -> Unit,
    private val saveCaptureFaces: (CaptureFaceRecord, (Throwable?) -> Unit) -> Unit,
) {
    /** Latest preview faces and focus target while face focus applies (STILL, setting on); null otherwise. */
    var detection by mutableStateOf<FaceDetectionState?>(null)
        private set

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
    /** STILL_CAPTURE results and RAW tickets for capture-time face records (main thread only). */
    private val captureFaces = CaptureFaceTracker()
    private var distortionSupported = false
    private var lastFaceDistortionOff: Boolean? = null
    private var loggedUnknownDistortion = false
    private var tapAeUntil = 0L
    private var faceAePending = false

    fun diagnosticBasisSummary(observedDistortionMode: Int?): String =
        DistortionCorrectionDiagnostic.basisLabel(
            distortionSupported,
            observedDistortionMode,
            faceActiveArray,
            facePreCorrectionArray,
        )

    fun onFaceFocusChanged(enabled: Boolean) {
        // Detection follows on the next preview result (refreshFaceDetection); no rebind.
        if (!enabled) {
            faceFocusTarget.reset()
            detection = null
        }
    }

    /** Drops held face selection and AE/AF regions before switching the distortion coordinate basis. */
    fun clearHeldRegionsForBasisChange(now: Long = clock()) {
        faceFocusTarget.clearSelection()
        faceAe?.forgetFace()
        faceAe?.submitted(now, null)
        faceAf?.forget()
        faceAf?.submitted(now, null)
    }

    /**
     * Marks tap AE/AF preparation when held face regions must be cleared before FocusMeteringAction.
     * Returns true when a clearing auxiliary snapshot is required before starting tap metering.
     */
    fun beginTapPreparation(includesAe: Boolean, includesAf: Boolean): Boolean {
        val prepareAe = includesAe && faceAe?.submitted != null
        val prepareAf = includesAf && faceAf?.submitted != null
        if (!prepareAe && !prepareAf) return false
        if (prepareAe) tapAeUntil = Long.MAX_VALUE
        if (prepareAf) tapAfUntil = Long.MAX_VALUE
        return true
    }

    fun onTapMeteringStarted(includesAe: Boolean, includesAf: Boolean, now: Long = clock()) {
        if (includesAe) tapAeUntil = now + TAP_HOLD_MS
        // Face AF stays off while the action (auto-cancelled after 5 s) owns AF, then resumes.
        if (includesAf) tapAfUntil = now + TAP_HOLD_MS
    }

    fun cancelTapHold() {
        tapAeUntil = 0L
        tapAfUntil = 0L
    }

    /** Resets per-session face state and configures from CameraX/Camera2 capabilities for one bind. */
    fun configure(info: CameraInfo, still: Boolean) {
        resetForBind()
        if (!still) return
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
                listOf(
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL,
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE,
                ).firstOrNull { modes?.contains(it) == true }
            } catch (failure: Exception) {
                log("FACE_AE face detect modes unavailable: ${failure.javaClass.simpleName}")
                null
            }
            // AF regions are read independently of AE regions; 0 keeps the camera's own continuous AF area.
            val maxRegionsAf = try {
                camera2.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            } catch (failure: Exception) {
                log("FACE_AF maxRegionsAF unavailable: ${failure.javaClass.simpleName}")
                0
            }
            configureAfRegions(maxRegionsAf)
            val maxRegions = camera2.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            configureAeRegions(maxRegions)
        } catch (failure: Exception) {
            log("FACE_AE capability read failed: ${failure.javaClass.simpleName}")
        }
    }

    /** JVM-testable session configuration with pre-read capabilities. */
    internal fun configure(still: Boolean, capabilities: FaceSessionCapabilities?) {
        resetForBind()
        if (!still || capabilities == null) return
        distortionSupported = capabilities.distortionSupported
        faceActiveArray = capabilities.activeArray
        facePreCorrectionArray = capabilities.preCorrectionArray
        faceDetectionMode = capabilities.detectionMode
        configureAfRegions(capabilities.maxRegionsAf)
        configureAeRegions(capabilities.maxRegionsAe)
    }

    private fun resetForBind() {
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
        detection = null
        onCancelTapPreparation()
        tapAeUntil = 0L
        faceAePending = false
        loggedUnknownDistortion = false
    }

    private fun configureAfRegions(maxRegionsAf: Int) {
        faceAf = FaceAfRegion(maxRegionsAf)
        if (maxRegionsAf == 0) log("FACE_AF maxRegionsAF=0; no face AF")
    }

    private fun configureAeRegions(maxRegionsAe: Int) {
        if (maxRegionsAe == 0) {
            log("FACE_AE maxRegionsAE=0; camera default metering")
            return
        }
        faceAe = FaceAeMetering(maxRegionsAe, faceActiveArray, facePreCorrectionArray, distortionSupported)
    }

    /** Detection mode for a snapshot with these controls, or null when no preview request should detect faces. */
    internal fun detectionModeFor(
        still: Boolean,
        faceFocus: Boolean,
        autoFocusAvailable: Boolean,
        autoMetering: Boolean,
    ): Int? = faceDetectionMode?.takeIf {
        FaceDetectionPolicy.enabled(
            still = still,
            faceFocus = faceFocus,
            autoFocusAvailable = autoFocusAvailable,
            aeRegionsAvailable = faceAe != null,
            autoMetering = autoMetering,
        )
    }

    /** Face AF conditions for a snapshot whose manual focus state is [manualFocus]. */
    internal fun afConditions(
        still: Boolean,
        faceFocus: Boolean,
        autoFocusAvailable: Boolean,
        manualFocus: Boolean,
        now: Long = clock(),
    ) = FaceAfConditions(
        still = still,
        faceFocus = faceFocus,
        maxRegionsAf = faceAf?.maxRegions ?: 0,
        autoFocusAvailable = autoFocusAvailable,
        manualFocus = manualFocus,
        tapFocusActive = now < tapAfUntil,
    )

    /**
     * Handles a preview tap in view coordinates. Returns true when a detected face was selected as the
     * AF target (releasing any running tap focus), or false when the caller should fall back to tap focus.
     */
    fun handlePreviewTap(previewView: PreviewView, x: Float, y: Float, state: FaceRuntimeState): Boolean {
        if (detection == null) return false
        if (!FaceAfPolicy.usable(afConditions(state.still, state.faceFocus, state.autoFocusAvailable, state.manualFocus))) {
            return false
        }
        // PreviewView maps sensor (active array) coordinates to the view; invert it for the tapped point,
        // then subtract the basis origin so it aligns with Face.getBounds() (inverse of FaceFrameMapping.boxes).
        val sensorToView = try { previewView.sensorToViewTransform } catch (_: Exception) { null } ?: return false
        val viewToSensor = Matrix()
        if (!sensorToView.invert(viewToSensor)) return false
        val point = floatArrayOf(x, y)
        viewToSensor.mapPoints(point)
        return selectTappedFace(point[0], point[1], state)
    }

    /** JVM-testable face tap selection from inverted sensor coordinates. */
    internal fun selectTappedFace(sensorX: Float, sensorY: Float, state: FaceRuntimeState): Boolean {
        val current = detection ?: return false
        val conditions = afConditions(state.still, state.faceFocus, state.autoFocusAvailable, state.manualFocus)
        if (!FaceAfPolicy.usable(conditions)) return false
        val (basisX, basisY) = FaceFrameMapping.sensorPointToBasis(sensorX, sensorY, current.basis) ?: return false
        val hit = selectFaceAt(basisX, basisY, state)
        val face = hit.takeIf {
            FaceAfPolicy.tapSelectsFace(
                afConditions(state.still, state.faceFocus, state.autoFocusAvailable, state.manualFocus),
                it != null,
            )
        } ?: return false
        log("FACE_AF select tapped face id=${face.id ?: "-"}")
        // A running tap focus would hold AF away from the face for up to 5 s; release it now.
        if (tapAfUntil > clock()) releaseTapFocus(state)
        return true
    }

    /** Cancels the CameraX tap focus so face AF can resume at once (auxiliary snapshot, same gates as face AE). */
    private fun releaseTapFocus(state: FaceRuntimeState) {
        if (!state.cameraAvailable || !state.controlReady || state.snapshotBlocked || faceAePending) return
        faceAePending = true
        fun releaseFailed(failure: Exception) {
            faceAePending = false
            log("FACE_AF tap focus release failed: ${failure.javaClass.simpleName}")
        }
        try {
            onClearFocusFeedback()
            submitAuxiliarySnapshot(
                true,
                {
                    faceAePending = false
                    log("FACE_AF tap focus released for the selected face")
                },
                ::releaseFailed,
            )
        } catch (failure: Exception) {
            releaseFailed(failure)
        }
    }

    internal fun faceBasis(distortionOff: Boolean?): AeRectangle? =
        if (distortionSupported && distortionOff == true) facePreCorrectionArray ?: faceActiveArray else faceActiveArray

    /** Publishes faces and the focus target for the UI; content-identical results are not republished. */
    private fun publishDetection(frame: FaceFrame?, state: FaceRuntimeState) {
        if (frame == null || !state.faceFocus || !state.still || !faceDetectionSent) {
            if (detection != null) detection = null
            if (frame == null || !state.faceFocus) faceFocusTarget.reset()
            return
        }
        val bounds = frame.crop?.takeIf { it.valid } ?: frame.basis?.takeIf { it.valid }
        val choice = faceFocusTarget.observe(frame.now, frame.basis, bounds, frame.faces)
        val next = FaceDetectionState(
            frame.faces,
            choice.target,
            choice.userSelected,
            frame.basis,
            frame.crop,
            frame.now,
            state.epoch,
            targetHeld = choice.held,
        )
        if (!next.sameContentAs(detection)) detection = next
    }

    /** Selects a face from [detection] (for example a tapped frame) as the focus target. */
    fun selectFace(face: DetectedFace, state: FaceRuntimeState) {
        if (detection == null) return
        if (faceFocusTarget.select(clock(), face)) publishDetection(lastFaceFrame, state)
    }

    /** Selects the face containing the sensor point; returns null when no face contains it. */
    fun selectFaceAt(sensorX: Int, sensorY: Int, state: FaceRuntimeState): DetectedFace? {
        if (detection == null) return null
        return faceFocusTarget.selectAt(clock(), sensorX, sensorY)
            ?.also { publishDetection(lastFaceFrame, state) }
    }

    internal fun buildFaceFrame(
        now: Long,
        distortionMode: Int?,
        crop: AeRectangle?,
        faces: List<DetectedFace>,
        sensorTimestampNs: Long?,
    ): FaceFrameObservation {
        if (distortionSupported && distortionMode == null && !loggedUnknownDistortion) {
            loggedUnknownDistortion = true
            log("FACE_AE distortion mode unavailable; active array basis")
        }
        val distortionOff = distortionMode?.let { it == DistortionCorrectionDiagnostic.MODE_OFF }
        return FaceFrameObservation(
            frame = FaceFrame(now, faceBasis(distortionOff), crop, faces, sensorTimestampNs, distortionMode),
            distortionOff = distortionOff,
        )
    }

    /** Reads this result's faces in sensor coordinates, or null if the result cannot be read. */
    private fun readFaceFrame(result: TotalCaptureResult, now: Long): FaceFrameObservation? = try {
        val distortion = result.get(CaptureResult.DISTORTION_CORRECTION_MODE)
        val crop = result.get(CaptureResult.SCALER_CROP_REGION)?.aeRectangle()
        val full = faceDetectionMode == CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL
        val faces = try {
            if (faceDetectionMode != null) result.get(CaptureResult.STATISTICS_FACES)?.map { face ->
                DetectedFace(face.bounds.aeRectangle(), face.id.takeIf { full && it != Face.ID_UNSUPPORTED })
            }.orEmpty() else emptyList()
        } catch (failure: Exception) {
            log("FACE_AE face statistics unavailable: ${failure.javaClass.simpleName}")
            emptyList()
        }
        val timestamp = try { result.get(CaptureResult.SENSOR_TIMESTAMP) } catch (_: Exception) { null }
        buildFaceFrame(now, distortion, crop, faces, timestamp)
    } catch (failure: Exception) {
        log("FACE_AE result unavailable: ${failure.javaClass.simpleName}")
        null
    }

    /** Sends one auxiliary snapshot when the wanted detection mode differs from the held options (e.g. the setting changed). */
    private fun refreshFaceDetection(state: FaceRuntimeState) {
        if (!state.cameraAvailable || !state.controlReady || state.snapshotBlocked || faceAePending) return
        val wanted = detectionModeFor(state.still, state.faceFocus, state.autoFocusAvailable, state.autoMetering) != null
        if (wanted == faceDetectionSent) return
        faceAePending = true
        fun refreshFailed(failure: Exception) {
            faceAePending = false
            log("FACE_DETECT refresh failed: ${failure.javaClass.simpleName}")
        }
        try {
            submitAuxiliarySnapshot(
                false,
                {
                    faceAePending = false
                    log("FACE_DETECT accepted=${if (faceDetectionSent) "on" else "off"}")
                },
                ::refreshFailed,
            )
        } catch (failure: Exception) {
            refreshFailed(failure)
        }
    }

    /**
     * Keeps every STILL_CAPTURE result (faces may be empty) so a RAW ticket is matched only when its
     * window holds exactly one STILL result. An unreadable result is kept without a timestamp so the
     * window becomes unmatchable rather than silently matching another result.
     */
    fun observeStillResult(stillMode: Boolean, result: TotalCaptureResult, now: Long) {
        if (!stillMode) return
        observeStillSample(stillMode = true, frame = readFaceFrame(result, now)?.frame, now = now)
    }

    /** JVM-testable STILL_CAPTURE face observation. */
    internal fun observeStillSample(stillMode: Boolean, frame: FaceFrame?, now: Long) {
        if (!stillMode) return
        val sample = frame?.sample() ?: CaptureFaceSample(now, null, emptyList(), null, null, null)
        captureFaces.still(sample)
    }

    /** Latest preview faces read with detection requested; freshness is judged when the ticket resolves. */
    private fun previewFaceSample(): CaptureFaceSample? =
        lastFaceFrame?.takeIf { faceDetectionSent && it.faces.isNotEmpty() }?.sample()

    fun onCaptureIssued(token: String, realtimeSensorClock: Boolean, now: Long = clock()) {
        captureFaces.issued(token, now, realtimeSensorClock, previewFaceSample())
    }

    /** After DNG publication: resolve this ticket and persist its faces keyed by the original fingerprint. */
    fun onCapturePublished(token: String, fingerprint: OriginalFingerprint, now: Long = clock()) {
        val faces = captureFaces.resolve(token, now, fingerprint)
        if (faces == null) {
            log("CAPTURE_FACES none token=$token; no matched STILL result or no faces")
            return
        }
        saveCaptureFaces(faces) { failure ->
            log(
                if (failure == null) "CAPTURE_FACES saved token=$token source=${faces.source} count=${faces.faces.size}"
                else "CAPTURE_FACES save failed token=$token ${(failure.cause ?: failure).javaClass.simpleName}",
            )
        }
    }

    fun observePreviewResult(result: TotalCaptureResult, now: Long, state: FaceRuntimeState) {
        observePreview(
            now = now,
            dispatchTime = clock(),
            state = state,
            readFrame = { readFaceFrame(result, now) },
            isAeActive = {
                try {
                    result.get(CaptureResult.CONTROL_AE_MODE) != CaptureResult.CONTROL_AE_MODE_OFF &&
                        result.get(CaptureResult.CONTROL_AE_LOCK) != true
                } catch (failure: Exception) {
                    log("FACE_AE result unavailable: ${failure.javaClass.simpleName}")
                    false
                }
            },
        )
    }

    /** JVM-testable preview frame processing for UI detection, detection refresh, face AF, and face AE. */
    internal fun observePreview(
        now: Long,
        dispatchTime: Long,
        state: FaceRuntimeState,
        readFrame: () -> FaceFrameObservation?,
        isAeActive: () -> Boolean,
    ) {
        if (dispatchTime - now >= 1_000) return
        // Faces for focus and the UI are read regardless of the exposure mode; AE regions keep their own gate below.
        val faceRead = faceDetectionMode != null && (faceAe != null || state.faceFocus)
        val faceFrame = if (faceRead) readFrame() else null
        val observedDistortionOff = faceFrame?.distortionOff
        if (observedDistortionOff != lastFaceDistortionOff) {
            if (lastFaceDistortionOff != null) {
                faceAf?.forget()
                faceFocusTarget.clearSelection()
            }
            lastFaceDistortionOff = observedDistortionOff
        }
        lastFaceFrame = faceFrame?.frame
        publishDetection(faceFrame?.frame, state)
        refreshFaceDetection(state)
        // AF and AE updates share one auxiliary snapshot; each snapshot carries both held regions.
        val afMetering = faceAf
        val afUpdate = faceAfUpdate(state, dispatchTime)
        val metering = faceAe
        val aeRegion = faceAeUpdate(now, dispatchTime, state, faceRead, faceFrame, readFrame, isAeActive)
        if (afUpdate == null && aeRegion == null) return
        if (!state.cameraAvailable) return
        if (state.snapshotBlocked || faceAePending) return
        faceAePending = true
        if (afUpdate != null) afMetering?.submitted(dispatchTime, afUpdate.region)
        if (aeRegion != null) metering?.submitted(dispatchTime, aeRegion)
        val reason = if (aeRegion == null) null else if (aeRegion.face) "face" else "center; no fresh usable face"
        fun updateFailed(failure: Exception) {
            faceAePending = false
            if (afUpdate != null) afMetering?.submitted(dispatchTime, null)
            if (aeRegion != null) metering?.submitted(dispatchTime, null)
            log("${if (aeRegion != null) "FACE_AE" else "FACE_AF"} update failed: ${failure.javaClass.simpleName}")
        }
        try {
            submitAuxiliarySnapshot(
                false,
                {
                    faceAePending = false
                    if (reason != null && metering?.submitted == aeRegion) log("FACE_AE accepted=$reason")
                    if (afUpdate != null && afMetering?.submitted == afUpdate.region) {
                        log("FACE_AF accepted=${if (afUpdate.region == null) "cleared" else "face"}")
                    }
                },
                ::updateFailed,
            )
        } catch (failure: Exception) {
            updateFailed(failure)
        }
    }

    /** The face AF region change to send for the current focus target, or null when nothing changes. */
    private fun faceAfUpdate(state: FaceRuntimeState, now: Long): FaceAfRegion.Update? {
        val af = faceAf ?: return null
        if (!state.controlReady) return null
        val conditions = afConditions(state.still, state.faceFocus, state.autoFocusAvailable, state.manualFocus, now)
        val current = detection
        val wanted = FaceAfPolicy.region(conditions, current?.target?.bounds, current?.crop ?: current?.basis)
        return af.update(now, FaceAfPolicy.allowed(conditions), wanted, held = current?.targetHeld == true)
    }

    /** The face AE region to send (existing face AE behaviour), or null when nothing changes. */
    private fun faceAeUpdate(
        now: Long,
        dispatchTime: Long,
        state: FaceRuntimeState,
        faceRead: Boolean,
        faceFrame: FaceFrameObservation?,
        readFrame: () -> FaceFrameObservation?,
        isAeActive: () -> Boolean,
    ): FaceAeMetering.Region? {
        val metering = faceAe ?: return null
        if (!state.controlReady || state.manualExposure || state.exposureLocked || now < tapAeUntil) return null
        if (!state.cameraAvailable) return null
        if (!isAeActive()) return null
        val observed = (if (faceRead) faceFrame else readFrame()) ?: return null
        val region = metering.observe(now, observed.distortionOff, observed.frame.crop, observed.frame.faces.map { it.bounds })
            ?: return null
        return region.takeIf { metering.shouldSubmit(dispatchTime, it) }
    }

    /**
     * Resolves face detection / AE / AF options for one CameraProbe control snapshot, updating
     * held submission and tap-hold state in lockstep with the snapshot being built.
     */
    fun prepareSnapshotOptions(
        auxiliary: Boolean,
        cancelFocus: Boolean,
        autoMetering: Boolean,
        manualFocus: Boolean,
        still: Boolean,
        faceFocus: Boolean,
        autoFocusAvailable: Boolean,
    ): SnapshotFaceOptions {
        if (!auxiliary || tapAeUntil == Long.MAX_VALUE || tapAfUntil == Long.MAX_VALUE) faceAePending = false
        val metering = faceAe
        if (cancelFocus) {
            tapAeUntil = 0L
            tapAfUntil = 0L
        }
        val detectionMode = detectionModeFor(still, faceFocus, autoFocusAvailable, autoMetering)
        faceDetectionSent = detectionMode != null
        val now = clock()
        val region = metering?.submitted?.takeIf {
            autoMetering && now >= tapAeUntil
        }
        if (region == null && metering?.submitted != null) {
            metering.forgetFace()
            metering.submitted(now, null)
        }
        // Face AF follows the snapshot's own focus mode: MF (focus distance), tap focus or the setting drop it.
        val afMetering = faceAf
        val afRegion = afMetering?.submitted?.takeIf {
            FaceAfPolicy.allowed(afConditions(still, faceFocus, autoFocusAvailable, manualFocus, now))
        }
        if (afRegion == null && afMetering?.submitted != null) {
            afMetering.forget()
            afMetering.submitted(now, null)
        }
        return SnapshotFaceOptions(detectionMode, region, afRegion, metering, afMetering)
    }

    /** Disables rejected face options before CameraProbe retries the base exposure snapshot. */
    fun onSnapshotOptionsRejected(options: SnapshotFaceOptions, failure: Exception) {
        log("FACE_AE options rejected; restoring exposure controls: ${failure.javaClass.simpleName}")
        faceDetectionMode = null
        faceDetectionSent = false
        val now = clock()
        options.metering?.forgetFace()
        options.metering?.submitted(now, null)
        options.afMetering?.forget()
        options.afMetering?.submitted(now, null)
        if (options.aeRegion?.face == false && options.detectionMode == null) faceAe = null
    }

    companion object {
        private const val TAP_HOLD_MS = 5_000L

        private fun Rect.aeRectangle() = AeRectangle(left, top, right, bottom)

        fun applySnapshotOptions(builder: CaptureRequestOptions.Builder, options: SnapshotFaceOptions) {
            options.detectionMode?.let {
                builder.setCaptureRequestOption(CaptureRequest.STATISTICS_FACE_DETECT_MODE, it)
            }
            options.aeRegion?.rectangle?.let {
                val rect = Rect(it.left, it.top, it.right, it.bottom)
                builder.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_REGIONS,
                    arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)),
                )
            }
            // AF mode is left to CameraX (CONTINUOUS_PICTURE in STILL); only the region follows the face.
            options.afRegion?.let {
                builder.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AF_REGIONS,
                    arrayOf(MeteringRectangle(Rect(it.left, it.top, it.right, it.bottom), MeteringRectangle.METERING_WEIGHT_MAX)),
                )
            }
        }
    }
}
