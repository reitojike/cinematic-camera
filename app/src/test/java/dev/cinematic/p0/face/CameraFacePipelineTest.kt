package dev.cinematic.p0.face

import dev.cinematic.p0.AeRectangle
import dev.cinematic.p0.DetectedFace
import dev.cinematic.p0.DistortionCorrectionDiagnostic
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraFacePipelineTest {
    private val active = AeRectangle(0, 0, 1200, 900)
    private val preCorrection = AeRectangle(10, 20, 1410, 1020)
    private val crop = AeRectangle(100, 200, 900, 800)
    private val smallFace = DetectedFace(AeRectangle(140, 240, 240, 340), id = 1)
    private val largeFace = DetectedFace(AeRectangle(500, 300, 800, 600), id = 2)
    private val original = OriginalFingerprint(100L, "a".repeat(64))

    private data class AuxiliaryCall(
        val cancelFocus: Boolean,
        val accepted: () -> Unit,
        val failed: (Exception) -> Unit,
    )

    private class Harness {
        var now = 1_000L
        val logs = mutableListOf<String>()
        var cancelTapPreparationCount = 0
        var clearFocusFeedbackCount = 0
        val auxiliaryCalls = mutableListOf<AuxiliaryCall>()
        val savedRecords = mutableListOf<Pair<CaptureFaceRecord, (Throwable?) -> Unit>>()
        var autoPrepareOnAuxiliary = true

        var runtime = FaceRuntimeState(
            epoch = 1,
            still = true,
            faceFocus = true,
            autoFocusAvailable = true,
            manualExposure = false,
            autoMetering = true,
            manualFocus = false,
            exposureLocked = false,
            controlReady = true,
            cameraAvailable = true,
            snapshotBlocked = false,
        )

        var lastPreparedOptions: SnapshotFaceOptions? = null

        val pipeline: CameraFacePipeline = CameraFacePipeline(
            clock = { now },
            log = { logs += it },
            onCancelTapPreparation = { cancelTapPreparationCount++ },
            onClearFocusFeedback = { clearFocusFeedbackCount++ },
            submitAuxiliarySnapshot = { cancelFocus, accepted, failed ->
                if (autoPrepareOnAuxiliary) {
                    lastPreparedOptions = pipeline.prepareSnapshotOptions(
                        auxiliary = true,
                        cancelFocus = cancelFocus,
                        autoMetering = runtime.autoMetering,
                        manualFocus = runtime.manualFocus,
                        still = runtime.still,
                        faceFocus = runtime.faceFocus,
                        autoFocusAvailable = runtime.autoFocusAvailable,
                    )
                }
                auxiliaryCalls += AuxiliaryCall(cancelFocus, accepted, failed)
            },
            saveCaptureFaces = { record, done ->
                savedRecords += record to done
            },
        )

        fun configureStill(
            distortionSupported: Boolean = true,
            activeArray: AeRectangle? = AeRectangle(0, 0, 1200, 900),
            preCorrectionArray: AeRectangle? = AeRectangle(10, 20, 1410, 1020),
            detectionMode: Int? = 2,
            maxRegionsAf: Int = 1,
            maxRegionsAe: Int = 1,
        ) {
            pipeline.configure(
                still = true,
                capabilities = FaceSessionCapabilities(
                    distortionSupported = distortionSupported,
                    activeArray = activeArray,
                    preCorrectionArray = preCorrectionArray,
                    detectionMode = detectionMode,
                    maxRegionsAf = maxRegionsAf,
                    maxRegionsAe = maxRegionsAe,
                ),
            )
        }

        fun sendInitialControlSnapshot() {
            lastPreparedOptions = pipeline.prepareSnapshotOptions(
                auxiliary = false,
                cancelFocus = false,
                autoMetering = runtime.autoMetering,
                manualFocus = runtime.manualFocus,
                still = runtime.still,
                faceFocus = runtime.faceFocus,
                autoFocusAvailable = runtime.autoFocusAvailable,
            )
        }

        fun observePreview(
            faces: List<DetectedFace>,
            frameTime: Long = now,
            dispatchTime: Long = now,
            distortionMode: Int? = DistortionCorrectionDiagnostic.MODE_FAST,
            frameCrop: AeRectangle? = AeRectangle(100, 200, 900, 800),
            aeActive: Boolean = true,
        ) {
            pipeline.observePreview(
                now = frameTime,
                dispatchTime = dispatchTime,
                state = runtime,
                readFrame = {
                    pipeline.buildFaceFrame(
                        now = frameTime,
                        distortionMode = distortionMode,
                        crop = frameCrop,
                        faces = faces,
                        sensorTimestampNs = frameTime * 1_000_000L,
                    )
                },
                isAeActive = { aeActive },
            )
        }
    }

    @Test
    fun configureStillAndCineResetsSessionStateAndDiagnosticBasis() {
        val h = Harness()
        h.configureStill()
        assertEquals(1, h.cancelTapPreparationCount)
        assertEquals("active (0,0)-(1200,900)", h.pipeline.diagnosticBasisSummary(DistortionCorrectionDiagnostic.MODE_FAST))
        assertEquals("pre-correction (10,20)-(1410,1020)", h.pipeline.diagnosticBasisSummary(DistortionCorrectionDiagnostic.MODE_OFF))

        h.sendInitialControlSnapshot()
        h.observePreview(listOf(smallFace))
        assertNotNull(h.pipeline.detection)

        // Switching to CINE clears face state and cancels tap preparation.
        h.pipeline.configure(still = false, capabilities = null)
        assertEquals(2, h.cancelTapPreparationCount)
        assertNull(h.pipeline.detection)
        assertEquals("—", h.pipeline.diagnosticBasisSummary(DistortionCorrectionDiagnostic.MODE_OFF))
    }

    @Test
    fun configureLogsZeroAfAndAeRegionCapabilitiesIndependently() {
        val h = Harness()
        h.configureStill(maxRegionsAf = 0, maxRegionsAe = 0)
        assertTrue(h.logs.contains("FACE_AF maxRegionsAF=0; no face AF"))
        assertTrue(h.logs.contains("FACE_AE maxRegionsAE=0; camera default metering"))
        assertEquals(2, h.pipeline.detectionModeFor(still = true, faceFocus = true, autoFocusAvailable = true, autoMetering = true))
        assertNull(h.pipeline.detectionModeFor(still = true, faceFocus = false, autoFocusAvailable = true, autoMetering = true))
    }

    @Test
    fun stalePreviewFrameIsIgnoredAndUnchangedFrameIsNotRepublished() {
        val h = Harness()
        h.configureStill()
        h.sendInitialControlSnapshot()

        // >= 1000 ms dispatch lag is ignored completely.
        h.observePreview(listOf(smallFace), frameTime = 1_000L, dispatchTime = 2_000L)
        assertNull(h.pipeline.detection)
        assertTrue(h.auxiliaryCalls.isEmpty())

        h.now = 2_000L
        h.observePreview(listOf(smallFace), frameTime = 2_000L, dispatchTime = 2_000L)
        val first = requireNotNull(h.pipeline.detection)
        assertEquals(2_000L, first.observedAt)
        h.auxiliaryCalls.removeFirst().accepted()

        // Identical face content at a later timestamp does not republish FaceDetectionState.
        h.now = 2_500L
        h.observePreview(listOf(smallFace), frameTime = 2_500L, dispatchTime = 2_500L)
        assertSame(first, h.pipeline.detection)
    }

    @Test
    fun combinedAfAndAeUpdateSharesOneAuxiliarySnapshotAndRollsBackOnFailure() {
        val h = Harness()
        h.configureStill()
        h.sendInitialControlSnapshot()

        h.observePreview(listOf(largeFace))
        assertEquals(1, h.auxiliaryCalls.size)
        assertFalse(h.auxiliaryCalls.single().cancelFocus)
        assertEquals(largeFace.bounds, h.lastPreparedOptions?.aeRegion?.rectangle)
        assertEquals(largeFace.bounds, h.lastPreparedOptions?.afRegion)

        // While in flight, a second frame cannot submit another auxiliary snapshot.
        h.now = 1_400L
        h.observePreview(listOf(smallFace))
        assertEquals(1, h.auxiliaryCalls.size)

        // Failure clears pending flag and rolls back submitted regions so the next frame retries.
        h.auxiliaryCalls.removeFirst().failed(IllegalStateException("camera busy"))
        assertTrue(h.logs.any { it.startsWith("FACE_AE update failed: IllegalStateException") })

        h.now = 1_800L
        h.observePreview(listOf(smallFace))
        assertEquals(1, h.auxiliaryCalls.size)
        h.auxiliaryCalls.removeFirst().accepted()
        assertTrue(h.logs.contains("FACE_AE accepted=face"))
        assertTrue(h.logs.contains("FACE_AF accepted=face"))
    }

    @Test
    fun faceFocusToggleResetsUiImmediatelyAndRefreshesDetectionOnNextPreview() {
        val h = Harness()
        h.configureStill()
        h.runtime = h.runtime.copy(manualExposure = true, autoMetering = false)
        h.sendInitialControlSnapshot()

        h.observePreview(listOf(smallFace))
        assertNotNull(h.pipeline.detection)
        assertEquals(1, h.auxiliaryCalls.size) // AF update under manual exposure; no AE region.
        assertNull(h.lastPreparedOptions?.aeRegion)
        assertEquals(smallFace.bounds, h.lastPreparedOptions?.afRegion)
        h.auxiliaryCalls.removeFirst().accepted()

        // Turn face focus off -> UI clears immediately without rebind.
        h.runtime = h.runtime.copy(faceFocus = false)
        h.pipeline.onFaceFocusChanged(false)
        assertNull(h.pipeline.detection)

        // Next preview triggers refreshFaceDetection auxiliary snapshot to turn STATISTICS_FACE_DETECT_MODE off.
        h.now = 1_500L
        h.observePreview(listOf(smallFace))
        assertEquals(1, h.auxiliaryCalls.size)
        assertNull(h.lastPreparedOptions?.detectionMode)
        h.auxiliaryCalls.removeFirst().accepted()
        assertTrue(h.logs.contains("FACE_DETECT accepted=off"))
    }

    @Test
    fun noFaceDetectModeStillRunsCenterAeMeteringLazily() {
        val h = Harness()
        h.configureStill(detectionMode = null, maxRegionsAf = 1, maxRegionsAe = 1)
        h.sendInitialControlSnapshot()

        h.observePreview(faces = emptyList())
        assertNull(h.pipeline.detection)
        assertEquals(1, h.auxiliaryCalls.size)
        assertEquals(crop.center(), h.lastPreparedOptions?.aeRegion?.rectangle)
        assertEquals(false, h.lastPreparedOptions?.aeRegion?.face)
        h.auxiliaryCalls.removeFirst().accepted()
        assertTrue(h.logs.contains("FACE_AE accepted=center; no fresh usable face"))
    }

    @Test
    fun tapPreparationClearsHeldRegionsAndTapOnFaceReleasesTapFocus() {
        val h = Harness()
        h.configureStill()
        h.sendInitialControlSnapshot()

        // No held regions yet -> no tap preparation needed.
        assertFalse(h.pipeline.beginTapPreparation(includesAe = true, includesAf = true))

        // Establish submitted face AE + AF regions and detected faces.
        h.observePreview(listOf(smallFace, largeFace))
        h.auxiliaryCalls.removeFirst().accepted()

        // Tap focus now needs preparation to clear held face regions first.
        assertTrue(h.pipeline.beginTapPreparation(includesAe = true, includesAf = true))
        val prepOptions = h.pipeline.prepareSnapshotOptions(
            auxiliary = true,
            cancelFocus = false,
            autoMetering = true,
            manualFocus = false,
            still = true,
            faceFocus = true,
            autoFocusAvailable = true,
        )
        assertNull(prepOptions.aeRegion)
        assertNull(prepOptions.afRegion)

        // Tap metering starts -> holds tap AE/AF for 5s.
        h.pipeline.onTapMeteringStarted(includesAe = true, includesAf = true)
        h.now = 2_000L
        h.observePreview(listOf(smallFace, largeFace))
        assertTrue(h.auxiliaryCalls.isEmpty()) // Suppressed during 5s tap hold.

        // Tapping inside smallFace selects it and immediately releases tap focus via cancelFocus=true snapshot.
        assertTrue(h.pipeline.selectTappedFace(190f, 290f, h.runtime))
        assertEquals(smallFace, h.pipeline.detection?.target)
        assertEquals(true, h.pipeline.detection?.userSelected)
        assertEquals(1, h.clearFocusFeedbackCount)
        assertEquals(1, h.auxiliaryCalls.size)
        assertTrue(h.auxiliaryCalls.single().cancelFocus)
        h.auxiliaryCalls.removeFirst().accepted()
        assertTrue(h.logs.contains("FACE_AF select tapped face id=1"))
        assertTrue(h.logs.contains("FACE_AF tap focus released for the selected face"))

        // Tapping outside any face returns false so CameraProbe falls back to tap focus.
        assertFalse(h.pipeline.selectTappedFace(50f, 50f, h.runtime))
    }

    @Test
    fun distortionModeChangeAndExplicitBasisClearDropSelectionAndHeldRegions() {
        val h = Harness()
        h.configureStill()
        h.sendInitialControlSnapshot()

        // First frame with unknown distortion logs once.
        h.observePreview(listOf(smallFace, largeFace), distortionMode = null)
        h.auxiliaryCalls.removeFirst().accepted()
        h.now = 1_400L
        h.observePreview(listOf(smallFace, largeFace), distortionMode = null)
        assertEquals(1, h.logs.count { it == "FACE_AE distortion mode unavailable; active array basis" })

        // Observe FAST, select smallFace, then switch to OFF -> selection is dropped.
        h.now = 1_800L
        h.observePreview(listOf(smallFace, largeFace), distortionMode = DistortionCorrectionDiagnostic.MODE_FAST)
        h.auxiliaryCalls.clear()
        h.pipeline.selectFace(smallFace, h.runtime)
        assertEquals(smallFace, h.pipeline.detection?.target)
        assertTrue(h.pipeline.detection?.userSelected == true)

        h.now = 2_200L
        h.observePreview(listOf(smallFace, largeFace), distortionMode = DistortionCorrectionDiagnostic.MODE_OFF)
        assertEquals(largeFace, h.pipeline.detection?.target)
        assertFalse(h.pipeline.detection?.userSelected == true)

        // Explicit diagnostic basis change clears held AE/AF regions so tap preparation is not needed.
        h.pipeline.clearHeldRegionsForBasisChange()
        assertFalse(h.pipeline.beginTapPreparation(includesAe = true, includesAf = true))
    }

    @Test
    fun snapshotOptionRejectionDisablesDetectionAndCenterOnlyAe() {
        val h = Harness()
        h.configureStill(detectionMode = null, maxRegionsAf = 1, maxRegionsAe = 1)
        h.sendInitialControlSnapshot()
        h.observePreview(faces = emptyList())
        val options = requireNotNull(h.lastPreparedOptions)
        assertFalse(options.aeRegion!!.face)

        h.pipeline.onSnapshotOptionsRejected(options, IllegalArgumentException("unsupported"))
        assertTrue(h.logs.contains("FACE_AE options rejected; restoring exposure controls: IllegalArgumentException"))
        // Center-only AE failure with no detection mode disables faceAe completely.
        val nextOptions = h.pipeline.prepareSnapshotOptions(
            auxiliary = false,
            cancelFocus = false,
            autoMetering = true,
            manualFocus = false,
            still = true,
            faceFocus = true,
            autoFocusAvailable = true,
        )
        assertFalse(nextOptions.hasOptions)
    }

    @Test
    fun captureTimeFaceTrackingResolvesStillAndPreviewFallbackAndSurvivesRebind() {
        val h = Harness()
        h.configureStill()
        h.sendInitialControlSnapshot()

        // Preview frame with faces while detection was sent.
        h.now = 1_000L
        h.observePreview(listOf(smallFace))
        h.auxiliaryCalls.removeFirst().accepted()

        // Ticket 1: STILL result has no faces -> resolves to PREVIEW_FALLBACK, even after a rebind.
        h.now = 1_200L
        h.pipeline.onCaptureIssued("t1", realtimeSensorClock = true)
        h.pipeline.observeStillSample(
            stillMode = true,
            frame = FaceFrame(1_300L, active, crop, emptyList(), sensorTimestampNs = 1_250_000_000L, distortionMode = 0),
            now = 1_300L,
        )
        // Rebind resets preview state, NOT pending capture face tickets.
        h.configureStill()
        h.now = 1_600L
        h.pipeline.onCapturePublished("t1", original)
        assertEquals(1, h.savedRecords.size)
        val (fallbackRecord, fallbackDone) = h.savedRecords.removeFirst()
        assertEquals(CaptureFaceSource.PREVIEW_FALLBACK, fallbackRecord.source)
        assertEquals(listOf(smallFace), fallbackRecord.faces)
        fallbackDone(null)
        assertTrue(h.logs.contains("CAPTURE_FACES saved token=t1 source=PREVIEW_FALLBACK count=1"))

        // Ticket 2: unreadable STILL frame (null) makes window unmatchable -> logs none, no save.
        h.now = 2_000L
        h.pipeline.onCaptureIssued("t2", realtimeSensorClock = true)
        h.pipeline.observeStillSample(stillMode = true, frame = null, now = 2_100L)
        h.now = 2_300L
        h.pipeline.onCapturePublished("t2", original)
        assertTrue(h.savedRecords.isEmpty())
        assertTrue(h.logs.contains("CAPTURE_FACES none token=t2; no matched STILL result or no faces"))
    }
}
