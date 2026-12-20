package dev.cinematic.p0.photoroll

import dev.cinematic.p0.photoedit.PhotoEditValues
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.OriginalGrant
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Previous/next in develop: loaded DNGs only, never at the ends, and never while the photo must stay. */
class DevelopPhotoStepTest {
    private val zone = ZoneId.of("UTC")
    private val base = 1_796_000_000L
    private fun item(id: Int, kind: CameraRollKind, added: Long = base - id) =
        PhotoRollItem("content://test/${kind.name.lowercase()}/$id", "ITEM_$id", kind, addedSeconds = added)

    // Newest first, as the camera roll lists: photos, videos and other RAW sit between the DNGs.
    private val items = listOf(
        item(0, CameraRollKind.PHOTO),
        item(1, CameraRollKind.DNG),
        item(2, CameraRollKind.VIDEO),
        item(3, CameraRollKind.RAW),
        item(4, CameraRollKind.DNG),
        item(5, CameraRollKind.PHOTO),
        item(6, CameraRollKind.DNG),
        item(7, CameraRollKind.VIDEO),
    )
    private val first = items[1].uri
    private val middle = items[4].uri
    private val last = items[6].uri

    @Test fun stepsSkipPhotosVideosAndOtherRaw() {
        assertEquals(DevelopStepTargets(first, last), developStepTargets(items, middle, fromRoll = true, zone = zone))
    }

    @Test fun endsHaveNoTargetInTheirDirection() {
        assertEquals(DevelopStepTargets(null, middle), developStepTargets(items, first, fromRoll = true, zone = zone))
        assertEquals(DevelopStepTargets(middle, null), developStepTargets(items, last, fromRoll = true, zone = zone))
        val single = listOf(item(0, CameraRollKind.PHOTO), item(1, CameraRollKind.DNG))
        assertEquals(DevelopStepTargets.None, developStepTargets(single, single[1].uri, fromRoll = true, zone = zone))
    }

    @Test fun filesImportAndMissingListingGiveNoTargets() {
        // Files or import: even when the same DNG is listed.
        assertEquals(DevelopStepTargets.None, developStepTargets(items, middle, fromRoll = false, zone = zone))
        // Background (and folder, filter, permission changes) clear the listing while develop is shown.
        assertEquals(DevelopStepTargets.None, developStepTargets(emptyList(), middle, fromRoll = true, zone = zone))
        // A listing that no longer holds the photo.
        assertEquals(DevelopStepTargets.None, developStepTargets(items.filterNot { it.uri == middle }, middle, true, zone))
        assertEquals(DevelopStepTargets.None, developStepTargets(items, null, fromRoll = true, zone = zone))
    }

    @Test fun orderFollowsTheGridDateGroups() {
        // The grid puts each date's items under one header in first-seen order, so an item listed after another
        // date (here an undated DNG between two of the same day) is shown and stepped after its group.
        val dayA = item(10, CameraRollKind.DNG)
        val undated = item(11, CameraRollKind.DNG, added = 0)
        val dayB = item(12, CameraRollKind.DNG)
        val listed = listOf(dayA, undated, dayB)
        assertEquals(listOf(dayA, dayB, undated), cameraRollDateGroups(listed, zone).flatMap { it.items })
        assertEquals(DevelopStepTargets(null, dayB.uri), developStepTargets(listed, dayA.uri, fromRoll = true, zone = zone))
        assertEquals(DevelopStepTargets(dayB.uri, null), developStepTargets(listed, undated.uri, fromRoll = true, zone = zone))
    }

    @Test fun editingRecipeHoldSaveAcceptanceAndBackgroundBlockStepping() {
        assertTrue(developStepAllowed(foreground = true, editing = false, savingRecipe = false, saving = false))
        assertFalse(developStepAllowed(foreground = true, editing = true, savingRecipe = false, saving = false))
        assertFalse(developStepAllowed(foreground = true, editing = false, savingRecipe = true, saving = false))
        assertFalse(developStepAllowed(foreground = true, editing = false, savingRecipe = false, saving = true))
        assertFalse(developStepAllowed(foreground = false, editing = false, savingRecipe = false, saving = false))
    }

    @Test fun buttonsAreEnabledOnlyWithATargetAndAnAllowedState() {
        val both = DevelopStepTargets(first, last)
        assertEquals(DevelopStepUiState(true, true), developStepUiState(both, allowed = true))
        assertEquals(DevelopStepUiState(false, false), developStepUiState(both, allowed = false))
        assertEquals(DevelopStepUiState(false, true), developStepUiState(DevelopStepTargets(null, last), allowed = true))
        assertEquals(DevelopStepUiState(true, false), developStepUiState(DevelopStepTargets(first, null), allowed = true))
        assertEquals(DevelopStepUiState(false, false), developStepUiState(DevelopStepTargets.None, allowed = true))
    }

    private val original = SharedOriginalReference(
        uri = "content://example.test/dng/42",
        fingerprint = OriginalFingerprint(4096L, "b".repeat(64)),
        grant = OriginalGrant.USER_SELECTED,
    )

    private fun displayedEditor(values: PhotoEditValues = PhotoEditValues(.5, 0.0, 0.0)): DevelopStrengthEditor {
        val bound = checkNotNull(DevelopStrengthEditor.empty(values).bind(original))
        return bound.shown(bound.ticket, values)
    }

    @Test fun holderRechecksTheStateAtTheTap() {
        val holder = DevelopEditorStateHolder()
        holder.editor = displayedEditor()
        val stepped = mutableListOf<String>()

        holder.stepIfAllowed(true, middle) { stepped += it }
        assertEquals(listOf(middle), stepped)

        // An end (no target) and the background never step.
        holder.stepIfAllowed(true, null) { stepped += it }
        holder.stepIfAllowed(false, middle) { stepped += it }
        assertEquals(1, stepped.size)

        // Editing keeps the photo until the edit is applied or cancelled.
        holder.beginEdit()
        assertNotNull(holder.editor.session)
        assertFalse(holder.canStep(true))
        holder.stepIfAllowed(true, middle) { stepped += it }
        holder.cancelEdit(checkNotNull(holder.editor.session).inputToken)
        assertTrue(holder.canStep(true))

        // Holding the recipe and accepting a save keep the photo.
        holder.savingRecipe = true
        holder.stepIfAllowed(true, middle) { stepped += it }
        holder.savingRecipe = false
        holder.saving = true
        holder.stepIfAllowed(true, middle) { stepped += it }
        assertEquals(1, stepped.size)

        // A foreground export handed to its service no longer holds `saving`; switching is allowed, as from the list.
        holder.saving = false
        holder.exportPaused = true
        holder.stepIfAllowed(true, last) { stepped += it }
        assertEquals(listOf(middle, last), stepped)
    }
}
