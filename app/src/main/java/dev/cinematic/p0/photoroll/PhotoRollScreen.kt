package dev.cinematic.p0.photoroll

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.cinematic.p0.LocalCaptureAngle
import dev.cinematic.p0.LocalCaptureHorizontal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PhotoRollScreen(repository: PhotoRollRepository, renderer: ManualDevelopPhotoRollRenderer, foreground: Boolean,
    gpuPublications: kotlinx.coroutines.flow.StateFlow<dev.cinematic.p0.gpu.preview.GpuInputPublication>,
    gpuTrimEpoch: Int = 0, gpuOwner: GpuPhotoRollOwner? = null, importConditions: (() -> dev.cinematic.p0.rawcapture.ManualDevelopConditions)? = null, close: () -> Unit) {
    var selectedUri by rememberSaveable { mutableStateOf<String?>(null) }
    DisposableEffect(selectedUri, foreground) {
        dev.cinematic.p0.diagnostics.PreviewPresentationTrace.invalidate()
        onDispose { dev.cinematic.p0.diagnostics.PreviewPresentationTrace.invalidate() }
    }
    var fromFiles by rememberSaveable { mutableStateOf(false) }
    // Only a DNG opened from the grid steps to its loaded neighbours; Files and import openings do not.
    var fromRoll by rememberSaveable { mutableStateOf(false) }
    var importBusy by remember { mutableStateOf(false) }
    var pickerPending by rememberSaveable { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var listing by remember { mutableStateOf(PhotoRollListing(emptyList())) }
    var listedQuery by remember { mutableStateOf<PhotoRollQuery?>(null) }
    var listedAccessEpoch by remember { mutableIntStateOf(-1) }
    var loadingTicket by remember { mutableStateOf<Any?>(null) }
    val loading = loadingTicket != null
    var notice by remember { mutableStateOf<String?>(null) }
    var viewerPending by remember { mutableStateOf(false) }
    var permissionPending by rememberSaveable { mutableStateOf(false) }
    var accessEpoch by remember { mutableIntStateOf(0) }
    var folderKey by rememberSaveable { mutableStateOf<String?>(null) }
    var kindFilterName by rememberSaveable { mutableStateOf(PhotoRollKindFilter.ALL.name) }
    val kindFilter = PhotoRollKindFilter.entries.firstOrNull { it.name == kindFilterName } ?: PhotoRollKindFilter.ALL
    var pageCursor by remember { mutableStateOf<PhotoRollPageCursor?>(null) }
    // Same foreground only: never saveable, recreated whenever the list must restart from the top.
    var positionEpoch by remember { mutableIntStateOf(0) }
    val position = remember(positionEpoch) { CameraRollPosition() }
    val currentPosition by rememberUpdatedState(position)
    var returnRefresh by remember { mutableStateOf(false) }
    var folderMenu by remember { mutableStateOf(false) }
    val saveScope = rememberCoroutineScope()
    val context = LocalContext.current
    val currentForeground by rememberUpdatedState(foreground)
    val rollMarks by remember(context) { AndroidCameraRollMarks.observe(context) }.collectAsState()
    LaunchedEffect(context, foreground, selectedUri) {
        if (foreground && selectedUri == null) AndroidCameraRollMarks.refresh(context)
    }
    val access = remember(accessEpoch, foreground) { currentCameraRollAccess(context) }
    val currentQuery by rememberUpdatedState(PhotoRollQuery(folderKey, kindFilter, after = pageCursor,
        includeFolders = pageCursor == null))
    val cancellationOwner = remember { PhotoRollWorkOwner<CancellationSignal> { it.cancel() } }
    val navigation = remember { CameraRollNavigation() }
    val listingWork = remember { CameraRollListingWork() }

    fun discardPosition() {
        positionEpoch++
        returnRefresh = false
    }

    fun chooseDng(uri: String, files: Boolean, roll: Boolean = false) {
        renderer.discardTransientInputs()
        cancellationOwner.cancel()
        fromFiles = files
        fromRoll = roll
        pageCursor = null
        position.viewed(uri)
        selectedUri = uri
        retry++
    }

    fun closeRoll() {
        navigation.exit()
        cancellationOwner.cancel()
        renderer.discardTransientInputs()
        close()
    }

    fun backToList() {
        cancellationOwner.cancel()
        renderer.discardTransientInputs()
        // Keep loaded pages only for the same successful listing; the first page is still re-read and merged.
        returnRefresh = canRetainCameraRollOnReturn(listing, listedAccessEpoch, accessEpoch)
        position.returned()
        selectedUri = null
        pageCursor = null
        retry++
    }

    BackHandler {
        if (selectedUri != null) backToList() else closeRoll()
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionPending = false; pageCursor = null; listing = PhotoRollListing(emptyList()); discardPosition(); accessEpoch++; retry++
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pickerPending = false
        if (uri != null) chooseDng(uri.toString(), true)
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, renderer) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) accessEpoch++
            if (event == Lifecycle.Event.ON_PAUSE) {
                renderer.discardTransientInputs()
                cancellationOwner.cancel()
                listing = PhotoRollListing(emptyList()); pageCursor = null; folderMenu = false
                discardPosition()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { cancellationOwner.cancel(); renderer.discardTransientInputs(); lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(renderer, selectedUri, retry, lifecycleOwner, currentQuery, accessEpoch) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (selectedUri != null) return@repeatOnLifecycle
            val query = currentQuery
            val previous = listing
            val keep = canKeepCameraRollTiles(listedQuery, listedAccessEpoch, query, accessEpoch)
            val merging = returnRefresh && query.after == null && keep
            if (query.after == null && !keep)
                listing = PhotoRollListing(emptyList())
            val ticket = listingWork.begin(query, accessEpoch)
            val cancellation = CancellationSignal()
            cancellationOwner.begin(cancellation)
            loadingTicket = ticket
            try {
                val page = withContext(Dispatchers.IO) {
                    repository.list(cancellation, query)
                }
                listingWork.commit(ticket, currentQuery, accessEpoch,
                    selectedUri == null && navigation.canOpenViewer(currentForeground, cancellation.isCanceled), cancellation.isCanceled) {
                    listing = when {
                        query.after != null -> page.copy(
                            items = (previous.items + page.items).distinctBy { it.uri }, folders = previous.folders)
                        merging -> mergeCameraRollReturn(previous, page)
                        else -> page
                    }
                    returnRefresh = false
                    currentPosition.listingCommitted()
                    listedQuery = query
                    listedAccessEpoch = accessEpoch
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                listingWork.commit(ticket, currentQuery, accessEpoch,
                    selectedUri == null && navigation.canOpenViewer(currentForeground, cancellation.isCanceled), cancellation.isCanceled) {
                    listing = PhotoRollListing(emptyList(), "一覧を取得できません。撮影へ戻り、再度開いてください。端末内DNGはFilesからも選べます")
                    returnRefresh = false
                    currentPosition.listingCommitted()
                }
            }
            finally { listingWork.finish(ticket); cancellationOwner.finish(cancellation); if (loadingTicket === ticket) loadingTicket = null }
        }
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            // Process save status survives selection/lifecycle reloads; cancel must not wait for preview IO.
            if (selectedUri == null) {
                val saveMessages = rememberForegroundSaveMessages(null, foreground)
                val library: @Composable ((@Composable () -> Unit)?) -> Unit = { importEntry ->
                CameraRollBrowser(listing, access, kindFilter, folderKey, loading, viewerPending, notice, renderer.mode,
                    foreground && !importBusy && !viewerPending && !permissionPending,
                    foreground && !importBusy && !loading && !viewerPending && !permissionPending,
                    foreground && !importBusy && !permissionPending && !pickerPending && !viewerPending,
                    foreground && !importBusy && !pickerPending && !viewerPending && !permissionPending,
                    folderMenu = folderMenu, setFolderMenu = { folderMenu = it }, close = ::closeRoll,
                    refresh = { returnRefresh = false; pageCursor = null; retry++ },
                    chooseFolder = { key -> folderKey = key; pageCursor = null; listing = PhotoRollListing(emptyList()); discardPosition(); retry++ },
                    chooseFilter = { filter -> kindFilterName = filter.name; pageCursor = null; listing = PhotoRollListing(emptyList()); discardPosition(); retry++ },
                    permission = {
                        if (navigation.canOpenViewer(currentForeground, false)) try {
                            permissionPending = true
                            permissions.launch(cameraRollReadPermissions(Build.VERSION.SDK_INT))
                        } catch (_: Exception) { permissionPending = false; notice = "アクセス許可を開けませんでした。設定から確認してください" }
                    },
                    settings = {
                        if (navigation.canOpenViewer(currentForeground, false)) try {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                        } catch (_: Exception) { notice = "アプリのアクセス設定を開けませんでした" }
                    },
                    files = {
                        if (!pickerPending && navigation.canOpenViewer(currentForeground, false)) try { pickerPending = true; picker.launch(arrayOf("*/*")) }
                        catch (_: Exception) { pickerPending = false; notice = "Filesを開けませんでした" }
                    },
                    more = { pageCursor = listing.nextCursor }, modifier = Modifier.weight(1f),
                    saveMessages = foregroundSaveMessages(saveMessages.state), saveAction = saveMessages.onAction,
                    importEntry = importEntry, marks = rollMarks, position = position) { item ->
                    if (item.kind == CameraRollKind.DNG) {
                        chooseDng(item.uri, false, roll = true)
                    } else if (!viewerPending) {
                        val cancellation = CancellationSignal()
                        cancellationOwner.begin(cancellation)
                        viewerPending = true
                        notice = null
                        saveScope.launch {
                            try {
                                val intent = withContext(Dispatchers.IO) { repository.viewIntent(item, cancellation) }
                                if (navigation.canOpenViewer(currentForeground, cancellation.isCanceled)) context.startActivity(intent)
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) {
                                if (!cancellation.isCanceled) notice = (failure as? PhotoRollSourceFailure)?.userMessage
                                    ?: "項目を開けませんでした。対応する標準ビューアとアクセス権を確認してください"
                            } finally { viewerPending = false; cancellationOwner.finish(cancellation) }
                        }
                    }
                }

                }
                if (importConditions != null) {
                    DngImportPanel(foreground && !pickerPending && !viewerPending && !permissionPending,
                        importConditions, { importBusy = it }, gpuPublications,
                        open = { uri -> importBusy = false; chooseDng(uri, false) },
                        content = { entry -> library(entry) })
                } else library(null)

            } else {
                val orientation = rememberDevelopOrientation(foreground)
                CompositionLocalProvider(
                    LocalCaptureAngle provides orientation.uiAngle,
                    LocalCaptureHorizontal provides orientation.horizontal,
                ) {
                    key(selectedUri) {
                        GpuPhotoRollEditor(repository, renderer, checkNotNull(selectedUri), fromFiles,
                            listing.items.firstOrNull { it.uri == selectedUri }?.name ?: "DNG（名前未取得）",
                            foreground, gpuPublications, gpuTrimEpoch, ::backToList, Modifier.weight(1f),
                            createSession = { assets -> gpuOwner?.open() ?: GpuPhotoRollSession(assets) },
                            stepTargets = remember(listing.items, selectedUri, fromRoll) {
                                developStepTargets(listing.items, selectedUri, fromRoll) },
                            // Same switch as choosing another DNG from the list: discard, re-check the original,
                            // retire this GPU owner before opening, and remember it for the list's reveal.
                            step = { uri -> chooseDng(uri, false, roll = true) })
                    }
                }
            }
        }
    }
}
