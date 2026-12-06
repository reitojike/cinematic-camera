package dev.cinematic.p0.rawcapture

/** Synthetic policy identities only. This file cannot register a production renderer. */
internal val syntheticOriginalDeclaration = OriginalRenderDeclaration(
    RenderPolicyVersion("synthetic-input", 1), RenderPolicyVersion("synthetic-raster", 1),
    RenderPolicyVersion("synthetic-detector", 1), RenderPolicyVersion("synthetic-metering", 1), -4.0, 4.0)

/** Evidence bound to one attempt of one fixed request, as the retained COMPLETE_ORIGINAL publication record stores it. */
internal fun syntheticObservation(request: RenderedJpegRequest, renderer: String, attemptId: String,
    declaration: OriginalRenderDeclaration = syntheticOriginalDeclaration): OriginalRenderObservation =
    OriginalRenderObservation(OriginalAttemptBinding(request.captureId, request.generation, attemptId, request.source.fingerprint,
        OriginalAttemptBinding.recipeHash(request.recipe), renderer), declaration.inputPolicy, declaration.geometryPolicy,
        RenderPolicyVersion("synthetic-profile", 1), AutoInputProfile.SUPPORTED, declaration.faceDetector, declaration.meteringPolicy, 0.0,
        OriginalRasterGeometry(request.output.width, request.output.height, 1, request.output.width, request.output.height, true))

/** Publication-journal fixture only. No automatic producer of this completion kind remains. */
internal fun syntheticOriginalCompletion(request: RenderedJpegRequest, renderer: String, attemptId: String,
    outputFingerprint: OriginalFingerprint, declaration: OriginalRenderDeclaration = syntheticOriginalDeclaration) =
    CompletedRender(request, renderer, RenderedResultKind.COMPLETE_ORIGINAL, RenderedFaceState.VERIFIED_NONE,
        RenderedExposureState.SUPPORTED,
        OriginalRenderCompletion(declaration, syntheticObservation(request, renderer, attemptId, declaration), outputFingerprint))
