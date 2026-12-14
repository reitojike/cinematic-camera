package dev.cinematic.p0.jpegrender.original

import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
import dev.cinematic.p0.gpu.GpuPreviewInputSize
import dev.cinematic.p0.raw.LinearSrgbImage
import dev.cinematic.p0.raw.original.NativeOriginalRaster
import dev.cinematic.p0.raw.original.OriginalFields
import dev.cinematic.p0.raw.original.OriginalRasterFile
import dev.cinematic.p0.raw.original.originalCheckpoint
import dev.cinematic.p0.rawcapture.DngContentVerifier
import dev.cinematic.p0.rawcapture.DngIoResources
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import org.json.JSONObject

/** Raster selection applies only to editor input, never to original-size saving. */
internal enum class PreviewRasterMode(val halfSize: Int, val scope: String) {
    FULL(0, "PRELIMINARY_ORIGINAL_NO_FACE_NO_VERIFIED_EV"),
    HALF_CANDIDATE(1, "HALF_PREVIEW_CANDIDATE_NOT_SAVE_INPUT"),
}

/**
 * Explicit single-owner handle for a verified preflight DNG snapshot passed from
 * [dev.cinematic.p0.photoroll.GpuPhotoRollInputs] to [Original24PreviewSession].
 *
 * Deletion responsibility is strictly exclusive at every point in time:
 * - Before [Original24PreviewSession] construction finishes ([markTransferredToSession]):
 *   the preflight owner deletes [file] on cancel, failure, or supersede via [deleteByPreflight].
 * - After [markTransferredToSession]: only [Original24PreviewSession] deletes [file] via [deleteBySession].
 */
internal class VerifiedPreflightSnapshot(
    val file: File,
    private val deleteFile: (File) -> Unit = { Files.deleteIfExists(it.toPath()) },
) {
    @Volatile var ownedBySession: Boolean = false
        private set
    @Volatile var deleted: Boolean = false
        private set

    val heldByPreflight get() = !ownedBySession && !deleted
    val heldBySession get() = ownedBySession && !deleted

    fun markTransferredToSession() {
        check(!ownedBySession && !deleted) { "Preflight snapshot cannot be transferred twice" }
        ownedBySession = true
    }

    fun deleteByPreflight() {
        if (!heldByPreflight) return
        deleteFile(file)
        deleted = true
    }

    fun deleteBySession() {
        if (!heldBySession) return
        deleteFile(file)
        deleted = true
    }
}

/** One caller-admitted IO session, never a queue/slot, saved image or face-protected completion.
 * The first render decodes an immutable, fingerprint-bound private snapshot to row-readable RGB16,
 * reduces it, closes all owners and deletes both files before retaining <=1024 AS_SHOT input.
 * Returns one immutable bounded AS_SHOT image; CPU look/Bitmap/draft retention is retired.
 * Source/capture/lifecycle invalidation and resource/memory admission belong to the existing factory.
 * A failed or stopped session never silently acquires a fresh decode attempt. */
internal class Original24PreviewSession(
    val source: SharedOriginalReference,
    private val scratchDirectory: File,
    private val resourceAdmission: (Original24MemoryStage) -> Unit,
    private val expectedGeometry: Original24PreflightGeometry,
    /** Optional provider-metadata fence supplied by the checked photo selection. Saves never use it. */
    private val checkPreviewSource: ((DngIoResources, () -> Boolean) -> Unit)? = null,
    private val rasterMode: PreviewRasterMode = PreviewRasterMode.FULL,
    /** Synchronous borrowed snapshot; caller must not close/retain the FD or overlap native work. */
    private val beforeExactDecode: ((Int, CancellationSignal, (() -> LinearSrgbImage)?) -> Unit)? = null,
    /** Anonymous stage observation for synthetic diagnostics; no new queue or native owner. */
    private val observeDecode: ((PreviewRasterMode, Boolean) -> Unit)? = null,
    /** Optional preflight-verified snapshot whose deletion ownership transfers to this session upon construction. */
    private val verifiedSnapshot: VerifiedPreflightSnapshot? = null,
    private val openOriginal: () -> InputStream,
) : AutoCloseable {
    private val active = AtomicBoolean(false)
    private val signal = CancellationSignal()
    @Volatile private var stopped = false
    @Volatile private var closed = false
    private var failed = false
    private var decodeStarted = false
    private var resources: DngIoResources? = null
    private var sourceFd: ParcelFileDescriptor? = null
    private var rasterFd: ParcelFileDescriptor? = null
    private var raster: OriginalRasterFile? = null
    private var ownsDirectory = false
    private var ownsSnapshot = false
    private var ownsRaster = false
    private val snapshotFile get() = verifiedSnapshot?.file ?: File(scratchDirectory, "source-snapshot.dng")
    private val rasterFile get() = File(scratchDirectory, "source-linear.rgb16")
    private val holdsSnapshot get() = ownsSnapshot || verifiedSnapshot?.heldBySession == true

    val hasUnreleasedResources get() = active.get() || sourceFd != null || rasterFd != null ||
        resources?.hasOpenResources == true || raster?.hasPendingOwners == true ||
        ownsDirectory || holdsSnapshot || ownsRaster

    init {
        require(source.fingerprint.bytes <= 64L * 1024 * 1024)
        verifiedSnapshot?.markTransferredToSession()
    }

    /** Terminal cancellation; a replacement session is a separate factory admission decision. */
    fun requestStop() { stopped = true; signal.cancel() }

    /**
     * GPU input only. Reuse the exact snapshot/decode/RGB16/BOX path below; do not
     * calculate a CPU look or allocate a Bitmap. The caller owns this one-shot session and must
     * close it even after failure, so failed descriptor/file closes retain their existing owner.
     * The immutable returned image has no file/descriptor ownership and survives session.close().
     * Select both GPU limits before the sole BOX reduction; no CPU preview entry remains.
     */
    internal fun loadGpuAsShotInput(shouldStop: () -> Boolean = { false }): LinearSrgbImage = exclusive {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Original preview requires existing IO owner" }
        check(!closed && !failed && !stopped) { "Original preview session is unavailable" }
        val stop = { stopped || signal.isCanceled || shouldStop() }
        var failure: Throwable? = null
        try {
            loadInput(stop, GpuPreviewInputSize::fit)
        } catch (error: Throwable) {
            failed = true
            failure = error
            if (error is OutOfMemoryError) throw Original24MemoryUnavailable(error)
            throw error
        } finally {
            try { releaseTransient() }
            catch (cleanup: Throwable) {
                failed = true
                val primary = failure
                if (primary == null) throw cleanup
                if (primary !== cleanup) primary.addSuppressed(cleanup)
            }
        }
    }

    private fun loadInput(stop: () -> Boolean,
        selectSize: (Int, Int) -> GpuPreviewInputSize.Size = { width, height ->
            val scale = min(1.0, 1024.0 / max(width, height))
            GpuPreviewInputSize.Size(floor(width * scale).toInt(), floor(height * scale).toInt())
        }): LinearSrgbImage {
        if (decodeStarted) throw IOException("Original preview decode cannot be restarted")
        decodeStarted = true
        originalCheckpoint(stop)
        if (scratchDirectory.exists() || !scratchDirectory.mkdir()) throw IOException("Original preview workspace unavailable")
        ownsDirectory = true
        // Existing original-trial scratch reserve; no full-size Float RGB or JPEG is produced.
        if (scratchDirectory.usableSpace < 2L * 1024 * 1024 * 1024) throw IOException("Insufficient original preview workspace")
        if (verifiedSnapshot == null) {
            DngContentVerifier.copy(source.fingerprint, { io().input(openOriginal()) }, {
                io().output(Files.newOutputStream(snapshotFile.toPath(), StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).also { ownsSnapshot = true })
            }, stop)
        } else if (Files.isSymbolicLink(snapshotFile.toPath()) ||
            !Files.isRegularFile(snapshotFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Verified preflight snapshot is unavailable")
        }
        sourceFd = ParcelFileDescriptor.open(snapshotFile, ParcelFileDescriptor.MODE_READ_ONLY)
        if (beforeExactDecode != null) {
            resourceAdmission(Original24MemoryStage.ORIGINAL_DECODE)
            val thread = Thread.currentThread()
            val borrowing = AtomicBoolean(true)
            val halfUsed = AtomicBoolean(false)
            var halfFailure: Throwable? = null
            try {
                // An optional HALF guide is only meaningful ahead of a FULL comparison.
                // A HALF editor input may still use saved and embedded JPEG guides.
                val halfGuide: (() -> LinearSrgbImage)? = if (rasterMode != PreviewRasterMode.FULL) null else {
                    {
                        check(Thread.currentThread() === thread && borrowing.get() && halfUsed.compareAndSet(false, true)) {
                            "Half guide must run once synchronously on its snapshot owner"
                        }
                        try { decodeRaster(PreviewRasterMode.HALF_CANDIDATE, stop, selectSize) }
                        catch (error: Throwable) { halfFailure = error; throw error }
                    }
                }
                beforeExactDecode.invoke(requireNotNull(sourceFd).fd, signal, halfGuide)
            } finally { borrowing.set(false) }
            // A caller cannot turn a failed native/cleanup attempt into permission to decode again.
            halfFailure?.let { throw it }
        }
        originalCheckpoint(stop)
        val reduced = decodeRaster(rasterMode, stop, selectSize)
        releaseTransient()
        originalCheckpoint(stop)
        return reduced
    }

    /** One raster at a time, borrowing the session's unchanged source FD. A half raster is fully
     * released before FULL starts; a failed close retains this owner and aborts the session. */
    private fun decodeRaster(mode: PreviewRasterMode, stop: () -> Boolean,
        selectSize: (Int, Int) -> GpuPreviewInputSize.Size): LinearSrgbImage {
        originalCheckpoint(stop)
        check(!ownsRaster && rasterFd == null && raster == null)
        resourceAdmission(Original24MemoryStage.ORIGINAL_DECODE)
        if (!rasterFile.createNewFile()) throw IOException("Original preview raster already exists")
        ownsRaster = true
        rasterFd = ParcelFileDescriptor.open(rasterFile, ParcelFileDescriptor.MODE_READ_WRITE)
        var failure: Throwable? = null
        try {
            observeDecode?.invoke(mode, true)
            val metadata = JSONObject(originalNativeMemoryCall {
                val inputFd = requireNotNull(sourceFd).fd
                val outputFd = requireNotNull(rasterFd).fd
                when (mode) {
                    PreviewRasterMode.FULL -> NativeOriginalRaster.decode24(inputFd, outputFd, signal)
                    PreviewRasterMode.HALF_CANDIDATE -> NativeOriginalRaster.decodeHalfPreview(inputFd, outputFd, signal)
                }
            })
            closeRasterDescriptor()
            originalCheckpoint(stop)
            // Source geometry remains full-resolution. Never weaken the full preflight contract
            // by treating half output dimensions as the original's dimensions.
            val sourceWidth = metadata.getInt("sourceWidth"); val sourceHeight = metadata.getInt("sourceHeight")
            val orientation = metadata.getInt("orientation")
            val geometry = Original24PreflightGeometry(metadata.getInt("rawWidth"), metadata.getInt("rawHeight"),
                sourceWidth, sourceHeight, orientation,
                if (orientation >= 5) sourceHeight else sourceWidth,
                if (orientation >= 5) sourceWidth else sourceHeight, metadata.getInt("cropLeft"), metadata.getInt("cropTop"), metadata.originalActiveArea())
            if (geometry != expectedGeometry) throw IOException("Original preview geometry differs from admitted preflight")
            val width = if (mode == PreviewRasterMode.FULL) geometry.outputWidth else (geometry.outputWidth + 1) / 2
            val height = if (mode == PreviewRasterMode.FULL) geometry.outputHeight else (geometry.outputHeight + 1) / 2
            if (metadata.getInt("width") != width || metadata.getInt("height") != height ||
                metadata.getInt("bits") != 16 || metadata.getInt("channels") != 3 || metadata.getInt("halfSize") != mode.halfSize ||
                metadata.getLong("pixelsWritten") != width.toLong() * height ||
                metadata.getString("color") != "linear-sRGB-D65" ||
                metadata.getString("scope") != mode.scope ||
                rasterFile.length() != width.toLong() * height * 6)
                throw IOException("Original preview raster observations differ")
            val rows = OriginalRasterFile(rasterFile, width, height, 2).also { raster = it }
            val (reducedWidth, reducedHeight) = selectSize(width, height)
            if (reducedWidth < 4 || reducedHeight < 4) throw IOException("Original preview aspect is unsupported")
            resourceAdmission(Original24MemoryStage.BOUNDED_PREVIEW)
            val reduced = OriginalFields.reduce(rows, reducedWidth, reducedHeight, 3, stop) { rgb, output ->
                rgb.copyInto(output)
            }.reducedRgb()
            // Bind the private native input and the current provider contents to the requested original.
            DngContentVerifier.verify(source.fingerprint, { io().input(snapshotFile.inputStream()) }, stop)
            verifyOriginal(stop)
            releaseRaster()
            originalCheckpoint(stop)
            observeDecode?.invoke(mode, false)
            return reduced
        } catch (error: Throwable) { failure = error; throw error }
        finally {
            try { releaseRaster() }
            catch (cleanup: Throwable) {
                val primary = failure
                if (primary == null) throw cleanup
                if (primary !== cleanup) primary.addSuppressed(cleanup)
            }
        }
    }

    private fun io() = resources ?: DngIoResources().also { resources = it }
    private fun verifyOriginal(stop: () -> Boolean) = DngContentVerifier.verify(source.fingerprint,
        { io().input(openOriginal()) }, stop)

    private fun closeDescriptors() {
        var failure: Throwable? = null
        try { sourceFd?.close(); sourceFd = null } catch (error: Throwable) { failure = error }
        try { closeRasterDescriptor() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
        }
        failure?.let { throw it }
    }

    private fun closeRasterDescriptor() { rasterFd?.close(); rasterFd = null }

    private fun releaseRaster() {
        var failure: Throwable? = null
        try { closeRasterDescriptor() } catch (error: Throwable) { failure = error }
        try { raster?.closePending() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
        }
        if (rasterFd == null && raster?.hasPendingOwners != true) {
            raster = null
            try { if (ownsRaster) { Files.deleteIfExists(rasterFile.toPath()); ownsRaster = false } }
            catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    /** Failed closes keep their exact owners. Delete only our known files after every close confirms. */
    private fun releaseTransient() {
        var failure: Throwable? = null
        fun release(action: () -> Unit) { try { action() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
        } }
        release { closeDescriptors() }
        release { resources?.releaseAll()?.let { throw it } }
        if (resources?.hasOpenResources == false) resources = null
        release { raster?.closePending() }
        if (sourceFd == null && rasterFd == null && resources?.hasOpenResources != true && raster?.hasPendingOwners != true) {
            raster = null
            release { if (ownsRaster) { Files.deleteIfExists(rasterFile.toPath()); ownsRaster = false } }
            release {
                if (verifiedSnapshot != null) verifiedSnapshot.deleteBySession()
                else if (ownsSnapshot) { Files.deleteIfExists(snapshotFile.toPath()); ownsSnapshot = false }
            }
            release { if (ownsDirectory && !ownsRaster && !holdsSnapshot) {
                if (!scratchDirectory.delete()) throw IOException("Original preview workspace cleanup unconfirmed")
                ownsDirectory = false
            } }
        }
        failure?.let { throw it }
    }

    override fun close() {
        requestStop()
        exclusive {
            closed = true
            releaseTransient()
        }
    }
    private inline fun <T> exclusive(action: () -> T): T {
        if (!active.compareAndSet(false, true)) throw IOException("Original preview session already active")
        try { return action() } finally { active.set(false) }
    }
}
