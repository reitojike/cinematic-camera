package dev.cinematic.p0.rawcapture

import android.content.Context
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.CompletableFuture
import dev.cinematic.p0.jpegrender.JpegGenerationRecipe

/** One process owner. Restore fixed requests, never fabricate production requests from trial output. */
@RequiresApi(29)
internal object AndroidAutoDevelopQueue {
    private var owner: AutoDevelopQueue? = null
    private lateinit var startup: CompletableFuture<Unit>
    private var adapters: List<RendererAdapter> = emptyList()
    /** Explicit enrollment before creating the process owner. No production caller/provider exists yet. */
    @Synchronized fun enrollManualRenderer(adapter: RendererAdapter) {
        check(owner == null) { "Retain the existing process owner; do not replace a live catalog" }
        require(adapter.quality == AutoRenderQuality.MANUAL_BOUNDED_1024_PRELIMINARY &&
            adapter.contract == JpegGenerationRecipe.PUBLICATION_CONTRACT)
        check(adapters.isEmpty())
        adapters = listOf(adapter)
    }
    @Synchronized fun get(context: Context): AutoDevelopQueue = owner ?: create(context.applicationContext).also { owner = it }

    /** GPU input waits only for cold recovery, never for later exports on the save queue. */
    @Synchronized fun startupCompletion(context: Context): CompletableFuture<Unit> {
        get(context)
        return startup
    }

    fun prepareManual(context: Context, source: SharedOriginalReference, recipe: JpegGenerationRecipe): CompletableFuture<ManualDevelopHandle> {
        require(!recipe.isTrial) { "Private trial has a separate handle" }
        val app = context.applicationContext
        val id = ManualDevelopRequests.identity(source)
        val queue = get(app)
        return queue.prepareManual(id) {
            ManualDevelopRequests(source, AndroidAtomicJournalStorage(File(app.noBackupFilesDir, "raw-captures"),
                id, CaptureJournalFile.MANUAL_REQUEST)).prepare(recipe.snapshot)
        }
    }
    fun preparePrivateTrial(context: Context, source: SharedOriginalReference,
        recipe: JpegGenerationRecipe = JpegGenerationRecipe.trial(),
        shouldStop: () -> Boolean = { false }): CompletableFuture<PrivatePreviewHandle> {
        require(recipe.isTrial && JpegGenerationRecipe.fromTrialSnapshot(recipe.snapshot) != null)
        val app = context.applicationContext
        val id = ManualDevelopRequests.identity(source)
        // This metadata admission runs on the same IO owner before any latest-generation fence is installed.
        // A cancelled Future alone is not evidence that native/FD/stream resources have actually closed.
        return get(app).preparePrivateTrial(id, shouldStop) {
            ManualDevelopRequests(source, AndroidAtomicJournalStorage(File(app.noBackupFilesDir, "raw-captures"),
                id, CaptureJournalFile.MANUAL_REQUEST)).prepare(recipe.snapshot)
        }
    }

    /** Cold-process IO before any other queue work. No develop journal (auto-develop.bin) is read or
     * restored; leftover files from the removed automatic path stay untouched on disk. */
    internal fun startupTask(noBackupFilesDir: File): List<AutoDevelopRequest> {
        Original24ScratchRecovery.product(noBackupFilesDir)
        return emptyList()
    }

    private fun create(context: Context): AutoDevelopQueue {
        val root = File(context.noBackupFilesDir, "raw-captures")
        fun journal(captureId: String, generation: Long): AutoDevelopJournal {
            val directory = RenderedJpegFiles(root, captureId, generation).generationRoot()
            return AutoDevelopJournal(captureId, generation,
                AndroidAtomicJournalStorage(requireNotNull(directory.parentFile), generation.toString(), CaptureJournalFile.AUTO_DEVELOP))
        }
        val catalog = AutoRendererCatalog(adapters) // Retired CPU requests stay readable but cannot enroll a producer.
        return AutoDevelopQueue(Executors.newSingleThreadExecutor { command ->
            Thread(command, "auto-develop").apply { priority = Thread.MIN_PRIORITY }
        }, DevelopExecution.coordinator, journalFactory = { request ->
            journal(request.captureId, request.generation)
        }, backendFactory = { request -> AndroidAutoDevelopBackend(context, request, catalog) }).also { queue ->
            // First task on the existing IO owner, ahead of manual/private prepare. Failure retains this owner.
            startup = queue.restore { startupTask(context.noBackupFilesDir) }
                .whenComplete { _, failure ->
                    if (failure != null) Log.w("CinematicRaw", "DEVELOP_STARTUP_HELD type=${failure.javaClass.simpleName}")
                }
            DevelopExecution.attach(queue)
        }
    }
}
