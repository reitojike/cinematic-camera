package dev.cinematic.p0.photoroll

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import dev.cinematic.p0.CaptureChromeTone
import dev.cinematic.p0.ScreenMessages
import dev.cinematic.p0.UiMessage
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.face.FaceAnalysisStatus
import dev.cinematic.p0.face.FaceModelInstall
import dev.cinematic.p0.face.FaceModelInstallState
import dev.cinematic.p0.gpu.GpuPhotoAnalysis
import dev.cinematic.p0.gpu.gpuFailurePolicy
import dev.cinematic.p0.jpegrender.original.Original24MemoryUnavailable
import dev.cinematic.p0.jpegrender.original.Original24Resources
import dev.cinematic.p0.photoedit.AndroidPhotoEditRecipes
import dev.cinematic.p0.photoedit.PhotoEditInputToken
import dev.cinematic.p0.photoedit.PhotoEditParameter
import dev.cinematic.p0.photoedit.PhotoEditRestoration
import dev.cinematic.p0.photoedit.PhotoEditValues
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Small process-death restoration state for the selected photo's saved edit values and authority. */
@Immutable
internal data class DevelopRecipeBookmark(
    val strength: Double = .5,
    val warmth: Double = 0.0,
    val exposure: Double = 0.0,
    val identity: String? = null,
    val contract: String? = null,
    val recipeLoaded: Boolean = false,
) {
    val values: PhotoEditValues get() = PhotoEditValues(strength, warmth, exposure)

    fun withValues(values: PhotoEditValues): DevelopRecipeBookmark = copy(
        strength = values.strength,
        warmth = values.temperature ?: 0.0,
        exposure = values.brightness ?: 0.0,
    )

    fun bound(source: SharedOriginalReference, values: PhotoEditValues): DevelopRecipeBookmark = copy(
        strength = values.strength,
        warmth = values.temperature ?: 0.0,
        exposure = values.brightness ?: 0.0,
        identity = PhotoEditRestoration.identity(source),
        contract = PhotoEditRestoration.contract(),
        recipeLoaded = true,
    )
}

internal val DevelopRecipeBookmarkSaver = listSaver<DevelopRecipeBookmark, Any?>(
    save = { bookmark ->
        listOf(
            bookmark.strength,
            bookmark.warmth,
            bookmark.exposure,
            bookmark.identity,
            bookmark.contract,
            bookmark.recipeLoaded,
        )
    },
    restore = { list ->
        DevelopRecipeBookmark(
            strength = list[0] as Double,
            warmth = list[1] as Double,
            exposure = list[2] as Double,
            identity = list[3] as String?,
            contract = list[4] as String?,
            recipeLoaded = list[5] as Boolean,
        )
    },
)

/** Per-GPU-session resources and transient state. Disposal order matches the legacy DisposableEffect. */
@Stable
internal class DevelopPreviewSessionScope internal constructor(
    val session: GpuPhotoRollSession?,
    private val cancellationSignal: CancellationSignal?,
    postGuide: (() -> Unit) -> Boolean,
    private val cancelSignal: () -> Unit,
    private val isCanceled: () -> Boolean,
    private val retireSession: () -> Unit,
    private val closeGuide: ((InitialPreviewHandoff) -> Unit)? = null,
) {
    val cancellation: CancellationSignal get() = requireNotNull(cancellationSignal)
    var initialGuide by mutableStateOf<InitialPreviewFrame?>(null)
    var exactPresented by mutableStateOf(false)
    var redetectedAnalysis by mutableStateOf<GpuPhotoAnalysis?>(null)
    var faceRun by mutableStateOf(DevelopFaceRedetection())
    val faceSignal = AtomicReference<FaceRedetectCommit?>(null)
    val guideHandoff: InitialPreviewHandoff = InitialPreviewHandoff(
        post = postGuide,
        eligible = { !isCanceled() && session?.presented?.value == null },
        publish = { initialGuide = it },
    )

    fun clearInitialGuide() {
        initialGuide = null
    }

    fun markExactPresented() {
        closeGuideHandoff()
        exactPresented = true
        initialGuide = null
    }

    fun cancelIo() {
        cancelSignal()
    }

    fun dispose(discardTransientInputs: () -> Unit) {
        faceSignal.get()?.cancel()
        closeGuideHandoff()
        cancelSignal()
        retireSession()
        discardTransientInputs()
    }

    fun dispose(renderer: ManualDevelopPhotoRollRenderer) {
        dispose(renderer::discardTransientInputs)
    }

    private fun closeGuideHandoff() {
        closeGuide?.invoke(guideHandoff) ?: guideHandoff.close()
    }

    companion object {
        fun create(session: GpuPhotoRollSession?, guideHandler: Handler): DevelopPreviewSessionScope {
            val signal = CancellationSignal()
            return DevelopPreviewSessionScope(
                session = session,
                cancellationSignal = signal,
                postGuide = { block -> guideHandler.post { block() } },
                cancelSignal = signal::cancel,
                isCanceled = signal::isCanceled,
                retireSession = { session?.retireForReuse() },
            )
        }
    }
}

internal data class DevelopEditorDerivationInput(
    val foreground: Boolean,
    val trimBlocked: Boolean,
    val hasInput: Boolean,
    val presented: PhotoEditValues?,
    val failure: Throwable?,
    val error: Throwable?,
    val editor: DevelopStrengthEditor,
    val exportPaused: Boolean,
    val metadataRestored: Boolean,
    val saving: Boolean,
    val savingRecipe: Boolean,
    val rechecking: Boolean,
    val justPublished: Boolean,
    val notice: String?,
    val noticeTone: CaptureChromeTone,
    val hasSaveOwner: Boolean,
    val saveCanCancelForeground: Boolean,
    val saveIsExplicitRecoveryRequest: Boolean,
    val saveState: PhotoRollSaveSnapshot?,
    val faceRedetecting: Boolean,
    val exactPresented: Boolean,
    val foregroundSaveState: ForegroundSaveMessageState,
    val shownFaces: FaceAnalysisResult? = null,
    val faceModelInstall: FaceModelInstallState = FaceModelInstallState(),
)

internal data class DevelopEditorDerivedSnapshot(
    val active: Boolean,
    val problem: Throwable?,
    val ready: Boolean,
    val phase: PhotoRollPhase,
    val canSave: Boolean,
    val beginEnabled: Boolean,
    val effectiveForeground: Boolean,
    val savePending: Boolean,
    val gpuReady: Boolean,
    val showInitialGuide: Boolean,
    val faceRedetectEnabled: Boolean,
    val diagnosticsEnabled: Boolean,
    val presentationState: DevelopMessageState,
    val productMessages: ScreenMessages,
    val productSave: DevelopSavePresentation,
    val productFailureFallback: UiMessage,
)

/** Pure derivation of editor readiness, safety gates, and product messages. */
internal fun deriveDevelopEditorSnapshot(input: DevelopEditorDerivationInput): DevelopEditorDerivedSnapshot {
    val active = input.foreground && !input.trimBlocked
    val problem = input.failure ?: input.error
    val gpuFailure = problem?.let { gpuFailurePolicy(it) }
    val ready = active && problem == null && input.hasInput && input.presented != null
    val phase = when {
        problem != null -> PhotoRollPhase.BLOCKED
        !active -> PhotoRollPhase.PAUSED
        ready || input.exportPaused -> PhotoRollPhase.DISPLAYED
        else -> PhotoRollPhase.CHECKING
    }
    val savePhase = input.saveState?.phase
    val problemMessage = gpuPhotoRollProblemMessage(problem, input.notice)
    val canSave = input.foreground && (input.metadataRestored || input.exportPaused) &&
        !input.saving && !input.savingRecipe && input.editor.session == null && input.hasSaveOwner &&
        ((ready && input.presented == input.editor.requestedValues &&
            input.editor.displayedValues == input.editor.requestedValues) ||
            (input.exportPaused && gpuSaveCanContinueWithoutPreview(savePhase))) &&
        savePhase in setOf(
            PhotoRollSavePhase.READY,
            PhotoRollSavePhase.PUBLISHED,
            PhotoRollSavePhase.UNCONFIRMED,
            PhotoRollSavePhase.GPU_FAILED,
            PhotoRollSavePhase.CANCELLED,
        ) &&
        !gpuSaveBlockedByFaceRedetect(input.faceRedetecting, savePhase)
    val memoryProblem = if (savePhase !in setOf(PhotoRollSavePhase.HOLD, PhotoRollSavePhase.UNCONFIRMED)) {
        gpuPhotoRollMemoryProblem(problem, input.foreground && !input.saving && !input.savingRecipe)
    } else null
    val presentationState = DevelopMessageState(
        phase = phase,
        savePhase = savePhase,
        exportPaused = input.exportPaused,
        saving = input.saving,
        savingRecipe = input.savingRecipe,
        editing = input.editor.session != null,
        foreground = input.foreground,
        memoryProblem = memoryProblem,
        gpuFailure = gpuFailure,
        message = problemMessage,
        sourceInvalid = gpuPhotoRollSourceInvalid(problem),
        saveStopping = input.foregroundSaveState.let { it.active && it.stopping && !it.held },
        saveFailureMessage = input.saveState?.gpuFailure?.description,
        canLeave = !input.savingRecipe,
        canResumePreview = input.foreground && !input.saving && !input.savingRecipe &&
            gpuSaveCanResumePreview(savePhase, input.exportPaused),
        canRecover = input.metadataRestored && input.foreground && !input.saving && !input.savingRecipe &&
            !input.saveCanCancelForeground,
        retryEnabled = input.foreground && !input.saving && !input.savingRecipe,
        rechecking = input.rechecking,
        justPublished = input.justPublished,
        faceRedetecting = input.faceRedetecting,
    )
    val faceRedetectEnabled = ready && !input.exportPaused && !input.saving && !input.savingRecipe && !input.faceRedetecting
    val noticeMessage = input.notice?.let { developOperationNotice(it, input.noticeTone) }
    val faceModelMessage = developFaceModelInstallMessage(
        input.shownFaces,
        input.faceModelInstall,
        requestEnabled = input.foreground,
        redetectEnabled = faceRedetectEnabled,
    )
    val productMessages = developMessages(
        presentationState,
        foregroundSaveMessages(input.foregroundSaveState, activeOnly = true) +
            developNoticeWithFaceModelInstall(noticeMessage, faceModelMessage),
    )
    val beginEnabled = ready && input.metadataRestored && !input.exportPaused &&
        !input.saving && !input.savingRecipe &&
        !(input.saveIsExplicitRecoveryRequest && savePhase == PhotoRollSavePhase.READY) &&
        canBeginStrengthEdit(PhotoRollPreviewMode.MANUAL_DEVELOP, input.foreground, input.saving, savePhase)
    return DevelopEditorDerivedSnapshot(
        active = active,
        problem = problem,
        ready = ready,
        phase = phase,
        canSave = canSave,
        beginEnabled = beginEnabled,
        effectiveForeground = input.foreground && !input.savingRecipe,
        savePending = input.saving || input.savingRecipe,
        gpuReady = ready && !input.exportPaused,
        showInitialGuide = active && !input.exportPaused && problem == null && !input.exactPresented && input.presented == null,
        faceRedetectEnabled = faceRedetectEnabled,
        diagnosticsEnabled = input.foreground && !input.saving && !input.savingRecipe && !input.faceRedetecting,
        presentationState = presentationState,
        productMessages = productMessages,
        productSave = developSavePresentation(presentationState),
        productFailureFallback = developFailureFallback(presentationState.canLeave),
    )
}

/** Photo-scoped plain Compose State Holder for GpuPhotoRollEditor. */
@Stable
internal class DevelopEditorStateHolder(
    private val bookmarkState: MutableState<DevelopRecipeBookmark> = mutableStateOf(DevelopRecipeBookmark()),
    initialTrimEpoch: Int = 0,
) {
    var bookmark: DevelopRecipeBookmark
        get() = bookmarkState.value
        set(value) { bookmarkState.value = value }

    var chrome by mutableStateOf(DevelopChromeState())
        private set
    var comparingToken by mutableStateOf<Any?>(null)
        private set
    /** Kept out of [chrome]: a pinch updates it every frame. Not saved across process death. */
    var previewZoom by mutableStateOf(DevelopPreviewZoom.Identity)
        private set
    var recoveryChoices by mutableStateOf(false)
    var retry by mutableIntStateOf(0)
    var trimBlocked by mutableStateOf(false)
    var observedTrim by mutableIntStateOf(initialTrimEpoch)
    var editor by mutableStateOf(DevelopStrengthEditor.empty(bookmarkState.value.values))
    var input by mutableStateOf<ManualDevelopPhotoRollRenderer.GpuInput?>(null)
    var error by mutableStateOf<Throwable?>(null)
    var notice by mutableStateOf<String?>(null)
    var noticeTone by mutableStateOf(CaptureChromeTone.FAILURE)
    var savingRecipe by mutableStateOf(false)
    var saving by mutableStateOf(false)
    var rechecking by mutableStateOf(false)
    var justPublished by mutableStateOf(false)
    var exportPaused by mutableStateOf(false)
    var save by mutableStateOf<PhotoRollJpegSaveOwner?>(null)
    var saveState by mutableStateOf<PhotoRollSaveSnapshot?>(null)
    var metadataRestored by mutableStateOf(false)

    fun isActive(foreground: Boolean): Boolean = foreground && !trimBlocked

    fun isComparingScopeCurrent(previewScopeToken: Any?): Boolean =
        previewScopeToken != null && comparingToken === previewScopeToken

    fun effectiveComparing(previewScopeToken: Any?): Boolean =
        chrome.comparing && isComparingScopeCurrent(previewScopeToken)

    fun toggleInfo() {
        chrome = chrome.toggleInfo()
    }

    fun dismissInfo() {
        chrome = chrome.dismissInfo()
    }

    fun selectParameter(parameter: PhotoEditParameter) {
        chrome = chrome.selectParameter(parameter)
    }

    fun setComparing(value: Boolean, previewScopeToken: Any?) {
        chrome = chrome.setComparing(value)
        comparingToken = if (value) previewScopeToken else null
    }

    fun updatePreviewZoom(zoom: DevelopPreviewZoom) {
        if (previewZoom != zoom) previewZoom = zoom
    }

    fun resetPreviewZoom() = updatePreviewZoom(DevelopPreviewZoom.Identity)

    fun showNotice(text: String, tone: CaptureChromeTone) {
        noticeTone = tone
        notice = text
    }

    fun onTrimEpoch(
        trimEpoch: Int,
        foreground: Boolean,
        clearPreviewCache: () -> Unit,
        clearGuide: () -> Unit,
    ) {
        if (trimEpoch != observedTrim) {
            clearPreviewCache()
            clearGuide()
            observedTrim = trimEpoch
            if (foreground) trimBlocked = true
        }
    }

    fun onForegroundChanged(foreground: Boolean) {
        if (!foreground) trimBlocked = false
    }

    /** Returns false when exportPaused retains the active save and must not reset or reopen preview. */
    fun resetForNewSession(clearGuide: () -> Unit): Boolean {
        // Background, trim and retry discard the display; magnification restarts at Fit.
        resetPreviewZoom()
        if (exportPaused) {
            input = null
            return false
        }
        clearGuide()
        input = null
        save = null
        saveState = null
        error = null
        notice = null
        metadataRestored = false
        editor = editor.suspendForLifecycle()
        return true
    }

    fun adoptActiveGpuSave(retained: ManualDevelopPhotoRollRenderer.ActiveGpuSave) {
        save = retained.save
        saveState = retained.save.snapshot
        exportPaused = true
        metadataRestored = true
        bookmark = bookmark.bound(retained.source, retained.values)
        editor = checkNotNull(DevelopStrengthEditor.empty(retained.values).bind(retained.source))
    }

    fun adoptLoadedInput(loaded: ManualDevelopPhotoRollRenderer.GpuInput) {
        input = loaded
        bookmark = bookmark.bound(loaded.original.reference, loaded.values)
        editor = checkNotNull(DevelopStrengthEditor.empty(loaded.values).bind(loaded.original.reference))
    }

    fun pauseForRetainedSave(
        retained: PhotoRollJpegSaveOwner,
        source: SharedOriginalReference,
        values: PhotoEditValues,
    ) {
        save = retained
        saveState = retained.snapshot
        exportPaused = true
        metadataRestored = true
        bookmark = bookmark.withValues(values)
        editor = checkNotNull(DevelopStrengthEditor.empty(values).bind(source))
    }

    fun applyRestoredValues(source: SharedOriginalReference, values: PhotoEditValues) {
        bookmark = bookmark.withValues(values)
        editor = checkNotNull(DevelopStrengthEditor.empty(values).bind(source))
    }

    fun onPresented(presented: PhotoEditValues?, hasFailure: Boolean) {
        editor = gpuPresentedEditor(editor, presented, error != null || hasFailure)
    }

    fun commit(next: DevelopStrengthEditor) {
        editor = next
        bookmark = bookmark.withValues(next.requestedValues)
    }

    fun beginEdit() {
        if (!exportPaused && !saving && !savingRecipe) {
            editor = editor.begin(.01, adjustments = true)
        }
    }

    fun changeEdit(token: PhotoEditInputToken, parameter: PhotoEditParameter, value: Double) {
        if (!savingRecipe) editor = editor.change(token, parameter, value)
    }

    fun resetEdit(token: PhotoEditInputToken) {
        if (!savingRecipe) {
            val next = editor.reset(token)
            commit(next.session?.let { next.apply(it.inputToken) } ?: next)
        }
    }

    fun applyEdit(token: PhotoEditInputToken) {
        if (!savingRecipe) commit(editor.apply(token))
    }

    fun cancelEdit(token: PhotoEditInputToken) {
        if (!savingRecipe) commit(editor.cancel(token))
    }

    fun handleBack(back: () -> Unit) {
        if (!savingRecipe) editor.session?.let { cancelEdit(it.inputToken) } ?: back()
    }

    fun leaveIfAllowed(back: () -> Unit) {
        if (!savingRecipe) back()
    }

    /** Re-checked at the tap: a save or recipe hold accepted in the same frame keeps this photo. */
    fun canStep(foreground: Boolean): Boolean =
        developStepAllowed(foreground, editor.session != null, savingRecipe, saving)

    fun stepIfAllowed(foreground: Boolean, target: String?, step: (String) -> Unit) {
        if (target != null && canStep(foreground)) step(target)
    }

    fun closeEdit(
        token: PhotoEditInputToken,
        presented: PhotoEditValues?,
        problem: Throwable?,
        recipes: AndroidPhotoEditRecipes,
        scope: CoroutineScope,
    ) {
        if (savingRecipe || presented != editor.requestedValues || problem != null) return
        val next = editor.close(token)
        if (next === editor) return
        val original = editor.original ?: return
        val current = editor.ticket
        val write = recipes.save(original, next.requestedValues)
        savingRecipe = true
        scope.launch {
            try {
                withContext(NonCancellable + Dispatchers.IO) { write.get() }
                if (editor.accepts(current)) {
                    editor = next
                    showNotice("調整設定をこの端末に保持しました。JPEGの保存とは別です。", CaptureChromeTone.ACCEPTED)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                showNotice("調整設定の保持を確認できません。閉じる操作を再試行してください", CaptureChromeTone.FAILURE)
            } finally {
                savingRecipe = false
            }
        }
    }

    fun openRecoveryChoices(canRecover: Boolean) {
        if (canRecover) recoveryChoices = true
    }

    fun dismissRecoveryChoices() {
        if (!saving) recoveryChoices = false
    }

    fun confirmRecovery(
        context: Context,
        sessionScope: DevelopPreviewSessionScope,
        scope: CoroutineScope,
    ) {
        val old = save ?: return
        recoveryChoices = false
        saving = true
        scope.launch {
            try {
                exportPaused = true
                sessionScope.session?.close()
                withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                val next = withContext(Dispatchers.IO) { old.requestExplicitRecovery { sessionScope.cancellation.isCanceled } }
                    ?: throw PhotoRollSourceFailure("この保存は再書き出しできません")
                ensureActive()
                sessionScope.cancellation.throwIfCanceled()
                if (save !== old) return@launch
                save = next
                saveState = next.snapshot
                next.startForegroundSave(context)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                showNotice("再書き出しの受付を確認できません。前回の記録を保留しています", CaptureChromeTone.FAILURE)
            } finally {
                saving = false
            }
        }
    }

    fun recheckRecovery(
        sessionScope: DevelopPreviewSessionScope,
        scope: CoroutineScope,
    ) {
        val old = save ?: return
        recoveryChoices = false
        saving = true
        rechecking = true
        scope.launch {
            try {
                exportPaused = true
                sessionScope.session?.close()
                withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                val result = withContext(Dispatchers.IO) { old.recheckPublication { sessionScope.cancellation.isCanceled } }
                ensureActive()
                if (save === old) saveState = result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                showNotice("保存結果を確認できません。保留を維持します", CaptureChromeTone.FAILURE)
            } finally {
                saving = false
                rechecking = false
            }
        }
    }

    fun saveOrOpen(
        canSave: Boolean,
        context: Context,
        sessionScope: DevelopPreviewSessionScope,
        scope: CoroutineScope,
    ) {
        if (!canSave || saving || savingRecipe) return
        // Re-read the live run: a re-detection started in the same frame must not overlap a render.
        if (gpuSaveBlockedByFaceRedetect(sessionScope.faceRun.running != null, saveState?.phase)) return
        val owner = save ?: return
        val openAfterCheck = saveState?.phase == PhotoRollSavePhase.PUBLISHED
        rechecking = saveState?.phase in setOf(PhotoRollSavePhase.PUBLISHED, PhotoRollSavePhase.UNCONFIRMED)
        saving = true
        scope.launch {
            try {
                if (!openAfterCheck) {
                    Original24Resources.requireAvailable(context)
                    exportPaused = true
                    // Do not overlap the preview texture budget with original-size export.
                    sessionScope.session?.close()
                    withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                    ensureActive()
                    sessionScope.cancellation.throwIfCanceled()
                    if (save !== owner) return@launch
                    if (owner.startForegroundSave(context)) return@launch
                }
                val result = withContext(Dispatchers.IO) { owner.advance { sessionScope.cancellation.isCanceled } }
                ensureActive()
                if (save === owner) {
                    saveState = result
                    if (result.phase == PhotoRollSavePhase.PUBLISHED && result.uri != null) try {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(result.uri), "image/jpeg")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                        )
                    } catch (_: Exception) {
                        showNotice("保存したJPEGを開けませんでした。対応する写真アプリを確認してください", CaptureChromeTone.FAILURE)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure
            } finally {
                saving = false
                rechecking = false
            }
        }
    }

    fun retryPreview(
        foreground: Boolean,
        problem: Throwable?,
        sessionFailed: Boolean,
        clearGuide: () -> Unit,
        clearPreviewCache: () -> Unit,
        releaseUnusedMemory: () -> Unit,
        requireMemoryAvailable: () -> Unit,
    ) {
        if (foreground && !savingRecipe && !saving) {
            clearPreviewCache()
            clearGuide()
            if (problem is Original24MemoryUnavailable) {
                try {
                    releaseUnusedMemory()
                    requireMemoryAvailable()
                    error = null
                    if (gpuMemoryRetryNeedsReopen(exportPaused, input != null, sessionFailed)) {
                        trimBlocked = false
                        retry++
                    }
                } catch (failure: Exception) {
                    error = failure
                } catch (failure: OutOfMemoryError) {
                    error = Original24MemoryUnavailable(failure)
                }
            } else {
                trimBlocked = false
                retry++
            }
        }
    }

    fun resumePreview(foreground: Boolean) {
        if (foreground && !saving && !savingRecipe && gpuSaveCanResumePreview(saveState?.phase, exportPaused)) {
            val owner = save
            if (owner != null && !owner.canCancelForegroundSave && gpuSaveCanResumePreview(owner.snapshot.phase, exportPaused)) {
                exportPaused = false
                retry++
            }
        }
    }

    fun redetectFaces(
        faceRedetectEnabled: Boolean,
        renderer: ManualDevelopPhotoRollRenderer,
        sessionScope: DevelopPreviewSessionScope,
        scope: CoroutineScope,
        onDetectorNotReady: () -> Unit = FaceModelInstall.shared::onDetectorNotReady,
    ) {
        val loaded = input ?: return
        if (!faceRedetectEnabled) return
        val next = sessionScope.faceRun.begin() ?: return
        val run = checkNotNull(next.running)
        val signal = CancellationSignal()
        val commit = FaceRedetectCommit(onCancel = signal::cancel)
        sessionScope.faceSignal.set(commit)
        sessionScope.faceRun = next
        notice = null
        val owner = sessionScope.session
        scope.launch {
            var result: GpuPhotoAnalysis? = null
            var cancelled = false
            try {
                result = withContext(Dispatchers.IO) { renderer.redetectFaces(loaded, signal, admitWrite = commit::claimWrite) }
            } catch (stopped: CancellationException) {
                commit.cancel()
                throw stopped
            } catch (_: android.os.OperationCanceledException) {
                cancelled = true
            } catch (_: Exception) {
                cancelled = signal.isCanceled
            }
            // This photo's session was closed (retry, other photo, background): nothing to replace or report.
            if (sessionScope.cancellation.isCanceled) return@launch
            // The model is still missing: offer the explicit request again instead of "obtained".
            if (result?.faceAnalysis?.status == FaceAnalysisStatus.NOT_READY) {
                onDetectorNotReady()
            }
            val (state, outcome) = sessionScope.faceRun.finish(run, result?.faceAnalysis, cancelled) ?: return@launch
            sessionScope.faceRun = state
            sessionScope.faceSignal.compareAndSet(commit, null)
            // The preview uses the same faces as the next save (the stored result was replaced).
            if (outcome in setOf(FaceRedetectOutcome.REPLACED_FACES, FaceRedetectOutcome.REPLACED_NONE) &&
                owner != null && !exportPaused && input === loaded) {
                val analysis = requireNotNull(result)
                sessionScope.redetectedAnalysis = analysis
                owner.renderer.openPhoto(loaded.input, analysis = analysis)
            }
            val (text, tone) = developFaceRedetectNotice(outcome)
            showNotice(text, tone)
        }
    }

    fun cancelFaceRedetect(sessionScope: DevelopPreviewSessionScope) {
        if (sessionScope.faceRun.running != null) {
            // Too late: the replacement is already stored, so the run reports it instead of "kept".
            if (sessionScope.faceSignal.get()?.cancel() == false) return
            sessionScope.faceSignal.set(null)
            sessionScope.faceRun = sessionScope.faceRun.cancel()
            val (text, tone) = developFaceRedetectNotice(FaceRedetectOutcome.CANCELLED)
            showNotice(text, tone)
        }
    }

    fun deriveSnapshot(
        foreground: Boolean,
        sessionScope: DevelopPreviewSessionScope,
        failure: Throwable?,
        presented: PhotoEditValues?,
        foregroundSaveState: ForegroundSaveMessageState,
        faceModelInstall: FaceModelInstallState = FaceModelInstallState(),
    ): DevelopEditorDerivedSnapshot = deriveDevelopEditorSnapshot(
        DevelopEditorDerivationInput(
            foreground = foreground,
            trimBlocked = trimBlocked,
            hasInput = input != null,
            presented = presented,
            failure = failure,
            error = error,
            editor = editor,
            exportPaused = exportPaused,
            metadataRestored = metadataRestored,
            saving = saving,
            savingRecipe = savingRecipe,
            rechecking = rechecking,
            justPublished = justPublished,
            notice = notice,
            noticeTone = noticeTone,
            hasSaveOwner = save != null,
            saveCanCancelForeground = save?.canCancelForegroundSave == true,
            saveIsExplicitRecoveryRequest = save?.isExplicitRecoveryRequest == true,
            saveState = saveState,
            faceRedetecting = sessionScope.faceRun.running != null,
            exactPresented = sessionScope.exactPresented,
            foregroundSaveState = foregroundSaveState,
            shownFaces = sessionScope.faceRun.faces ?: input?.analysis?.faceAnalysis,
            faceModelInstall = faceModelInstall,
        ),
    )
}
