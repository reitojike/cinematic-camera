package dev.cinematic.p0.photoroll

import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.rawcapture.SharedOriginalReference

/** A checked selection, not authority to save, publish, or change the exact input. */
internal data class InitialPreviewIdentity(
    val source: SharedOriginalReference,
    val geometry: Original24PreflightGeometry,
    val canonicalRecipe: String,
) {
    init { require(canonicalRecipe.isNotBlank()) }
}

internal enum class InitialPreviewKind {
    SAVED_CACHE, SAVED_JPEG, HALF_GUIDE;
    val edited get() = this == SAVED_CACHE || this == SAVED_JPEG
}
