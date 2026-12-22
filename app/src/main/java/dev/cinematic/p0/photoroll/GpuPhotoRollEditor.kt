package dev.cinematic.p0.photoroll

import dev.cinematic.p0.*
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import dev.cinematic.p0.gpu.preview.*
import dev.cinematic.p0.photoedit.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow

internal const val DevelopInfoLimitations = "色は暫定で、24MP 以下の対応 DNG のみ読み込めます。"

/** Product editor ownership for the default GPU path. The CPU editor and its draft actor are unchanged.
 * Input open and committed save-generation preparation are separate from the latest-value GL mailbox. */
@Composable internal fun GpuPhotoRollEditor(repository: PhotoRollRepository, renderer: ManualDevelopPhotoRollRenderer,
    source: String, fromFiles: Boolean, name: String, foreground: Boolean,
    publications: StateFlow<GpuInputPublication>, trimEpoch: Int, back: () -> Unit, modifier: Modifier = Modifier,
    createSession: (android.content.res.AssetManager) -> GpuPhotoRollSession = { GpuPhotoRollSession(it) },
    /** Loaded neighbouring DNGs; null hides the previous/next buttons. */
    stepTargets: DevelopStepTargets? = null,
    step: (String) -> Unit = {},
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val recipes = remember(context) { AndroidPhotoEditRecipes(context) }
    val scope = rememberCoroutineScope()
    val guideHandler = remember { Handler(Looper.getMainLooper()) }
    val bookmarkState = rememberSaveable(source, stateSaver = DevelopRecipeBookmarkSaver) {
        mutableStateOf(DevelopRecipeBookmark())
    }
    val holder = remember(source) { DevelopEditorStateHolder(bookmarkState, initialTrimEpoch = trimEpoch) }
    val active = holder.isActive(foreground)
    // Invariant: exportPaused is intentionally excluded from remember keys so saving closes explicitly
    // and only explicit resume (exportPaused = false; retry++) creates a new session.
    val session = remember(source, holder.retry, active) {
        if (active && !holder.exportPaused) createSession(context.assets) else null
    }
    val sessionScope = remember(session) { DevelopPreviewSessionScope.create(session, guideHandler) }
    // Face frames follow the capture face focus setting (read again when the screen returns to the front).
    val faceFocus = remember(context, foreground) { CapturePreferences(context).faceFocus() }
    DisposableEffect(sessionScope) {
        onDispose { sessionScope.dispose(renderer) }
    }
    // UI_HIDDEN and more severe trims release only this preview owner, never foreground export.
    LaunchedEffect(trimEpoch) {
        holder.onTrimEpoch(
            trimEpoch = trimEpoch,
            foreground = foreground,
            clearPreviewCache = renderer::clearInitialPreviewCache,
            clearGuide = sessionScope::clearInitialGuide,
        )
    }
    LaunchedEffect(foreground) { holder.onForegroundChanged(foreground) }
    LaunchedEffect(session) {
        // Background/trim must not discard the retained save or implicitly reopen its preview.
        if (!holder.resetForNewSession(sessionScope::clearInitialGuide)) return@LaunchedEffect
        if (session == null) return@LaunchedEffect
        val bookmark = holder.bookmark
        val savedValues = bookmark.values
        val restore = !bookmark.recipeLoaded
        val identity = bookmark.identity
        val contract = bookmark.contract
        val cancellation = sessionScope.cancellation
        try {
            // Reopening A while its own FGS owns it must not bypass the explicit resume contract.
            renderer.activeGpuSave(source)?.let { retained ->
                holder.adoptActiveGpuSave(retained)
                session.close()
                withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                return@LaunchedEffect
            }
            withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
            val deadline = GpuInputRequestDeadline(nowMillis = SystemClock::elapsedRealtime)
            var loading: Deferred<Result<ManualDevelopPhotoRollRenderer.GpuInput>>? = null
            coroutineScope {
                try {
                    awaitGpuInputReadiness(
                        publications,
                        session.renderer.surfaceAttached,
                        deadline,
                        checkMemoryAdmission = {
                            dev.cinematic.p0.jpegrender.original.Original24Resources.requireAvailable(
                                context,
                                dev.cinematic.p0.jpegrender.original.Original24MemoryStage.ORIGINAL_DECODE,
                            )
                        },
                    ) {
                        val admitted = CompletableDeferred<GpuInputAdmissionResult>()
                        loading = async(Dispatchers.IO) {
                            gpuPhotoRollInputResult {
                                renderer.openGpu(
                                    repository,
                                    Uri.parse(source),
                                    fromFiles,
                                    cancellation,
                                    deadline,
                                    { admitted.complete(GpuInputAdmissionResult(it)) },
                                    guide = sessionScope.guideHandoff::offer,
                                ) { original ->
                                    if (restore) recipes.read(original.reference) ?: PhotoAdjustmentPolicy.defaults
                                    else {
                                        PhotoEditRestoration.requireMatches(original.reference, identity, contract)
                                        savedValues
                                    }
                                }
                            }.also { result ->
                                result.exceptionOrNull()?.let { admitted.complete(GpuInputAdmissionResult(it)) }
                            }
                        }
                        admitted
                    }
                } catch (cancelled: CancellationException) {
                    cancellation.cancel()
                    throw cancelled
                } catch (failure: Exception) {
                    // The timeout is visible now, even while structured cancellation is waiting
                    // for a blocked native/queue owner to acknowledge release. Never admit later.
                    cancellation.cancel()
                    currentCoroutineContext().ensureActive()
                    holder.error = failure
                    throw failure
                }
                val loaded = checkNotNull(loading).await().getOrThrow()
                ensureActive()
                cancellation.throwIfCanceled()
                holder.adoptLoadedInput(loaded)
                loaded.retainedSave?.takeIf { gpuSaveMustPauseLoadedPreview(it.snapshot.phase) }?.let { retained ->
                    if (retained.snapshot.phase !in setOf(PhotoRollSavePhase.HOLD, PhotoRollSavePhase.UNCONFIRMED) &&
                        (retained.appliedStrength != loaded.values.strength ||
                            retained.appliedAdjustments != PhotoAdjustmentPolicy.adjustments(loaded.values))) {
                        throw PhotoRollSourceFailure("前の保存が未確定です。保存状態を確認してください")
                    }
                    val adjustments = requireNotNull(retained.appliedAdjustments)
                    val values = PhotoEditValues(requireNotNull(retained.appliedStrength), adjustments.warmth, adjustments.exposureEv)
                    holder.pauseForRetainedSave(retained, loaded.original.reference, values)
                    session.close()
                    withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                    return@coroutineScope
                }
                session.submit(loaded.values)
                session.renderer.openPhoto(loaded.input, analysis = loaded.analysis)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            holder.error = failure
        } catch (failure: OutOfMemoryError) {
            currentCoroutineContext().ensureActive()
            holder.error = dev.cinematic.p0.jpegrender.original.Original24MemoryUnavailable(failure)
        }
    }
    val failure by session?.failure?.collectAsState() ?: remember { mutableStateOf<Throwable?>(null) }
    val presented by session?.presented?.collectAsState() ?: remember { mutableStateOf<PhotoEditValues?>(null) }
    LaunchedEffect(failure) {
        if (failure != null) sessionScope.cancelIo()
    }
    val ticket = holder.editor.ticket
    LaunchedEffect(presented, ticket) {
        if (presented != null && holder.input?.values == presented) {
            sessionScope.markExactPresented()
        }
        holder.onPresented(presented, failure != null)
    }
    // The image is already submitted above. A queued metadata read must not delay photo B's
    // display/cancellation while photo A exports; only editing/saving waits for its authority.
    LaunchedEffect(holder.input, session) {
        val loaded = holder.input ?: return@LaunchedEffect
        if (session == null || holder.exportPaused) return@LaunchedEffect
        try {
            val restored = withContext(Dispatchers.IO) { renderer.restoreGpuSave(loaded, sessionScope.cancellation) }
            ensureActive()
            if (restored != null) {
                if (gpuSaveMustPauseLoadedPreview(restored.snapshot.phase) &&
                    restored.snapshot.phase !in setOf(PhotoRollSavePhase.HOLD, PhotoRollSavePhase.UNCONFIRMED) &&
                    (restored.appliedStrength != loaded.values.strength ||
                        restored.appliedAdjustments != PhotoAdjustmentPolicy.adjustments(loaded.values))) {
                    throw PhotoRollSourceFailure("前の保存が未確定です。保存状態を確認してください")
                }
                holder.save = restored
                holder.saveState = restored.snapshot
                if (restored.snapshot.phase in setOf(PhotoRollSavePhase.CANCELLED, PhotoRollSavePhase.HOLD, PhotoRollSavePhase.UNCONFIRMED) ||
                    restored.isExplicitRecoveryRequest && restored.snapshot.phase == PhotoRollSavePhase.READY) {
                    val adjustments = requireNotNull(restored.appliedAdjustments)
                    val values = PhotoEditValues(
                        requireNotNull(restored.appliedStrength),
                        adjustments.warmth,
                        adjustments.exposureEv,
                    )
                    holder.applyRestoredValues(loaded.original.reference, values)
                    session.submit(values)
                }
                if (gpuSaveMustPauseLoadedPreview(restored.snapshot.phase)) {
                    holder.exportPaused = true
                    session.close()
                    withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                }
            }
            holder.metadataRestored = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            holder.error = failure
        }
    }
    // No original read, bitmap, coarse pass or save generation is performed for pointer ticks.
    // Only an accepted release/reset/cancel changes the immutable save-generation request.
    LaunchedEffect(ticket, holder.input, session, holder.metadataRestored) {
        val loaded = holder.input ?: return@LaunchedEffect
        if (!holder.metadataRestored) return@LaunchedEffect
        if (holder.save?.isExplicitRecoveryRequest == true && holder.save?.snapshot?.phase == PhotoRollSavePhase.READY) return@LaunchedEffect
        if (session == null || (holder.save?.appliedStrength == ticket.values.strength &&
            holder.save?.appliedAdjustments == PhotoAdjustmentPolicy.adjustments(ticket.values))) return@LaunchedEffect
        holder.save = null
        holder.saveState = null
        try {
            val prepared = withContext(Dispatchers.IO) { renderer.prepareGpuSave(loaded, ticket.values, sessionScope.cancellation) }
            ensureActive()
            if (holder.editor.accepts(ticket)) {
                holder.save = prepared
                holder.saveState = prepared.snapshot
                // Save metadata remains serialized. Loading a new preview never waits for export.
                // A retained failed/held generation still requires explicit recovery, as before.
                if (gpuSaveMustPauseLoadedPreview(prepared.snapshot.phase)) {
                    holder.exportPaused = true
                    session.close()
                    withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (holder.editor.accepts(ticket)) holder.error = failure
        }
    }
    LaunchedEffect(holder.save, foreground) {
        val owner = holder.save ?: return@LaunchedEffect
        if (foreground) {
            var previous = owner.snapshot.phase
            owner.snapshots.collect {
                if (previous == PhotoRollSavePhase.SAVING && it.phase == PhotoRollSavePhase.PUBLISHED) holder.justPublished = true
                previous = it.phase
                holder.saveState = it
            }
        }
    }
    LaunchedEffect(holder.justPublished) {
        if (holder.justPublished) { delay(4000); holder.justPublished = false }
    }
    LaunchedEffect(holder.notice, holder.noticeTone) {
        if (holder.notice != null && holder.noticeTone != CaptureChromeTone.FAILURE) { delay(4000); holder.notice = null }
    }
    BackHandler { holder.handleBack(back) }
    val faceModelInstall by dev.cinematic.p0.face.FaceModelInstall.shared.state.collectAsState()
    val openedFaceStatus = holder.input?.analysis?.faceAnalysis?.status
    LaunchedEffect(holder.input) {
        // A fresh open that is still NOT_READY means an earlier "obtained" no longer holds.
        if (openedFaceStatus == dev.cinematic.p0.face.FaceAnalysisStatus.NOT_READY) {
            dev.cinematic.p0.face.FaceModelInstall.shared.onDetectorNotReady()
        }
    }
    val foregroundMessageBinding = rememberForegroundSaveMessages(holder.save, foreground)
    val derived = holder.deriveSnapshot(
        foreground,
        sessionScope,
        failure,
        presented,
        foregroundMessageBinding.state,
        faceModelInstall,
    )
    val activeGpuSession = session.takeUnless { holder.exportPaused }
    val previewScopeToken = remember(derived.effectiveForeground, activeGpuSession) { Any() }
    if (holder.recoveryChoices) CaptureDialog(
        MessageDialog(
            "前回の保存結果を確認できません",
            "保存先に JPEG がある可能性があります。保存し直す場合は、前回と同じ設定で別の JPEG を作ります。原本と前回の記録は保持します。",
            MessageControl(MessageAction.CLOSE, "今は保存しない", enabled = !holder.saving),
            MessageControl(MessageAction.CONFIRM, "重複の可能性はあるが保存し直す", enabled = foreground && !holder.saving && !holder.savingRecipe),
            confirmationLast = true,
        ),
        onDismissRequest = { holder.dismissRecoveryChoices() },
        modifier = Modifier.captureRotatedContent(LocalCaptureAngle.current, LocalCaptureHorizontal.current),
        onAction = { action ->
            when (action) {
                MessageAction.CONFIRM -> holder.confirmRecovery(context, sessionScope, scope)
                MessageAction.CLOSE -> holder.dismissRecoveryChoices()
                else -> Unit
            }
        },
    ) {
        CaptureTextAction(
            MessageControl(
                MessageAction.RECHECK_SAVE,
                "もう一度確認",
                enabled = foreground && !holder.saving && !holder.savingRecipe,
            ),
            onAction = { holder.recheckRecovery(sessionScope, scope) },
        )
    }
    val saveAction = { holder.saveOrOpen(derived.canSave, context, sessionScope, scope) }
    val retryAction = {
        holder.retryPreview(
            foreground = foreground,
            problem = derived.problem,
            sessionFailed = failure != null,
            clearGuide = sessionScope::clearInitialGuide,
            clearPreviewCache = renderer::clearInitialPreviewCache,
            releaseUnusedMemory = renderer::releaseUnusedMemoryForRetry,
            requireMemoryAvailable = { dev.cinematic.p0.jpegrender.original.Original24Resources.requireAvailable(context) },
        )
    }
    val shownFaces = sessionScope.faceRun.faces ?: holder.input?.analysis?.faceAnalysis
    val faceRedetect = developFaceRedetectControl(faceFocus, shownFaces, enabled = derived.faceRedetectEnabled)
    // After the model was obtained, a NOT_READY photo is re-detected explicitly even without the face focus setting.
    val modelReadyForRedetect = shownFaces?.status == dev.cinematic.p0.face.FaceAnalysisStatus.NOT_READY &&
        faceModelInstall.phase == dev.cinematic.p0.face.FaceModelInstallPhase.INSTALLED
    PhotoRollDevelopView(
        uiState = DevelopScreenState(
            name = name,
            mode = PhotoRollPreviewMode.MANUAL_DEVELOP,
            editor = holder.editor,
            phase = derived.phase,
            foreground = derived.effectiveForeground,
            save = DevelopSaveUiState(
                savePhase = holder.saveState?.phase,
                savePending = derived.savePending,
                saveEnabled = derived.canSave,
                beginEnabled = derived.beginEnabled,
                presentation = derived.productSave,
            ),
            preview = DevelopPreviewUiState(
                gpuSession = activeGpuSession,
                gpuReady = derived.gpuReady,
                gpuPresentedValues = presented,
                initialGuide = sessionScope.initialGuide.takeIf { derived.showInitialGuide },
                faceFrames = holder.input?.let { developFaceFrames(faceFocus, shownFaces, it.input.width, it.input.height) },
                faceRedetect = faceRedetect,
                imageSize = holder.input?.let { androidx.compose.ui.unit.IntSize(it.input.width, it.input.height) },
                zoom = holder.previewZoom,
            ),
            messages = DevelopMessagesUiState(
                productMessages = derived.productMessages,
                productFailureFallback = derived.productFailureFallback,
            ),
            chrome = holder.chrome,
            comparingScopeMatches = holder.isComparingScopeCurrent(previewScopeToken),
            step = stepTargets?.let { developStepUiState(it, holder.canStep(foreground)) },
        ),
        actions = DevelopActions(
            readEditor = { holder.editor },
            onBack = { holder.leaveIfAllowed(back) },
            onSave = saveAction,
            onBeginEdit = { holder.beginEdit() },
            onChange = { token, parameter, value -> holder.changeEdit(token, parameter, value) },
            onReset = { token -> holder.resetEdit(token) },
            onApply = { token -> holder.applyEdit(token) },
            onCancel = { token -> holder.cancelEdit(token) },
            onCloseEdit = { token -> holder.closeEdit(token, presented, derived.problem, recipes, scope) },
            onProductAction = { action ->
                when (action) {
                    MessageAction.BACK_TO_LIST -> holder.leaveIfAllowed(back)
                    MessageAction.RETRY -> retryAction()
                    MessageAction.CONFIRM -> saveAction()
                    MessageAction.RESUME_PREVIEW -> holder.resumePreview(foreground)
                    MessageAction.RECHECK_SAVE -> holder.openRecoveryChoices(derived.presentationState.canRecover)
                    MessageAction.REDETECT_FACES -> holder.redetectFaces(
                        faceRedetect?.enabled == true || (modelReadyForRedetect && derived.faceRedetectEnabled),
                        renderer,
                        sessionScope,
                        scope,
                    )
                    MessageAction.CANCEL_FACE_REDETECT -> holder.cancelFaceRedetect(sessionScope)
                    MessageAction.INSTALL_FACE_MODEL -> if (foreground) {
                        holder.notice = null
                        dev.cinematic.p0.face.FaceModelInstall.shared.request(context)
                    }
                    else -> foregroundMessageBinding.onAction(action)
                }
            },
            onToggleInfo = { holder.toggleInfo() },
            onDismissInfo = { holder.dismissInfo() },
            onSelectParameter = { holder.selectParameter(it) },
            onSetComparing = { holder.setComparing(it, previewScopeToken) },
            onZoomChange = { holder.updatePreviewZoom(it) },
            onPrevious = { holder.stepIfAllowed(foreground, stepTargets?.previous, step) },
            onNext = { holder.stepIfAllowed(foreground, stepTargets?.next, step) },
        ),
        modifier = modifier,
        info = {
            if (dev.cinematic.p0.CAPTURE_DIAGNOSTICS_AVAILABLE && derived.diagnosticsEnabled) {
                holder.input?.let { FaceDiagnosticSheet(renderer, it) }
            }
            DevelopPhotoInfoContent(
                developPhotoInfoRows(
                    DevelopPhotoInfoInput(
                        outputWidth = holder.input?.geometry?.outputWidth ?: holder.save?.width?.takeIf { it > 0 },
                        outputHeight = holder.input?.geometry?.outputHeight ?: holder.save?.height?.takeIf { it > 0 },
                        captureMetadata = holder.input?.captureMetadata ?: DevelopCaptureMetadata.EMPTY,
                        faceAnalysis = shownFaces,
                        baseEvSource = (sessionScope.redetectedAnalysis ?: holder.input?.analysis)?.baseEvSource,
                    ),
                ),
            )
            Text(DevelopInfoLimitations, style = CaptureDesign.Body, color = CaptureDesign.Muted)
        },
    )
}
