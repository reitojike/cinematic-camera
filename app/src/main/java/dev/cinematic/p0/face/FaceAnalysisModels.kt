package dev.cinematic.p0.face

import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.raw.DetectedFaceMasks
import dev.cinematic.p0.raw.FaceMask
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.RenderedFaceState
import java.math.BigDecimal

/** ML Kit performance mode; included in detectorId and FaceAnalysisBindingKey so it can change safely. */
internal enum class FaceDetectorPerformanceMode(val idToken: String) {
    FAST("FAST"),
    ACCURATE("ACCURATE"),
}

/** Play Services ML Kit detector parameters. Defaults match the face-evaluation baseline. */
internal data class FaceDetectorConfig(
    val performanceMode: FaceDetectorPerformanceMode = FaceDetectorPerformanceMode.FAST,
    val minFaceSize: Float = DEFAULT_MIN_FACE_SIZE,
) {
    init {
        require(minFaceSize.isFinite() && minFaceSize in 0.01f..1.0f) {
            "minFaceSize must be finite and within 0.01..1.0"
        }
    }

    /** Evaluation-compatible identifier, e.g. mlkit-play-17.1.0-FAST-min0.1-no-tracking. */
    val detectorId: String
        get() = "mlkit-play-$SDK_VERSION-${performanceMode.idToken}-min${formatFloatToken(minFaceSize)}-no-tracking"

    companion object {
        const val SDK_VERSION = "17.1.0"
        const val DEFAULT_MIN_FACE_SIZE = 0.1f
        val DEFAULT = FaceDetectorConfig()

        private fun formatFloatToken(value: Float): String =
            BigDecimal(value.toString()).stripTrailingZeros().toPlainString()
    }
}

/** Per-photo face analysis state (design §5.1). Never conflates unverified/failed states with VERIFIED_NONE. */
internal enum class FaceAnalysisStatus(val code: Int) {
    VERIFIED_FACES(1),
    VERIFIED_NONE(2),
    NOT_READY(3),
    FAILED(4),
    CANCELLED(5),
    NOT_RUN(6);

    fun toRenderedFaceState(): RenderedFaceState = when (this) {
        VERIFIED_FACES -> RenderedFaceState.VERIFIED_FACES
        VERIFIED_NONE -> RenderedFaceState.VERIFIED_NONE
        NOT_READY -> RenderedFaceState.NOT_RUN
        FAILED -> RenderedFaceState.FAILED
        CANCELLED -> RenderedFaceState.NOT_RUN
        NOT_RUN -> RenderedFaceState.NOT_RUN
    }

    val isVerified: Boolean
        get() = this == VERIFIED_FACES || this == VERIFIED_NONE

    /** CANCELLED results are never persisted (design §5.1); the next analysis retries from NOT_RUN. */
    val isPersistable: Boolean
        get() = this != CANCELLED

    companion object {
        fun fromCode(code: Int): FaceAnalysisStatus? = entries.singleOrNull { it.code == code }
    }
}

/**
 * Edge-based normalized bounding box in the crop+oriented visible raster coordinate system
 * (Original24PreflightGeometry.outputWidth x outputHeight). Out-of-frame coordinates are
 * preserved without clipping (develop spec "顔保護マスク", design §2.4).
 */
internal data class NormalizedFaceBox(
    val u0: Float,
    val v0: Float,
    val u1: Float,
    val v1: Float,
) {
    init {
        require(u0.isFinite() && v0.isFinite() && u1.isFinite() && v1.isFinite()) {
            "Normalized face box coordinates must be finite"
        }
        require(u1 > u0 && v1 > v0) { "Normalized face box must have positive width and height" }
    }

    val width: Float get() = u1 - u0
    val height: Float get() = v1 - v0
    val area: Double get() = width.toDouble() * height.toDouble()
}

/** Integer bounding box in an arbitrary target raster (including 24MP and band-local coordinates). */
internal data class TargetFaceBox(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
) {
    init {
        require(width >= 1 && height >= 1) { "Target face box dimensions must be at least 1" }
    }

    /** Translate full-frame box coordinates into a horizontal band starting at bandOriginY. */
    fun inBand(bandOriginY: Int): TargetFaceBox = copy(y = y - bandOriginY)
}

/**
 * Binding key for FaceAnalysisResult (design §5.3). Any field mismatch discards the cached/persisted
 * result and falls back to NOT_RUN.
 */
internal data class FaceAnalysisBindingKey(
    val originalFingerprint: OriginalFingerprint,
    val geometry: Original24PreflightGeometry,
    val rasterScope: String,
    val detectorInputVersion: String = FaceDetectionInput.VERSION,
    val detectorId: String = FaceDetectorConfig.DEFAULT.detectorId,
    val acceptancePolicyVersion: String = FaceAcceptancePolicy.VERSION,
) {
    init {
        require(rasterScope.isNotBlank() && rasterScope.toByteArray(Charsets.UTF_8).size <= MAX_TOKEN_BYTES) {
            "Invalid rasterScope"
        }
        require(detectorInputVersion.isNotBlank() && detectorInputVersion.toByteArray(Charsets.UTF_8).size <= MAX_TOKEN_BYTES) {
            "Invalid detectorInputVersion"
        }
        require(detectorId.isNotBlank() && detectorId.toByteArray(Charsets.UTF_8).size <= MAX_TOKEN_BYTES) {
            "Invalid detectorId"
        }
        require(acceptancePolicyVersion.isNotBlank() && acceptancePolicyVersion.toByteArray(Charsets.UTF_8).size <= MAX_TOKEN_BYTES) {
            "Invalid acceptancePolicyVersion"
        }
    }

    companion object {
        const val MAX_TOKEN_BYTES = 128
    }
}

/** Versioned acceptance filter for detector-returned boxes; records rejected counts for diagnostics (§5.2 rule 6). */
internal object FaceAcceptancePolicy {
    const val VERSION = "face-acceptance-v1;" + FaceMetering.VERSION
    private const val MIN_COORD = -3.0f
    private const val MAX_COORD = 4.0f

    data class Selection(
        val accepted: List<NormalizedFaceBox>,
        val rawDetectedCount: Int,
        val rejectedCount: Int,
    )

    /**
     * Filter raw normalized candidates without clipping partially out-of-frame boxes.
     * Boxes completely outside [0, 1] x [0, 1] or outside safe projection bounds are rejected.
     */
    fun select(rawCandidates: List<NormalizedFaceBox>): Selection {
        val rawCount = rawCandidates.size
        val eligible = ArrayList<NormalizedFaceBox>(rawCount)
        var rejected = 0
        for (box in rawCandidates) {
            val overlapsFrame = box.u1 > 0f && box.v1 > 0f && box.u0 < 1f && box.v0 < 1f
            val withinDomain = box.u0 >= MIN_COORD && box.v0 >= MIN_COORD &&
                box.u1 <= MAX_COORD && box.v1 <= MAX_COORD
            if (overlapsFrame && withinDomain) {
                eligible.add(box)
            } else {
                rejected++
            }
        }
        val accepted = if (eligible.size <= DetectedFaceMasks.MAX_BOXES) {
            eligible.toList()
        } else {
            rejected += eligible.size - DetectedFaceMasks.MAX_BOXES
            eligible.sortedByDescending { it.area }.take(DetectedFaceMasks.MAX_BOXES)
        }
        return Selection(accepted = accepted, rawDetectedCount = rawCount, rejectedCount = rejected)
    }

    fun toVerifiedResult(
        rawCandidates: List<NormalizedFaceBox>,
        bindingKey: FaceAnalysisBindingKey,
    ): FaceAnalysisResult {
        val selection = select(rawCandidates)
        val status = if (selection.accepted.isNotEmpty()) {
            FaceAnalysisStatus.VERIFIED_FACES
        } else {
            FaceAnalysisStatus.VERIFIED_NONE
        }
        return FaceAnalysisResult(
            status = status,
            bindingKey = bindingKey,
            boxes = selection.accepted,
            rawDetectedCount = selection.rawDetectedCount,
            rejectedCount = selection.rejectedCount,
        )
    }
}

/**
 * Immutable per-photo face analysis result shared across preview and save (design §1.2, §5.1, §5.3).
 * Status is carried explicitly and never inferred from a zero FaceMask.
 */
internal data class FaceAnalysisResult(
    val status: FaceAnalysisStatus,
    val bindingKey: FaceAnalysisBindingKey,
    val boxes: List<NormalizedFaceBox>,
    val rawDetectedCount: Int = boxes.size,
    val rejectedCount: Int = 0,
) {
    init {
        require(boxes.size <= DetectedFaceMasks.MAX_BOXES) {
            "Accepted face boxes exceed ${DetectedFaceMasks.MAX_BOXES}"
        }
        require(rawDetectedCount >= 0 && rejectedCount >= 0) {
            "Face counts must be non-negative"
        }
        when (status) {
            FaceAnalysisStatus.VERIFIED_FACES -> {
                require(boxes.isNotEmpty()) { "VERIFIED_FACES requires at least one box" }
                require(rawDetectedCount >= boxes.size + rejectedCount) {
                    "rawDetectedCount must cover accepted and rejected faces"
                }
            }
            FaceAnalysisStatus.VERIFIED_NONE -> {
                require(boxes.isEmpty()) { "VERIFIED_NONE must carry no accepted boxes" }
                require(rawDetectedCount >= rejectedCount) {
                    "rawDetectedCount must cover rejected faces"
                }
            }
            FaceAnalysisStatus.NOT_READY,
            FaceAnalysisStatus.FAILED,
            FaceAnalysisStatus.CANCELLED,
            FaceAnalysisStatus.NOT_RUN -> {
                require(boxes.isEmpty()) { "$status must carry no face boxes" }
                require(rawDetectedCount == 0 && rejectedCount == 0) {
                    "$status must not carry detection counts"
                }
            }
        }
    }

    val renderedFaceState: RenderedFaceState get() = status.toRenderedFaceState()
    val isVerified: Boolean get() = status.isVerified
    val isPersistable: Boolean get() = status.isPersistable && bindingKey.detectorId != CaptureFaceAnalysis.DETECTOR_ID

    /**
     * Validate this result against the expected binding key (design §5.3).
     * Any mismatch or CANCELLED status discards this result and returns NOT_RUN.
     */
    fun resolveFor(expectedKey: FaceAnalysisBindingKey): FaceAnalysisResult =
        if (bindingKey == expectedKey && status != FaceAnalysisStatus.CANCELLED) this
        else notRun(expectedKey)

    /**
     * Project accepted faces onto a target raster (<=1024px) and generate a FaceMask using the
     * unchanged DetectedFaceMasks.fromBoxes formula (design §2.4, §3.1).
     * Non-VERIFIED_FACES states always produce an all-zero mask while keeping their explicit status.
     */
    fun toFaceMask(width: Int, height: Int, shouldStop: () -> Boolean = { false }): FaceMask {
        val targetBoxes = if (status == FaceAnalysisStatus.VERIFIED_FACES) {
            FaceCoordinateMapping.toDetectedFaceBoxes(boxes, width, height)
        } else {
            emptyList()
        }
        return DetectedFaceMasks.fromBoxes(width, height, targetBoxes, shouldStop)
    }

    companion object {
        fun notRun(bindingKey: FaceAnalysisBindingKey) =
            FaceAnalysisResult(FaceAnalysisStatus.NOT_RUN, bindingKey, emptyList())

        fun notReady(bindingKey: FaceAnalysisBindingKey) =
            FaceAnalysisResult(FaceAnalysisStatus.NOT_READY, bindingKey, emptyList())

        fun failed(bindingKey: FaceAnalysisBindingKey) =
            FaceAnalysisResult(FaceAnalysisStatus.FAILED, bindingKey, emptyList())

        fun cancelled(bindingKey: FaceAnalysisBindingKey) =
            FaceAnalysisResult(FaceAnalysisStatus.CANCELLED, bindingKey, emptyList())
    }
}
