package dev.cinematic.p0.photoroll

/** Only an editor that explicitly closed its accepted preview may continue its retained save. */
internal fun gpuSaveCanContinueWithoutPreview(phase: PhotoRollSavePhase?) = phase in setOf(
    PhotoRollSavePhase.GPU_FAILED, PhotoRollSavePhase.CANCELLED, PhotoRollSavePhase.PUBLISHED, PhotoRollSavePhase.UNCONFIRMED)

/**
 * A running face re-detection may replace the stored face analysis after a save has captured the old one,
 * so a save that renders a JPEG may not start until the run is finished or cancelled.
 * Opening an already published JPEG renders nothing and stays available.
 */
internal fun gpuSaveBlockedByFaceRedetect(redetecting: Boolean, phase: PhotoRollSavePhase?) =
    redetecting && phase != PhotoRollSavePhase.PUBLISHED

/** Never reopen GPU input while a save is active or its owners/publication remain unconfirmed. */
internal fun gpuSaveCanResumePreview(phase: PhotoRollSavePhase?, exportPaused: Boolean) = exportPaused && phase in setOf(
    PhotoRollSavePhase.READY, PhotoRollSavePhase.PUBLISHED, PhotoRollSavePhase.CANCELLED)

/** A recreated editor may recover its handle, but may not display over an unresolved save. */
internal fun gpuSaveMustPauseLoadedPreview(phase: PhotoRollSavePhase) = phase !in setOf(
    PhotoRollSavePhase.READY, PhotoRollSavePhase.PUBLISHED, PhotoRollSavePhase.CANCELLED)
