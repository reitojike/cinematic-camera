package dev.cinematic.p0.rawcapture

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** Public definition identifiers, not camera metadata, masks, file paths or success flags. */
internal data class RenderPolicyVersion(val id: String, val revision: Int) {
    init { require(id.matches(Regex("[A-Za-z0-9_.-]{1,64}")) && revision > 0) }
}

/** Frozen requirements. Registration, not this declaration, adopts an actual producer/policy. */
internal data class OriginalRenderDeclaration(
    val inputPolicy: RenderPolicyVersion,
    val geometryPolicy: RenderPolicyVersion,
    val faceDetector: RenderPolicyVersion,
    val meteringPolicy: RenderPolicyVersion,
    val minimumEv: Double,
    val maximumEv: Double,
) {
    init { require(minimumEv.isFinite() && maximumEv.isFinite() && minimumEv <= maximumEv) }
}

/**
 * Effective original raster before physical EXIF orientation, as defined by geometryPolicy.
 * sampledWidth/Height are the physically oriented input sample grid BEFORE any resize, not the
 * JPEG/header dimensions. fullCoverage acknowledges every original sample was processed. A
 * validated row/tile producer may report that grid without allocating a full RGB image.
 */
internal data class OriginalRasterGeometry(
    val sourceWidth: Int, val sourceHeight: Int, val sourceOrientation: Int,
    val sampledWidth: Int, val sampledHeight: Int, val fullCoverage: Boolean,
) {
    init {
        fun valid(w: Int, h: Int) = w in 1..32768 && h in 1..32768 && w.toLong() * h <= 100_000_000
        require(valid(sourceWidth, sourceHeight) && valid(sampledWidth, sampledHeight) && sourceOrientation in 1..8)
    }
    val orientedWidth get() = if (sourceOrientation >= 5) sourceHeight else sourceWidth
    val orientedHeight get() = if (sourceOrientation >= 5) sourceWidth else sourceHeight
    fun covers(output: JpegOutputDescription) = fullCoverage && sampledWidth == orientedWidth &&
        sampledHeight == orientedHeight && output.width == orientedWidth && output.height == orientedHeight
}

/**
 * Reads the declaration embedded in a retired capture-time develop intent so that receipt's framing
 * stays checked. The strict JPEG publication completion that also embedded evidence has been retired.
 */
internal object OriginalEvidenceCodec {
    fun writeDeclaration(out: DataOutputStream, value: OriginalRenderDeclaration?) {
        out.writeBoolean(value != null); value?.let { declaration(out, it) }
    }
    fun readDeclaration(input: DataInputStream) = if (flag(input)) declaration(input) else null

    private fun declaration(out: DataOutputStream, value: OriginalRenderDeclaration) {
        policy(out, value.inputPolicy); policy(out, value.geometryPolicy); policy(out, value.faceDetector); policy(out, value.meteringPolicy)
        out.writeDouble(value.minimumEv); out.writeDouble(value.maximumEv)
    }
    private fun declaration(input: DataInputStream) = OriginalRenderDeclaration(policy(input), policy(input), policy(input), policy(input),
        input.readDouble(), input.readDouble())
    private fun policy(out: DataOutputStream, value: RenderPolicyVersion) { out.writeUTF(value.id); out.writeInt(value.revision) }
    private fun policy(input: DataInputStream) = RenderPolicyVersion(text(input, 64), input.readInt())
    private fun flag(input: DataInputStream) = when (input.readUnsignedByte()) { 0 -> false; 1 -> true; else -> throw IOException("Invalid original evidence flag") }
    private fun text(input: DataInputStream, maxBytes: Int) = input.readUTF().also {
        if (it.toByteArray(Charsets.UTF_8).size !in 1..maxBytes) throw IOException("Invalid original evidence field length")
    }
}
