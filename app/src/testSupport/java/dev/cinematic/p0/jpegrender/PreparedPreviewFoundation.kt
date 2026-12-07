package dev.cinematic.p0.jpegrender

import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.PhotoAdjustments
import dev.cinematic.p0.raw.FaceMask
import dev.cinematic.p0.raw.PreparedStageClearGlow
import dev.cinematic.p0.raw.StageClearLook
import dev.cinematic.p0.raw.StageClearProtections
import java.util.concurrent.CancellationException

/** The retained trial foundation: immutable R7 pixels, small Glow fields and checked metadata.
 * Never retains an as-shot image, ROI, face mask, decoder, stream, or an Android display owner. */
internal class PreparedPreviewFoundation(
    val base: LinearSrgbImage,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val physicallyOriented: Boolean,
    val externalEv: Double,
    val geometryVersion: String = GEOMETRY_VERSION,
    val adjustments: PhotoAdjustments = PhotoAdjustments(),
) {
    @Volatile private var previewFields: PreparedStageClearGlow? = null
    val pixelBytes: Long get() = base.width.toLong() * base.height * 3 * 4
    val previewFieldBytes: Long get() = previewFields?.retainedFieldBytes ?: 0

    fun renderTrial(faces: FaceMask, strength: Double, shouldStop: () -> Boolean): StageClearProtections.Result {
        fun checkpoint() { if (shouldStop()) throw CancellationException("Trial preview stopped") }
        checkpoint()
        if (base.width < 2 || base.height < 2) {
            return StageClearLook.renderFromBase(base, faces, strength).also { checkpoint() }
        }
        val fields = previewFields ?: synchronized(this) {
            previewFields ?: PreparedStageClearGlow.prepare(base, ::checkpoint).also { previewFields = it }
        }
        checkpoint()
        return fields.render(faces, strength, ::checkpoint).also { checkpoint() }
    }

    companion object {
        /** Bump whenever the native physical orientation/bounded scaling or R7 foundation changes. */
        const val GEOMETRY_VERSION = "physical-bounded-1024-r7-final-v2"
    }
}
