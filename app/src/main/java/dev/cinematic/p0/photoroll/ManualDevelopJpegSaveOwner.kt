package dev.cinematic.p0.photoroll

import dev.cinematic.p0.rawcapture.ManualOriginal24SaveReason
import android.annotation.TargetApi
import dev.cinematic.p0.raw.PhotoAdjustments
import dev.cinematic.p0.rawcapture.AndroidManualOriginal24Saves
import dev.cinematic.p0.rawcapture.ManualOriginal24SavePhase
import dev.cinematic.p0.rawcapture.ManualOriginal24SaveState
import dev.cinematic.p0.rawcapture.SharedOriginalReference
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine

internal fun manualSaveSnapshot(state: ManualOriginal24SaveState): PhotoRollSaveSnapshot = if (state.reason == ManualOriginal24SaveReason.FACE_UNVERIFIED)
    manualSaveSnapshot(state.copy(reason = null)).copy(recoveryMessage =
        "顔検出を確認できないため、試験品質JPEGを保存できません。写真を開き直して顔検出を再試行してください。")
else when (state.phase) {
    ManualOriginal24SavePhase.READY -> PhotoRollSaveSnapshot(PhotoRollSavePhase.READY)
    ManualOriginal24SavePhase.SAVING -> PhotoRollSaveSnapshot(PhotoRollSavePhase.SAVING)
    ManualOriginal24SavePhase.PUBLISHED -> if (state.uri != null)
        PhotoRollSaveSnapshot(PhotoRollSavePhase.PUBLISHED, state.uri) else PhotoRollSaveSnapshot(PhotoRollSavePhase.HOLD)
    ManualOriginal24SavePhase.UNCONFIRMED -> PhotoRollSaveSnapshot(PhotoRollSavePhase.UNCONFIRMED, gpuFailure = state.gpuFailure,
        recoveryMessage = if (state.reason == ManualOriginal24SaveReason.PENDING_BYTES_DIFFER)
            "未公開の JPEG が完成時の内容と一致しません。書きかけや変更の可能性があるため、上書きせず保留しています。" else null)
    ManualOriginal24SavePhase.GPU_FAILED -> PhotoRollSaveSnapshot(PhotoRollSavePhase.GPU_FAILED, gpuFailure = state.gpuFailure)
    ManualOriginal24SavePhase.CANCELLED -> PhotoRollSaveSnapshot(PhotoRollSavePhase.CANCELLED, gpuFailure = state.gpuFailure)
    ManualOriginal24SavePhase.HOLD -> PhotoRollSaveSnapshot(PhotoRollSavePhase.HOLD, gpuFailure = state.gpuFailure)
}

internal fun manualSaveVisibleSnapshot(core: ManualOriginal24SaveState,
    local: PhotoRollSaveSnapshot?): PhotoRollSaveSnapshot {
    val observed = manualSaveSnapshot(core)
    return if (observed.phase in setOf(PhotoRollSavePhase.HOLD, PhotoRollSavePhase.GPU_FAILED, PhotoRollSavePhase.CANCELLED)) observed else local ?: observed
}

/** A UI view of one durable generation. The raw owner keeps publication and retry authority. */
@TargetApi(29)
internal class ManualDevelopJpegSaveOwner(
    private val handle: AndroidManualOriginal24Saves.ManualOriginal24Handle,
    private val resources: () -> PhotoRollResources,
) : PhotoRollJpegSaveOwner {
    override val supportsForegroundSave = true
    override val isExplicitRecoveryRequest get() = handle.isExplicitRecoveryRequest
    private val running = AtomicBoolean(false)
    private val localFailure = MutableStateFlow<PhotoRollSaveSnapshot?>(null)
    private var retryGpuFailure = false
    private var retryCancellation = false
    private val exportWork = object : ForegroundExportWork {
        override val identity get() = handle
        override val progress get() = handle.progress
        private var request: dev.cinematic.p0.rawcapture.ManualDevelopCoordinator.ForegroundExportRequest? = null
        override fun reserveForeground(conditions: dev.cinematic.p0.rawcapture.ManualDevelopConditions): Boolean {
            request = handle.reserveForegroundExport(conditions)
            if (request != null) handle.resetProgressPresentation()
            return request != null
        }
        override val resourcesClosed get() = !handle.hasUnreleasedResources
        override fun advance(conditions: () -> dev.cinematic.p0.rawcapture.ManualDevelopConditions, stop: () -> Boolean) =
            handle.advanceForegroundExport(requireNotNull(request), conditions, retryGpuFailure = retryGpuFailure, retryCancellation = retryCancellation, stop = stop).thenApply { Unit }
        override fun observe(conditions: dev.cinematic.p0.rawcapture.ManualDevelopConditions) = handle.updateExportConditions(conditions)
        override fun requestStop() { request?.let(handle::stopForegroundExport) }
        override fun finished(failure: Throwable?) {
            request?.let(handle::abandonForegroundExport)
            request = null
            retryGpuFailure = false
            retryCancellation = false
            localFailure.value = if (failure == null) null else if (handle.hasUnreleasedResources)
                PhotoRollSaveSnapshot(PhotoRollSavePhase.HOLD) else PhotoRollSaveSnapshot(PhotoRollSavePhase.UNCONFIRMED)
        }
    }
    override val snapshots = combine(handle.state, localFailure, ForegroundExports.changes) { core, local, _ -> visible(core, local) }
    override val snapshot get() = visible(handle.state.value, localFailure.value)
    private fun visible(core: ManualOriginal24SaveState, local: PhotoRollSaveSnapshot?): PhotoRollSaveSnapshot {
        if (core.phase == ManualOriginal24SavePhase.HOLD) return manualSaveSnapshot(core)
        val active = ForegroundExports.gate.active()?.takeIf { it.value.identity === handle }
        return if (active != null) PhotoRollSaveSnapshot(if (active.held) PhotoRollSavePhase.HOLD else PhotoRollSavePhase.SAVING)
            else manualSaveVisibleSnapshot(core, local)
    }
    override val width get() = handle.geometry.outputWidth
    override val height get() = handle.geometry.outputHeight
    override val appliedStrength: Double get() = handle.appliedStrength
    override val appliedAdjustments: PhotoAdjustments get() = handle.appliedAdjustments

    override fun matches(source: SharedOriginalReference, mode: PhotoRollPreviewMode) =
        mode == PhotoRollPreviewMode.MANUAL_DEVELOP && handle.matches(source)

    override fun startForegroundSave(context: android.content.Context): Boolean {
        if (snapshot.phase == PhotoRollSavePhase.PUBLISHED) return false
        if (snapshot.phase !in setOf(PhotoRollSavePhase.READY, PhotoRollSavePhase.UNCONFIRMED, PhotoRollSavePhase.GPU_FAILED, PhotoRollSavePhase.CANCELLED)) return true
        retryGpuFailure = snapshot.phase == PhotoRollSavePhase.GPU_FAILED
        retryCancellation = snapshot.phase == PhotoRollSavePhase.CANCELLED
        localFailure.value = null
        if (!ForegroundExports.start(context, exportWork, resources().developConditions(rendererAvailable = true)))
            localFailure.value = PhotoRollSaveSnapshot(PhotoRollSavePhase.UNCONFIRMED)
        return true
    }
    override val canCancelForegroundSave get() = ForegroundExports.owns(exportWork)
    override fun cancelForegroundSave() { ForegroundExports.cancel(exportWork) }

    override fun requestExplicitRecovery(shouldStop: () -> Boolean): PhotoRollJpegSaveOwner {
        val future = handle.requestExplicitRecovery(shouldStop)
        while (true) {
            try { return ManualDevelopJpegSaveOwner(future.get(250, TimeUnit.MILLISECONDS), resources) }
            catch (_: TimeoutException) { /* Durable request remains on the existing serial owner. */ }
        }
    }

    override fun advance(shouldStop: () -> Boolean) = advanceOwned(shouldStop, publicationOnly = false)
    override fun recheckPublication(shouldStop: () -> Boolean) = advanceOwned(shouldStop, publicationOnly = true)

    private fun advanceOwned(shouldStop: () -> Boolean, publicationOnly: Boolean): PhotoRollSaveSnapshot {
        if (!running.compareAndSet(false, true)) return PhotoRollSaveSnapshot(PhotoRollSavePhase.SAVING)
        try {
            val explicitGpuRetry = snapshot.phase == PhotoRollSavePhase.GPU_FAILED
            val explicitCancellationRetry = snapshot.phase == PhotoRollSavePhase.CANCELLED
            localFailure.value = null
            if (shouldStop()) return uncertain()
            val conditions = resources().developConditions(rendererAvailable = true)
            val future = if (publicationOnly) handle.recheckPublication(conditions, shouldStop)
                else handle.advance(conditions, retryGpuFailure = explicitGpuRetry, retryCancellation = explicitCancellationRetry, stop = shouldStop)
            var stopRequested = false
            while (true) {
                if (shouldStop() && !stopRequested) { stopRequested = true; handle.requestStop() }
                try {
                    val result = future.get(250, TimeUnit.MILLISECONDS)
                    if (shouldStop()) return uncertain()
                    return manualSaveSnapshot(result)
                } catch (_: TimeoutException) { /* The same queue owner still owns the work. */ }
            }
        } catch (_: InterruptedException) {
            handle.requestStop()
            Thread.currentThread().interrupt()
            return uncertain()
        } catch (_: Exception) { return uncertain() }
        catch (_: OutOfMemoryError) { handle.requestStop(); return uncertain() }
        finally { running.set(false) }
    }

    private fun uncertain(): PhotoRollSaveSnapshot {
        val core = manualSaveSnapshot(handle.state.value)
        return (if (core.phase in setOf(PhotoRollSavePhase.HOLD, PhotoRollSavePhase.GPU_FAILED, PhotoRollSavePhase.CANCELLED)) core else
            PhotoRollSaveSnapshot(PhotoRollSavePhase.UNCONFIRMED)).also { localFailure.value = it }
    }
}
