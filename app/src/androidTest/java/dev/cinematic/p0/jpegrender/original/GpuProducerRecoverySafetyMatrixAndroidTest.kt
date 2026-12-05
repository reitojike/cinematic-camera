package dev.cinematic.p0.jpegrender.original

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.cinematic.p0.raw.original.*
import dev.cinematic.p0.raw.original.OriginalStage
import dev.cinematic.p0.raw.original.OriginalStageTrace
import dev.cinematic.p0.rawcapture.*
import dev.cinematic.p0.testing.writeSyntheticTrialDng
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** T3 M2. Original test names are stable method selectors. */
@RunWith(AndroidJUnit4::class)
class GpuProducerRecoverySafetyMatrixAndroidTest {
    // A42 — GpuSaveProducerSafetyAndroidTest
    @Test fun gpuBandFailureAndCancellationDrainBeforeFreshAttemptCanSucceed() =
        Producer().gpuBandFailureAndCancellationDrainBeforeFreshAttemptCanSucceed()

    @Test fun unchangedMetadataCannotBypassColdSaveFingerprintBeforeOrAfterGpuJpeg() =
        Producer().unchangedMetadataCannotBypassColdSaveFingerprintBeforeOrAfterGpuJpeg()

    @Test fun partialOutputWriteNeverReturnsTrialResultOrAllowsAnotherRender() =
        Producer().partialOutputWriteNeverReturnsTrialResultOrAllowsAnotherRender()

    @Test fun failedOutputCloseRetainsOwnerUntilThatSameCloseIsAcknowledged() =
        Producer().failedOutputCloseRetainsOwnerUntilThatSameCloseIsAcknowledged()

    @Test fun sameLengthDecodableReadbackChangeNeverBecomesTrialResult() =
        Producer().sameLengthDecodableReadbackChangeNeverBecomesTrialResult()

    @Test fun stopAfterOutputStartsCannotReturnTrialResultOrRestartTheAttempt() =
        Producer().stopAfterOutputStartsCannotReturnTrialResultOrRestartTheAttempt()

    @Test fun gpuPackingReportFailureCannotPublishOrRestartTheAttempt() =
        Producer().gpuPackingReportFailureCannotPublishOrRestartTheAttempt()

    @Test fun failedReportingCannotHideThePrivateWriteFailure() =
        Producer().failedReportingCannotHideThePrivateWriteFailure()

    @Test fun unknownScratchFileKeepsGpuAttemptOwnedUntilExplicitRemovalAndClose() =
        Producer().unknownScratchFileKeepsGpuAttemptOwnedUntilExplicitRemovalAndClose()

    // A43 — GpuSaveReadbackSafetyAndroidTest
    @Test fun bothOrientationsAndStrengthsKeepSameFileProofOriginalAndReleasedOwners() =
        Readback().bothOrientationsAndStrengthsKeepSameFileProofOriginalAndReleasedOwners()

    // A44 — GpuScratchRecoverySafetyAndroidTest
    @Test fun realGpuBackendRemovesPartialJpegAfterCancellationAndFailure() =
        ScratchRecovery().realGpuBackendRemovesPartialJpegAfterCancellationAndFailure()

    @Test fun repeatedGpuCancellationLeavesNoScratchDescriptorsOrPhotoCopies() =
        ScratchRecovery().repeatedGpuCancellationLeavesNoScratchDescriptorsOrPhotoCopies()

    @Test fun coldRecoveryRejectsSymlinksOnAndroid() =
        ScratchRecovery().coldRecoveryRejectsSymlinksOnAndroid()

    @Test fun preflightFailedDeletionRetainsSnapshotAndSlotForRetry() =
        ScratchRecovery().preflightFailedDeletionRetainsSnapshotAndSlotForRetry()

    // A55 — SharedRasterCancellationSafetyAndroidTest
    @Test fun fullSizePartialRasterRemainsOwnedUntilWorkersDrainAndExplicitDispose() =
        SharedRaster().fullSizePartialRasterRemainsOwnedUntilWorkersDrainAndExplicitDispose()

    /** Ordinary GPU native-input/JPEG producer failures. Private 64x48 fixture; no shared publication. */
    private class Producer {
        fun gpuBandFailureAndCancellationDrainBeforeFreshAttemptCanSucceed() {
            for (cancel in listOf(false, true)) withFixture { f ->
                val injected = if (cancel) java.util.concurrent.CancellationException("Synthetic GPU band cancellation")
                    else dev.cinematic.p0.gpu.GpuContextLostException("Synthetic band failure, not a driver loss")
                var reached = 0
                val witness = GpuExportBoundaryWitness {
                    reached++
                    throw injected
                }
                val failure = Original24GpuOutput.observeForDiagnostics(witness).use { f.requireFailedAttempt() }
                assertEquals("No later GPU event may run after the fault", 1, reached)
                assertTrue("Preserve the injected primary in the failure chain",
                    generateSequence(failure as Throwable?) { it.cause }.any { it === injected })
                assertEquals("Fault occurs before opening a private JPEG", 0, f.outputOpens)
                assertFalse(f.output.exists())
                assertFalse(f.attempt.hasUnreleasedResources)
                assertFalse(f.scratch.exists())
                witness.assertReleased()
                f.requireRerenderRejected()
                f.verifyOriginal()
                f.requireFreshAttemptSucceeds()
            }
        }
        fun unchangedMetadataCannotBypassColdSaveFingerprintBeforeOrAfterGpuJpeg() {
            for (changeAfterOutput in listOf(false, true)) withFixture { f ->
                var restore: (() -> Unit)? = null
                if (changeAfterOutput) f.afterWrite = {
                    if (restore == null) restore = f.changePrivateOriginalWithoutChangingMetadata()
                } else restore = f.changePrivateOriginalWithoutChangingMetadata()
                try {
                    var proof: Original24RenderedJpeg? = null
                    assertThrows(DngContentChanged::class.java) { proof = f.attempt.render { false } }
                    assertNull("Changed source never becomes a verified JPEG result", proof)
                    assertEquals(if (changeAfterOutput) 1 else 0, f.outputOpens)
                    if (changeAfterOutput) {
                        assertTrue(f.writeCalls > 0)
                        assertEquals(1, f.readbackCalls)
                        assertTrue(f.outputCloseAcknowledged)
                    }
                    assertFalse(f.attempt.hasUnreleasedResources)
                    f.requireRerenderRejected()
                } finally { restore?.invoke() }
                f.verifyOriginal()
            }
        }

        fun partialOutputWriteNeverReturnsTrialResultOrAllowsAnotherRender() = withFixture { f ->
            f.failWrite = true
            f.requireFailedAttempt()
            assertTrue("Fault must be reached after native decode and row rendering", f.writeCalls > 0)
            assertTrue(f.output.length() > 0)
            assertEquals(0, f.readbackCalls)
            assertTrue(f.outputCloseAcknowledged)
            assertFalse(f.attempt.hasUnreleasedResources)
            f.requireRerenderRejected()
            f.verifyOriginal()
        }

        fun failedOutputCloseRetainsOwnerUntilThatSameCloseIsAcknowledged() = withFixture { f ->
            f.failClose = true
            f.requireFailedAttempt()
            assertTrue(f.writeCalls > 0)
            assertEquals(0, f.readbackCalls)
            assertTrue(f.closeCalls > 0)
            assertFalse(f.outputCloseAcknowledged)
            assertTrue(f.attempt.hasUnreleasedResources)
            f.requireRerenderRejected()
            assertThrows(IOException::class.java) { f.attempt.close() }
            assertFalse(f.outputCloseAcknowledged)
            assertTrue(f.attempt.hasUnreleasedResources)
            f.failClose = false
            f.attempt.close()
            assertTrue(f.outputCloseAcknowledged)
            assertFalse(f.attempt.hasUnreleasedResources)
            f.requireRerenderRejected()
            f.verifyOriginal()
        }

        fun sameLengthDecodableReadbackChangeNeverBecomesTrialResult() = withFixture { f ->
            f.alterReadback = true
            f.requireFailedAttempt()
            assertEquals(1, f.readbackCalls)
            assertTrue("Changed readback must remain a decodable JPEG of the same length", f.alteredReadbackInspected)
            assertTrue(f.outputCloseAcknowledged)
            assertFalse(f.attempt.hasUnreleasedResources)
            f.requireRerenderRejected()
            f.verifyOriginal()
        }

        fun stopAfterOutputStartsCannotReturnTrialResultOrRestartTheAttempt() = withFixture { f ->
            f.afterWrite = { f.attempt.requestStop() }
            f.requireFailedAttempt()
            assertTrue("Cancellation must occur after actual output bytes", f.writeCalls > 0)
            assertTrue(f.output.length() > 0)
            assertEquals(0, f.readbackCalls)
            assertTrue(f.outputCloseAcknowledged)
            assertFalse(f.attempt.hasUnreleasedResources)
            f.requireRerenderRejected()
            f.verifyOriginal()
        }

        fun gpuPackingReportFailureCannotPublishOrRestartTheAttempt() {
            val diagnosticFailure = IOException("Synthetic GPU row packing report failure")
            val trace = OriginalStageTrace { stage, _, _ -> if (stage == OriginalStage.BITMAP_PACK) throw diagnosticFailure }
            withFixture(trace) { f ->
                assertSame(diagnosticFailure, f.requireFailedAttempt())
                assertEquals(0, f.outputOpens)
                assertFalse(f.attempt.hasUnreleasedResources)
                f.requireRerenderRejected()
            }
        }

        fun failedReportingCannotHideThePrivateWriteFailure() {
            var unobserved: Throwable? = null
            withFixture { f ->
                f.failWrite = true
                unobserved = f.requireFailedAttempt()
                assertNotNull(f.writeFailure)
            }
            val diagnosticFailure = IOException("Synthetic codec report failure")
            val trace = OriginalStageTrace { stage, _, complete ->
                if (stage == OriginalStage.JPEG_ENCODE && !complete) throw diagnosticFailure
            }
            withFixture(trace) { f ->
                f.failWrite = true
                val actual = f.requireFailedAttempt()
                // Bitmap.compress may convert the stream exception into false; preserve the producer's
                // normal codec failure rather than assuming the platform propagates that stream object.
                assertNotNull(f.writeFailure)
                assertEquals(requireNotNull(unobserved).javaClass, actual.javaClass)
                assertEquals(requireNotNull(unobserved).message, actual.message)
                assertTrue(actual.suppressed.contains(diagnosticFailure))
                assertTrue(f.outputCloseAcknowledged)
                assertFalse(f.attempt.hasUnreleasedResources)
            }
        }

        fun unknownScratchFileKeepsGpuAttemptOwnedUntilExplicitRemovalAndClose() {
            lateinit var owned: Fixture
            var reached = false
            val trace = object : OriginalStageTrace {
                override fun started(stage: OriginalStage) {
                    if (stage == OriginalStage.BITMAP_PACK && !reached) {
                        reached = true
                        File(owned.scratch, "owned-by-test.tmp").writeText("keep")
                        owned.attempt.requestStop()
                    }
                }
                override fun finished(stage: OriginalStage, elapsedNanos: Long, completed: Boolean) = Unit
            }
            withFixture(trace) { f ->
                owned = f
                val blocker = File(f.scratch, "owned-by-test.tmp")
                var primary: Throwable? = null
                try {
                    assertThrows(java.util.concurrent.CancellationException::class.java) { f.attempt.render { false } }
                    assertTrue("GPU-selected attempt must reach the pack entry before the injected stop; drawing has not begun", reached)
                    assertTrue(f.attempt.hasUnreleasedResources)
                    assertEquals("keep", blocker.readText())
                    assertThrows(IllegalStateException::class.java) { f.attempt.close() }
                    assertTrue(f.attempt.hasUnreleasedResources)
                    assertTrue(blocker.delete()) // Only the test owns this synthetic obstruction.
                    f.attempt.close()
                    assertFalse(f.attempt.hasUnreleasedResources)
                    assertFalse(f.scratch.exists())
                    f.verifyOriginal()
                } catch (error: Throwable) { primary = error; throw error }
                finally {
                    preserveSafetyCleanup(primary,
                        { if (blocker.exists()) { assertEquals("keep", blocker.readText()); check(blocker.delete()) } },
                        { f.attempt.close() })
                }
            }
        }

        private fun withFixture(trace: OriginalStageTrace? = null, action: (Fixture) -> Unit) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            requireGpuSaveSafetyFixture()
            val f = Fixture(context, trace)
            var failure: Throwable? = null
            try { action(f) } catch (error: Throwable) { failure = error; throw error }
            finally {
                preserveSafetyCleanup(failure,
                    { f.failClose = false; f.attempt.close() },
                    { assertFalse(f.attempt.hasUnreleasedResources) },
                    { f.verifyOriginal() })
            }
        }

        private class Fixture(private val context: Context, trace: OriginalStageTrace?) {
            private val root = File(context.noBackupFilesDir, "original24-failure-${UUID.randomUUID()}")
                .also { check(it.mkdir()) }
            private val original = File(root, "synthetic.dng")
            val output = File(root, "output.jpg")
            private val originalFingerprint = original.outputStream().use { writeSyntheticTrialDng(it, 64, 48, 1) }
                .let { DngContentVerifier.identify(it, { original.inputStream() }) }
            private val source = SharedOriginalReference("content://example.test/original24/failure", originalFingerprint,
                OriginalGrant.USER_SELECTED)
            var failWrite = false
            var failClose = false
            var alterReadback = false
            var afterWrite: () -> Unit = {}
            var outputOpens = 0
            var writeCalls = 0
            var writeFailure: IOException? = null
            var closeCalls = 0
            var readbackCalls = 0
            var outputCloseAcknowledged = false
            var alteredReadbackInspected = false
            private val io = object : AutoRenderIo {
                override fun openOriginal(): InputStream = original.inputStream()
                override fun openOriginalDescriptor(): AutoReadOnlyDescriptor =
                    error("Native input must use its verified immutable snapshot")
                override fun openOutput(): OutputStream {
                    outputOpens++
                    val delegate = Files.newOutputStream(output.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                    return object : OutputStream() {
                        override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                        override fun write(bytes: ByteArray, offset: Int, count: Int) {
                            if (count == 0) return
                            writeCalls++
                            if (failWrite) {
                                delegate.write(bytes, offset, 1)
                                throw IOException("Injected private JPEG write failure").also { writeFailure = it }
                            }
                            delegate.write(bytes, offset, count)
                            afterWrite()
                        }
                        override fun flush() = delegate.flush()
                        override fun close() {
                            closeCalls++
                            if (failClose) throw IOException("Injected private JPEG close failure")
                            delegate.close()
                            outputCloseAcknowledged = true
                        }
                    }
                }
                override fun openOutputRead(): InputStream {
                    readbackCalls++
                    check(outputCloseAcknowledged)
                    if (!alterReadback) return output.inputStream()
                    val encoded = output.readBytes()
                    val changed = alterQuantization(encoded)
                    assertEquals(encoded.size, changed.size)
                    val inspected = AndroidJpegInspector().inspect({ ByteArrayInputStream(changed) }, encoded.size.toLong()) { false }
                    val actual = DngContentVerifier.identify(encoded.size.toLong(), { ByteArrayInputStream(encoded) })
                    assertEquals(64, inspected.output.width)
                    assertEquals(48, inspected.output.height)
                    assertNotEquals(actual, inspected.fingerprint)
                    alteredReadbackInspected = true
                    return ByteArrayInputStream(changed)
                }
            }
            val scratch = File(root, "scratch")
            val attempt = Original24Attempt(context, Original24Request("TRIAL24_synthetic_failure", 1, source), io,
                scratch, trace)

            fun requireFreshAttemptSucceeds() {
                val freshScratch = File(root, "fresh-scratch")
                val fresh = Original24Attempt(context, Original24Request("TRIAL24_synthetic_failure", 2, source),
                    io, freshScratch)
                fresh.use {
                    val result = it.render { false }
                    assertEquals(source, result.request.source)
                    assertEquals(2L, result.request.generation)
                    assertEquals(64, result.output.width)
                    assertEquals(48, result.output.height)
                    assertEquals(result.fingerprint,
                        AndroidJpegInspector().inspect({ output.inputStream() }, output.length()) { false }.fingerprint)
                }
                assertFalse(fresh.hasUnreleasedResources)
                assertFalse(freshScratch.exists())
                assertTrue(outputCloseAcknowledged)
                verifyOriginal()
            }
            fun changePrivateOriginalWithoutChangingMetadata(): () -> Unit {
                val bytes = original.readBytes()
                val modified = original.lastModified()
                original.writeBytes(bytes.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })
                check(original.setLastModified(modified))
                assertEquals(bytes.size.toLong(), original.length())
                assertEquals(modified, original.lastModified())
                return { original.writeBytes(bytes); check(original.setLastModified(modified)) }
            }

            fun requireFailedAttempt(): Throwable {
                var result: Original24RenderedJpeg? = null
                val failure = assertThrows(Exception::class.java) { result = attempt.render { false } }
                assertNull("A failed producer cannot provide evidence to construct a publication proof", result)
                verifyOriginal()
                return failure
            }

            fun requireRerenderRejected() {
                val opens = outputOpens
                val writes = writeCalls
                val reads = readbackCalls
                assertThrows(IllegalStateException::class.java) { attempt.render { false } }
                assertEquals(opens, outputOpens)
                assertEquals(writes, writeCalls)
                assertEquals(reads, readbackCalls)
            }

            fun verifyOriginal() { assertEquals(originalFingerprint, DngContentVerifier.verify(originalFingerprint, { original.inputStream() })) }
        }

        companion object {
            /** Alter a legal 8-bit quantization coefficient, keeping markers, geometry and byte length. */
            private fun alterQuantization(encoded: ByteArray): ByteArray {
                val changed = encoded.clone()
                var offset = 2 // SOI
                while (offset + 4 < changed.size) {
                    check(changed[offset] == 0xff.toByte())
                    val marker = changed[offset + 1].toInt() and 255
                    check(marker != 0xda && marker != 0xd9) { "JPEG quantization table missing" }
                    val length = ((changed[offset + 2].toInt() and 255) shl 8) or (changed[offset + 3].toInt() and 255)
                    check(length >= 2 && offset + 2 + length <= changed.size)
                    if (marker == 0xdb && (changed[offset + 4].toInt() and 0xf0) == 0) {
                        val coefficient = changed[offset + 5].toInt() and 255
                        check(coefficient in 1..255)
                        changed[offset + 5] = (if (coefficient == 255) 254 else coefficient + 1).toByte()
                        return changed
                    }
                    offset += 2 + length
                }
                error("JPEG quantization table missing")
            }
        }
    }

    /** Ordinary GPU counterpart of the private pipeline readback guarantee; no publication. */
    private class Readback {
        fun bothOrientationsAndStrengthsKeepSameFileProofOriginalAndReleasedOwners() {
            requireGpuSaveSafetyFixture()
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val root = File(context.noBackupFilesDir, "gpu-readback-${UUID.randomUUID()}")
            check(root.mkdir())
            // Keep private evidence on failure; this test never removes user-owned media.
            for (orientation in listOf(1, 6)) {
                val input = File(root, "input-$orientation.dng")
                val bytes = input.outputStream().use { writeSyntheticTrialDng(it, 64, 48, orientation) }
                val fingerprint = DngContentVerifier.identify(bytes, { input.inputStream() })
                val source = SharedOriginalReference("content://example.test/gpu-readback/$orientation",
                    fingerprint, OriginalGrant.USER_SELECTED)
                val hashes = mutableListOf<String>()
                for ((index, strength) in listOf(0.0, .5).withIndex()) {
                    val output = File(root, "output-$orientation-$index.jpg")
                    val io = object : AutoRenderIo {
                        override fun openOriginal() = input.inputStream()
                        override fun openOriginalDescriptor(): AutoReadOnlyDescriptor =
                            error("Only verified immutable attempt snapshots may enter native input")
                        override fun openOutput() = Files.newOutputStream(output.toPath(),
                            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                        override fun openOutputRead() = output.inputStream()
                    }
                    val attempt = Original24Attempt(context,
                        Original24Request("synthetic_readback", index + 1L, source, strength),
                        io, File(root, "scratch-$orientation-$index"))
                    var primary: Throwable? = null
                    try {
                        val result = attempt.render { false }
                        val width = if (orientation == 6) 48 else 64
                        val height = if (orientation == 6) 64 else 48
                        assertEquals(width, result.output.width)
                        assertEquals(height, result.output.height)
                        assertTrue(result.geometry.fullCoverage)
                        assertEquals(strength, result.request.strength, 0.0)
                        assertEquals(RenderedFaceState.NOT_RUN, result.face)
                        assertEquals(RenderedExposureState.DIAGNOSTIC, result.exposure)
                        assertEquals(AutoInputProfile.UNKNOWN, result.profile)
                        val readback = AndroidJpegInspector().inspect({ output.inputStream() }, output.length()) { false }
                        assertEquals(result.fingerprint, readback.fingerprint)
                        val bitmap = requireNotNull(BitmapFactory.decodeFile(output.path,
                            BitmapFactory.Options().apply { inSampleSize = 1; inScaled = false }))
                        try { assertEquals(width, bitmap.width); assertEquals(height, bitmap.height) }
                        finally { bitmap.recycle() }
                        DngContentVerifier.verify(fingerprint, { input.inputStream() })
                        hashes.add(result.fingerprint.sha256)
                    } catch (failure: Throwable) { primary = failure; throw failure }
                    finally {
                        try { attempt.close() }
                        catch (close: Throwable) {
                            val failure = primary
                            if (failure == null) throw close
                            if (close !== failure) failure.addSuppressed(close)
                        }
                    }
                    assertFalse(attempt.hasUnreleasedResources)
                }
                assertNotEquals("Strength must affect the real GPU JPEG", hashes[0], hashes[1])
            }
        }
    }

    /** Android filesystem guarantees, restricted to a fresh synthetic state namespace. */
    private class ScratchRecovery {
        private val context get() = isolatedGpuSaveSafetyApp()
        fun realGpuBackendRemovesPartialJpegAfterCancellationAndFailure() = withOriginal { source ->
            for (afterOutput in listOf(false, true)) for (failure in listOf(false, true)) {
                cancelledBackend(source, afterOutput, failure)
            }
        }

        fun repeatedGpuCancellationLeavesNoScratchDescriptorsOrPhotoCopies() = withOriginal { source ->
            repeat(3) {
                for (afterOutput in listOf(false, true)) cancelledBackend(source, afterOutput, false)
                val captures = File(context.noBackupFilesDir, "raw-captures")
                val retained = captures.walkTopDown().filter { it.isFile }.toList()
                assertTrue("No photograph or partial JPEG accumulates across cancelled sessions: ${retained.map { it.name }}",
                    retained.isEmpty())
            }
        }

        private fun cancelledBackend(source: SharedOriginalReference, afterOutput: Boolean, fail: Boolean) {
            val app = context
            val id = ManualOriginal24Requests.identity(source)
            val request = Original24Request(id, System.nanoTime(), source)
            val geometry = Original24PreflightGeometry(64, 48, 64, 48, 1, 64, 48, 0, 0)
            val directory = RenderedJpegFiles(File(app.noBackupFilesDir, "raw-captures"), id, request.generation).generationRoot()
            val scratch = File(directory, "original-work")
            val output = File(directory, "output.jpg")
            val journal = JpegPublicationJournal(request.captureId, request.generation,
                AndroidAtomicJournalStorage(requireNotNull(directory.parentFile), request.generation.toString(),
                    CaptureJournalFile.JPEG_PUBLICATION))
            val backend = AndroidManualOriginal24Saves.Backend(app, request, geometry,
                { journal }, { true })
            seedVerifiedNoFaces(app, source, geometry)
            var reached = false
            var primary: Throwable? = null
            try {
                assertEquals(dev.cinematic.p0.face.FaceAnalysisStatus.VERIFIED_NONE, backend.faceStatusForRender())
                assertThrows(Exception::class.java) {
                    backend.render {
                        val trigger = if (afterOutput) output.length() > 0 else File(scratch, "source-snapshot.dng").exists()
                        if (trigger) {
                            reached = true
                            if (fail) throw java.io.IOException("Synthetic producer failure after owned boundary")
                        }
                        trigger
                    }
                }
                backend.releaseResources()
                assertTrue("Must reach the exact requested private-file boundary", reached)
                assertFalse(backend.hasUnreleasedResources)
                assertFalse(scratch.exists())
                assertFalse(output.exists())
                assertNull("No publication journal may be written by render-only failure/cancellation", journal.read())
                val prefix = directory.canonicalPath + "/"
                val descriptors = File("/proc/self/fd").listFiles() ?: error("Cannot enumerate descriptors")
                val open = descriptors.mapNotNull { runCatching { Files.readSymbolicLink(it.toPath()).toString() }.getOrNull() }
                assertTrue("No descriptor may retain the cancelled generation", open.none { it.startsWith(prefix) })
                assertEquals(source.fingerprint, DngContentVerifier.verify(source.fingerprint,
                    { requireNotNull(app.contentResolver.openInputStream(Uri.parse(source.uri))) }))
            } catch (error: Throwable) { primary = error; throw error }
            finally { preserveSafetyCleanup(primary, { backend.releaseResources() }) }
        }

        private fun withOriginal(body: (SharedOriginalReference) -> Unit) {
            val app = context
            val resolver = app.contentResolver
            val name = "synthetic_retired_safety_${UUID.randomUUID()}.dng"
            val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Cinematic Camera Synthetic Tests/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }))
            var success = false
            try {
                val bytes = requireNotNull(resolver.openOutputStream(uri, "w")).use { writeSyntheticTrialDng(it, 64, 48, 1) }
                check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
                val fingerprint = DngContentVerifier.identify(bytes, { requireNotNull(resolver.openInputStream(uri)) })
                body(SharedOriginalReference(uri.toString(), fingerprint, OriginalGrant.APP_OWNED))
                assertEquals(fingerprint, DngContentVerifier.verify(fingerprint, { requireNotNull(resolver.openInputStream(uri)) }))
                success = true
            } finally {
                // Preserve evidence on failure; never delete any other row or installed app data.
                if (success) {
                    resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                        MediaStore.MediaColumns.OWNER_PACKAGE_NAME), null, null, null)!!.use { cursor ->
                        check(cursor.moveToFirst() && cursor.count == 1)
                        check(cursor.getLong(0) == ContentUris.parseId(uri) && cursor.getString(1) == name)
                        check(cursor.getString(2) == app.packageName)
                    }
                    check(resolver.delete(uri, null, null) == 1)
                }
            }
        }

        fun coldRecoveryRejectsSymlinksOnAndroid() {
            val root = File(context.noBackupFilesDir, "save-symlink-synthetic-${UUID.randomUUID()}").also { check(it.mkdir()) }
            val target = File(root, "foreign").also { check(it.mkdir()) }
            val original = File(target, "source-snapshot.dng").also { it.writeText("keep") }
            val work = File(root, "raw-captures/TRIAL24_${"a".repeat(56)}/renders/1/original-work")
            check(requireNotNull(work.parentFile).mkdirs())
            Files.createSymbolicLink(work.toPath(), target.toPath())
            assertThrows(java.io.IOException::class.java) { Original24ScratchRecovery.product(root) }
            assertEquals("keep", original.readText())
            Files.delete(work.toPath())
            val files = RenderedJpegFiles(root, "synthetic", 1)
            check(files.generationRoot().mkdirs())
            val output = File(files.generationRoot(), "output.jpg")
            Files.createSymbolicLink(output.toPath(), original.toPath())
            assertThrows(java.io.IOException::class.java) { files.discardFailedOutput() }
            assertEquals("keep", original.readText())
            Files.delete(output.toPath())
        }

        fun preflightFailedDeletionRetainsSnapshotAndSlotForRetry() {
            val root = File(context.noBackupFilesDir, "save-preflight-synthetic-${UUID.randomUUID()}").also { check(it.mkdir()) }
            // A nonempty directory injects delete failure without changing filesystem permissions.
            val snapshot = File(root, "snapshot.dng").also { check(it.mkdir()) }
            val blocker = File(snapshot, "owned-by-test").also { it.writeText("keep") }
            val source = SharedOriginalReference("content://example.test/preflight", OriginalFingerprint(1, "0".repeat(64)), OriginalGrant.USER_SELECTED)
            val type = Class.forName("dev.cinematic.p0.rawcapture.AndroidManualOriginal24Saves\$Authority")
            val authority = type.getDeclaredConstructor(android.content.Context::class.java, SharedOriginalReference::class.java)
                .apply { isAccessible = true }.newInstance(context, source)
            val snapshotField = type.getDeclaredField("preflightSnapshot").apply { isAccessible = true }
            val slotField = type.getDeclaredField("preflightSlot").apply { isAccessible = true }
            val release = type.getDeclaredMethod("releasePreflight").apply { isAccessible = true }
            val conditions = AutoDevelopConditions(true, false, false, false, true, true, true, true, true)
            val slot = requireNotNull(DevelopExecution.tryStartPreviewObserved(conditions))
            snapshotField.set(authority, snapshot); slotField.set(authority, slot)
            var primary: Throwable? = null
            try {
                val error = assertThrows(java.lang.reflect.InvocationTargetException::class.java) { release.invoke(authority) }
                assertTrue(error.cause is java.nio.file.DirectoryNotEmptyException)
                assertSame(snapshot, snapshotField.get(authority)); assertSame(slot, slotField.get(authority))
                assertNull(DevelopExecution.tryStartPreviewObserved(conditions))
                assertEquals("keep", blocker.readText())
                assertTrue(blocker.delete())
                release.invoke(authority)
                assertFalse(snapshot.exists())
                assertNull(snapshotField.get(authority)); assertNull(slotField.get(authority))
                val next = requireNotNull(DevelopExecution.tryStartPreviewObserved(conditions))
                assertTrue(DevelopExecution.completeAfterResourcesClosed(next))
            } catch (error: Throwable) { primary = error; throw error }
            finally {
                preserveSafetyCleanup(primary,
                    { if (blocker.exists()) { assertEquals("keep", blocker.readText()); check(blocker.delete()) } },
                    { release.invoke(authority) })
            }
        }
    }

    /** Retained shared-raster ownership contract, not a CPU image-quality comparison. */
    private class SharedRaster {
        fun fullSizePartialRasterRemainsOwnedUntilWorkersDrainAndExplicitDispose() {
            requireGpuSaveSafetyFixture()
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val scratch = File(context.noBackupFilesDir, "shared-raster-cancel-${UUID.randomUUID()}")
            val work = OriginalRasterWorkspace(scratch)
            val cancelled = AtomicBoolean(false)
            val workers = ConcurrentHashMap.newKeySet<Thread>()
            val input = object : OriginalRaster {
                override val width = 6000
                override val height = 4000
                override fun rows(stop: () -> Boolean, consume: (Int, FloatArray) -> Unit) {
                    val row = FloatArray(width * 3) { .42f }
                    repeat(height) { y -> originalCheckpoint(stop); consume(y, row) }
                }
            }
            var primary: Throwable? = null
            try {
                assertThrows(CancellationException::class.java) {
                    work.mapParallelRows(input, { cancelled.get() }, 4) { y, row ->
                        workers.add(Thread.currentThread())
                        if (y == 128) cancelled.set(true)
                        originalCheckpoint { cancelled.get() || Thread.currentThread().isInterrupted }
                        row
                    }
                }
                val partial = scratch.listFiles().orEmpty().single()
                assertTrue("Ordered rows reached the private partial file", partial.length() > 0)
                assertTrue(partial.length() < 6000L * 4000 * 12)
                assertTrue("Exercise real workers", workers.isNotEmpty())
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                workers.forEach { worker ->
                    val remaining = deadline - System.nanoTime()
                    assertTrue("Owned worker drain deadline", remaining > 0)
                    worker.join(TimeUnit.NANOSECONDS.toMillis(remaining) + 1)
                    assertFalse("Owned worker remains alive: ${worker.name}", worker.isAlive)
                }
            } catch (failure: Throwable) { primary = failure; throw failure }
            finally {
                try {
                    // Never dispose after unconfirmed close; no recursive test-side deletion.
                    work.closePending()
                    work.disposeConfirmed()
                    assertFalse(scratch.exists())
                } catch (cleanup: Throwable) {
                    val failure = primary
                    if (failure == null) throw cleanup
                    if (failure !== cleanup) failure.addSuppressed(cleanup)
                }
            }
        }
    }
}
