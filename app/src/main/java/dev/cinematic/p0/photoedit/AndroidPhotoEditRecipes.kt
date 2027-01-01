package dev.cinematic.p0.photoedit

import android.content.Context
import dev.cinematic.p0.face.FaceAnalysisBindingKey
import dev.cinematic.p0.face.FaceAnalysisResult
import dev.cinematic.p0.face.FaceAnalysisStore
import dev.cinematic.p0.photoroll.AndroidCameraRollMarks
import dev.cinematic.p0.rawcapture.*
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Single process-wide IO queue provides AtomicFile exclusion and close-admission order. */
internal class AndroidPhotoEditRecipes(context: Context) {
    private val app = context.applicationContext
    private val root = File(app.noBackupFilesDir, "photo-edit-recipes")
    private val queue = PhotoEditRecipeQueue(
        executor,
        storage = { source ->
            AndroidAtomicJournalStorage(root, ManualOriginal24Requests.identity(source), CaptureJournalFile.EDIT_RECIPE)
        },
        onRead = { source, values ->
            if (values != null) AndroidCameraRollMarks.recordRecipeSaved(app, source.uri)
            else AndroidCameraRollMarks.clearRecipeSaved(app, source.uri)
        },
        onSaved = { source ->
            AndroidCameraRollMarks.recordRecipeSaved(app, source.uri)
        },
    )
    private fun faceStore(source: SharedOriginalReference) = FaceAnalysisStore(
        source,
        AndroidAtomicJournalStorage(root, ManualOriginal24Requests.identity(source), CaptureJournalFile.FACE_ANALYSIS),
    )

    /** Call from IO; it observes all earlier admitted close requests. */
    fun read(source: SharedOriginalReference): PhotoEditValues? = try {
        queue.read(source).get()
    } catch (failure: java.util.concurrent.ExecutionException) {
        throw (failure.cause ?: failure)
    }
    /** Call when Close is accepted, not later from a cancellable/possibly reordered IO coroutine. */
    fun save(source: SharedOriginalReference, values: PhotoEditValues) = queue.save(source, values)

    /** Read persisted face analysis bound to expectedKey; returns null on absence or key mismatch. */
    fun readFaceAnalysis(
        source: SharedOriginalReference,
        expectedKey: FaceAnalysisBindingKey,
    ): FaceAnalysisResult? = try {
        CompletableFuture.supplyAsync({
            faceStore(source).read(expectedKey)
        }, executor).get()
    } catch (failure: java.util.concurrent.ExecutionException) {
        throw (failure.cause ?: failure)
    }

    /**
     * Atomically persist face analysis alongside the photo's edit recipe record (design §5.4 P2).
     * [admit] is decided on the queue right before the write; false skips it and completes with false.
     */
    fun saveFaceAnalysis(
        source: SharedOriginalReference,
        result: FaceAnalysisResult,
        admit: () -> Boolean = { true },
    ): CompletableFuture<Boolean> = saveFaceAnalysisOn(executor, { faceStore(source) }, result, admit)

    private companion object {
        val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "photo-edit-recipes") }
    }
}

/** The admission is taken on [executor] itself, so a cancel that wins while the write is queued prevents it. */
internal fun saveFaceAnalysisOn(
    executor: Executor,
    store: () -> FaceAnalysisStore,
    result: FaceAnalysisResult,
    admit: () -> Boolean,
): CompletableFuture<Boolean> = CompletableFuture.supplyAsync({
    if (admit()) { store().save(result); true } else false
}, executor)
