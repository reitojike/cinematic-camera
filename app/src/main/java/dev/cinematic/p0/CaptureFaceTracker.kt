package dev.cinematic.p0

import dev.cinematic.p0.face.CaptureFaceRecord
import dev.cinematic.p0.face.CaptureFaceSource
import dev.cinematic.p0.rawcapture.OriginalFingerprint

/**
 * Faces read from one capture result in sensor coordinates of [basis].
 * [observedAtMs] is the elapsedRealtime at which the app observed the result; [sensorTimestampNs]
 * is the result's SENSOR_TIMESTAMP (null when the result did not carry one or could not be read).
 */
internal data class CaptureFaceSample(
    val observedAtMs: Long,
    val sensorTimestampNs: Long?,
    val faces: List<DetectedFace>,
    val basis: AeRectangle?,
    val crop: AeRectangle?,
    val distortionMode: Int?,
)

/**
 * Pure correspondence between STILL_CAPTURE results and RAW capture tickets.
 *
 * CameraX's file-output callbacks (OnImageSavedCallback / OutputFileResults) expose no image
 * timestamp, so the ImageProxy time cannot be compared directly. The probe issues at most one RAW
 * capture at a time, so a ticket's STILL result is the STILL result observed between its issue and
 * the next issue (or its publication). A ticket is matched only when exactly one distinct
 * SENSOR_TIMESTAMP was observed in that window; with a realtime sensor clock the timestamp must also
 * lie inside the window. Missing, unreadable or ambiguous results produce no match (no record),
 * never a guess.
 */
internal object CaptureFaceMatching {
    const val PREVIEW_FRESHNESS_MS = 1_000L

    fun matchStill(
        issuedAtMs: Long,
        windowEndMs: Long,
        stills: List<CaptureFaceSample>,
        realtimeSensorClock: Boolean,
    ): CaptureFaceSample? {
        if (windowEndMs < issuedAtMs) return null
        val inWindow = stills.filter { it.observedAtMs in issuedAtMs..windowEndMs }
        if (inWindow.isEmpty() || inWindow.any { it.sensorTimestampNs == null }) return null
        val distinct = inWindow.distinctBy { it.sensorTimestampNs }
        val only = distinct.singleOrNull() ?: return null
        val timestamp = only.sensorTimestampNs ?: return null
        if (timestamp < 0) return null
        if (realtimeSensorClock) {
            // Exposure starts after the request is issued and before the result is observed.
            val earliest = issuedAtMs * NANOS_PER_MILLI
            val latest = windowEndMs * NANOS_PER_MILLI + (NANOS_PER_MILLI - 1)
            if (timestamp !in earliest..latest) return null
        }
        return only
    }

    /** A preview sample usable in place of a face-less STILL result: taken at or before issue and less than [freshnessMs] older. */
    fun freshPreview(issuedAtMs: Long, preview: CaptureFaceSample?, freshnessMs: Long = PREVIEW_FRESHNESS_MS): CaptureFaceSample? =
        preview?.takeIf {
            it.faces.isNotEmpty() && it.observedAtMs <= issuedAtMs && issuedAtMs - it.observedAtMs < freshnessMs
        }

    fun resolve(
        original: OriginalFingerprint,
        issuedAtMs: Long,
        windowEndMs: Long,
        stills: List<CaptureFaceSample>,
        realtimeSensorClock: Boolean,
        preview: CaptureFaceSample?,
        freshnessMs: Long = PREVIEW_FRESHNESS_MS,
    ): CaptureFaceRecord? {
        val still = matchStill(issuedAtMs, windowEndMs, stills, realtimeSensorClock) ?: return null
        val captureTimestamp = still.sensorTimestampNs ?: return null
        val faces = still.faces.take(CaptureFaceRecord.MAX_FACES)
        if (faces.isNotEmpty()) {
            return CaptureFaceRecord(original, CaptureFaceSource.STILL_CAPTURE, faces, still.basis, still.crop,
                still.distortionMode, captureTimestamp, captureTimestamp)
        }
        val fallback = freshPreview(issuedAtMs, preview, freshnessMs) ?: return null
        return CaptureFaceRecord(original, CaptureFaceSource.PREVIEW_FALLBACK, fallback.faces.take(CaptureFaceRecord.MAX_FACES),
            fallback.basis, fallback.crop, fallback.distortionMode, captureTimestamp, fallback.sensorTimestampNs)
    }

    private const val NANOS_PER_MILLI = 1_000_000L
}

/**
 * Main-thread bookkeeping of issued RAW tickets and observed STILL results. Bounded: at most
 * [maxPending] tickets and [maxStills] results are retained. Dropping a result that could belong to a
 * pending ticket makes that ticket unresolvable, so trimming never turns an ambiguous window into a match.
 */
internal class CaptureFaceTracker(
    private val maxPending: Int = 4,
    private val maxStills: Int = 16,
    private val freshnessMs: Long = CaptureFaceMatching.PREVIEW_FRESHNESS_MS,
) {
    private class Pending(
        val token: String,
        val issuedAtMs: Long,
        val realtimeSensorClock: Boolean,
        val preview: CaptureFaceSample?,
    ) {
        var windowEndMs: Long? = null
        var lost = false
    }

    private val pending = ArrayDeque<Pending>()
    private val stills = ArrayDeque<CaptureFaceSample>()

    /** Records that the RAW request of [token] is being issued now; closes the previous ticket's window. */
    fun issued(token: String, atMs: Long, realtimeSensorClock: Boolean, preview: CaptureFaceSample?) {
        pending.lastOrNull()?.let { if (it.windowEndMs == null) it.windowEndMs = atMs }
        pending.removeAll { it.token == token }
        pending.addLast(Pending(token, atMs, realtimeSensorClock, preview))
        while (pending.size > maxPending) pending.removeFirst()
        prune()
    }

    /** Records one observed STILL_CAPTURE result; ignored while no ticket is pending. */
    fun still(sample: CaptureFaceSample) {
        if (pending.isEmpty()) return
        stills.addLast(sample)
        while (stills.size > maxStills) {
            val dropped = stills.removeFirst()
            pending.forEach { if (dropped.observedAtMs >= it.issuedAtMs) it.lost = true }
        }
    }

    /** Resolves and forgets [token]'s ticket once its DNG is published; null when no record should be written. */
    fun resolve(token: String, nowMs: Long, original: OriginalFingerprint): CaptureFaceRecord? {
        val ticket = pending.firstOrNull { it.token == token } ?: return null
        pending.remove(ticket)
        val record = if (ticket.lost) null else CaptureFaceMatching.resolve(original, ticket.issuedAtMs,
            ticket.windowEndMs ?: nowMs, stills.toList(), ticket.realtimeSensorClock, ticket.preview, freshnessMs)
        prune()
        return record
    }

    val pendingCount get() = pending.size

    private fun prune() {
        val oldest = pending.minOfOrNull { it.issuedAtMs }
        if (oldest == null) stills.clear() else stills.removeAll { it.observedAtMs < oldest }
    }
}
