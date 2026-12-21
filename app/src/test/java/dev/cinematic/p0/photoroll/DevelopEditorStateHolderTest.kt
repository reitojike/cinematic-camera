package dev.cinematic.p0.photoroll

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaverScope
import dev.cinematic.p0.CaptureChromeTone
import dev.cinematic.p0.MessageAction
import dev.cinematic.p0.face.FaceAnalysisBindingKey
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.face.FaceAnalysisStatus
import dev.cinematic.p0.face.FaceModelInstallPhase
import dev.cinematic.p0.face.FaceModelInstallState
import dev.cinematic.p0.jpegrender.original.Original24MemoryUnavailable
import dev.cinematic.p0.jpegrender.original.Original24PreflightGeometry
import dev.cinematic.p0.photoedit.PhotoEditParameter
import dev.cinematic.p0.photoedit.PhotoEditValues
import dev.cinematic.p0.rawcapture.OriginalFingerprint
import dev.cinematic.p0.rawcapture.OriginalGrant
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DevelopEditorStateHolderTest {
    private val original = SharedOriginalReference(
        uri = "content://example.test/dng/42",
        fingerprint = OriginalFingerprint(4096L, "b".repeat(64)),
        grant = OriginalGrant.USER_SELECTED,
    )

    private val idleForegroundSave = ForegroundSaveMessageState(
        supported = true,
        active = false,
        held = false,
        stopping = false,
        foreground = true,
        notificationsAllowed = true,
        canRequestNotifications = true,
    )

    private fun displayedEditor(values: PhotoEditValues = PhotoEditValues(.5, 0.0, 0.0)): DevelopStrengthEditor {
        val bound = checkNotNull(DevelopStrengthEditor.empty(values).bind(original))
        return bound.shown(bound.ticket, values)
    }

    private fun baseInput(
        editor: DevelopStrengthEditor = displayedEditor(),
        presented: PhotoEditValues? = editor.requestedValues,
        savePhase: PhotoRollSavePhase? = PhotoRollSavePhase.READY,
    ): DevelopEditorDerivationInput = DevelopEditorDerivationInput(
        foreground = true,
        trimBlocked = false,
        hasInput = true,
        presented = presented,
        failure = null,
        error = null,
        editor = editor,
        exportPaused = false,
        metadataRestored = true,
        saving = false,
        savingRecipe = false,
        rechecking = false,
        justPublished = false,
        notice = null,
        noticeTone = CaptureChromeTone.FAILURE,
        hasSaveOwner = savePhase != null,
        saveCanCancelForeground = false,
        saveIsExplicitRecoveryRequest = false,
        saveState = savePhase?.let { PhotoRollSaveSnapshot(it) },
        faceRedetecting = false,
        exactPresented = true,
        foregroundSaveState = idleForegroundSave,
    )

    private fun fakeSaveOwner(
        phase: PhotoRollSavePhase,
        canCancelForeground: Boolean = false,
        explicitRecovery: Boolean = false,
    ): PhotoRollJpegSaveOwner = object : PhotoRollJpegSaveOwner {
        private val flow = MutableStateFlow(PhotoRollSaveSnapshot(phase))
        override val canCancelForegroundSave: Boolean get() = canCancelForeground
        override val isExplicitRecoveryRequest: Boolean get() = explicitRecovery
        override val snapshots: Flow<PhotoRollSaveSnapshot> get() = flow
        override val snapshot: PhotoRollSaveSnapshot get() = flow.value
        override val width: Int get() = 1000
        override val height: Int get() = 1000
        override fun matches(source: SharedOriginalReference, mode: PhotoRollPreviewMode): Boolean = true
        override fun advance(shouldStop: () -> Boolean): PhotoRollSaveSnapshot = snapshot
    }

    private fun roundTrip(bookmark: DevelopRecipeBookmark): DevelopRecipeBookmark {
        val scope = object : SaverScope {
            override fun canBeSaved(value: Any): Boolean =
                value is Double || value is String || value is Boolean
        }
        val saved = with(DevelopRecipeBookmarkSaver) { checkNotNull(scope.save(bookmark)) }
        return checkNotNull(DevelopRecipeBookmarkSaver.restore(saved))
    }

    @Test fun recipeBookmarkSaverRoundTripsDefaultAndBoundStates() {
        val initial = DevelopRecipeBookmark()
        assertEquals(initial, roundTrip(initial))
        assertEquals(PhotoEditValues(.5, 0.0, 0.0), initial.values)

        val bound = initial.bound(original, PhotoEditValues(.75, -15.0, .4))
        assertTrue(bound.recipeLoaded)
        assertNotNull(bound.identity)
        assertNotNull(bound.contract)
        assertEquals(bound, roundTrip(bound))

        val updated = bound.withValues(PhotoEditValues(.3, 10.0, -.5))
        assertEquals(bound.identity, updated.identity)
        assertEquals(bound.contract, updated.contract)
        assertTrue(updated.recipeLoaded)
        assertEquals(PhotoEditValues(.3, 10.0, -.5), updated.values)
        assertEquals(updated, roundTrip(updated))
    }

    @Test fun previewSessionScopeDisposesInExactLegacyOrder() {
        val events = mutableListOf<String>()
        val scope = DevelopPreviewSessionScope(
            session = null,
            cancellationSignal = null,
            postGuide = { false },
            cancelSignal = { events += "cancellation.cancel" },
            isCanceled = { false },
            retireSession = { events += "session.retireForReuse" },
            closeGuide = { handoff ->
                events += "guideHandoff.close"
                handoff.close()
            },
        )
        scope.faceSignal.set(FaceRedetectCommit(onCancel = { events += "faceSignal.cancel" }))

        scope.dispose(discardTransientInputs = { events += "renderer.discardTransientInputs" })

        assertEquals(
            listOf(
                "faceSignal.cancel",
                "guideHandoff.close",
                "cancellation.cancel",
                "session.retireForReuse",
                "renderer.discardTransientInputs",
            ),
            events,
        )
    }

    @Test fun derivedPhaseMatchesPriorityOfProblemActiveReadyAndExportPaused() {
        val ready = deriveDevelopEditorSnapshot(baseInput())
        assertEquals(PhotoRollPhase.DISPLAYED, ready.phase)
        assertTrue(ready.ready)

        val checking = deriveDevelopEditorSnapshot(baseInput(presented = null))
        assertEquals(PhotoRollPhase.CHECKING, checking.phase)
        assertFalse(checking.ready)

        val pausedByBackground = deriveDevelopEditorSnapshot(baseInput().copy(foreground = false))
        assertEquals(PhotoRollPhase.PAUSED, pausedByBackground.phase)

        val pausedByTrim = deriveDevelopEditorSnapshot(baseInput().copy(trimBlocked = true))
        assertEquals(PhotoRollPhase.PAUSED, pausedByTrim.phase)

        val pausedForExport = deriveDevelopEditorSnapshot(baseInput(presented = null).copy(hasInput = false, exportPaused = true))
        assertEquals(PhotoRollPhase.DISPLAYED, pausedForExport.phase)
        assertFalse(pausedForExport.gpuReady)

        val blocked = deriveDevelopEditorSnapshot(baseInput().copy(error = PhotoRollSourceFailure("読み込めません")))
        assertEquals(PhotoRollPhase.BLOCKED, blocked.phase)
        assertTrue(blocked.presentationState.sourceInvalid)

        val failureWinsOverError = deriveDevelopEditorSnapshot(
            baseInput().copy(
                failure = IllegalStateException("gl"),
                error = PhotoRollSourceFailure("src"),
            ),
        )
        assertEquals(PhotoRollPhase.BLOCKED, failureWinsOverError.phase)
        assertFalse(failureWinsOverError.presentationState.sourceInvalid)
    }

    @Test fun canSaveEnforcesEditingSavingRecipeFaceRedetectAndExportPausedContracts() {
        val ready = deriveDevelopEditorSnapshot(baseInput())
        assertTrue(ready.canSave)

        // Active edit session must disable Save.
        val editing = displayedEditor().begin(.01, adjustments = true)
        assertFalse(deriveDevelopEditorSnapshot(baseInput(editor = editing)).canSave)

        // Saving recipe or saving blocks Save and leaving.
        val savingRecipe = deriveDevelopEditorSnapshot(baseInput().copy(savingRecipe = true))
        assertFalse(savingRecipe.canSave)
        assertFalse(savingRecipe.beginEnabled)
        assertFalse(savingRecipe.effectiveForeground)
        assertTrue(savingRecipe.savePending)
        assertFalse(savingRecipe.presentationState.canLeave)
        assertFalse(savingRecipe.presentationState.canRecover)
        assertFalse(savingRecipe.presentationState.retryEnabled)
        assertFalse(savingRecipe.faceRedetectEnabled)
        assertFalse(savingRecipe.diagnosticsEnabled)

        // Face re-detection blocks rendering saves, but opening an already-published JPEG stays enabled.
        for (phase in listOf(
            PhotoRollSavePhase.READY,
            PhotoRollSavePhase.GPU_FAILED,
            PhotoRollSavePhase.CANCELLED,
            PhotoRollSavePhase.UNCONFIRMED,
        )) {
            assertFalse(
                phase.name,
                deriveDevelopEditorSnapshot(baseInput(savePhase = phase).copy(faceRedetecting = true)).canSave,
            )
        }
        assertTrue(
            deriveDevelopEditorSnapshot(
                baseInput(savePhase = PhotoRollSavePhase.PUBLISHED).copy(faceRedetecting = true),
            ).canSave,
        )

        // Without preview (exportPaused), only continuable phases allow Save/Open.
        for (phase in PhotoRollSavePhase.entries) {
            val expected = phase in setOf(
                PhotoRollSavePhase.GPU_FAILED,
                PhotoRollSavePhase.CANCELLED,
                PhotoRollSavePhase.PUBLISHED,
                PhotoRollSavePhase.UNCONFIRMED,
            )
            val snapshot = deriveDevelopEditorSnapshot(
                baseInput(presented = null, savePhase = phase).copy(hasInput = false, exportPaused = true, metadataRestored = false),
            )
            assertEquals(phase.name, expected, snapshot.canSave)
        }
    }

    @Test fun beginEnabledAndMemoryProblemRespectRecoveryAndHoldSafety() {
        assertTrue(deriveDevelopEditorSnapshot(baseInput(savePhase = PhotoRollSavePhase.READY)).beginEnabled)
        assertTrue(deriveDevelopEditorSnapshot(baseInput(savePhase = PhotoRollSavePhase.PUBLISHED)).beginEnabled)
        assertTrue(deriveDevelopEditorSnapshot(baseInput(savePhase = PhotoRollSavePhase.CANCELLED)).beginEnabled)

        assertFalse(deriveDevelopEditorSnapshot(baseInput(savePhase = PhotoRollSavePhase.READY).copy(metadataRestored = false)).beginEnabled)
        assertFalse(deriveDevelopEditorSnapshot(baseInput(savePhase = PhotoRollSavePhase.READY).copy(exportPaused = true)).beginEnabled)
        assertFalse(
            deriveDevelopEditorSnapshot(
                baseInput(savePhase = PhotoRollSavePhase.READY).copy(saveIsExplicitRecoveryRequest = true),
            ).beginEnabled,
        )
        assertFalse(deriveDevelopEditorSnapshot(baseInput(savePhase = PhotoRollSavePhase.HOLD)).beginEnabled)
        assertFalse(deriveDevelopEditorSnapshot(baseInput(savePhase = PhotoRollSavePhase.UNCONFIRMED)).beginEnabled)
        assertFalse(deriveDevelopEditorSnapshot(baseInput(savePhase = PhotoRollSavePhase.GPU_FAILED)).beginEnabled)
        assertFalse(deriveDevelopEditorSnapshot(baseInput(savePhase = PhotoRollSavePhase.SAVING)).beginEnabled)

        val oom = Original24MemoryUnavailable(OutOfMemoryError("oom"))
        assertNotNull(deriveDevelopEditorSnapshot(baseInput(savePhase = PhotoRollSavePhase.READY).copy(error = oom)).presentationState.memoryProblem)
        assertNull(deriveDevelopEditorSnapshot(baseInput(savePhase = PhotoRollSavePhase.HOLD).copy(error = oom)).presentationState.memoryProblem)
        assertNull(deriveDevelopEditorSnapshot(baseInput(savePhase = PhotoRollSavePhase.UNCONFIRMED).copy(error = oom)).presentationState.memoryProblem)
    }

    @Test fun showInitialGuideRequiresActiveUnpausedNoProblemAndNoExactPresentation() {
        val waiting = baseInput(presented = null).copy(exactPresented = false)
        assertTrue(deriveDevelopEditorSnapshot(waiting).showInitialGuide)
        assertFalse(deriveDevelopEditorSnapshot(waiting.copy(exactPresented = true)).showInitialGuide)
        assertFalse(deriveDevelopEditorSnapshot(waiting.copy(presented = PhotoEditValues(.5, 0.0, 0.0))).showInitialGuide)
        assertFalse(deriveDevelopEditorSnapshot(waiting.copy(exportPaused = true)).showInitialGuide)
        assertFalse(deriveDevelopEditorSnapshot(waiting.copy(foreground = false)).showInitialGuide)
        assertFalse(deriveDevelopEditorSnapshot(waiting.copy(trimBlocked = true)).showInitialGuide)
        assertFalse(deriveDevelopEditorSnapshot(waiting.copy(error = IllegalStateException("fail"))).showInitialGuide)
    }

    @Test fun comparingResetsSynchronouslyWhenPreviewScopeTokenChanges() {
        val holder = DevelopEditorStateHolder()
        val scope1 = Any()
        val scope2 = Any()

        assertFalse(holder.effectiveComparing(scope1))
        holder.setComparing(true, scope1)
        assertTrue(holder.effectiveComparing(scope1))
        assertTrue(holder.isComparingScopeCurrent(scope1))

        // Scope change turns effectiveComparing off immediately without a LaunchedEffect.
        assertFalse(holder.effectiveComparing(scope2))
        assertFalse(holder.isComparingScopeCurrent(scope2))

        // Re-enabling under the new scope updates comparingToken even while chrome.comparing is true.
        holder.setComparing(true, scope2)
        assertTrue(holder.effectiveComparing(scope2))
        assertFalse(holder.effectiveComparing(scope1))

        holder.setComparing(false, scope2)
        assertFalse(holder.effectiveComparing(scope2))
        assertNull(holder.comparingToken)
    }

    @Test fun trimForegroundAndSessionResetPreserveExportPausedAuthority() {
        val holder = DevelopEditorStateHolder(initialTrimEpoch = 1)
        var cacheClears = 0
        var guideClears = 0

        holder.onTrimEpoch(1, foreground = true, { cacheClears++ }, { guideClears++ })
        assertEquals(0, cacheClears)
        assertFalse(holder.trimBlocked)

        holder.onTrimEpoch(2, foreground = true, { cacheClears++ }, { guideClears++ })
        assertEquals(1, cacheClears)
        assertEquals(1, guideClears)
        assertTrue(holder.trimBlocked)
        assertFalse(holder.isActive(foreground = true))

        holder.onForegroundChanged(foreground = false)
        assertFalse(holder.trimBlocked)
        assertTrue(holder.isActive(foreground = true))

        // While exportPaused, session reset must NOT discard save or metadataRestored.
        val retainedSave = fakeSaveOwner(PhotoRollSavePhase.SAVING)
        holder.save = retainedSave
        holder.saveState = retainedSave.snapshot
        holder.metadataRestored = true
        holder.exportPaused = true
        assertFalse(holder.resetForNewSession { guideClears++ })
        assertEquals(retainedSave, holder.save)
        assertTrue(holder.metadataRestored)

        // When not exportPaused, session reset clears transient fields and suspends active edits.
        holder.exportPaused = false
        holder.editor = displayedEditor().begin(.01, adjustments = true)
        holder.error = IllegalStateException("old")
        holder.showNotice("notice", CaptureChromeTone.ACCEPTED)
        assertTrue(holder.resetForNewSession { guideClears++ })
        assertNull(holder.save)
        assertNull(holder.saveState)
        assertNull(holder.error)
        assertNull(holder.notice)
        assertFalse(holder.metadataRestored)
        assertNull(holder.editor.session)
    }

    @Test fun previewZoomIsKeptOutOfChromeAndResetForEveryNewSession() {
        val holder = DevelopEditorStateHolder()
        assertEquals(DevelopPreviewZoom.Identity, holder.previewZoom)
        val chrome = holder.chrome
        val zoomed = DevelopPreviewZoom(2f, 10f, -5f)
        holder.updatePreviewZoom(zoomed)
        assertEquals(zoomed, holder.previewZoom)
        assertSame("a pinch does not touch the view chrome", chrome, holder.chrome)
        // Opening/closing the editor panel keeps the magnification.
        holder.selectParameter(PhotoEditParameter.TEMPERATURE)
        assertEquals(zoomed, holder.previewZoom)
        // Background, trim and retry go through resetForNewSession.
        assertTrue(holder.resetForNewSession {})
        assertEquals(DevelopPreviewZoom.Identity, holder.previewZoom)
        // The exportPaused early return also starts at Fit (no preview is shown there).
        holder.updatePreviewZoom(zoomed)
        holder.exportPaused = true
        assertFalse(holder.resetForNewSession {})
        assertEquals(DevelopPreviewZoom.Identity, holder.previewZoom)
        holder.updatePreviewZoom(zoomed)
        holder.resetPreviewZoom()
        assertEquals(DevelopPreviewZoom.Identity, holder.previewZoom)
    }

    @Test fun editLifecycleAndBackHandlerSyncBookmarkAndRespectSavingRecipe() {
        val bookmarkState = mutableStateOf(DevelopRecipeBookmark())
        val holder = DevelopEditorStateHolder(bookmarkState = bookmarkState)
        holder.editor = displayedEditor(PhotoEditValues(.5, 0.0, 0.0))

        holder.beginEdit()
        val token = checkNotNull(holder.editor.session).inputToken
        holder.changeEdit(token, PhotoEditParameter.STRENGTH, .8)
        holder.applyEdit(token)
        assertEquals(.8, bookmarkState.value.strength, 0.0)

        var leftCount = 0
        holder.savingRecipe = true
        holder.handleBack { leftCount++ }
        assertNotNull(holder.editor.session)
        assertEquals(0, leftCount)

        holder.savingRecipe = false
        holder.handleBack { leftCount++ }
        assertNull(holder.editor.session)
        assertEquals(0, leftCount)
        assertEquals(.5, bookmarkState.value.strength, 0.0)

        holder.handleBack { leftCount++ }
        assertEquals(1, leftCount)
    }

    @Test fun resumePreviewAndRetryPreviewRespectGuards() {
        val holder = DevelopEditorStateHolder()
        val cancellable = fakeSaveOwner(PhotoRollSavePhase.CANCELLED, canCancelForeground = true)
        holder.save = cancellable
        holder.saveState = cancellable.snapshot
        holder.exportPaused = true

        holder.resumePreview(foreground = true)
        assertTrue(holder.exportPaused)
        assertEquals(0, holder.retry)

        val finished = fakeSaveOwner(PhotoRollSavePhase.CANCELLED, canCancelForeground = false)
        holder.save = finished
        holder.saveState = finished.snapshot
        holder.resumePreview(foreground = true)
        assertFalse(holder.exportPaused)
        assertEquals(1, holder.retry)

        // Memory retry while exportPaused keeps retry count unchanged once memory is available again.
        holder.exportPaused = true
        val oom = Original24MemoryUnavailable(OutOfMemoryError("oom"))
        holder.error = oom
        var released = 0
        holder.retryPreview(
            foreground = true,
            problem = oom,
            sessionFailed = false,
            clearGuide = {},
            clearPreviewCache = {},
            releaseUnusedMemory = { released++ },
            requireMemoryAvailable = {},
        )
        assertEquals(1, released)
        assertNull(holder.error)
        assertEquals(1, holder.retry)
    }

    @Test fun cancelFaceRedetectRespectsCommitBarrier() {
        val holder = DevelopEditorStateHolder()
        val scope = DevelopPreviewSessionScope(
            session = null,
            cancellationSignal = null,
            postGuide = { false },
            cancelSignal = {},
            isCanceled = { false },
            retireSession = {},
        )

        // Cancel wins before write claim.
        var signalCancelled = false
        val commit1 = FaceRedetectCommit(onCancel = { signalCancelled = true })
        scope.faceRun = checkNotNull(scope.faceRun.begin())
        scope.faceSignal.set(commit1)
        holder.cancelFaceRedetect(scope)
        assertTrue(signalCancelled)
        assertNull(scope.faceRun.running)
        assertNull(scope.faceSignal.get())
        assertEquals(CaptureChromeTone.NORMAL, holder.noticeTone)
        assertNotNull(holder.notice)

        // Write claim wins before cancel: cancel must not clear run or claim "kept".
        holder.notice = null
        val commit2 = FaceRedetectCommit()
        assertTrue(commit2.claimWrite())
        scope.faceRun = checkNotNull(scope.faceRun.begin())
        scope.faceSignal.set(commit2)
        holder.cancelFaceRedetect(scope)
        assertNotNull(scope.faceRun.running)
        assertNull(holder.notice)
    }

    @Test fun failedRedetectNoticeOnNotReadyPhotoRetainsRecoveryActionEvenWithFaceFocusOff() {
        val geometry = Original24PreflightGeometry(120, 100, 80, 50, 1, 80, 50)
        val key = FaceAnalysisBindingKey(original.fingerprint, geometry, "FULL")
        val notReady = FaceAnalysisResult.notReady(key)
        val verifiedNone = FaceAnalysisResult(FaceAnalysisStatus.VERIFIED_NONE, key, emptyList())
        val (failText, failTone) = developFaceRedetectNotice(FaceRedetectOutcome.FAILED)
        assertEquals(CaptureChromeTone.FAILURE, failTone)
        // Confirm the face-focus-off path has no info-dialog re-detect control; recovery must stay on the banner.
        assertNull(developFaceRedetectControl(faceFocus = false, notReady, enabled = true))

        // Case 1: Re-detection returned NOT_READY -> install phase reset to NOT_REQUESTED + FAILURE notice set.
        val notRequestedSnapshot = deriveDevelopEditorSnapshot(
            baseInput().copy(
                notice = failText,
                noticeTone = failTone,
                shownFaces = notReady,
                faceModelInstall = FaceModelInstallState(FaceModelInstallPhase.NOT_REQUESTED),
            ),
        )
        val notRequestedBanner = checkNotNull(notRequestedSnapshot.productMessages.banner)
        assertEquals(CaptureChromeTone.FAILURE, notRequestedBanner.tone)
        assertEquals(failText, notRequestedBanner.body)
        assertTrue(checkNotNull(notRequestedBanner.note).contains("保存できません"))
        assertEquals(MessageAction.INSTALL_FACE_MODEL, notRequestedBanner.primary?.action)
        assertEquals("モデルを取得", notRequestedBanner.primary?.label)
        assertTrue(checkNotNull(notRequestedBanner.primary).enabled)

        // Background disables the model install action on the merged banner.
        val bgNotRequested = deriveDevelopEditorSnapshot(
            baseInput().copy(
                foreground = false,
                notice = failText,
                noticeTone = failTone,
                shownFaces = notReady,
                faceModelInstall = FaceModelInstallState(FaceModelInstallPhase.NOT_REQUESTED),
            ),
        )
        assertFalse(checkNotNull(bgNotRequested.productMessages.banner?.primary).enabled)

        // Case 2: Re-detection failed with exception/FAILED -> install phase stays INSTALLED + FAILURE notice set.
        val installedSnapshot = deriveDevelopEditorSnapshot(
            baseInput().copy(
                notice = failText,
                noticeTone = failTone,
                shownFaces = notReady,
                faceModelInstall = FaceModelInstallState(FaceModelInstallPhase.INSTALLED),
            ),
        )
        val installedBanner = checkNotNull(installedSnapshot.productMessages.banner)
        assertEquals(CaptureChromeTone.FAILURE, installedBanner.tone)
        assertEquals(failText, installedBanner.body)
        assertTrue(checkNotNull(installedBanner.note).contains("顔を検出し直すと保存できるようになります"))
        assertEquals(MessageAction.REDETECT_FACES, installedBanner.primary?.action)
        assertEquals("顔を検出し直す", installedBanner.primary?.label)
        assertTrue(checkNotNull(installedBanner.primary).enabled)

        // Saving disables the re-detect action on the merged banner.
        val savingInstalled = deriveDevelopEditorSnapshot(
            baseInput().copy(
                saving = true,
                notice = failText,
                noticeTone = failTone,
                shownFaces = notReady,
                faceModelInstall = FaceModelInstallState(FaceModelInstallPhase.INSTALLED),
            ),
        )
        assertFalse(checkNotNull(savingInstalled.productMessages.banner?.primary).enabled)

        // Case 3: Install FAILED + FAILURE notice still offers retry install action.
        val failedInstallSnapshot = deriveDevelopEditorSnapshot(
            baseInput().copy(
                notice = failText,
                noticeTone = failTone,
                shownFaces = notReady,
                faceModelInstall = FaceModelInstallState(FaceModelInstallPhase.FAILED),
            ),
        )
        val failedInstallBanner = checkNotNull(failedInstallSnapshot.productMessages.banner)
        assertEquals(CaptureChromeTone.FAILURE, failedInstallBanner.tone)
        assertEquals(failText, failedInstallBanner.body)
        assertEquals(MessageAction.INSTALL_FACE_MODEL, failedInstallBanner.primary?.action)
        assertTrue(checkNotNull(failedInstallBanner.primary).enabled)

        // Case 4: Non-NOT_READY photo keeps the plain FAILURE notice without model guidance/action.
        val verifiedSnapshot = deriveDevelopEditorSnapshot(
            baseInput().copy(
                notice = failText,
                noticeTone = failTone,
                shownFaces = verifiedNone,
                faceModelInstall = FaceModelInstallState(FaceModelInstallPhase.NOT_REQUESTED),
            ),
        )
        val verifiedBanner = checkNotNull(verifiedSnapshot.productMessages.banner)
        assertEquals(CaptureChromeTone.FAILURE, verifiedBanner.tone)
        assertEquals(failText, verifiedBanner.body)
        assertNull(verifiedBanner.note)
        assertNull(verifiedBanner.primary)
    }
}
