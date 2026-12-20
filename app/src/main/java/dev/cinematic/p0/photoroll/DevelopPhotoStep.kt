package dev.cinematic.p0.photoroll

import androidx.compose.runtime.Immutable
import java.time.ZoneId

/**
 * Neighbouring DNGs of the photo shown in develop, within the camera roll pages already loaded.
 * "Previous" is the item before it in the list order (newer, toward the top) and "next" the item after it.
 * Photos, videos and other RAW files are skipped; nothing is loaded for stepping.
 */
@Immutable
internal data class DevelopStepTargets(val previous: String? = null, val next: String? = null) {
    companion object { val None = DevelopStepTargets() }
}

/**
 * Targets for [current] in the loaded [items]. Only a photo opened from the camera roll grid can step:
 * Files and import openings ([fromRoll] false), or a listing that no longer holds [current] (cleared by
 * background, folder, filter or permission changes) give no targets.
 */
internal fun developStepTargets(items: List<PhotoRollItem>, current: String?, fromRoll: Boolean,
    zone: ZoneId = ZoneId.systemDefault()): DevelopStepTargets {
    if (!fromRoll || current == null) return DevelopStepTargets.None
    // The order shown by the grid (date groups in turn), so stepping matches what the list shows.
    val dngs = cameraRollDateGroups(items, zone).flatMap { it.items }.filter { it.kind == CameraRollKind.DNG }
    val at = dngs.indexOfFirst { it.uri == current }
    if (at < 0) return DevelopStepTargets.None
    return DevelopStepTargets(dngs.getOrNull(at - 1)?.uri, dngs.getOrNull(at + 1)?.uri)
}

/**
 * Whether the develop screen may switch photos now. Editing, holding the adjustment recipe and accepting a save
 * keep the current photo; a foreground export already handed to its service and face re-detection do not block,
 * as when another DNG is chosen from the list (the switch discards the preview and re-detection of this photo).
 */
internal fun developStepAllowed(foreground: Boolean, editing: Boolean, savingRecipe: Boolean, saving: Boolean): Boolean =
    foreground && !editing && !savingRecipe && !saving

/** Header buttons; null target or a blocked state disables the button. */
@Immutable
internal data class DevelopStepUiState(val previousEnabled: Boolean = false, val nextEnabled: Boolean = false)

internal fun developStepUiState(targets: DevelopStepTargets, allowed: Boolean): DevelopStepUiState =
    DevelopStepUiState(allowed && targets.previous != null, allowed && targets.next != null)
