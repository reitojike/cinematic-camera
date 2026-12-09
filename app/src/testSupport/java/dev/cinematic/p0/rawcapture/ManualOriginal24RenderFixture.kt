package dev.cinematic.p0.rawcapture

import dev.cinematic.p0.face.BaseEvSource
import dev.cinematic.p0.face.FaceExposureEvidence

internal fun manualOriginal24RenderFixture(
    request: RenderedJpegRequest,
    geometry: OriginalRasterGeometry,
    fingerprint: OriginalFingerprint,
    strength: Double = .5,
): ManualOriginal24Render {
    val adjustments = ManualOriginal24Render.adjustmentsFromRecipe(request.recipe, strength)
    val evidence = FaceExposureEvidence(
        RenderedFaceState.VERIFIED_NONE, BaseEvSource.CENTRAL_P97, -.25, adjustments.exposureEv, 0.0,
    )
    return ManualOriginal24Render(
        request, geometry, fingerprint, strength, evidence.baseEv + evidence.manualEv, adjustments, evidence,
    )
}
