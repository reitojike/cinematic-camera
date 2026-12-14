package dev.cinematic.p0

/** One face from STATISTICS_FACES in sensor coordinates; [id] is present only in FULL detection mode. */
internal data class DetectedFace(val bounds: AeRectangle, val id: Int? = null)

/**
 * UI-facing face snapshot of the current preview (STILL only, face focus setting on).
 * Rectangles stay in the sensor coordinates of [basis] (active or pre-correction array);
 * [crop] is the capture crop of the same result. [observedAt] is the elapsedRealtime of the
 * result whose content last changed; unchanged results are not republished. [targetHeld] is true
 * while a selected target is missing from the latest result and only kept by the tracking hold.
 */
internal data class FaceDetectionState(
    val faces: List<DetectedFace>,
    val target: DetectedFace?,
    val userSelected: Boolean,
    val basis: AeRectangle?,
    val crop: AeRectangle?,
    val observedAt: Long,
    val epoch: Int,
    val targetHeld: Boolean = false,
) {
    /** Equal ignoring [observedAt]; the probe republishes only when this is false. */
    fun sameContentAs(other: FaceDetectionState?): Boolean =
        other != null && copy(observedAt = 0L) == other.copy(observedAt = 0L)
}

/**
 * Whether preview requests enable STATISTICS_FACE_DETECT_MODE.
 * Face AE (existing) keeps its own condition: AE regions are usable and exposure is automatic.
 * Face focus adds detection while the setting is on, in STILL, when AF or AE regions exist,
 * including manual exposure (faces are then never used as AE regions).
 */
internal object FaceDetectionPolicy {
    fun enabled(
        still: Boolean,
        faceFocus: Boolean,
        autoFocusAvailable: Boolean,
        aeRegionsAvailable: Boolean,
        autoMetering: Boolean,
    ): Boolean = still && (
        (aeRegionsAvailable && autoMetering) ||
            (faceFocus && (autoFocusAvailable || aeRegionsAvailable))
        )
}

/**
 * Chooses the face to focus on. The default is the face with the largest intersection with the
 * capture crop (the same criterion as [FaceAeMetering]). A user-selected face is tracked by
 * [DetectedFace.id] when it has one (FULL mode) and otherwise by the best IoU match (SIMPLE mode).
 * A selected face that is missing for [holdMs] is dropped and the default applies again.
 * Time is injected by the caller so tests are deterministic.
 */
internal class FaceFocusTarget(
    private val holdMs: Long = 1_000L,
    private val minimumIou: Double = 0.1,
) {
    data class Choice(val target: DetectedFace?, val userSelected: Boolean, val held: Boolean = false)

    private var selected: DetectedFace? = null
    private var selectedSeenAt = 0L
    private var basis: AeRectangle? = null
    private var latest: List<DetectedFace> = emptyList()

    val hasSelection get() = selected != null

    fun observe(now: Long, basis: AeRectangle?, bounds: AeRectangle?, faces: List<DetectedFace>): Choice {
        // A face selected in another basis (distortion correction switched) cannot be matched; drop it.
        if (this.basis != null && basis != this.basis) selected = null
        this.basis = basis
        val usableBounds = bounds?.takeIf { it.valid }
        val candidates = faces.filter { it.bounds.nonEmpty && (usableBounds == null || it.bounds.intersect(usableBounds) != null) }
        latest = candidates
        selected?.let { selection ->
            val match = match(selection, candidates)
            if (match != null) {
                selected = match
                selectedSeenAt = now
                return Choice(match, userSelected = true)
            }
            if (now - selectedSeenAt < holdMs) return Choice(selection, userSelected = true, held = true)
            selected = null
        }
        val largest = candidates.maxByOrNull { face ->
            usableBounds?.let { face.bounds.intersect(it)?.area } ?: face.bounds.area
        }
        return Choice(largest, userSelected = false)
    }

    /** Selects [face] (for example from a tapped frame); it is tracked from the next observation. */
    fun select(now: Long, face: DetectedFace): Boolean {
        if (!face.bounds.nonEmpty) return false
        selected = face
        selectedSeenAt = now
        return true
    }

    /** Selects the smallest latest face containing the sensor point, if any. */
    fun selectAt(now: Long, x: Int, y: Int): DetectedFace? {
        val face = latest.filter { x >= it.bounds.left && x < it.bounds.right && y >= it.bounds.top && y < it.bounds.bottom }
            .minByOrNull { it.bounds.area } ?: return null
        select(now, face)
        return face
    }

    fun clearSelection() { selected = null }

    fun reset() {
        selected = null
        basis = null
        latest = emptyList()
    }

    private fun match(selection: DetectedFace, candidates: List<DetectedFace>): DetectedFace? {
        selection.id?.let { id -> return candidates.firstOrNull { it.id == id } }
        return candidates.map { it to iou(selection.bounds, it.bounds) }
            .filter { it.second >= minimumIou }
            .maxByOrNull { it.second }?.first
    }

    companion object {
        private val AeRectangle.nonEmpty get() = width > 0 && height > 0

        fun iou(a: AeRectangle, b: AeRectangle): Double {
            val width = minOf(a.right, b.right) - maxOf(a.left, b.left)
            val height = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
            if (width <= 0 || height <= 0 || !a.nonEmpty || !b.nonEmpty) return 0.0
            val overlap = width.toLong() * height
            val union = a.area + b.area - overlap
            return if (union <= 0L) 0.0 else overlap.toDouble() / union
        }
    }
}
