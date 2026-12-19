package dev.cinematic.p0.photoroll

import android.content.Intent
import dev.cinematic.p0.*
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import dev.cinematic.p0.gpu.*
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
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val recipes = remember(context) { AndroidPhotoEditRecipes(context) }
    val scope = rememberCoroutineScope()
    var retry by remember { mutableIntStateOf(0) }
    var trimBlocked by remember { mutableStateOf(false) }
    var observedTrim by remember { mutableIntStateOf(trimEpoch) }
    var savedStrength by rememberSaveable { mutableDoubleStateOf(.5) }
    var savedWarmth by rememberSaveable { mutableDoubleStateOf(0.0) }
    var savedExposure by rememberSaveable { mutableDoubleStateOf(0.0) }
    var savedIdentity by rememberSaveable { mutableStateOf<String?>(null) }
    var savedContract by rememberSaveable { mutableStateOf<String?>(null) }
    var recipeLoaded by rememberSaveable { mutableStateOf(false) }
    var editor by remember { mutableStateOf(DevelopStrengthEditor.empty(PhotoEditValues(savedStrength, savedWarmth, savedExposure))) }
    var input by remember { mutableStateOf<ManualDevelopPhotoRollRenderer.GpuInput?>(null) }
    var error by remember { mutableStateOf<Throwable?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeTone by remember { mutableStateOf(CaptureChromeTone.FAILURE) }
    var savingRecipe by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var rechecking by remember { mutableStateOf(false) }
    var justPublished by remember { mutableStateOf(false) }
    var exportPaused by remember { mutableStateOf(false) }
    var save by remember { mutableStateOf<PhotoRollJpegSaveOwner?>(null) }
    var saveState by remember { mutableStateOf<PhotoRollSaveSnapshot?>(null) }
    var metadataRestored by remember { mutableStateOf(false) }
    var recoveryChoices by remember { mutableStateOf(false) }
    val active = foreground && !trimBlocked
    val session = remember(source, retry, active) {
        if (active && !exportPaused) createSession(context.assets) else null
    }
    val cancellation = remember(session) { CancellationSignal() }
    var initialGuide by remember(session) { mutableStateOf<InitialPreviewFrame?>(null) }
    var exactPresented by remember(session) { mutableStateOf(false) }
    val guideHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    val guideHandoff = remember(session) { InitialPreviewHandoff(
        post = { block -> guideHandler.post { block() } },
        eligible = { !cancellation.isCanceled && session?.presented?.value == null },
        publish = { initialGuide = it }) }
    // Face frames follow the capture face focus setting (read again when the screen returns to the front).
    val faceFocus = remember(context, foreground) { CapturePreferences(context).faceFocus() }
    var redetectedAnalysis by remember(session) { mutableStateOf<dev.cinematic.p0.gpu.GpuPhotoAnalysis?>(null) }
    var faceRun by remember(session) { mutableStateOf(DevelopFaceRedetection()) }
    val faceSignal = remember(session) { arrayOfNulls<FaceRedetectCommit>(1) }
    DisposableEffect(session) {
        onDispose { faceSignal[0]?.cancel(); guideHandoff.close(); cancellation.cancel(); session?.retireForReuse(); renderer.discardTransientInputs() }
    }
    // UI_HIDDEN and more severe trims release only this preview owner, never foreground export.
    LaunchedEffect(trimEpoch) {
        if (trimEpoch != observedTrim) {
            renderer.clearInitialPreviewCache()
            initialGuide = null
            observedTrim = trimEpoch
            if (foreground) trimBlocked = true
        }
    }
    LaunchedEffect(foreground) { if (!foreground) trimBlocked = false }
    LaunchedEffect(session) {
        // Background/trim must not discard the retained save or implicitly reopen its preview.
        if (exportPaused) { input = null; return@LaunchedEffect }
        initialGuide = null
        input = null; save = null; saveState = null; error = null; notice = null; metadataRestored = false
        editor = editor.suspendForLifecycle()
        if (session == null) return@LaunchedEffect
        val savedValues = PhotoEditValues(savedStrength, savedWarmth, savedExposure)
        val restore = !recipeLoaded
        val identity = savedIdentity
        val contract = savedContract
        try {
            // Reopening A while its own FGS owns it must not bypass the explicit resume contract.
            renderer.activeGpuSave(source)?.let { retained ->
                save = retained.save; saveState = retained.save.snapshot; exportPaused = true; metadataRestored = true
                savedStrength = retained.values.strength
                savedWarmth = retained.values.temperature ?: 0.0
                savedExposure = retained.values.brightness ?: 0.0
                savedIdentity = PhotoEditRestoration.identity(retained.source)
                savedContract = PhotoEditRestoration.contract()
                recipeLoaded = true
                editor = checkNotNull(DevelopStrengthEditor.empty(retained.values).bind(retained.source))
                session.close()
                withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                return@LaunchedEffect
            }
            withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
            val deadline = GpuInputRequestDeadline(nowMillis = SystemClock::elapsedRealtime)
            var loading: Deferred<Result<ManualDevelopPhotoRollRenderer.GpuInput>>? = null
            coroutineScope {
                try {
                awaitGpuInputReadiness(publications, session.renderer.surfaceAttached, deadline,
                    checkMemoryAdmission = { dev.cinematic.p0.jpegrender.original.Original24Resources.requireAvailable(
                        context, dev.cinematic.p0.jpegrender.original.Original24MemoryStage.ORIGINAL_DECODE) }) {
                    val admitted = CompletableDeferred<GpuInputAdmissionResult>()
                    loading = async(Dispatchers.IO) {
                        gpuPhotoRollInputResult {
                            renderer.openGpu(repository, Uri.parse(source), fromFiles, cancellation, deadline,
                                { admitted.complete(GpuInputAdmissionResult(it)) }, guide = guideHandoff::offer) { original ->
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
                    error = failure
                    throw failure
                }
                val loaded = checkNotNull(loading).await().getOrThrow()
                ensureActive(); cancellation.throwIfCanceled()
                input = loaded
                recipeLoaded = true
                savedIdentity = PhotoEditRestoration.identity(loaded.original.reference)
                savedContract = PhotoEditRestoration.contract()
                savedStrength = loaded.values.strength
                savedWarmth = loaded.values.temperature ?: 0.0
                savedExposure = loaded.values.brightness ?: 0.0
                editor = checkNotNull(DevelopStrengthEditor.empty(loaded.values).bind(loaded.original.reference))
                loaded.retainedSave?.takeIf { gpuSaveMustPauseLoadedPreview(it.snapshot.phase) }?.let { retained ->
                    if (retained.snapshot.phase !in setOf(PhotoRollSavePhase.HOLD, PhotoRollSavePhase.UNCONFIRMED) &&
                        (retained.appliedStrength != loaded.values.strength ||
                        retained.appliedAdjustments != PhotoAdjustmentPolicy.adjustments(loaded.values)))
                        throw PhotoRollSourceFailure("前の保存が未確定です。保存状態を確認してください")
                    save = retained; saveState = retained.snapshot; exportPaused = true; metadataRestored = true
                    val adjustments = requireNotNull(retained.appliedAdjustments)
                    val values = PhotoEditValues(requireNotNull(retained.appliedStrength), adjustments.warmth, adjustments.exposureEv)
                    savedStrength = values.strength; savedWarmth = values.temperature ?: 0.0; savedExposure = values.brightness ?: 0.0
                    editor = checkNotNull(DevelopStrengthEditor.empty(values).bind(loaded.original.reference))
                    session.close()
                    withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                    return@coroutineScope
                }
                session.submit(loaded.values)
                session.renderer.openPhoto(loaded.input, analysis = loaded.analysis)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { currentCoroutineContext().ensureActive(); error = failure }
        catch (failure: OutOfMemoryError) {
            currentCoroutineContext().ensureActive()
            error = dev.cinematic.p0.jpegrender.original.Original24MemoryUnavailable(failure)
        }
    }
    val failure by session?.failure?.collectAsState() ?: remember { mutableStateOf<Throwable?>(null) }
    val presented by session?.presented?.collectAsState() ?: remember { mutableStateOf<PhotoEditValues?>(null) }
    LaunchedEffect(failure) {
        if (failure != null) cancellation.cancel()
    }
    val ticket = editor.ticket
    LaunchedEffect(presented, ticket) {
        if (presented != null && input?.values == presented) {
            guideHandoff.close(); exactPresented = true; initialGuide = null
        }
        editor = gpuPresentedEditor(editor, presented, error != null || failure != null)
    }
    // The image is already submitted above. A queued metadata read must not delay photo B's
    // display/cancellation while photo A exports; only editing/saving waits for its authority.
    LaunchedEffect(input, session) {
        val loaded = input ?: return@LaunchedEffect
        if (session == null || exportPaused) return@LaunchedEffect
        try {
            val restored = withContext(Dispatchers.IO) { renderer.restoreGpuSave(loaded, cancellation) }
            ensureActive()
            if (restored != null) {
                if (gpuSaveMustPauseLoadedPreview(restored.snapshot.phase) &&
                    restored.snapshot.phase !in setOf(PhotoRollSavePhase.HOLD, PhotoRollSavePhase.UNCONFIRMED) &&
                    (restored.appliedStrength != loaded.values.strength ||
                        restored.appliedAdjustments != PhotoAdjustmentPolicy.adjustments(loaded.values)))
                    throw PhotoRollSourceFailure("前の保存が未確定です。保存状態を確認してください")
                save = restored; saveState = restored.snapshot
                if (restored.snapshot.phase in setOf(PhotoRollSavePhase.CANCELLED, PhotoRollSavePhase.HOLD, PhotoRollSavePhase.UNCONFIRMED) ||
                    restored.isExplicitRecoveryRequest && restored.snapshot.phase == PhotoRollSavePhase.READY) {
                    val adjustments = requireNotNull(restored.appliedAdjustments)
                    val values = PhotoEditValues(requireNotNull(restored.appliedStrength), adjustments.warmth,
                        adjustments.exposureEv)
                    savedStrength = values.strength; savedWarmth = values.temperature ?: 0.0
                    savedExposure = values.brightness ?: 0.0
                    editor = checkNotNull(DevelopStrengthEditor.empty(values).bind(loaded.original.reference))
                    session.submit(values)
                }
                if (gpuSaveMustPauseLoadedPreview(restored.snapshot.phase)) {
                    exportPaused = true
                    session.close()
                    withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                }
            }
            metadataRestored = true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { currentCoroutineContext().ensureActive(); error = failure }
    }
    // No original read, bitmap, coarse pass or save generation is performed for pointer ticks.
    // Only an accepted release/reset/cancel changes the immutable save-generation request.
    LaunchedEffect(ticket, input, session, metadataRestored) {
        val loaded = input ?: return@LaunchedEffect
        if (!metadataRestored) return@LaunchedEffect
        if (save?.isExplicitRecoveryRequest == true && save?.snapshot?.phase == PhotoRollSavePhase.READY) return@LaunchedEffect
        if (session == null || (save?.appliedStrength == ticket.values.strength &&
            save?.appliedAdjustments == PhotoAdjustmentPolicy.adjustments(ticket.values))) return@LaunchedEffect
        save = null; saveState = null
        try {
            val prepared = withContext(Dispatchers.IO) { renderer.prepareGpuSave(loaded, ticket.values, cancellation) }
            ensureActive()
            if (editor.accepts(ticket)) {
                save = prepared; saveState = prepared.snapshot
                // Save metadata remains serialized. Loading a new preview never waits for export.
                // A retained failed/held generation still requires explicit recovery, as before.
                if (gpuSaveMustPauseLoadedPreview(prepared.snapshot.phase)) {
                    exportPaused = true
                    session.close()
                    withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (editor.accepts(ticket)) error = failure
        }
    }
    LaunchedEffect(save, foreground) {
        val owner = save ?: return@LaunchedEffect
        if (foreground) {
            var previous = owner.snapshot.phase
            owner.snapshots.collect {
                if (previous == PhotoRollSavePhase.SAVING && it.phase == PhotoRollSavePhase.PUBLISHED) justPublished = true
                previous = it.phase
                saveState = it
            }
        }
    }
    LaunchedEffect(justPublished) {
        if (justPublished) { delay(4000); justPublished = false }
    }
    LaunchedEffect(notice, noticeTone) {
        if (notice != null && noticeTone != CaptureChromeTone.FAILURE) { delay(4000); notice = null }
    }
    fun commit(next: DevelopStrengthEditor) {
        editor = next
        savedStrength = next.requestedStrength
        savedWarmth = next.requestedValues.temperature ?: 0.0
        savedExposure = next.requestedValues.brightness ?: 0.0
    }
    fun cancelEdit(token: PhotoEditInputToken) { commit(editor.cancel(token)) }
    BackHandler {
        if (!savingRecipe) editor.session?.let { cancelEdit(it.inputToken) } ?: back()
    }
    val problem = failure ?: error
    val gpuFailure = problem?.let { gpuFailurePolicy(it) }
    val ready = active && problem == null && input != null && presented != null
    val phase = when {
        problem != null -> PhotoRollPhase.BLOCKED
        !active -> PhotoRollPhase.PAUSED
        ready || exportPaused -> PhotoRollPhase.DISPLAYED
        else -> PhotoRollPhase.CHECKING
    }
    val problemMessage = gpuPhotoRollProblemMessage(problem, notice)
    val canSave = foreground && (metadataRestored || exportPaused) && !saving && !savingRecipe && editor.session == null && save != null &&
        ((ready && presented == editor.requestedValues && editor.displayedValues == editor.requestedValues) ||
            (exportPaused && gpuSaveCanContinueWithoutPreview(saveState?.phase))) &&
        saveState?.phase in setOf(PhotoRollSavePhase.READY, PhotoRollSavePhase.PUBLISHED,
            PhotoRollSavePhase.UNCONFIRMED, PhotoRollSavePhase.GPU_FAILED, PhotoRollSavePhase.CANCELLED) &&
        !gpuSaveBlockedByFaceRedetect(faceRun.running != null, saveState?.phase)
    val memoryProblem = if (saveState?.phase !in setOf(PhotoRollSavePhase.HOLD, PhotoRollSavePhase.UNCONFIRMED))
        gpuPhotoRollMemoryProblem(problem, foreground && !saving && !savingRecipe) else null
    val confirmRecovery = confirmRecovery@{
                val old = save ?: return@confirmRecovery
                recoveryChoices = false; saving = true
                scope.launch {
                    try {
                        exportPaused = true
                        session?.close()
                        withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                        val next = withContext(Dispatchers.IO) { old.requestExplicitRecovery { cancellation.isCanceled } }
                            ?: throw PhotoRollSourceFailure("この保存は再書き出しできません")
                        ensureActive(); cancellation.throwIfCanceled()
                        if (save !== old) return@launch
                        save = next; saveState = next.snapshot
                        next.startForegroundSave(context)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { noticeTone = CaptureChromeTone.FAILURE; notice = "再書き出しの受付を確認できません。前回の記録を保留しています" }
                    finally { saving = false }
                }
    }
    val recheckRecovery = recheckRecovery@{
                    val old = save ?: return@recheckRecovery
                    recoveryChoices = false; saving = true; rechecking = true
                    scope.launch {
                        try {
                            exportPaused = true; session?.close()
                            withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                            val result = withContext(Dispatchers.IO) { old.recheckPublication { cancellation.isCanceled } }
                            ensureActive()
                            if (save === old) saveState = result
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { noticeTone = CaptureChromeTone.FAILURE; notice = "保存結果を確認できません。保留を維持します" }
                        finally { saving = false; rechecking = false }
                    }
    }
    if (recoveryChoices) CaptureDialog(
        MessageDialog("前回の保存結果を確認できません",
            "保存先に JPEG がある可能性があります。保存し直す場合は、前回と同じ設定で別の JPEG を作ります。原本と前回の記録は保持します。",
            MessageControl(MessageAction.CLOSE, "今は保存しない", enabled = !saving),
            MessageControl(MessageAction.CONFIRM, "重複の可能性はあるが保存し直す", enabled = foreground && !saving && !savingRecipe),
            confirmationLast = true),
        onDismissRequest = { if (!saving) recoveryChoices = false },
        modifier = Modifier.captureRotatedContent(LocalCaptureAngle.current, LocalCaptureHorizontal.current),
        onAction = { action -> when (action) {
            MessageAction.CONFIRM -> confirmRecovery()
            MessageAction.CLOSE -> if (!saving) recoveryChoices = false
            else -> Unit
        } },
    ) {
        CaptureTextAction(MessageControl(MessageAction.RECHECK_SAVE, "もう一度確認",
            enabled = foreground && !saving && !savingRecipe), onAction = { recheckRecovery() })
    }
    val saveAction = saveAction@{
            if (!canSave || saving || savingRecipe) return@saveAction
            // Re-read the live run: a re-detection started in the same frame must not overlap a render.
            if (gpuSaveBlockedByFaceRedetect(faceRun.running != null, saveState?.phase)) return@saveAction
            val owner = save ?: return@saveAction
            val openAfterCheck = saveState?.phase == PhotoRollSavePhase.PUBLISHED
            rechecking = saveState?.phase in setOf(PhotoRollSavePhase.PUBLISHED, PhotoRollSavePhase.UNCONFIRMED)
            saving = true
            scope.launch {
                try {
                    if (!openAfterCheck) {
                        dev.cinematic.p0.jpegrender.original.Original24Resources.requireAvailable(context)
                        exportPaused = true
                        // Do not overlap the preview texture budget with original-size export.
                        session?.close()
                        withContext(Dispatchers.IO) { GpuPhotoRollRetiredOwners.releaseBeforeOpen() }
                        ensureActive(); cancellation.throwIfCanceled()
                        if (save !== owner) return@launch
                        if (owner.startForegroundSave(context)) return@launch
                    }
                    val result = withContext(Dispatchers.IO) { owner.advance { cancellation.isCanceled } }
                    ensureActive()
                    if (save === owner) {
                        saveState = result
                        if (result.phase == PhotoRollSavePhase.PUBLISHED && result.uri != null) try {
                            context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(result.uri), "image/jpeg")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                        } catch (_: Exception) { noticeTone = CaptureChromeTone.FAILURE; notice = "保存したJPEGを開けませんでした。対応する写真アプリを確認してください" }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { error = failure }
                finally { saving = false; rechecking = false }
            }
        }
    val retryAction = { if (foreground && !savingRecipe && !saving) {
            renderer.clearInitialPreviewCache()
            initialGuide = null
            if (problem is dev.cinematic.p0.jpegrender.original.Original24MemoryUnavailable) {
                try {
                    renderer.releaseUnusedMemoryForRetry()
                    dev.cinematic.p0.jpegrender.original.Original24Resources.requireAvailable(context)
                    error = null
                    if (gpuMemoryRetryNeedsReopen(exportPaused, input != null, failure != null)) {
                        trimBlocked = false; retry++
                    }
                } catch (failure: Exception) { error = failure }
                catch (failure: OutOfMemoryError) {
                    error = dev.cinematic.p0.jpegrender.original.Original24MemoryUnavailable(failure)
                }
            } else { trimBlocked = false; retry++ }
        } }
    val resumePreview = {
        if (foreground && !saving && !savingRecipe && gpuSaveCanResumePreview(saveState?.phase, exportPaused)) {
            val owner = save
            if (owner != null && !owner.canCancelForegroundSave && gpuSaveCanResumePreview(owner.snapshot.phase, exportPaused)) {
                exportPaused = false
                retry++
            }
        }
    }
    val shownFaces = faceRun.faces ?: input?.analysis?.faceAnalysis
    val redetectEnabled = ready && !exportPaused && !saving && !savingRecipe && faceRun.running == null
    val faceRedetect = developFaceRedetectControl(faceFocus, shownFaces, enabled = redetectEnabled)
    val faceModelInstall by dev.cinematic.p0.face.FaceModelInstall.shared.state.collectAsState()
    // After the model was obtained, a NOT_READY photo is re-detected explicitly even without the face focus setting.
    val modelReadyForRedetect = shownFaces?.status == dev.cinematic.p0.face.FaceAnalysisStatus.NOT_READY &&
        faceModelInstall.phase == dev.cinematic.p0.face.FaceModelInstallPhase.INSTALLED
    val redetectFaces = redetect@{
        val loaded = input ?: return@redetect
        if (faceRedetect?.enabled != true && !(modelReadyForRedetect && redetectEnabled)) return@redetect
        val next = faceRun.begin() ?: return@redetect
        val run = checkNotNull(next.running)
        val signal = CancellationSignal()
        val commit = FaceRedetectCommit(onCancel = signal::cancel)
        faceSignal[0] = commit
        faceRun = next
        notice = null
        val owner = session
        scope.launch {
            var result: dev.cinematic.p0.gpu.GpuPhotoAnalysis? = null
            var cancelled = false
            try {
                result = withContext(Dispatchers.IO) { renderer.redetectFaces(loaded, signal, admitWrite = commit::claimWrite) }
            } catch (stopped: CancellationException) { commit.cancel(); throw stopped }
            catch (_: android.os.OperationCanceledException) { cancelled = true }
            catch (_: Exception) { cancelled = signal.isCanceled }
            // This photo's session was closed (retry, other photo, background): nothing to replace or report.
            if (cancellation.isCanceled) return@launch
            // The model is still missing: offer the explicit request again instead of "obtained".
            if (result?.faceAnalysis?.status == dev.cinematic.p0.face.FaceAnalysisStatus.NOT_READY)
                dev.cinematic.p0.face.FaceModelInstall.shared.onDetectorNotReady()
            val (state, outcome) = faceRun.finish(run, result?.faceAnalysis, cancelled) ?: return@launch
            faceRun = state
            if (faceSignal[0] === commit) faceSignal[0] = null
            // The preview uses the same faces as the next save (the stored result was replaced).
            if (outcome in setOf(FaceRedetectOutcome.REPLACED_FACES, FaceRedetectOutcome.REPLACED_NONE) &&
                owner != null && !exportPaused && input === loaded) {
                val analysis = requireNotNull(result)
                redetectedAnalysis = analysis
                owner.renderer.openPhoto(loaded.input, analysis = analysis)
            }
            val (text, tone) = developFaceRedetectNotice(outcome)
            noticeTone = tone; notice = text
        }
    }
    val cancelFaceRedetect = cancel@{
        if (faceRun.running != null) {
            // Too late: the replacement is already stored, so the run reports it instead of "kept".
            if (faceSignal[0]?.cancel() == false) return@cancel
            faceSignal[0] = null
            faceRun = faceRun.cancel()
            val (text, tone) = developFaceRedetectNotice(FaceRedetectOutcome.CANCELLED)
            noticeTone = tone; notice = text
        }
    }
    val foregroundMessageBinding = rememberForegroundSaveMessages(save, foreground)
    val presentationState = DevelopMessageState(
        phase = phase, savePhase = saveState?.phase, exportPaused = exportPaused,
        saving = saving, savingRecipe = savingRecipe, editing = editor.session != null, foreground = foreground,
        memoryProblem = memoryProblem, gpuFailure = gpuFailure, message = problemMessage,
        sourceInvalid = gpuPhotoRollSourceInvalid(problem),
        saveStopping = foregroundMessageBinding.state.let { it.active && it.stopping && !it.held },
        saveFailureMessage = saveState?.gpuFailure?.description,
        canLeave = !savingRecipe,
        canResumePreview = foreground && !saving && !savingRecipe && gpuSaveCanResumePreview(saveState?.phase, exportPaused),
        canRecover = metadataRestored && foreground && !saving && !savingRecipe && save?.canCancelForegroundSave != true,
        retryEnabled = foreground && !saving && !savingRecipe, rechecking = rechecking, justPublished = justPublished,
        faceRedetecting = faceRun.running != null,
    )
    val noticeMessage = notice?.let {
        developOperationNotice(it, noticeTone)
    }
    val openedFaceStatus = input?.analysis?.faceAnalysis?.status
    LaunchedEffect(input) {
        // A fresh open that is still NOT_READY means an earlier "obtained" no longer holds.
        if (openedFaceStatus == dev.cinematic.p0.face.FaceAnalysisStatus.NOT_READY)
            dev.cinematic.p0.face.FaceModelInstall.shared.onDetectorNotReady()
    }
    val faceModelMessage = developFaceModelInstallMessage(shownFaces, faceModelInstall,
        requestEnabled = foreground, redetectEnabled = redetectEnabled)
    val productMessages = developMessages(presentationState,
        foregroundSaveMessages(foregroundMessageBinding.state, activeOnly = true) +
            listOfNotNull(noticeMessage, faceModelMessage))
    PhotoRollDevelopView(name, PhotoRollPreviewMode.MANUAL_DEVELOP, editor, { editor }, phase,
        productMessages = productMessages, productSave = developSavePresentation(presentationState),
        productFailureFallback = developFailureFallback(presentationState.canLeave),
        onProductAction = { action -> when (action) {
            MessageAction.BACK_TO_LIST -> if (!savingRecipe) back()
            MessageAction.RETRY -> retryAction()
            MessageAction.CONFIRM -> saveAction()
            MessageAction.RESUME_PREVIEW -> resumePreview()
            MessageAction.RECHECK_SAVE -> if (presentationState.canRecover) recoveryChoices = true
            MessageAction.REDETECT_FACES -> redetectFaces()
            MessageAction.CANCEL_FACE_REDETECT -> cancelFaceRedetect()
            MessageAction.INSTALL_FACE_MODEL -> if (foreground) {
                notice = null
                dev.cinematic.p0.face.FaceModelInstall.shared.request(context)
            }
            else -> foregroundMessageBinding.onAction(action)
        } },
        foreground = foreground && !savingRecipe, savePhase = saveState?.phase, savePending = saving || savingRecipe,
        saveEnabled = canSave, beginEnabled = ready && metadataRestored && !exportPaused && !saving && !savingRecipe &&
            !(save?.isExplicitRecoveryRequest == true && saveState?.phase == PhotoRollSavePhase.READY) &&
            canBeginStrengthEdit(PhotoRollPreviewMode.MANUAL_DEVELOP, foreground, saving, saveState?.phase),
        save = saveAction,
        begin = { if (!exportPaused && !saving && !savingRecipe) editor = editor.begin(.01, adjustments = true) },
        back = { if (!savingRecipe) back() },
        change = { token, parameter, value -> if (!savingRecipe) editor = editor.change(token, parameter, value) },
        reset = { token -> if (!savingRecipe) {
            val next = editor.reset(token)
            commit(next.session?.let { next.apply(it.inputToken) } ?: next)
        } },
        apply = { token -> if (!savingRecipe) commit(editor.apply(token)) },
        cancel = { token -> if (!savingRecipe) cancelEdit(token) },
        close = closeAction@{ token ->
            if (savingRecipe || presented != editor.requestedValues || problem != null) return@closeAction
            val next = editor.close(token)
            if (next === editor) return@closeAction
            val original = editor.original ?: return@closeAction
            val current = editor.ticket
            val write = recipes.save(original, next.requestedValues)
            savingRecipe = true
            scope.launch {
                try {
                    withContext(NonCancellable + Dispatchers.IO) { write.get() }
                    if (editor.accepts(current)) {
                        editor = next; noticeTone = CaptureChromeTone.ACCEPTED; notice = "調整設定をこの端末に保持しました。JPEGの保存とは別です。"
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { noticeTone = CaptureChromeTone.FAILURE; notice = "調整設定の保持を確認できません。閉じる操作を再試行してください" }
                finally { savingRecipe = false }
            }
        },
        gpuSession = session.takeUnless { exportPaused }, gpuReady = ready && !exportPaused,
        gpuPresentedValues = presented,
        initialGuide = initialGuide.takeIf { active && !exportPaused && problem == null && !exactPresented && presented == null },
        faceFrames = input?.let { developFaceFrames(faceFocus, shownFaces, it.input.width, it.input.height) },
        faceRedetect = faceRedetect,
        modifier = modifier,
        info = {
            if (dev.cinematic.p0.CAPTURE_DIAGNOSTICS_AVAILABLE && foreground && !saving && !savingRecipe && faceRun.running == null) {
                input?.let { FaceDiagnosticSheet(renderer, it) }
            }
            DevelopPhotoInfoContent(
                developPhotoInfoRows(
                    DevelopPhotoInfoInput(
                        outputWidth = input?.geometry?.outputWidth ?: save?.width?.takeIf { it > 0 },
                        outputHeight = input?.geometry?.outputHeight ?: save?.height?.takeIf { it > 0 },
                        captureMetadata = input?.captureMetadata ?: DevelopCaptureMetadata.EMPTY,
                        faceAnalysis = shownFaces,
                        baseEvSource = (redetectedAnalysis ?: input?.analysis)?.baseEvSource,
                    ),
                ),
            )
            Text(DevelopInfoLimitations,
                style = CaptureDesign.Body, color = CaptureDesign.Muted)
        })
}
