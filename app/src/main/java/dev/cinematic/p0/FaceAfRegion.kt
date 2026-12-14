package dev.cinematic.p0

/** Inputs that decide whether the focus target face may be sent as CONTROL_AF_REGIONS. */
internal data class FaceAfConditions(
    val still: Boolean,
    val faceFocus: Boolean,
    /** CONTROL_MAX_REGIONS_AF; 0 means the camera cannot take AF regions. */
    val maxRegionsAf: Int,
    val autoFocusAvailable: Boolean,
    val manualFocus: Boolean,
    /** A CameraX FocusMeteringAction with AF is (or is about to be) active; its regions must not compete. */
    val tapFocusActive: Boolean,
)

/**
 * Face AF policy: continuous AF (the camera's CONTINUOUS_PICTURE mode stays) on the focus target face.
 * No face AF region is sent with the setting off, outside STILL (CINE), without AF or AF regions,
 * in manual focus, during tap focus, or without a target face. Exposure mode does not matter.
 */
internal object FaceAfPolicy {
    /** Whether face AF can run apart from tap focus; a tapped face frame is selected only then. */
    fun usable(c: FaceAfConditions): Boolean =
        c.still && c.faceFocus && c.maxRegionsAf > 0 && c.autoFocusAvailable && !c.manualFocus

    fun allowed(c: FaceAfConditions): Boolean = usable(c) && !c.tapFocusActive

    /** The AF region for [target] clipped to [bounds] (capture crop or basis array), or null when none should be sent. */
    fun region(c: FaceAfConditions, target: AeRectangle?, bounds: AeRectangle?): AeRectangle? {
        if (!allowed(c) || target == null) return null
        val usableBounds = bounds?.takeIf { it.valid } ?: return target.takeIf { it.valid }
        return target.intersect(usableBounds)
    }

    /** A preview tap selects a face only when face AF is usable and a face contains the point; otherwise it is a tap focus. */
    fun tapSelectsFace(c: FaceAfConditions, faceHit: Boolean): Boolean = usable(c) && faceHit
}

/**
 * Holds and throttles the submitted face AF region with the same pacing as [FaceAeMetering]:
 * at most one update per [minIntervalMs], only when the region changes noticeably, and a face
 * that briefly disappears keeps its region for [holdMs] so detection flicker does not move AF.
 */
internal class FaceAfRegion(
    val maxRegions: Int,
    private val holdMs: Long = 1_000L,
    private val minIntervalMs: Long = 300L,
) {
    data class Update(val region: AeRectangle?)

    private var lastFace: AeRectangle? = null
    private var lastFaceAt = 0L
    private var lastUpdateAt: Long? = null
    var submitted: AeRectangle? = null
        private set

    /**
     * The region to keep sending: [wanted] when present, else the last face within [holdMs]; null when not allowed.
     * A [held] wanted region (a selected face missing from the result) does not restart the hold, so the
     * region is cleared [holdMs] after the face was last actually detected, not after the tracking hold ends.
     */
    fun observe(now: Long, allowed: Boolean, wanted: AeRectangle?, held: Boolean = false): AeRectangle? {
        if (!allowed) {
            forget()
            return null
        }
        if (wanted != null && !held) {
            lastFace = wanted
            lastFaceAt = now
            return wanted
        }
        if (wanted != null) lastFace = wanted
        return lastFace?.takeIf { now - lastFaceAt < holdMs }
    }

    fun shouldSubmit(now: Long, region: AeRectangle?): Boolean {
        if (lastUpdateAt?.let { now - it < minIntervalMs } == true) return false
        val previous = submitted ?: return region != null
        return region == null || region.differsFrom(previous)
    }

    /** One step of observe and throttle; null when nothing needs to be sent. */
    fun update(now: Long, allowed: Boolean, wanted: AeRectangle?, held: Boolean = false): Update? {
        val region = observe(now, allowed, wanted, held)
        return if (shouldSubmit(now, region)) Update(region) else null
    }

    fun submitted(now: Long, region: AeRectangle?) {
        lastUpdateAt = now
        submitted = region
    }

    fun forget() {
        lastFace = null
    }
}
