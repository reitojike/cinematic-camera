package dev.cinematic.p0.photoroll

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.cinematic.p0.CaptureChromeTone
import dev.cinematic.p0.CaptureDesign
import dev.cinematic.p0.FaceFrameBox
import dev.cinematic.p0.MessageAction
import dev.cinematic.p0.MessageControl
import dev.cinematic.p0.face.CaptureFaceAnalysis
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.face.FaceAnalysisStatus
import dev.cinematic.p0.face.NormalizedFaceBox
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/** Face frames for the develop image, in normalized coordinates of the presented (oriented) image. */
internal data class DevelopFaceFrames(val boxes: List<NormalizedFaceBox>, val imageWidth: Int, val imageHeight: Int)

/**
 * Same mapping as `display/present.frag` with rotation 0: `imageSize × min(surfaceW/imageW, visibleH/imageH)
 * × zoom`, centred in the visible region plus the zoom pan. Frames are display elements and are never rotated.
 */
internal object DevelopFaceFrameMapping {
    fun boxes(frames: DevelopFaceFrames, surfaceWidth: Float, visibleHeight: Float,
        zoom: DevelopPreviewZoom = DevelopPreviewZoom.Identity): List<FaceFrameBox> {
        val imageW = frames.imageWidth.toFloat()
        val imageH = frames.imageHeight.toFloat()
        if (!(imageW > 0f && imageH > 0f && surfaceWidth > 0f && visibleHeight > 0f)) return emptyList()
        if (!(surfaceWidth.isFinite() && visibleHeight.isFinite())) return emptyList()
        val fitted = developFittedSize(IntSize(frames.imageWidth, frames.imageHeight), surfaceWidth, visibleHeight)
        val zoomedW = fitted.width * zoom.scale
        val zoomedH = fitted.height * zoom.scale
        val originX = (surfaceWidth - zoomedW) * .5f + zoom.panX
        val originY = (visibleHeight - zoomedH) * .5f + zoom.panY
        // Normalized boxes may extend outside the image; magnified ones may leave the visible region.
        // Only the part on the image and inside the visible region is drawn.
        val minX = maxOf(originX, 0f); val maxX = minOf(originX + zoomedW, surfaceWidth)
        val minY = maxOf(originY, 0f); val maxY = minOf(originY + zoomedH, visibleHeight)
        if (!(minX < maxX && minY < maxY)) return emptyList()
        return frames.boxes.mapNotNull { box ->
            val l = (originX + box.u0 * zoomedW).coerceIn(minX, maxX)
            val t = (originY + box.v0 * zoomedH).coerceIn(minY, maxY)
            val r = (originX + box.u1 * zoomedW).coerceIn(minX, maxX)
            val b = (originY + box.v1 * zoomedH).coerceIn(minY, maxY)
            if (l < r && t < b) FaceFrameBox(l, t, r, b, selected = true) else null
        }
    }
}

/** Frames follow the capture "顔フォーカス" setting; there is no develop-only switch. */
internal fun developFaceFrames(faceFocus: Boolean, faces: FaceAnalysisResult?, imageWidth: Int, imageHeight: Int): DevelopFaceFrames? {
    if (!faceFocus || faces == null || faces.status != FaceAnalysisStatus.VERIFIED_FACES) return null
    if (imageWidth <= 0 || imageHeight <= 0) return null
    return DevelopFaceFrames(faces.boxes, imageWidth, imageHeight)
}

/** Whether the shown faces came from the adopted capture-time record (it outranks ML Kit at open and save). */
internal fun FaceAnalysisResult.isCaptureRecord(): Boolean = bindingKey.detectorId == CaptureFaceAnalysis.DETECTOR_ID

/**
 * The re-detect action is offered only with the face focus setting on and only for ML Kit results:
 * an adopted capture-time record is re-evaluated first on open and save, so an ML Kit re-run could not
 * change what is saved. Null means the action is not shown.
 */
internal fun developFaceRedetectControl(faceFocus: Boolean, faces: FaceAnalysisResult?, enabled: Boolean): MessageControl? {
    if (!faceFocus || faces == null || faces.isCaptureRecord()) return null
    return MessageControl(MessageAction.REDETECT_FACES, "顔を検出し直す", enabled)
}

internal enum class FaceRedetectOutcome { REPLACED_FACES, REPLACED_NONE, CANCELLED, FAILED }

/**
 * One explicit re-detection at a time. A cancelled or superseded run can never replace the frames,
 * even if its result arrives later. Unverified results keep the previous frames.
 */
internal data class DevelopFaceRedetection(
    val faces: FaceAnalysisResult? = null,
    val running: Long? = null,
    val lastRun: Long = 0,
) {
    /** Null while a run is active. */
    fun begin(): DevelopFaceRedetection? = if (running != null) null else copy(running = lastRun + 1, lastRun = lastRun + 1)

    fun cancel(): DevelopFaceRedetection = copy(running = null)

    /** Null when [run] is no longer the active run (cancelled or replaced): the result is discarded. */
    fun finish(run: Long, result: FaceAnalysisResult?, cancelled: Boolean): Pair<DevelopFaceRedetection, FaceRedetectOutcome>? {
        if (running != run) return null
        val idle = copy(running = null)
        return when {
            cancelled || result?.status == FaceAnalysisStatus.CANCELLED -> idle to FaceRedetectOutcome.CANCELLED
            result == null || !result.isVerified -> idle to FaceRedetectOutcome.FAILED
            result.status == FaceAnalysisStatus.VERIFIED_FACES -> idle.copy(faces = result) to FaceRedetectOutcome.REPLACED_FACES
            else -> idle.copy(faces = result) to FaceRedetectOutcome.REPLACED_NONE
        }
    }
}

/**
 * Cancel and the persisted replacement of one re-detection are decided once: whichever claims first wins.
 * A cancel that wins prevents the write even while it waits in the persistence queue; a cancel that
 * loses must not report "kept the previous frames", because the stored result was already replaced.
 */
internal class FaceRedetectCommit(private val onCancel: () -> Unit = {}) {
    private val state = AtomicInteger(OPEN)

    /** True when the run is cancelled (now or before); false when its replacement was already committed. */
    fun cancel(): Boolean {
        if (state.compareAndSet(OPEN, CANCELLED)) { onCancel(); return true }
        return state.get() == CANCELLED
    }

    /** Called on the writer right before writing; false when the run was cancelled first. */
    fun claimWrite(): Boolean = state.compareAndSet(OPEN, COMMITTED)

    private companion object { const val OPEN = 0; const val CANCELLED = 1; const val COMMITTED = 2 }
}

/** Uses the existing operation notice: FAILURE is a banner, the rest are toasts. */
internal fun developFaceRedetectNotice(outcome: FaceRedetectOutcome): Pair<String, CaptureChromeTone> = when (outcome) {
    FaceRedetectOutcome.REPLACED_FACES -> "顔を検出し直しました。" to CaptureChromeTone.ACCEPTED
    FaceRedetectOutcome.REPLACED_NONE -> "顔を検出し直しました。顔は見つかりませんでした。" to CaptureChromeTone.ACCEPTED
    FaceRedetectOutcome.CANCELLED -> "顔の検出し直しを取り消しました。枠は前のままです。" to CaptureChromeTone.NORMAL
    FaceRedetectOutcome.FAILED -> "顔を検出し直せませんでした。枠は前のままです。" to CaptureChromeTone.FAILURE
}

internal const val DevelopFaceFrameDescription = "検出した顔の枠"

/** Display-only frames over the visible image region; drawn in portrait coordinates and never rotated. */
@Composable
internal fun BoxScope.DevelopFaceFrameOverlay(frames: DevelopFaceFrames, surfaceWidthPx: Int, visibleHeightPx: Int,
    zoom: DevelopPreviewZoom = DevelopPreviewZoom.Identity) {
    val density = LocalDensity.current
    DevelopFaceFrameMapping.boxes(frames, surfaceWidthPx.toFloat(), visibleHeightPx.toFloat(), zoom).forEach { box ->
        val width = with(density) { (box.right - box.left).toDp() }
        val height = with(density) { (box.bottom - box.top).toDp() }
        Box(Modifier.offset { IntOffset(box.left.roundToInt(), box.top.roundToInt()) }
            .requiredSize(width, height)
            .border(1.5.dp, CaptureDesign.Text)
            .semantics { contentDescription = DevelopFaceFrameDescription })
    }
}
