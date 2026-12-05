package dev.cinematic.p0

import kotlin.math.abs

internal data class AeRectangle(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    val valid get() = left >= 0 && top >= 0 && width > 0 && height > 0
    val area get() = width.toLong() * height

    fun intersect(bounds: AeRectangle) = AeRectangle(
        maxOf(left, bounds.left), maxOf(top, bounds.top),
        minOf(right, bounds.right), minOf(bottom, bounds.bottom),
    ).takeIf { it.valid }

    fun center(): AeRectangle {
        val w = (width / 2).coerceAtLeast(1)
        val h = (height / 2).coerceAtLeast(1)
        val x = left + (width - w) / 2
        val y = top + (height - h) / 2
        return AeRectangle(x, y, x + w, y + h)
    }

    fun differsFrom(other: AeRectangle): Boolean {
        val xTolerance = (minOf(width, other.width) / 20).coerceAtLeast(1)
        val yTolerance = (minOf(height, other.height) / 20).coerceAtLeast(1)
        return abs(left - other.left) >= xTolerance || abs(right - other.right) >= xTolerance ||
            abs(top - other.top) >= yTolerance || abs(bottom - other.bottom) >= yTolerance
    }
}

internal class FaceAeMetering(
    val maxRegions: Int,
    private val active: AeRectangle?,
    private val preCorrection: AeRectangle?,
    private val distortionSupported: Boolean,
) {
    data class Region(val rectangle: AeRectangle, val face: Boolean)

    private var lastFaceAt = 0L
    private var lastFace: AeRectangle? = null
    private var lastDistortionOff: Boolean? = null
    private var lastUpdateAt: Long? = null
    var submitted: Region? = null
        private set

    fun basis(distortionOff: Boolean?): AeRectangle? =
        if (distortionSupported && distortionOff == true) preCorrection ?: active else active

    fun observe(now: Long, distortionOff: Boolean?, crop: AeRectangle?, faces: List<AeRectangle>): Region? {
        if (maxRegions < 1) return null
        val bounds = crop?.takeIf { it.valid } ?: basis(distortionOff)?.takeIf { it.valid } ?: return null
        if (lastDistortionOff != distortionOff) forgetFace()
        lastDistortionOff = distortionOff
        val face = faces.asSequence().mapNotNull { it.intersect(bounds) }.maxByOrNull { it.area }
        if (face != null) {
            lastFace = face
            lastFaceAt = now
        }
        val fresh = lastFace?.takeIf { now - lastFaceAt < 1_000 }?.intersect(bounds)
        return Region(fresh ?: bounds.center(), face = fresh != null)
    }

    fun shouldSubmit(now: Long, region: Region): Boolean {
        if (lastUpdateAt?.let { now - it < 300 } == true) return false
        val previous = submitted ?: return true
        return region.face != previous.face || region.rectangle.differsFrom(previous.rectangle)
    }

    fun submitted(now: Long, region: Region?) {
        lastUpdateAt = now
        submitted = region
    }

    fun forgetFace() {
        lastFace = null
    }
}
