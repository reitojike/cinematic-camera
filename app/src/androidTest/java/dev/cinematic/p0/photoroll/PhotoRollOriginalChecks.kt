package dev.cinematic.p0.photoroll

import android.os.CancellationSignal
import android.os.OperationCanceledException
import dev.cinematic.p0.rawcapture.ManualDevelopCoordinator
import dev.cinematic.p0.rawcapture.DevelopExecution
import java.util.concurrent.ConcurrentHashMap

/** Hash lease ends BEFORE preparing/awaiting a queue handle. There is no second execution gate. */
internal object PhotoRollOriginalChecks {
    private val owners = ConcurrentHashMap<ManualDevelopCoordinator.Attempt, PhotoRollReadResources>()
    private fun release(token: ManualDevelopCoordinator.Attempt, reader: PhotoRollReadResources) {
        if (reader.finished && reader.closeRetained() && owners.remove(token, reader)) DevelopExecution.completeAfterResourcesClosed(token)
    }
    fun <T> run(resources: () -> PhotoRollResources, cancellation: CancellationSignal, preview: Boolean = false,
        gpuRequest: dev.cinematic.p0.gpu.preview.GpuInputRequestDeadline? = null,
        onGpuAdmission: (Throwable?) -> Unit = {},
        read: (PhotoRollReadResources, () -> Boolean) -> T): T {
        owners.forEach { (token, reader) -> release(token, reader) }
        var admitted: ManualDevelopCoordinator.Attempt? = null
        if (gpuRequest != null) {
            cancellation.throwIfCanceled()
            val conditions = resources().developConditions(rendererAvailable = true)
            lateinit var result: ManualDevelopCoordinator.GpuInputPreviewAdmission
            admitted = gpuRequest.tryAdmit {
                DevelopExecution.tryStartGpuInputPreviewObserved(conditions).also { result = it }.attempt
            }
            if (admitted == null) throw dev.cinematic.p0.gpu.preview.GpuInputAdmissionRefused(result.snapshot).also(onGpuAdmission)
            onGpuAdmission(null)
        }
        while (admitted == null) {
            cancellation.throwIfCanceled()
            val conditions = resources().developConditions(rendererAvailable = true)
            photoRollAdmissionFailure(conditions, preview)?.let { throw PhotoRollSourceFailure(it) }
            admitted = if (preview) DevelopExecution.tryStartPreviewObserved(conditions)
                else DevelopExecution.tryStartObserved(conditions)
            if (admitted == null) {
                if (owners.values.any { it.finished }) throw PhotoRollSourceFailure("前の原本読み取りの解放を確認できません。原本を確認して再試行してください")
                Thread.sleep(100)
            }
        }
        val token = requireNotNull(admitted)
        val reader = PhotoRollReadResources()
        owners[token] = reader
        try {
            cancellation.throwIfCanceled()
            if (DevelopExecution.shouldStop(token)) throw OperationCanceledException()
            return read(reader) { cancellation.isCanceled || DevelopExecution.shouldStop(token) }
        } finally { reader.finished = true; release(token, reader) }
    }
}
