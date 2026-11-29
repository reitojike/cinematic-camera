package dev.cinematic.p0.jpegrender.original

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.opengl.EGL14
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.gpu.*
import dev.cinematic.p0.gpu.DevelopEngine
import dev.cinematic.p0.gpu.DevelopEngineSetting
import dev.cinematic.p0.gpu.EglContexts
import dev.cinematic.p0.gpu.GlCapabilities
import dev.cinematic.p0.gpu.GlThread
import dev.cinematic.p0.gpu.GpuAvailability
import dev.cinematic.p0.gpu.GpuContextLostException
import dev.cinematic.p0.gpu.diag.GpuStageTap
import dev.cinematic.p0.gpu.preview.GpuInputRequestDeadline
import dev.cinematic.p0.photoroll.*
import dev.cinematic.p0.raw.PhotoAdjustments
import dev.cinematic.p0.raw.R7PreviewInputs
import dev.cinematic.p0.raw.original.NativeOriginalRaster
import dev.cinematic.p0.raw.original.OriginalFields
import dev.cinematic.p0.raw.original.OriginalRasterFile
import dev.cinematic.p0.raw.original.OriginalStage
import dev.cinematic.p0.raw.original.OriginalStageTrace
import dev.cinematic.p0.rawcapture.*
import dev.cinematic.p0.testing.writeSyntheticTrialDng
import java.io.File
import java.io.FilterOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** T3 M4. Original test names are stable method selectors. */
@RunWith(AndroidJUnit4::class)
class GpuPublicationSafetyMatrixAndroidTest {
    // A38 — GpuPreviewPublicationSafetyAndroidTest
    @Test fun over1024GpuPreviewThenExplicitSaveKeepsRecipeAndOnePublicJpeg() =
        PreviewPublication().over1024GpuPreviewThenExplicitSaveKeepsRecipeAndOnePublicJpeg()

    // A40 — GpuSaveJournalSafetyAndroidTest
    @Test fun gpuSaveKeepsStageOrderPublicationAndEveryJournalRevisionAcrossRetries() =
        Journal().gpuSaveKeepsStageOrderPublicationAndEveryJournalRevisionAcrossRetries()

    // A37 — GpuFullSizeSaveSafetyAndroidTest
    @Test fun pseudoContextLossRequiresExplicitRetryAndKeepsFrozenGpuAt12Mp() =
        FullSize().pseudoContextLossRequiresExplicitRetryAndKeepsFrozenGpuAt12Mp()

    @Test fun fiveConsecutiveGpuWritesUseNewGenerationsAndReleaseEachOwnerAt12Mp() =
        FullSize().fiveConsecutiveGpuWritesUseNewGenerationsAndReleaseEachOwnerAt12Mp()

    @Test fun optIn24MpGpuWritePublishesOriginalSizeAndReleasesOwners() =
        FullSize().optIn24MpGpuWritePublishesOriginalSizeAndReleasesOwners()

    @Test fun optIn24MpCancellationDrainsGpuOwnerAndPreservesOriginal() =
        FullSize().optIn24MpCancellationDrainsGpuOwnerAndPreservesOriginal()

    /** Synthetic factory/publication wiring only. Pixel acceptance stays in the GPU engine suites. */
    private class PreviewPublication {
        fun over1024GpuPreviewThenExplicitSaveKeepsRecipeAndOnePublicJpeg() {
            val app = isolatedGpuSaveSafetyApp()
            requireGpuSaveSafetyFixture()
            val capabilities = GlThread().use { thread -> thread.call {
                EglContexts(thread, app.assets).use { GlCapabilities.inspect(it) }
            } }
            assertTrue("GPU capabilities missing: ${capabilities.missing}", capabilities.supported)
            val setting = DevelopEngineSetting(app)
            assertFalse(setting.visible)
            val preferences = app.getSharedPreferences("capture-probe", Context.MODE_PRIVATE)
            val previousSetting = preferences.getString("develop/engine", null)
            val resolver = app.contentResolver
            val sourceName = "synthetic_original24_gpu_save_${UUID.randomUUID()}.dng"
            var sourceUri: Uri? = null
            var outputUri: Uri? = null
            var outputName: String? = null
            var handle: AndroidManualOriginalTrialSaves.ManualOriginalTrialHandle? = null
            val stopped = AtomicBoolean(false)
            val switchedToCpu = AtomicBoolean(false)
            val observedGpu = AtomicBoolean(false)
            val settingLock = Any()
            var success = false
            var failure: Throwable? = null
            try {
                assertFalse(setting.select(DevelopEngine.CPU, GpuAvailability.Available))
                assertEquals(DevelopEngine.GPU, setting.current())
                val originalUri = requireNotNull(resolver.insert(
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, sourceName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Cinematic Camera Synthetic Tests/")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    })).also { sourceUri = it }
                val sourceBytes = requireNotNull(resolver.openOutputStream(originalUri, "w")).use {
                    writeSyntheticTrialDng(it, 2304, 1536, 6)
                }
                assertEquals(1, resolver.update(originalUri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null))
                val fingerprint = DngContentVerifier.identify(sourceBytes,
                    { requireNotNull(resolver.openInputStream(originalUri)) })
                val source = SharedOriginalReference(originalUri.toString(), fingerprint, OriginalGrant.APP_OWNED)
                val allowed = AutoDevelopConditions(true, false, false, false, true, true, true, true,
                    previewMemoryAvailable = true)
                val strength = .45
                val edits = PhotoAdjustments(20.0, .3)
                DevelopExecution.updateConditions(allowed)
                val save = AndroidManualOriginalTrialSaves.prepare(app, source, strength, allowed, edits, stopped::get)
                    .get(30, TimeUnit.SECONDS).also { handle = it }
                assertEquals(source, save.request.source)
                assertEquals(strength, save.appliedStrength, 0.0)
                assertEquals(edits, save.appliedAdjustments)
                assertEquals(ManualOriginalTrialRender.recipe(strength, edits), save.request.recipe)
                assertTrue(save.matches(source))
                assertEquals(ManualOriginalTrialSavePhase.READY, save.state.value.phase)
                assertEquals(2304, save.geometry.rawWidth); assertEquals(1536, save.geometry.rawHeight)
                assertEquals(2304, save.geometry.sourceWidth); assertEquals(1536, save.geometry.sourceHeight)
                assertEquals(6, save.geometry.orientation)
                assertEquals(1536, save.geometry.outputWidth); assertEquals(2304, save.geometry.outputHeight)

                val ready = PhotoRollResources(true, 0, false, 2L * 1024 * 1024 * 1024,
                    PhotoRollCameraSnapshot(false, false, false, false), true, true)
                val input = GpuPhotoRollInputs.open(app, { ready }, PhotoRollRepository(resolver, app.packageName),
                    originalUri, false, 64L * 1024 * 1024, CancellationSignal(),
                    GpuInputRequestDeadline(nowMillis = SystemClock::elapsedRealtime), {}) { stopped.get() }
                    .get(30, TimeUnit.SECONDS)
                assertEquals(source, input.original.reference)
                assertEquals(save.geometry, input.geometry)
                assertSame(save, AndroidManualOriginalTrialSaves.prepareGpu(app, source, input.geometry, strength,
                    allowed, edits, stopped::get).get(30, TimeUnit.SECONDS))
                assertSame(save, AndroidManualOriginalTrialSaves.knownPrepared(source))
                // The save meters exposure from a bounded reduction of the native full-size decode.
                // The HALF-based preview analysis may differ slightly. Require the saved EV to equal
                // the full-size computation without a CPU look or JPEG similarity threshold.
                val sourceFile = File.createTempFile("gpu-save-source-", ".dng", app.cacheDir)
                val analysis = try {
                    val rasterFile = File.createTempFile("gpu-save-raster-", ".rgb16", app.cacheDir)
                    try {
                        requireNotNull(resolver.openInputStream(originalUri)).use { stream ->
                            sourceFile.outputStream().use { stream.copyTo(it) }
                        }
                        val report = ParcelFileDescriptor.open(sourceFile, ParcelFileDescriptor.MODE_READ_ONLY).use { dng ->
                            ParcelFileDescriptor.open(rasterFile, ParcelFileDescriptor.MODE_READ_WRITE).use { target ->
                                JSONObject(NativeOriginalRaster.decode24(dng.fd, target.fd, CancellationSignal()))
                            }
                        }
                        val width = report.getInt("width")
                        val height = report.getInt("height")
                        assertEquals(save.geometry.outputWidth, width)
                        assertEquals(save.geometry.outputHeight, height)
                        val raster = OriginalRasterFile(rasterFile, width, height, 2)
                        val scale = min(1.0, 1024.0 / max(width, height))
                        OriginalFields.reduce(raster, max(4, floor(width * scale).toInt()),
                            max(4, floor(height * scale).toInt()), 3, stopped::get) { rgb, out ->
                            rgb.copyInto(out)
                        }.reducedRgb()
                    } finally {
                        rasterFile.delete()
                    }
                } finally {
                    sourceFile.delete()
                }
                val expectedEv = R7PreviewInputs.prepare(R7PreviewInputs.AsShotInput(analysis,
                    R7PreviewInputs.Source.LIBRAW_PRELIMINARY_AS_SHOT), emptyList(), stopped::get)
                    .exposure.externalBaseEv + edits.exposureEv
                val directory = RenderedJpegFiles(File(app.noBackupFilesDir, "raw-captures"),
                    save.request.captureId, save.request.generation).generationRoot()
                val scratch = File(directory, "original-work")
                val snapshot = File(scratch, "source-snapshot.dng")
                val journal = JpegPublicationJournal(save.request.captureId, save.request.generation,
                    AndroidAtomicJournalStorage(requireNotNull(directory.parentFile), save.request.generation.toString(),
                        CaptureJournalFile.JPEG_PUBLICATION))
                assertFalse("Preparation cannot generate the saved JPEG", File(directory, "output.jpg").exists())
                assertNull(journal.read())

                assertEquals(682, input.image.width)
                assertEquals(1024, input.image.height)
                GlThread().use { thread -> thread.call {
                    EglContexts(thread, app.assets).use { egl ->
                        val ledger = GpuMemoryLedger(GpuMemoryLedger.PREVIEW_BUDGET)
                        DefaultStageClearGpu(egl, ledger, GpuFrameMode.FULL_RECOMPUTE, createPresenter = windowTestPresenter(egl, ledger)).use { engine ->
                            engine.openPhoto(input.image) { false }.use { photo ->
                                val displayed = engine.renderForTest(photo, GpuRenderParams(strength, edits), GpuStageTap.Point.DISPLAY8)
                                assertEquals(682, displayed.width)
                                assertEquals(1024, displayed.height)
                            }
                        }
                        assertEquals(0L, ledger.allocatedBytes)
                        assertEquals(0, ledger.textureCount)
                    }
                } }
                assertFalse("Rendering a preview cannot create a saved JPEG", File(directory, "output.jpg").exists())
                assertNull("Rendering a preview cannot create publication authority", journal.read())
                val published = save.advance(allowed) {
                    // The snapshot exists only after Backend.render has frozen beginExport(). Use
                    // the existing stop callback, not a new product hook or a timing-dependent sleep.
                    synchronized(settingLock) {
                        if (!stopped.get() && !switchedToCpu.get() && snapshot.isFile) {
                            check(preferences.edit().putString("develop/engine", "CPU").commit())
                            switchedToCpu.set(true)
                        }
                    }
                    // Only the real GPU producer invokes this save's callback with a current EGL
                    // context. A CPU fallback would publish a JPEG but fail this routing witness.
                    if (switchedToCpu.get() && EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT)
                        observedGpu.set(true)
                    stopped.get()
                }.get(120, TimeUnit.SECONDS)
                assertEquals("Save result: $published", ManualOriginalTrialSavePhase.PUBLISHED, published.phase)
                assertTrue("Setting changed after the save snapshot", switchedToCpu.get())
                assertEquals(DevelopEngine.GPU, setting.current())
                assertTrue("The frozen GPU save must actually run with a current EGL context", observedGpu.get())
                assertFalse(save.hasUnreleasedResources)
                assertFalse("The producer must release its snapshot/raster workspace", scratch.exists())
                val jpegUri = Uri.parse(requireNotNull(published.uri)).also { outputUri = it }
                assertNotEquals(originalUri, jpegUri)
                val record = requireNotNull(journal.read())
                outputName = record.target.displayName
                assertEquals(JpegPublicationPhase.PUBLISHED, record.phase)
                assertEquals(published.uri, record.uri)
                val proof = record.render as ManualOriginalTrialRender
                assertEquals(source, proof.request.source)
                assertEquals(save.request.recipe, proof.request.recipe)
                assertEquals(strength, proof.appliedStrength, 0.0)
                assertEquals(edits, proof.adjustments)
                assertEquals(expectedEv, proof.externalEv, 0.0)
                assertEquals(OriginalRasterGeometry(2304, 1536, 6, 1536, 2304, true), proof.geometry)
                val inspection = AndroidJpegInspector().inspect(
                    { requireNotNull(resolver.openInputStream(jpegUri)) }, record.fingerprint.bytes) { false }
                assertEquals(record.fingerprint, inspection.fingerprint)
                assertEquals(proof.request.output, inspection.output)
                assertEquals(1536, inspection.output.width); assertEquals(2304, inspection.output.height)
                assertEquals(1, inspection.output.orientation)
                assertEquals("sRGB", inspection.output.color)
                val decoded = requireNotNull(resolver.openInputStream(jpegUri)).use {
                    requireNotNull(BitmapFactory.decodeStream(it))
                }
                try {
                    assertEquals(1536, decoded.width); assertEquals(2304, decoded.height)
                    assertTrue(requireNotNull(decoded.colorSpace).isSrgb)
                } finally { decoded.recycle() }

                val reopened = save.advance(allowed, stop = stopped::get).get(30, TimeUnit.SECONDS)
                assertEquals(ManualOriginalTrialSavePhase.PUBLISHED, reopened.phase)
                assertEquals(published.uri, reopened.uri)
                assertEquals(record, journal.read())
                assertEquals(record.fingerprint, DngContentVerifier.identify(record.fingerprint.bytes,
                    { requireNotNull(resolver.openInputStream(jpegUri)) }))
                assertEquals(fingerprint, DngContentVerifier.verify(fingerprint,
                    { requireNotNull(resolver.openInputStream(originalUri)) }))
                assertFalse(save.hasUnreleasedResources)
                AndroidManualOriginalTrialSaves.discardPreview(app).get(30, TimeUnit.SECONDS)
                success = true
            } catch (error: Throwable) { failure = error; throw error }
            finally {
                // Prevent any late callback from changing the setting after restoration. A cancelled
                // future is not a resource-close receipt; drain the same queue before touching rows.
                synchronized(settingLock) { stopped.set(true) }
                preserveSafetyCleanup(failure, {
                    if (!success) {
                        handle?.requestStop()
                        AndroidManualOriginalTrialSaves.discardPreview(app).get(30, TimeUnit.SECONDS)
                        // Retain synthetic rows and private evidence after every failed/uncertain run.
                    } else {
                        val originalUri = requireNotNull(sourceUri)
                        val jpegUri = requireNotNull(outputUri)
                        val jpegName = requireNotNull(outputName)
                        // Verify both exact owned rows before deleting either; no collection cleanup.
                        requireOwnedPublishedRow(resolver, originalUri, sourceName, app.packageName)
                        requireOwnedPublishedRow(resolver, jpegUri, jpegName, app.packageName)
                        deleteExactOwnedRow(resolver, jpegUri, jpegName, app.packageName)
                        deleteExactOwnedRow(resolver, originalUri, sourceName, app.packageName)
                    }
                }, {
                    val editor = preferences.edit()
                    if (previousSetting == null) editor.remove("develop/engine")
                    else editor.putString("develop/engine", previousSetting)
                    check(editor.commit()) { "Restore original develop-engine preference" }
                })
            }
        }

        private fun requireOwnedPublishedRow(resolver: ContentResolver, uri: Uri, name: String, owner: String) {
            require(uri.scheme == "content" && uri.authority == "media" && ContentUris.parseId(uri) > 0)
            val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.IS_PENDING)
            requireNotNull(resolver.query(uri, columns, null, null, null)).use { cursor ->
                check(cursor.count == 1 && cursor.moveToFirst())
                check(cursor.getLong(0) == ContentUris.parseId(uri) && cursor.getString(1) == name &&
                    cursor.getString(2) == owner && !cursor.isNull(3) && cursor.getInt(3) == 0)
            }
        }

        private fun deleteExactOwnedRow(resolver: ContentResolver, uri: Uri, name: String, owner: String) {
            requireOwnedPublishedRow(resolver, uri, name, owner)
            check(resolver.delete(uri,
                "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0",
                arrayOf(owner, name)) == 1)
        }
    }

    /** Real decode/render, owner, journal and MediaStore publication; no production test hook.
     * Factory/admission/FGS/UI wiring remains covered separately, not simulated by this adapter. */
    private class Journal {
        fun gpuSaveKeepsStageOrderPublicationAndEveryJournalRevisionAcrossRetries() {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
            requireGpuSaveSafetyFixture()
            // Cover rotated/manual and unrotated/full-strength recipes without CPU worker comparisons.
            verifyCase(app, orientation = 6, strength = .45, edits = PhotoAdjustments(20.0, .3), generations = listOf(1))
            verifyCase(app, orientation = 1, strength = 1.0, edits = PhotoAdjustments.NONE, generations = listOf(1))
        }

        private data class Observation(
            val jpeg: ByteArray,
            val stages: List<OriginalStage>,
            val events: List<String>,
            val records: List<JpegPublicationRecord>,
        )

        private fun verifyCase(app: Context, orientation: Int, strength: Double, edits: PhotoAdjustments, generations: List<Int>) {
            val resolver = app.contentResolver
            val sourceName = "synthetic_save_parity_${UUID.randomUUID()}.dng"
            val sourceUri = requireNotNull(resolver.insert(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, sourceName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Cinematic Camera Synthetic Tests/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }))
            val root = File(app.noBackupFilesDir, "synthetic-save-parity-${UUID.randomUUID()}")
            check(root.mkdir())
            val outputs = mutableListOf<JpegPublicationRecord>()
            var success = false
            try {
                val sourceBytes = requireNotNull(resolver.openOutputStream(sourceUri, "w")).use {
                    writeSyntheticTrialDng(it, 64, 48, orientation)
                }
                assertEquals(1, resolver.update(sourceUri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null))
                val source = SharedOriginalReference(sourceUri.toString(), DngContentVerifier.identify(sourceBytes,
                    { requireNotNull(resolver.openInputStream(sourceUri)) }), OriginalGrant.APP_OWNED)
                val observations = generations.map { generation ->
                    val request = Original24Request(ManualOriginalTrialRequests.identity(source), generation.toLong(), source, strength, edits)
                    runArm(app, File(root, "generation-$generation"), request).also { outputs += it.records.last() }
                }
                assertEquals(source.fingerprint, DngContentVerifier.verify(source.fingerprint,
                    { requireNotNull(resolver.openInputStream(sourceUri)) }))
                android.util.Log.i("GpuSaveJournalSafety", "PASS synthetic=64x48 orientation=$orientation strength=$strength " +
                    "generations=${generations.joinToString(",")} jpegBytes=${observations[0].jpeg.size} " +
                    "sha256=${observations[0].records.last().fingerprint.sha256} journalStates=7 retries=2")
                success = true
            } finally {
                // On any failed/uncertain outcome retain only this test's synthetic evidence for inspection.
                if (success) {
                    val rows = MediaStoreJpegRows(app)
                    outputs.forEach { record ->
                        assertTrue(record.target.accepts(requireNotNull(rows.inspect(requireNotNull(record.uri))), false))
                    }
                    requireOwnedSource(app, sourceUri, sourceName)
                    outputs.forEach { record ->
                        assertEquals(1, resolver.delete(Uri.parse(requireNotNull(record.uri)),
                            "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0",
                            arrayOf(app.packageName, record.target.displayName)))
                    }
                    assertEquals(1, resolver.delete(sourceUri,
                        "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0",
                        arrayOf(app.packageName, sourceName)))
                    assertTrue(root.deleteRecursively())
                }
            }
        }

        private fun runArm(app: Context, root: File, request: Original24Request): Observation {
            check(root.mkdir())
            val events = mutableListOf<String>()
            val stages = mutableListOf<OriginalStage>()
            val records = mutableListOf<JpegPublicationRecord>()
            fun trackedStorage(kind: CaptureJournalFile, onCommit: (ByteArray) -> Unit): AtomicJournalStorage {
                val delegate = AndroidAtomicJournalStorage(root, request.captureId, kind)
                return object : AtomicJournalStorage by delegate {
                    override fun replace(contents: ByteArray) {
                        delegate.replace(contents)
                        assertArrayEquals(contents, delegate.read(CaptureReceiptCodec.MAX_BYTES))
                        onCommit(contents)
                    }
                }
            }
            val intentStorage = trackedStorage(CaptureJournalFile.MANUAL_REQUEST) {
                assertArrayEquals(ManualOriginalTrialRequestCodec.encode(request), it)
                events += "INTENT"
            }
            val journalStorage = trackedStorage(CaptureJournalFile.JPEG_PUBLICATION) {
                val record = JpegPublicationCodec.decode(it)
                assertEquals(request.captureId, record.target.captureId)
                assertEquals(request.generation, record.target.generation)
                assertEquals(request.captureId, record.render.request.captureId)
                assertEquals(request.generation, record.render.request.generation)
                assertEquals(request.source, record.render.request.source)
                assertEquals(request.recipe, record.render.request.recipe)
                records += record
                events += "JOURNAL_${record.phase}"
            }
            val journal = JpegPublicationJournal(request.captureId, request.generation, journalStorage)
            val files = RenderedJpegFiles(root, request.captureId, request.generation)
            val sourceUri = Uri.parse(request.source.uri)
            fun sourceInput() = requireNotNull(app.contentResolver.openInputStream(sourceUri))
            val io = object : AutoRenderIo {
                override fun openOriginal() = sourceInput()
                override fun openOriginalDescriptor(): AutoReadOnlyDescriptor = error("Use verified snapshot")
                override fun openOutput() = files.createOutput()
                override fun openOutputRead() = files.openRead()
            }
            val scratch = File(root, "scratch")
            var attempt: Original24Attempt? = null
            var publication: RecoverablePhotoPublisher? = null
            var renderCount = 0
            var publisherCount = 0
            val delegateRows = MediaStoreJpegRows(app)
            val rows = object : RenderedJpegRows by delegateRows {
                override fun insert(target: JpegPublicationTarget): String? {
                    assertEquals(JpegPublicationPhase.INSERTING, journal.read()?.phase)
                    assertFalse(requireNotNull(attempt).hasUnreleasedResources)
                    events += "ROW_INSERT"
                    return delegateRows.insert(target)
                }
                override fun openOutput(target: JpegPublicationTarget, uri: String): java.io.OutputStream {
                    assertEquals(JpegPublicationPhase.COPYING, journal.read()?.phase)
                    events += "ROW_WRITE"
                    return object : FilterOutputStream(delegateRows.openOutput(target, uri)) {
                        private var closed = false
                        override fun write(bytes: ByteArray, offset: Int, length: Int) = out.write(bytes, offset, length)
                        override fun close() {
                            if (!closed) { super.close(); closed = true; events += "ROW_CLOSE" }
                        }
                    }
                }
                override fun publish(target: JpegPublicationTarget, uri: String) {
                    assertEquals(JpegPublicationPhase.PUBLISHING, journal.read()?.phase)
                    assertFalse(requireNotNull(attempt).hasUnreleasedResources)
                    delegateRows.publish(target, uri)
                    events += "ROW_PUBLISH"
                }
            }
            val backend = object : ManualOriginalTrialSaveBackend {
                override val hasUnreleasedResources get() = attempt?.hasUnreleasedResources == true
                override fun readPublication() = journal.read()
                override fun render(stop: () -> Boolean): ManualOriginalTrialRender {
                    renderCount++
                    assertArrayEquals(ManualOriginalTrialRequestCodec.encode(request), intentStorage.read(ManualOriginalTrialRequestCodec.MAX_BYTES))
                    events += "RENDER_ENTER"
                    val engine = Original24Attempt(app, request, io, scratch,
                        trace = OriginalStageTrace { stage, _, complete -> assertTrue(complete); stages += stage },
                        developEngine = DevelopEngine.GPU).also { attempt = it }
                    val result = engine.use { it.render(stop) }
                    assertFalse(engine.hasUnreleasedResources)
                    assertFalse(scratch.exists())
                    events += "RENDER_CLOSED"
                    return ManualOriginalTrialRender(RenderedJpegRequest(request.captureId, request.generation, request.source,
                        request.recipe, result.output), result.geometry, result.fingerprint, request.strength, result.externalEv, request.adjustments)
                }
                override fun publisher(render: ManualOriginalTrialRender): ManualOriginalTrialPublication {
                    publisherCount++
                    assertFalse(hasUnreleasedResources)
                    files.sealCompleted()
                    events += "PUBLISHER"
                    val owner = RecoverablePhotoPublisher(journal, rows, render, setOf(ManualOriginalTrialRender.CONTRACT),
                        object : RenderedJpegInput {
                            override fun openJpeg() = files.openRead()
                            override fun openOriginal(reference: SharedOriginalReference): java.io.InputStream {
                                assertEquals(request.source, reference)
                                return sourceInput()
                            }
                        }, AndroidJpegInspector()) { true }.also { publication = it }
                    return object : ManualOriginalTrialPublication {
                        override val hasUnreleasedResources get() = owner.hasUnreleasedResources
                        override fun advance(stop: () -> Boolean) = owner.advance(stop)
                        override fun releaseResources() = owner.releaseResources()
                    }
                }
                override fun releaseResources() { attempt?.close() }
            }
            val owner = ManualOriginalTrialSaveOwner(request, backend, intentStorage) { true }
            var failure: Throwable? = null
            try {
                val result = owner.advance()
                assertEquals("Save failed: ${owner.lastFailure?.javaClass?.simpleName}", ManualOriginalTrialSavePhase.PUBLISHED, result.phase)
                assertFalse(owner.hasUnreleasedResources)
                val record = requireNotNull(journal.read())
                assertEquals(record.uri, result.uri)
                assertEquals(request.source, record.render.request.source)
                assertEquals(request.recipe, record.render.request.recipe)
                assertEquals(request.captureId, record.target.captureId)
                assertEquals(request.generation, record.target.generation)
                assertEquals(JpegPublicationPhase.entries.filter { it != JpegPublicationPhase.UNKNOWN }, records.map { it.phase })
                assertEquals((0L..6L).toList(), records.map { it.revision })
                assertEquals(1, records.map { it.target }.distinct().size)
                assertEquals(listOf(null, null) + List(5) { record.uri }, records.map { it.uri })
                assertEquals(listOf("INTENT", "RENDER_ENTER", "RENDER_CLOSED", "PUBLISHER",
                    "JOURNAL_PREPARED", "JOURNAL_INSERTING", "ROW_INSERT", "JOURNAL_ROW_RECORDED",
                    "JOURNAL_COPYING", "ROW_WRITE", "ROW_CLOSE", "JOURNAL_BYTES_COMPLETE",
                    "JOURNAL_PUBLISHING", "ROW_PUBLISH", "JOURNAL_PUBLISHED"), events)
                assertTrue(stages.containsAll(listOf(OriginalStage.JPEG_ENCODE, OriginalStage.JPEG_INSPECT,
                    OriginalStage.SOURCE_VERIFY_AFTER, OriginalStage.RESOURCE_CLOSE)))
                assertTrue(stages.indexOf(OriginalStage.JPEG_ENCODE) < stages.indexOf(OriginalStage.JPEG_INSPECT))
                assertTrue(stages.indexOf(OriginalStage.JPEG_INSPECT) < stages.indexOf(OriginalStage.SOURCE_VERIFY_AFTER))
                assertTrue(stages.indexOf(OriginalStage.SOURCE_VERIFY_AFTER) < stages.indexOf(OriginalStage.RESOURCE_CLOSE))
                assertFalse(OriginalStage.R7_COLOR_FUSED in stages)
                val jpeg = requireNotNull(app.contentResolver.openInputStream(Uri.parse(requireNotNull(record.uri)))).use { it.readBytes() }
                val inspection = AndroidJpegInspector().inspect({ jpeg.inputStream() }, jpeg.size.toLong()) { false }
                assertEquals(record.fingerprint, inspection.fingerprint)
                assertEquals(record.render.request.output, inspection.output)
                assertEquals(1, inspection.output.orientation)
                val persisted = requireNotNull(journalStorage.read(JpegPublicationCodec.MAX_BYTES))
                val eventsBeforeRetry = events.toList()
                val stagesBeforeRetry = stages.toList()
                repeat(2) {
                    assertEquals(result, owner.advance())
                    assertEquals(record, journal.read())
                    assertArrayEquals(persisted, journalStorage.read(JpegPublicationCodec.MAX_BYTES))
                    assertEquals(eventsBeforeRetry, events)
                    assertEquals(stagesBeforeRetry, stages)
                    assertEquals(1, renderCount); assertEquals(1, publisherCount)
                    assertFalse(owner.hasUnreleasedResources)
                }
                assertEquals(request.source.fingerprint, DngContentVerifier.verify(request.source.fingerprint, ::sourceInput))
                return Observation(jpeg, stages.toList(), events.toList(), records.toList())
            } catch (error: Throwable) { failure = error; throw error }
            finally {
                preserveSafetyCleanup(failure,
                    { owner.releaseResources() },
                    { assertFalse(owner.hasUnreleasedResources) },
                    { assertFalse(publication?.hasUnreleasedResources == true) })
            }
        }

        private fun requireOwnedSource(app: Context, uri: Uri, name: String) {
            requireNotNull(app.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.IS_PENDING), null, null, null)).use {
                check(it.count == 1 && it.moveToFirst())
                check(it.getString(0) == name && it.getString(1) == app.packageName && !it.isNull(2) && it.getInt(2) == 0)
            }
        }
    }

    /**
     * #289: synthetic 12MP factory/export safety, never a physical-device or pixel-quality gate.
     * The exception injection is NOT a real driver loss. Current EGL witnesses route selection;
     * owner/workspace observations do not expose or prove the private GPU texture-ledger balance.
     * Cancellation before a render proof and UI/FGS retry are deliberately separate coverage.
     */
    private class FullSize {
        fun pseudoContextLossRequiresExplicitRetryAndKeepsFrozenGpuAt12Mp() = withFixture { fixture ->
            val save = fixture.prepare(.45, PhotoAdjustments(20.0, .3))
            val request = save.request
            val beforeCount = fixture.failureCount()
            check(beforeCount in 0 until Long.MAX_VALUE) { "Failure counter must permit one observable increment" }
            val injected = GpuWitness(fixture, save, injectAt = INJECT_AT_GL_CHECKPOINT)

            val failed = save.advance(ALLOWED, stop = injected::stop).get(SAVE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals(ManualOriginalTrialSavePhase.GPU_FAILED, failed.phase)
            assertEquals(ManualOriginalTrialSaveReason.OPERATION_FAILED, failed.reason)
            assertTrue("A failed image producer must not publish a URI", failed.uri == null)
            assertEquals(GpuSaveFailure(GpuSaveFailureReason.CONTEXT_LOST, 1), failed.gpuFailure)
            assertTrue("The one-shot GL-side pseudo exception must be reached", injected.injected.get())
            assertEquals(INJECT_AT_GL_CHECKPOINT, injected.checkpoints.get())
            assertTrue("GPU entry must observe the source snapshot and full RGB16 raster", injected.sourceReady.get())
            assertEquals(DevelopEngine.GPU, fixture.setting.current())
            fixture.assertFailedProducerClosed(save)
            fixture.assertOriginalUnchanged()
            fixture.assertFailureRecord(beforeCount + 1, GpuSaveFailureReason.CONTEXT_LOST.code)
            val intent = requireNotNull(fixture.intent(save).read(ManualOriginalTrialRequestCodec.MAX_BYTES))
            assertTrue("A retry must retain the exact durable intent",
                intent.contentEquals(ManualOriginalTrialRequestCodec.encode(request)))

            // A normal advance may inspect/release the owner, but must not silently render again.
            val ordinary = GpuWitness(fixture, save)
            val unchanged = save.advance(ALLOWED, stop = ordinary::stop).get(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertTrue("Normal advance must keep the same retryable failure", failed == unchanged)
            assertEquals(0, ordinary.checkpoints.get())
            fixture.assertFailedProducerClosed(save)
            fixture.assertFailureRecord(beforeCount + 1, GpuSaveFailureReason.CONTEXT_LOST.code)
            assertTrue("Normal advance must not replace the durable intent",
                intent.contentEquals(requireNotNull(fixture.intent(save).read(ManualOriginalTrialRequestCodec.MAX_BYTES))))
            fixture.assertOriginalUnchanged()

            // Change only the next-save preference. This same generation must still retry on GPU.
            check(fixture.app.getSharedPreferences("capture-probe", Context.MODE_PRIVATE).edit().putString(ENGINE_KEY, "CPU").commit())
            assertEquals(DevelopEngine.GPU, fixture.setting.current())
            val retry = GpuWitness(fixture, save)
            val published = save.advance(ALLOWED, retryGpuFailure = true, stop = retry::stop)
                .get(SAVE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertTrue("Explicit retry must keep the original immutable request", request == save.request)
            assertEquals(GpuSaveFailure(GpuSaveFailureReason.CONTEXT_LOST, 1), published.gpuFailure)
            fixture.verifyPublication(save, published, retry)
            fixture.assertFailureRecord(beforeCount + 1, GpuSaveFailureReason.CONTEXT_LOST.code)
            assertEquals(DevelopEngine.GPU, fixture.setting.current())
            assertTrue("Successful retry must not erase or replace the durable intent",
                intent.contentEquals(requireNotNull(fixture.intent(save).read(ManualOriginalTrialRequestCodec.MAX_BYTES))))
            Log.i(TAG, "case=pseudo_context_loss pixels=12000000 injection=current_egl_callback " +
                "checkpoint=$INJECT_AT_GL_CHECKPOINT reason=gpu_context_lost ownerCount=1 " +
                "aggregateDelta=1 automaticRetry=false explicitRetry=published resourcesClosed=true")
        }

        fun fiveConsecutiveGpuWritesUseNewGenerationsAndReleaseEachOwnerAt12Mp() = withFixture { fixture ->
            val beforeCount = fixture.failureCount()
            val beforeReason = fixture.failureReason()
            val generations = mutableSetOf<Long>()
            val recipes = mutableSetOf<RenderRecipeSnapshot>()
            val publications = mutableSetOf<Uri>()
            var previous: AndroidManualOriginalTrialSaves.ManualOriginalTrialHandle? = null
            repeat(5) { index ->
                // Every nonzero strength and pair of accepted edits is distinct. No published-handle
                // reconciliation is counted as a write, and every iteration must enter a real GL save.
                val strength = .25 + index * .1
                val edits = PhotoAdjustments(-20.0 + index * 10.0, -.2 + index * .1)
                val save = fixture.prepare(strength, edits)
                previous?.let {
                    assertNotSame(it, save)
                    assertFalse("The previous owner must be closed before a new generation", it.hasUnreleasedResources)
                    assertEquals(it.request.generation + 1, save.request.generation)
                }
                assertTrue("Every write needs a distinct generation", generations.add(save.request.generation))
                assertTrue("Every write needs a distinct recipe", recipes.add(save.request.recipe))
                val witness = GpuWitness(fixture, save)
                val published = save.advance(ALLOWED, stop = witness::stop).get(SAVE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                assertNull(published.gpuFailure)
                val record = fixture.verifyPublication(save, published, witness)
                assertTrue("Every generation must publish its own JPEG", publications.add(Uri.parse(requireNotNull(record.uri))))
                fixture.assertFailureRecord(beforeCount, beforeReason)
                assertEquals(DevelopEngine.GPU, fixture.setting.current())
                previous = save
                Log.i(TAG, "case=consecutive_write pixels=12000000 completed=${index + 1} " +
                    "newGeneration=true gpuObserved=true publicationVerified=true originalUnchanged=true resourcesClosed=true")
            }
            assertEquals(5, generations.size)
            assertEquals(5, recipes.size)
            assertEquals(5, publications.size)
            assertTrue("All five producer/publication owners must be closed", fixture.handles.all { !it.hasUnreleasedResources })
        }

        fun optIn24MpGpuWritePublishesOriginalSizeAndReleasesOwners() {
            check(InstrumentationRegistry.getArguments().getString("gpuExport24") == "true") { "24MP execution requires gpuExport24=true" }
            withFixture(width = 6000, height = 4000) { fixture ->
                val beforeCount = fixture.failureCount()
                val beforeReason = fixture.failureReason()
                val save = fixture.prepare(.45, PhotoAdjustments(20.0, .3))
                val witness = GpuWitness(fixture, save)
                val published = save.advance(ALLOWED, stop = witness::stop)
                    .get(SAVE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                assertNull(published.gpuFailure)
                fixture.verifyPublication(save, published, witness)
                fixture.assertFailureRecord(beforeCount, beforeReason)
                assertEquals(DevelopEngine.GPU, fixture.setting.current())
                Log.i(TAG, "case=single_24mp_write pixels=24000000 gpuObserved=true " +
                    "publicationVerified=true originalUnchanged=true resourcesClosed=true")
            }
        }

        fun optIn24MpCancellationDrainsGpuOwnerAndPreservesOriginal() {
            check(InstrumentationRegistry.getArguments().getString("gpuExport24") == "true")
            withFixture(width = 6000, height = 4000) { fixture ->
                val save = fixture.prepare(.45, PhotoAdjustments(20.0, .3))
                val request = save.request
                val beforeCount = fixture.failureCount()
                val beforeReason = fixture.failureReason()
                val witness = GpuWitness(fixture, save, cancelAt = INJECT_AT_GL_CHECKPOINT)
                val cancelled = save.advance(ALLOWED, stop = witness::stop).get(SAVE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                assertEquals(INJECT_AT_GL_CHECKPOINT, witness.checkpoints.get())
                assertTrue("Cancellation follows a full-size native raster and real GPU entry", witness.sourceReady.get())
                assertEquals(ManualOriginalTrialSavePhase.CANCELLED, cancelled.phase)
                assertEquals(ManualOriginalTrialSaveReason.STOPPED, cancelled.reason)
                assertNull(cancelled.uri)
                assertNull(cancelled.gpuFailure)
                fixture.assertFailedProducerClosed(save)
                fixture.assertOriginalUnchanged()
                fixture.assertFailureRecord(beforeCount, beforeReason)
                val intent = requireNotNull(fixture.intent(save).read(ManualOriginalTrialRequestCodec.MAX_BYTES))
                assertArrayEquals(ManualOriginalTrialRequestCodec.encode(request), intent)
                fixture.stopped.set(false)
                val noRetry = GpuWitness(fixture, save)
                assertEquals(cancelled, save.advance(ALLOWED, stop = noRetry::stop).get(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                assertEquals(0, noRetry.checkpoints.get())
                fixture.assertFailedProducerClosed(save)
                assertArrayEquals(intent, fixture.intent(save).read(ManualOriginalTrialRequestCodec.MAX_BYTES))
            }
        }
        /** Count callbacks with a current EGL context, not rows, bands, passes, or elapsed time. */
        private class GpuWitness(
            private val fixture: Fixture,
            private val save: AndroidManualOriginalTrialSaves.ManualOriginalTrialHandle,
            private val injectAt: Int? = null,
            private val cancelAt: Int? = null,
        ) {
            val checkpoints = AtomicInteger()
            val sourceReady = AtomicBoolean()
            val injected = AtomicBoolean()

            fun stop(): Boolean {
                if (fixture.stopped.get()) return true
                if (EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT) {
                    val checkpoint = checkpoints.incrementAndGet()
                    if (checkpoint == 1) {
                        val scratch = fixture.scratch(save)
                        val snapshot = File(scratch, "source-snapshot.dng")
                        val ready = snapshot.isFile && snapshot.length() == fixture.source.fingerprint.bytes &&
                            File(scratch, "source-linear.rgb16").let {
                                it.isFile && it.length() == fixture.width.toLong() * fixture.height * 6
                            }
                        if (ready) {
                            DngContentVerifier.verify(fixture.source.fingerprint, { snapshot.inputStream() }, fixture.stopped::get)
                            sourceReady.set(true)
                        }
                    }
                    // Delayed, bounded pseudo failure exercises a started producer. Fence polling
                    // also invokes stop: this number deliberately claims no exact band boundary.
                    if (checkpoint == cancelAt) { fixture.stopped.set(true); return true }
                    if (checkpoint == injectAt && injected.compareAndSet(false, true))
                        throw GpuContextLostException("Synthetic export pseudo context loss")
                }
                // The post-GL classification/cleanup checks must see false, not cancellation.
                return false
            }
        }

        private class Fixture(val app: Context, val width: Int, val height: Int) {
            val resolver: ContentResolver = app.contentResolver
            val setting = DevelopEngineSetting(app)
            val stopped = AtomicBoolean()
            val handles = mutableListOf<AndroidManualOriginalTrialSaves.ManualOriginalTrialHandle>()
            val outputs = mutableListOf<OwnedRow>()
            val sourceName = "synthetic_gpu_export_safety_${UUID.randomUUID()}.dng"
            var sourceUri: Uri? = null
            lateinit var source: SharedOriginalReference
            private val failures = app.getSharedPreferences("gpu-export-failures", Context.MODE_PRIVATE)

            fun createSource() {
                val uri = requireNotNull(resolver.insert(
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, sourceName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Cinematic Camera Synthetic Tests/")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    })).also { sourceUri = it }
                // Streaming fixture generation avoids a second full-size source byte array.
                val bytes = requireNotNull(resolver.openOutputStream(uri, "w")).use {
                    writeSyntheticTrialDng(it, width, height, 1)
                }
                assertTrue("Synthetic source must respect factory admission", bytes in 1..64L * 1024 * 1024)
                assertEquals(1, resolver.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null))
                val fingerprint = DngContentVerifier.identify(bytes, { requireNotNull(resolver.openInputStream(uri)) })
                source = SharedOriginalReference(uri.toString(), fingerprint, OriginalGrant.APP_OWNED)
            }

            fun prepare(strength: Double, edits: PhotoAdjustments): AndroidManualOriginalTrialSaves.ManualOriginalTrialHandle {
                val save = AndroidManualOriginalTrialSaves.prepare(app, source, strength, ALLOWED, edits, stopped::get)
                    .get(PREPARE_TIMEOUT_SECONDS, TimeUnit.SECONDS).also(handles::add)
                assertTrue("Prepared source must remain the synthetic original", source == save.request.source && save.matches(source))
                assertEquals(strength, save.appliedStrength, 0.0)
                assertEquals(edits, save.appliedAdjustments)
                assertEquals(ManualOriginalTrialRender.recipe(strength, edits), save.request.recipe)
                assertEquals(ManualOriginalTrialSavePhase.READY, save.state.value.phase)
                assertEquals(width, save.geometry.rawWidth); assertEquals(height, save.geometry.rawHeight)
                assertEquals(width, save.geometry.sourceWidth); assertEquals(height, save.geometry.sourceHeight)
                assertEquals(width, save.geometry.outputWidth); assertEquals(height, save.geometry.outputHeight)
                assertEquals(1, save.geometry.orientation)
                assertFalse("Preparation must not create a JPEG", File(directory(save), "output.jpg").exists())
                assertTrue("A new generation must not already have a publication", journal(save).read() == null)
                assertFalse(save.hasUnreleasedResources)
                return save
            }

            fun directory(save: AndroidManualOriginalTrialSaves.ManualOriginalTrialHandle) =
                RenderedJpegFiles(File(app.noBackupFilesDir, "raw-captures"), save.request.captureId,
                    save.request.generation).generationRoot()
            fun scratch(save: AndroidManualOriginalTrialSaves.ManualOriginalTrialHandle) = File(directory(save), "original-work")
            private fun storage(save: AndroidManualOriginalTrialSaves.ManualOriginalTrialHandle, file: CaptureJournalFile) =
                AndroidAtomicJournalStorage(requireNotNull(directory(save).parentFile), save.request.generation.toString(), file)
            fun intent(save: AndroidManualOriginalTrialSaves.ManualOriginalTrialHandle) = storage(save, CaptureJournalFile.MANUAL_REQUEST)
            fun journal(save: AndroidManualOriginalTrialSaves.ManualOriginalTrialHandle) =
                JpegPublicationJournal(save.request.captureId, save.request.generation, storage(save, CaptureJournalFile.JPEG_PUBLICATION))

            fun assertOriginalUnchanged() {
                val verified = DngContentVerifier.verify(source.fingerprint,
                    { requireNotNull(resolver.openInputStream(requireNotNull(sourceUri))) })
                assertEquals(source.fingerprint, verified)
                requireOwnedPublishedRow(resolver, OwnedRow(requireNotNull(sourceUri), sourceName), app.packageName)
            }

            fun assertFailedProducerClosed(save: AndroidManualOriginalTrialSaves.ManualOriginalTrialHandle) {
                assertFalse("The failed producer must release all observable owner resources", save.hasUnreleasedResources)
                assertFalse("The failed producer must remove its snapshot/RGB16 workspace", scratch(save).exists())
                assertFalse("A pre-JPEG GPU failure must not retain an output", File(directory(save), "output.jpg").exists())
                assertTrue("A pre-JPEG GPU failure must not reach publication", journal(save).read() == null)
            }

            fun failureCount() = failures.getLong("count", 0)
            fun failureReason(): String? = failures.getString("lastReason", null)
            fun assertFailureRecord(count: Long, reason: String?) {
                // Only observe the real AndroidGpuSaveFailures store. Do not seed/reset the count.
                assertEquals(count, failureCount())
                assertEquals(reason, failureReason())
            }

            fun verifyPublication(save: AndroidManualOriginalTrialSaves.ManualOriginalTrialHandle,
                state: ManualOriginalTrialSaveState, witness: GpuWitness): JpegPublicationRecord {
                assertEquals(ManualOriginalTrialSavePhase.PUBLISHED, state.phase)
                assertTrue("Every completed write must actually enter GPU with current EGL", witness.checkpoints.get() > 0)
                assertTrue("Every write must rebuild the snapshot and complete RGB16 source", witness.sourceReady.get())
                assertFalse("Producer and publisher resources must be closed", save.hasUnreleasedResources)
                assertFalse("Successful write must remove its snapshot/RGB16 workspace", scratch(save).exists())
                val uri = Uri.parse(requireNotNull(state.uri))
                assertTrue("JPEG publication must not replace the source row", uri != sourceUri)
                val record = requireNotNull(journal(save).read())
                outputs += OwnedRow(uri, record.target.displayName)
                assertEquals(JpegPublicationPhase.PUBLISHED, record.phase)
                assertTrue("Publication journal and owner must agree", record.uri == state.uri)
                val proof = record.render as ManualOriginalTrialRender
                assertTrue("Render proof must identify this source", proof.request.source == source)
                assertTrue("Render proof must identify this generation", proof.request.captureId == save.request.captureId)
                assertEquals(save.request.generation, proof.request.generation)
                assertEquals(save.request.recipe, proof.request.recipe)
                assertEquals(save.appliedStrength, proof.appliedStrength, 0.0)
                assertEquals(save.appliedAdjustments, proof.adjustments)
                assertEquals(OriginalRasterGeometry(width, height, 1, width, height, true), proof.geometry)
                requireOwnedPublishedRow(resolver, outputs.last(), app.packageName)
                val inspection = AndroidJpegInspector().inspect(
                    { requireNotNull(resolver.openInputStream(uri)) }, record.fingerprint.bytes) { false }
                assertEquals(record.fingerprint, inspection.fingerprint)
                assertEquals(proof.request.output, inspection.output)
                assertEquals(width, inspection.output.width); assertEquals(height, inspection.output.height)
                assertEquals(1, inspection.output.orientation)
                assertEquals("sRGB", inspection.output.color)
                // Decode the actual JPEG at a bounded sample size, not a CPU look or pixel oracle.
                val decoded = requireNotNull(resolver.openInputStream(uri)).use {
                    requireNotNull(BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 8 }))
                }
                try {
                    assertEquals(width / 8, decoded.width); assertEquals(height / 8, decoded.height)
                    assertTrue(requireNotNull(decoded.colorSpace).isSrgb)
                } finally { decoded.recycle() }
                assertOriginalUnchanged()
                return record
            }
        }

        private data class OwnedRow(val uri: Uri, val name: String)

        private fun withFixture(width: Int = WIDTH, height: Int = HEIGHT, run: (Fixture) -> Unit) {
            val app = isolatedGpuSaveSafetyApp()
            requireGpuSaveSafetyFixture()
            val capabilities = GlThread().use { thread -> thread.call {
                EglContexts(thread, app.assets).use { GlCapabilities.inspect(it) }
            } }
            assertTrue("GPU capabilities missing: ${capabilities.missing}", capabilities.supported)
            assertTrue("The source width requires matching texture support", capabilities.maxTextureSize >= width)
            val preferences = app.getSharedPreferences("capture-probe", Context.MODE_PRIVATE)
            val hadEngine = preferences.contains(ENGINE_KEY)
            val previousEngine = preferences.getString(ENGINE_KEY, null)
            val fixture = Fixture(app, width, height)
            var success = false
            var failure: Throwable? = null
            try {
                assertFalse(fixture.setting.visible)
                assertFalse(fixture.setting.select(DevelopEngine.CPU, GpuAvailability.Available))
                assertEquals(DevelopEngine.GPU, fixture.setting.current())
                DevelopExecution.updateConditions(ALLOWED)
                fixture.createSource()
                run(fixture)
                // Same serial queue drain is a resource-close boundary; Future cancellation is not.
                AndroidManualOriginalTrialSaves.discardPreview(app).get(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                assertTrue(fixture.handles.all { !it.hasUnreleasedResources })
                fixture.assertOriginalUnchanged()
                success = true
            } catch (error: Throwable) { failure = error; throw error }
            finally {
                fixture.stopped.set(true)
                var terminal = failure
                fun attempt(action: () -> Unit) {
                    try { action() } catch (error: Throwable) {
                        val first = terminal
                        if (first == null) terminal = error
                        else if (first !== error) first.addSuppressed(error)
                    }
                }
                if (!success) {
                    fixture.handles.forEach { handle -> attempt { handle.requestStop() } }
                    attempt {
                        AndroidManualOriginalTrialSaves.discardPreview(app).get(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    }
                    // Preserve exact synthetic rows/private evidence on every failed or uncertain run.
                }
                attempt {
                    val editor = preferences.edit()
                    if (hadEngine) editor.putString(ENGINE_KEY, previousEngine) else editor.remove(ENGINE_KEY)
                    check(editor.commit()) { "Restore exact prior develop-engine preference" }
                    check(preferences.contains(ENGINE_KEY) == hadEngine && preferences.getString(ENGINE_KEY, null) == previousEngine)
                }
                if (success && terminal == null) attempt {
                    val source = OwnedRow(requireNotNull(fixture.sourceUri), fixture.sourceName)
                    val rows = fixture.outputs + source
                    assertEquals("Cleanup targets must be distinct", rows.size, rows.map { it.uri }.toSet().size)
                    // Validate every exact owned row before deleting any. No collection cleanup.
                    rows.forEach { requireOwnedPublishedRow(fixture.resolver, it, app.packageName) }
                    rows.forEach { row ->
                        requireOwnedPublishedRow(fixture.resolver, row, app.packageName)
                        check(fixture.resolver.delete(row.uri,
                            "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0",
                            arrayOf(app.packageName, row.name)) == 1)
                    }
                }
                if (failure == null) terminal?.let { throw it }
            }
        }

        companion object {
            private const val TAG = "GpuExportSafety"
            private const val ENGINE_KEY = "develop/engine"
            private const val WIDTH = 4000
            private const val HEIGHT = 3000
            private const val INJECT_AT_GL_CHECKPOINT = 1024
            // Safety bounds only, not speed targets or performance measurements.
            private const val PREPARE_TIMEOUT_SECONDS = 120L
            private const val SAVE_TIMEOUT_SECONDS = 600L
            private const val CLOSE_TIMEOUT_SECONDS = 60L
            private val ALLOWED = AutoDevelopConditions(true, false, false, false, true, true, true, true,
                previewMemoryAvailable = true)

            private fun requireOwnedPublishedRow(resolver: ContentResolver, row: OwnedRow, owner: String) {
                require(row.uri.scheme == "content" && row.uri.authority == "media" && ContentUris.parseId(row.uri) > 0)
                val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.IS_PENDING)
                requireNotNull(resolver.query(row.uri, columns, null, null, null)).use { cursor ->
                    check(cursor.count == 1 && cursor.moveToFirst())
                    check(cursor.getLong(0) == ContentUris.parseId(row.uri) && cursor.getString(1) == row.name &&
                        cursor.getString(2) == owner && !cursor.isNull(3) && cursor.getInt(3) == 0)
                }
            }
        }
    }
}
