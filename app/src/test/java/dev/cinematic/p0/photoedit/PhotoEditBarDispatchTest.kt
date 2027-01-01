package dev.cinematic.p0.photoedit

import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.OriginalGrant
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import org.junit.Assert.*
import org.junit.Test

class PhotoEditBarDispatchTest {
    private val scale = PhotoEditScale(0.0, 1.0, .1) // Fixture policy only.

    private inner class Driver {
        var draft = .5
        val key = Any()
        val notified = mutableListOf<Double>()
        fun gesture(x: Float = 50f) = PhotoEditBarGesture(scale, draft, x, 24f, 0f, 100f, 5f, 8f)
        fun send(input: PhotoEditBarInput?) = dispatchPhotoEditBarInput(scale, key, key, true, { draft }, input) {
            draft = it
            notified += it
        }
        fun pointer(gesture: PhotoEditBarGesture, x: Float, pressed: Boolean = true) =
            gesture.update(x, 24f, pressed, true).also { send(it.input) }
    }

    @Test fun dragOutAndBackBeforeRecompositionRestoresTheActualOwnerValue() {
        val owner = Driver()
        val displayedValue = owner.draft // Never recomposed throughout these inputs.
        val gesture = owner.gesture()
        owner.pointer(gesture, 60f)
        owner.pointer(gesture, 50f)
        owner.pointer(gesture, 50f, false)
        assertEquals(listOf(.4, .5), owner.notified)
        assertEquals(displayedValue, owner.draft, 0.0)
    }

    @Test fun consecutiveFineAdjustmentsUseTheOwnersLatestValueBeforeRecomposition() {
        val owner = Driver()
        for (direction in listOf(1, 1, -1, -1)) owner.send(PhotoEditBarInput.Step(direction))
        assertEquals(listOf(.6, .7, .6, .5), owner.notified)
        assertEquals(.5, owner.draft, 1e-12)
    }

    @Test fun consecutiveBarTapsAndAConcurrentStepReadTheActualOwnerWithoutRecomposition() {
        val owner = Driver()
        for (expected in listOf(.6, .7)) {
            owner.pointer(owner.gesture(95f), 95f, false)
            assertEquals(expected, owner.draft, 1e-12)
        }
        val heldTap = owner.gesture(95f)
        assertTrue(owner.send(PhotoEditBarInput.Step(1)))
        owner.pointer(heldTap, 95f, false)
        assertEquals(.9, owner.draft, 1e-12)
    }

    @Test fun fingerUpPreservesOtherInputAndAppliesOnlyItsRemainingNonzeroMotion() {
        for (other in listOf(PhotoEditBarInput.Step(1), PhotoEditBarInput.SetValue(.2))) {
            for (upX in listOf(60f, 65f)) {
                val owner = Driver()
                val gesture = owner.gesture()
                owner.pointer(gesture, 60f)
                assertTrue(owner.send(other))
                val accepted = owner.draft
                val count = owner.notified.size
                val update = owner.pointer(gesture, upX, false)
                assertEquals(accepted - (upX - 60f) / 100.0, owner.draft, 1e-12)
                if (upX == 60f) {
                    assertNull(update.input)
                    assertEquals(count, owner.notified.size)
                }
            }
        }
    }

    @Test fun bothDragDirectionsApplyOnlyTheirNewMotionToTheUpdatedOwner() {
        for (other in listOf(PhotoEditBarInput.Step(1), PhotoEditBarInput.SetValue(.2))) {
            val owner = Driver()
            val gesture = owner.gesture()
            owner.pointer(gesture, 60f)
            owner.send(other)
            val accepted = owner.draft
            owner.pointer(gesture, 65f)
            assertEquals(accepted - .05, owner.draft, 1e-12)
            owner.pointer(gesture, 55f)
            assertEquals(accepted + .05, owner.draft, 1e-12)
            owner.pointer(gesture, 55f, false)
            assertEquals(accepted + .05, owner.draft, 1e-12)
        }
        val owner = Driver()
        val gesture = owner.gesture()
        owner.pointer(gesture, -150f)
        owner.send(PhotoEditBarInput.Step(-1))
        assertEquals(.9, owner.draft, 1e-12)
        owner.pointer(gesture, -150f)
        assertEquals(.9, owner.draft, 1e-12)
        owner.pointer(gesture, -145f)
        assertEquals(.85, owner.draft, 1e-12)
    }

    @Test fun inputAfterDownButBeforeFirstDragIsPreservedAndPointerCancelDoesNotRollItBack() {
        val owner = Driver()
        val gesture = owner.gesture()
        owner.send(PhotoEditBarInput.Step(1))
        owner.pointer(gesture, 60f)
        assertEquals(.5, owner.draft, 1e-12)
        assertNull(gesture.update(70f, 24f, true, false).input)
        owner.pointer(gesture, 70f, false)
        assertEquals(.5, owner.draft, 1e-12)
    }

    @Test fun staleDisabledOrInvalidInputCannotReadOrMutateAnotherOwner() {
        val key = Any()
        val noRead = { fail("Invalid authority must not read the current draft"); 0.0 }
        val noWrite: (Double) -> Unit = { fail("Refused input must not mutate the owner") }
        for (input in listOf(PhotoEditBarInput.SetValue(.6), PhotoEditBarInput.Step(1), PhotoEditBarInput.RelativeDrag(.1))) {
            assertFalse(dispatchPhotoEditBarInput(scale, key, Any(), true, noRead, input, noWrite))
            assertFalse(dispatchPhotoEditBarInput(scale, key, key, false, noRead, input, noWrite))
            assertFalse(dispatchPhotoEditBarInput(scale, key, key, true, { Double.NaN }, input, noWrite))
        }
        for (input in listOf(null, PhotoEditBarInput.SetValue(Double.NaN), PhotoEditBarInput.SetValue(1.1),
            PhotoEditBarInput.Step(0), PhotoEditBarInput.Step(2), PhotoEditBarInput.RelativeDrag(Double.POSITIVE_INFINITY),
            PhotoEditBarInput.RelativeDrag(0.0)))
            assertFalse(dispatchPhotoEditBarInput(scale, key, key, true, noRead, input, noWrite))
        assertFalse(dispatchPhotoEditBarInput(scale, key, key, true, { .6 }, PhotoEditBarInput.SetValue(.6), noWrite))
    }

    @Test fun capturedTokenCannotWriteAnOldSessionSnapshotBackAfterResetCancelOrPhotoChange() {
        val source = SharedOriginalReference("content://example.test/images/1", OriginalFingerprint(12, "a".repeat(64)), OriginalGrant.USER_SELECTED)
        val scales = PhotoEditScales(.1, PhotoEditScale(-1.0, 1.0, .1), PhotoEditScale(-1.0, 1.0, .1))
        val values = PhotoEditValues(.5, 0.0, 0.0)
        val original = PhotoEditSession.open(source, scales, values, values)
        val capturedToken = original.inputToken
        for (replacement in listOf(original.reset(capturedToken), original.cancel(capturedToken),
            PhotoEditSession.open(source.copy(uri = "content://example.test/images/2"), scales, values, values))) {
            var owner = replacement
            for (input in listOf(PhotoEditBarInput.SetValue(.8), PhotoEditBarInput.Step(1), PhotoEditBarInput.RelativeDrag(.1))) {
                // Composition has not updated the key yet. The callback must still use the current Session.
                dispatchPhotoEditBarInput(scale, capturedToken, capturedToken, true, { owner.draft.strength }, input) {
                    owner = owner.change(capturedToken, PhotoEditParameter.STRENGTH, it)
                }
                assertSame(replacement, owner)
            }
        }
    }

    @Test fun developMajorGridIndicesCurrentIndexFlingBoundsAndRangeCoverAllThreeParameters() {
        val strength = PhotoAdjustmentPolicy.scales.strength
        val temp = requireNotNull(PhotoAdjustmentPolicy.scales.temperature)
        val bright = requireNotNull(PhotoAdjustmentPolicy.scales.brightness)

        val strengthMajor = photoEditMajorGridIndices(strength)
        assertEquals((0..50 step 5).toList(), strengthMajor)
        assertEquals(5, photoEditCurrentGridIndex(strength, 0.5, strengthMajor))
        assertEquals(-1, photoEditCurrentGridIndex(strength, 0.52, strengthMajor))
        assertEquals(-1, photoEditCurrentGridIndex(strength, 0.501, strengthMajor))
        assertEquals(5, photoEditGridScrollAnchor(strength, 0.52, strengthMajor))

        val tempMajor = photoEditMajorGridIndices(temp)
        assertEquals((0..40 step 5).toList(), tempMajor)
        assertEquals(4, photoEditCurrentGridIndex(temp, 0.0, tempMajor))
        assertEquals(listOf(-100.0, -75.0, -50.0, -25.0, 0.0, 25.0, 50.0, 75.0, 100.0), tempMajor.map { temp.detentValue(it) })

        val brightMajor = photoEditMajorGridIndices(bright)
        assertEquals((0..40 step 5).toList(), brightMajor)
        assertEquals(4, photoEditCurrentGridIndex(bright, 0.0, brightMajor))
        assertEquals(listOf(-2.0, -1.5, -1.0, -0.5, 0.0, 0.5, 1.0, 1.5, 2.0), brightMajor.map { bright.detentValue(it) })

        assertTrue(photoEditFlingAtEnd(strength, 1.0, 1f))
        assertFalse(photoEditFlingAtEnd(strength, 1.0, -1f))
        assertTrue(photoEditFlingAtEnd(strength, 0.0, -1f))
        assertFalse(photoEditFlingAtEnd(strength, 0.0, 1f))
        assertFalse(photoEditFlingAtEnd(strength, 0.5, 1f))
        assertTrue(photoEditFlingAtEnd(strength, Double.NaN, 1f))

        val range = requireNotNull(photoEditRange(bright, 0.0) { String.format(java.util.Locale.ROOT, "%+.1f", it) })
        assertEquals("-2.0", range.min)
        assertEquals("+2.0", range.max)
        assertEquals(0.5f, range.fraction, 1e-6f)
    }

    @Test fun gridSelectionCommitAppliesMajorDetentFinishesUnchangedAndIgnoresNullOrStale() {
        val strength = PhotoAdjustmentPolicy.scales.strength
        val major = photoEditMajorGridIndices(strength)
        val key = Any()
        var draft = 0.5
        val drafts = mutableListOf<Double>()
        var finishes = 0

        // Direct selection to index 8 (detent 40 -> 0.80) updates draft and finishes once.
        assertTrue(
            photoEditCommitGridSelection(
                scale = strength,
                gridIndices = major,
                target = 8,
                expectedKey = key,
                currentKey = key,
                enabled = true,
                valueNow = { draft },
                onValueChange = { draft = it; drafts += it },
                onFinished = { finishes++ },
            ),
        )
        assertEquals(0.8, draft, 1e-12)
        assertEquals(listOf(0.8), drafts)
        assertEquals(1, finishes)

        // Selecting the current value emits no change but still finishes, so a draft left unfinished
        // by an interrupted fling is committed on release (the owner ignores a finish with no draft).
        assertTrue(
            photoEditCommitGridSelection(
                scale = strength,
                gridIndices = major,
                target = 8,
                expectedKey = key,
                currentKey = key,
                enabled = true,
                valueNow = { draft },
                onValueChange = { fail("Unchanged value must not emit") },
                onFinished = { finishes++ },
            ),
        )
        assertEquals(0.8, draft, 1e-12)
        assertEquals(listOf(0.8), drafts)
        assertEquals(2, finishes)

        // Null target (released outside grid), out-of-bounds, stale key, or disabled do nothing.
        for ((target, currentKey, enabled) in listOf(
            Triple(null, key, true),
            Triple(99, key, true),
            Triple(2, Any(), true),
            Triple(2, key, false),
        )) {
            assertFalse(
                photoEditCommitGridSelection(
                    scale = strength,
                    gridIndices = major,
                    target = target,
                    expectedKey = key,
                    currentKey = currentKey,
                    enabled = enabled,
                    valueNow = { draft },
                    onValueChange = { fail("Rejected grid selection must not mutate draft") },
                    onFinished = { fail("Rejected grid selection must not finish") },
                ),
            )
        }

        // An invalid owner value (session gone) neither mutates nor finishes.
        assertFalse(
            photoEditCommitGridSelection(
                scale = strength,
                gridIndices = major,
                target = 2,
                expectedKey = key,
                currentKey = key,
                enabled = true,
                valueNow = { Double.NaN },
                onValueChange = { fail("Invalid owner value must not mutate draft") },
                onFinished = { fail("Invalid owner value must not finish") },
            ),
        )
    }
}
