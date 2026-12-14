package dev.cinematic.p0

import android.content.Context
import android.graphics.ImageFormat
import android.os.SystemClock
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import dev.cinematic.p0.photoroll.AndroidPhotoRollCameraObservations
import dev.cinematic.p0.rawcapture.RawCaptureQueue
import dev.cinematic.p0.rawcapture.DngPublicationPhase
import dev.cinematic.p0.rawcapture.DngPublicationRecord
import dev.cinematic.p0.rawcapture.RawCaptureNotice
import dev.cinematic.p0.rawcapture.RawCaptureObserver
import dev.cinematic.p0.rawcapture.RawCapturePresentation
import dev.cinematic.p0.rawcapture.RawCaptureTicket
import dev.cinematic.p0.rawcapture.RawOutput
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** Owns the callbacks and file work for one capture. UI and camera controls stay with the caller. */
internal class CaptureSaveSession(
    private val token: String,
    private val generation: Int,
    private val main: Executor,
    private val mediaIo: Executor,
    private val closed: () -> Boolean,
    private val epoch: () -> Int,
    private val activeToken: () -> String?,
) {
    fun isCurrent() = !closed() && generation == epoch() && activeToken() == token

    fun armJpegDeadline(
        arm: (() -> Unit) -> Unit,
        state: () -> StillExposureState?,
        unknown: (StillExposureState) -> Unit,
    ) {
        arm {
            val current = state()
            if (activeToken() == token && current?.singleIssued == true && !current.filesTerminal) {
                unknown(current.unknown("CameraX撮影結果が未確定・撮影設定を保持中。接続停止で復旧できます"))
            }
        }
    }

    fun onJpegFileSaved(
        callbacks: PhotoCallbackGate,
        imageFormat: Int,
        ignored: () -> Unit,
        received: () -> Unit,
        allReceived: () -> Unit,
    ) {
        val outcome = callbacks.saved(imageFormat)
        if (outcome == PhotoCallbackOutcome.IGNORED) {
            ignored()
            return
        }
        received()
        if (outcome == PhotoCallbackOutcome.COMPLETE) allReceived()
    }

    fun onJpegCaptureFailure(
        callbacks: PhotoCallbackGate,
        captureClosed: AtomicBoolean,
        cameraXFinished: Boolean,
        cleanup: () -> Unit,
    ): Boolean {
        val accepted = callbacks.fail()
        // A local callback failure can precede the actual CameraX error.
        if (accepted || (cameraXFinished && !callbacks.publishing)) {
            mediaIo.execute {
                if (!captureClosed.get()) {
                    cleanup()
                    if (cameraXFinished) captureClosed.set(true)
                }
            }
        }
        return accepted
    }

    fun publishJpeg(
        saving: () -> Unit,
        publish: () -> (Boolean) -> Unit,
        failed: (Exception) -> Unit,
        cleanup: () -> Unit,
        beforePublish: () -> Unit,
    ) {
        if (isCurrent()) saving()
        beforePublish()
        mediaIo.execute {
            try {
                val notify = publish()
                main.execute { notify(isCurrent()) }
            } catch (e: Exception) { main.execute { failed(e) } }
            finally { cleanup() }
        }
    }

    fun captureJpeg(
        context: Context, capture: ImageCapture, captureFormat: Int, captureRotation: Int?,
        cameraId: String?, desired: () -> String, appCaptureStart: Long,
        captureSettings: StillExposureTarget?, prepared: Boolean, log: ProbeLog,
        begin: () -> Unit, reaffirm: () -> Unit, singleStarted: () -> Boolean,
        armDeadline: () -> Unit, saving: () -> Unit,
        saved: () -> Unit, event: (String) -> Unit, finish: () -> Unit,
        failedCurrent: (Exception, Boolean) -> Unit,
    ) {
        var cameraRequestIssued = false
        var photoRollCameraXIssued = false
        val photoRollCaptureClosed = AtomicBoolean(false)
        AndroidPhotoRollCameraObservations.holdCaptureUntil { photoRollCaptureClosed.get() }
        begin()
        var staging = emptyList<File>()
        fun clean(files: List<File>) {
            files.forEach { file ->
                try {
                    if (file.exists() && !file.delete()) log.write("WARN staging cleanup failed token=$token")
                } catch (e: Exception) { log.write("WARN staging cleanup token=$token ${e.javaClass.simpleName}") }
            }
        }
        fun failed(e: Exception) {
            log.write("CAPTURE_TIMING token=$token failureAfterAppRequestMs=${SystemClock.elapsedRealtime() - appCaptureStart}; not sensor shutter lag")
            if (isCurrent()) {
                failedCurrent(e, cameraRequestIssued)
            } else log.write("CAPTURE_LATE_ERROR token=$token ${e.javaClass.simpleName}: ${e.message}")
        }
        try {
            val dir = File(context.cacheDir, "capture-staging")
            check(dir.isDirectory || dir.mkdirs()) { "Cannot create capture staging directory" }
            val raw = File(dir, "$token.dng")
            val jpeg = File(dir, "$token.jpg")
            val sources = probePhotoSources(captureFormat, raw, jpeg)
            staging = sources.map { it.file }
            val expectedFormats = probePhotoCallbackFormats(sources)
            val callbacks = PhotoCallbackGate(expectedFormats)
            reaffirm()
            log.write("STILL_CAPTURE_TARGET token=$token fixed=${captureSettings?.plan?.capture} previewTarget=${captureSettings?.plan?.preview}; no per-file sensor correspondence assumed")
            log.write("CAPTURE_BEGIN token=$token id=$cameraId format=${CameraProbe.formatName(captureFormat)} targetRotation=$captureRotation desired=[${desired()}] selectedResolution=${capture.resolutionInfo?.resolution} target=${PhotoPublisher.RELATIVE_PATH}")
            val callback = object : ImageCapture.OnImageSavedCallback {
                private fun fail(e: Exception, cameraXFinished: Boolean) {
                    val accepted = onJpegCaptureFailure(
                        callbacks, photoRollCaptureClosed, cameraXFinished || !photoRollCameraXIssued,
                    ) { clean(staging) }
                    if (!accepted) {
                        log.write("CAPTURE_LATE_CALLBACK_ERROR token=$token afterAppRequestMs=${SystemClock.elapsedRealtime() - appCaptureStart} ${e.javaClass.simpleName}")
                        return
                    }
                    failed(e)
                }
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    try {
                        onJpegFileSaved(
                            callbacks, result.imageFormat,
                            ignored = {
                                log.write("CAPTURE_IGNORED_FILE_CALLBACK token=$token imageFormat=${result.imageFormat} terminal=${callbacks.terminal} publishing=${callbacks.publishing}")
                                // A duplicate before the pair completes still shares the live staging files.
                                if (callbacks.terminal && !callbacks.publishing) mediaIo.execute { clean(staging) }
                            },
                            received = {
                                log.write("CAPTURE_FILE_CALLBACK token=$token imageFormat=${result.imageFormat} afterAppRequestMs=${SystemClock.elapsedRealtime() - appCaptureStart}; includes camera/file/callback delivery, not shutter lag")
                            },
                            allReceived = ::publishAll,
                        )
                    } catch (e: Exception) { fail(e, cameraXFinished = false) }
                }
                private fun publishAll() {
                    var allCallbacksAt = 0L
                    var publication: PhotoPublisher? = null
                    publishJpeg(
                        saving = saving,
                        publish = {
                            val mediaWorkStart = SystemClock.elapsedRealtime()
                            logProbePhotoMetadata(sources, token, captureRotation, captureSettings, log)
                            val photos = publishProbePhotos(context, sources) { publication = it }
                            val publishedAt = SystemClock.elapsedRealtime()
                            val notify: (Boolean) -> Unit = { current ->
                                log.write("CAPTURE_TIMING token=$token allFileCallbacksAfterAppRequestMs=${allCallbacksAt - appCaptureStart} ioQueueMs=${mediaWorkStart - allCallbacksAt} metadataAndPublishWorkMs=${publishedAt - mediaWorkStart} appRequestToPublishedMs=${publishedAt - appCaptureStart} publishToUiNotificationMs=${SystemClock.elapsedRealtime() - publishedAt}; app stages only, not sensor shutter lag")
                                if (current) saved()
                                photos.forEach { photo ->
                                    val message = "${if (current) "SAVED" else "CAPTURE_LATE_SAVED"} token=$token mime=${photo.format.mimeType} uri=${photo.uri} name=${photo.name} bytes=${photo.bytes} folder=${PhotoPublisher.RELATIVE_PATH} viewerValidity=UNVERIFIED"
                                    if (current) event(message) else log.write(message)
                                }
                                log.write("CAPTURE_COMPLETE token=$token files=${photos.joinToString { it.name }}")
                                if (current) finish()
                            }
                            notify
                        },
                        failed = ::failed,
                        cleanup = { clean(staging); if (publication?.resourcesClosed != false) photoRollCaptureClosed.set(true) },
                        beforePublish = { allCallbacksAt = SystemClock.elapsedRealtime() },
                    )
                }

                override fun onError(exception: ImageCaptureException) {
                    fail(exception, cameraXFinished = true)
                }
            }
            fun options(file: File) = ImageCapture.OutputFileOptions.Builder(file).build()
            if (prepared) {
                check(singleStarted()) { "Capture settings not accepted for this revision" }
                cameraRequestIssued = true
                armDeadline()
            }
            log.write("CAPTURE_SINGLE_ISSUED token=$token preparationAfterAppRequestMs=${SystemClock.elapsedRealtime() - appCaptureStart}; output callback time logged separately")
            photoRollCameraXIssued = true
            when (captureFormat) {
                ImageCapture.OUTPUT_FORMAT_RAW_JPEG -> capture.takePicture(options(raw), options(jpeg), main, callback)
                ImageCapture.OUTPUT_FORMAT_RAW -> capture.takePicture(options(raw), main, callback)
                else -> capture.takePicture(options(jpeg), main, callback)
            }
        } catch (e: Exception) {
            mediaIo.execute { clean(staging); if (!photoRollCameraXIssued) photoRollCaptureClosed.set(true) }
            failed(e)
        }
    }

    /** RAW only: durable per-format receipt first, shared IO after capture/preview recovery. */
    fun captureRaw(
        capture: ImageCapture, queue: RawCaptureQueue, pair: Boolean, prepared: Boolean,
        manual: Boolean, rawPresentation: RawCapturePresentation,
        log: ProbeLog, rotation: () -> Int?, begin: () -> Unit, singleStarted: () -> Boolean,
        cancelPhotoDeadline: () -> Unit, armDeadline: (() -> Unit) -> Unit,
        observe: (RawCaptureObserver) -> Unit, activeTicket: () -> RawCaptureTicket?,
        trackTicket: (RawCaptureTicket) -> Unit, failedCurrent: (Boolean) -> Unit,
        unknown: () -> Unit, received: (RawCapturePresentation.Completion) -> Unit,
        shared: (Boolean) -> Unit, event: (String) -> Unit,
        stillIssued: () -> Unit = {},
        published: (DngPublicationRecord) -> Unit = {},
    ) {
        var issued = false
        val photoRollCallbacksFinished = AtomicBoolean(true) // No CameraX request until explicitly issued below.
        val photoRollExpected = if (pair) setOf(RawOutput.DNG, RawOutput.JPEG) else setOf(RawOutput.DNG)
        val photoRollReceived = mutableSetOf<RawOutput>() // CameraX callbacks and observation run on main.
        val presentation = rawPresentation.request(token) ?: rawPresentation.begin(token, manual)
        begin()
        fun current() = isCurrent() && rawPresentation.ownsCapture(presentation)
        fun latest() = !closed() && generation == epoch() && rawPresentation.ownsSharedNotice(presentation)
        fun failed(failure: Exception) {
            if (!current()) { log.write("RAW_LATE_FAILURE type=${failure.javaClass.simpleName}"); return }
            rawPresentation.failed(presentation)
            failedCurrent(issued)
        }
        val observer = RawCaptureObserver { ticket, notice ->
            when (notice) {
                is RawCaptureNotice.Prepared -> {
                    if (!current()) queue.interrupt(ticket)
                    else try {
                        val callback = object : ImageCapture.OnImageSavedCallback {
                            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                                val output = when (result.imageFormat) {
                                    ImageFormat.RAW_SENSOR -> RawOutput.DNG
                                    ImageFormat.JPEG -> RawOutput.JPEG
                                    else -> null
                                }
                                if (output == null) queue.interrupt(ticket, IllegalArgumentException("Unexpected RAW output format"))
                                else {
                                    photoRollReceived += output
                                    if (photoRollReceived.containsAll(photoRollExpected)) photoRollCallbacksFinished.set(true)
                                    queue.received(ticket, output)
                                }
                            }
                            override fun onError(exception: ImageCaptureException) {
                                onRawCaptureError(photoRollCallbacksFinished) {
                                    queue.interrupt(ticket, exception)
                                }
                            }
                        }
                        fun options(output: RawOutput) = ImageCapture.OutputFileOptions.Builder(notice.outputs.getValue(output)).build()
                        if (prepared) {
                            check(singleStarted()) { "Capture settings not accepted" }
                        }
                        issued = true
                        check(rawPresentation.issued(presentation)) { "RAW presentation owner changed" }
                        cancelPhotoDeadline()
                        armDeadline {
                            if (current()) {
                                rawPresentation.unknown(presentation)
                                unknown()
                                queue.interrupt(ticket)
                            }
                        }
                        photoRollCallbacksFinished.set(false)
                        try { stillIssued() }
                        catch (failure: Exception) { log.write("CAPTURE_FACES issue hook failed: ${failure.javaClass.simpleName}") }
                        if (pair) capture.takePicture(options(RawOutput.DNG), options(RawOutput.JPEG), main, callback)
                        else capture.takePicture(options(RawOutput.DNG), main, callback)
                        log.write("RAW_CAPTURE_ISSUED pair=$pair targetRotation=${rotation()}; callbacks/receipts separate from shared handoff")
                    } catch (failure: Exception) { queue.interrupt(ticket, failure) }
                }
                is RawCaptureNotice.Received -> {
                    val receipt = notice.receipt
                    val completion = if (current()) rawPresentation.received(presentation, receipt) else null
                    if (completion != null) received(completion)
                }
                is RawCaptureNotice.Shared -> {
                    // Published DNG identity, independent of which capture the UI shows now.
                    if (notice.record.phase == DngPublicationPhase.SHARED_ONLY) {
                        try { published(notice.record) }
                        catch (failure: Exception) { log.write("CAPTURE_FACES published hook failed: ${failure.javaClass.simpleName}") }
                    }
                    if (latest()) {
                        if (notice.record.phase == DngPublicationPhase.SHARED_ONLY) {
                            shared(!notice.interrupted)
                            event(if (notice.interrupted) "中断した撮影のDNG原本を共有保存しました"
                                else if (pair) "DNGを共有保存しました。撮影JPEGはアプリ内に保持しています" else "DNGを共有保存しました")
                        } else if (notice.record.phase == DngPublicationPhase.UNKNOWN) {
                            shared(false)
                            event("DNG共有保存を確認できません。元データを保持しています")
                        }
                    }
                }
                is RawCaptureNotice.Failed -> {
                    if (notice.stage == "shared") {
                        if (latest()) {
                            shared(false)
                            event("DNG共有保存を完了できません。保存データを保持し、再開を待ちます")
                        }
                    } else failed(notice.failure)
                }
            }
        }
        observe(observer)
        cancelPhotoDeadline()
        armDeadline {
            if (current() && !issued) {
                activeTicket()?.let { queue.interrupt(it) }
                failed(TimeoutException("RAW output preparation timed out"))
            }
        }
        try {
            val ticket = queue.prepare(token, photoRollExpected, observer)
            trackTicket(ticket)
            // Keep only ticket/atomic state, never the Activity or its observer, in this process lease.
            AndroidPhotoRollCameraObservations.holdCaptureUntil {
                photoRollCallbacksFinished.get() && ticket.writerReleased.get()
            }
        } catch (failure: Exception) { failed(failure) }
    }
}

/** CameraX error resolves the callback wait, independently of the queue's writer reservation. */
internal fun onRawCaptureError(callbacksFinished: AtomicBoolean, interrupt: () -> Unit) {
    if (callbacksFinished.compareAndSet(false, true)) interrupt()
}
