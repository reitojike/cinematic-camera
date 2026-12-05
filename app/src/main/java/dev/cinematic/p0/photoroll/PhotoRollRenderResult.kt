package dev.cinematic.p0.photoroll

import android.graphics.Bitmap
import android.net.Uri
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.OriginalGrant
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import dev.cinematic.p0.raw.PhotoAdjustments

/** A checked shared original. Open only with ContentResolver's read-only stream/FD APIs. */
internal data class PhotoRollOriginal(val uri: Uri, val fingerprint: OriginalFingerprint, val grant: OriginalGrant,
    /** In-memory preview hint only; deliberately excluded from reference and durable identity. */
    val previewObservation: PhotoRollSourceObservation? = null) {
    /** Selection origin only. This never grants or persists provider permissions. */
    val reference get() = SharedOriginalReference(uri.toString(), fingerprint, grant)
}

internal data class PhotoRollRenderRequest(
    val original: PhotoRollOriginal,
    val lookVersion: String = "stage-clear-v1",
    val strength: Double = 0.5,
    val adjustments: PhotoAdjustments = PhotoAdjustments(),
    val maxEdge: Int = 1024,
    val mode: PhotoRollPreviewMode = PhotoRollPreviewMode.STAGE_CLEAR,
    /** Null outside the integrated diagnostic; 1 is normal serial, 2 is candidate pixel workers. */
    val diagnosticWorkers: Int? = null,
    val explicitRetry: Boolean = false,
    /** An edit release must refresh exact decisions even if display pixels were retained. */
    val refreshDecisions: Boolean = false,
    /** Diagnostic serial admission keeps the permit until an abandoned queue future finishes. */
    val awaitCancelledOwner: Boolean = false,
    val onStage: (PhotoRollRenderStage) -> Unit = {},
)

internal sealed interface PhotoRollRenderResult {
    /** Display preview only, not a full-resolution JPEG or publication receipt.
     * Every result transfers fresh UI-owned Bitmap copies; no alias or reuse across render calls. */
    data class Preview(
        val bitmap: Bitmap,
        val mode: PhotoRollPreviewMode,
        /** Optional retained owner. Manual-trial publication uses a distinct explicit contract. */
        val jpegSave: PhotoRollJpegSaveOwner? = null,
        /** Independent display-owned pixels. Same source, orientation and dimensions as [bitmap]. */
        val comparisonBitmap: Bitmap? = null,
        /** Frozen strength of a checked private artifact, never the UI's current draft. */
        val trialStrength: Double? = null,
        val trialAdjustments: PhotoAdjustments? = null,
        /** Frozen strength of this saveable render, checked before editing or Save. */
        val appliedStrength: Double? = null,
        val appliedAdjustments: PhotoAdjustments? = null,
        /** What the same-size Before pixels represent; required for completed-render comparison. */
        val comparisonDescription: String? = null,
    ) : PhotoRollRenderResult {
        val comparisonLabel get() = comparisonBitmap?.let {
            comparisonDescription ?: if (mode == PhotoRollPreviewMode.PRIVATE_TRIAL)
                "RAWの基準表示（撮影時WB・暫定色、露出補正・ルックなし）" else null
        }
    }
    data class Unavailable(val reason: String) : PhotoRollRenderResult
}
