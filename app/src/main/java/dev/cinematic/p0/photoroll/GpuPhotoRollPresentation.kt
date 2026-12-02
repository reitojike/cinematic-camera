package dev.cinematic.p0.photoroll

import dev.cinematic.p0.photoedit.PhotoEditValues

/** Only an actual successful After presentation can confirm a committed recipe. */
internal fun gpuPresentedEditor(editor: DevelopStrengthEditor, presented: PhotoEditValues?, failed: Boolean): DevelopStrengthEditor =
    if (!failed && presented == editor.requestedValues) editor.shown(editor.ticket, editor.requestedValues)
    else editor.showingDraft()
