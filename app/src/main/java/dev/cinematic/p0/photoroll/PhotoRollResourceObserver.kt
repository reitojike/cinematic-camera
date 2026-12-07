package dev.cinematic.p0.photoroll

import android.app.ActivityManager
import android.content.Context
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import dev.cinematic.p0.rawcapture.ManualDevelopConditions
import dev.cinematic.p0.rawcapture.ManualDevelopBlocker
import dev.cinematic.p0.rawcapture.ManualDevelopPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Observes availability; never opens, closes or controls a CameraX camera/session. */
internal class PhotoRollResourceObserver(context: Context,
    private val publishConditions: (ManualDevelopConditions) -> Unit = {},
    private val authority: PhotoRollObservationAuthority = PhotoRollObservationOwners.authority,
    private val serviceOwned: Boolean = false,
    private val onPublication: ((PhotoRollObservationMetadata) -> Unit)? = null,
) {
    private val cameraManager = context.getSystemService(CameraManager::class.java)
    private val activityManager = context.getSystemService(ActivityManager::class.java)
    private val powerManager = context.getSystemService(PowerManager::class.java)
    private val privateRoot = context.noBackupFilesDir
    @Volatile private var foreground = false
    private val available = ConcurrentHashMap<String, Boolean>()
    @Volatile private var ids: Set<String>? = null
    @Volatile private var registered = false
    @Volatile private var generation = 0L
    private val observationLock = Any()
    private var observationEpoch = 0L
    private var lastPublishedBlockers: Set<ManualDevelopBlocker>? = null
    private var polling: CoroutineScope? = null
    private var callback: CameraManager.AvailabilityCallback? = null
    private val cameraSampler = onPublication?.let { PhotoRollCameraObservationSampler() }

    fun start() {
        stop()
        try {
            ids = cameraManager?.cameraIdList?.toSet()?.takeIf { it.isNotEmpty() }
            if (ids != null) {
                registered = true
                val epoch = generation
                val next = object : CameraManager.AvailabilityCallback() {
                    override fun onCameraAvailable(cameraId: String) { if (registered && generation == epoch) observeCamera(cameraId, true) }
                    override fun onCameraUnavailable(cameraId: String) { if (registered && generation == epoch) observeCamera(cameraId, false) }
                }
                callback = next
                cameraManager?.registerAvailabilityCallback(next, Handler(Looper.getMainLooper()))
                polling = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope -> scope.launch {
                    while (isActive) {
                        val observedEpoch = synchronized(observationLock) { generation to observationEpoch }
                        val cameraSample = cameraSampler?.capture(generation, registered, ids, available)
                        val conditions = snapshot().developConditions(rendererAvailable = true)
                        synchronized(observationLock) {
                            if (registered && generation == observedEpoch.first && observationEpoch == observedEpoch.second) {
                                val blockers = ManualDevelopPolicy.blockers(conditions)
                                if (foreground && lastPublishedBlockers != blockers) {
                                    Log.i("CinematicRaw", "PHOTO_ROLL_BLOCKERS=${blockers.map { it.name }.sorted().joinToString(",")}")
                                    lastPublishedBlockers = blockers
                                }
                                val publish = publication(cameraSample, resourceObserved = true)
                                if (serviceOwned) publish(conditions)
                                else authority.observed(this@PhotoRollResourceObserver, conditions, publish)
                            }
                        }
                        delay(500)
                    }
                } }
            }
        } catch (_: Exception) { stop() }
    }

    fun stop() {
        synchronized(observationLock) {
            foreground = false
            registered = false
            generation++
            observationEpoch++
            lastPublishedBlockers = null
            val publish = publication()
            if (serviceOwned) publish(ManualDevelopConditions())
            else authority.foreground(this, false, publish)
        }
        polling?.cancel(); polling = null
        try { callback?.let { cameraManager?.unregisterAvailabilityCallback(it) } } catch (_: Exception) { /* Unconfirmed remains blocked. */ }
        callback = null
        available.clear(); ids = null
    }

    fun foreground(value: Boolean) = synchronized(observationLock) {
        foreground = value
        observationEpoch++ // A pre-pause IO observation must not restore an old allowed snapshot.
        lastPublishedBlockers = null
        Log.i("CinematicRaw", "PHOTO_ROLL_FOREGROUND=$value")
        authority.foreground(this, value, publication())
    }

    private fun observeCamera(cameraId: String, value: Boolean) {
        val sampler = cameraSampler
        if (sampler == null) available[cameraId] = value
        else sampler.change { available[cameraId] = value }
    }

    // Runs under the existing publication lock. The listener must not wait for main/GL work.
    private fun publication(sample: PhotoRollCameraObservationSampler.Sample? = null,
        resourceObserved: Boolean = false): (ManualDevelopConditions) -> Unit {
        val listener = onPublication ?: return publishConditions
        val sampler = checkNotNull(cameraSampler)
        val captured = sample ?: sampler.capture(generation, registered, ids, available)
        val epoch = observationEpoch
        return photoRollPublicationWithMetadata(publishConditions, listener) { conditions ->
            if (captured.generation != generation || epoch != observationEpoch) null
            else PhotoRollObservationMetadata(conditions, generation, epoch, resourceObserved,
                captured.complete, captured.unavailable, sampler.consistent(captured, generation))
        }
    }

    fun snapshot(): PhotoRollResources {
        val idle = ids?.let { known -> registered && known.all { available[it] == true } }
        val thermal = try { if (Build.VERSION.SDK_INT >= 29) powerManager?.currentThermalStatus else null } catch (_: Exception) { null }
        val memory = try { activityManager?.let { manager -> ActivityManager.MemoryInfo().also(manager::getMemoryInfo) } }
            catch (_: Exception) { null }
        val storage = try { StatFs(privateRoot.absolutePath).availableBytes >= PRIVATE_REQUIRED_BYTES }
            catch (_: Exception) { null }
        return PhotoRollResources(idle, thermal, memory?.lowMemory, memory?.availMem,
            AndroidPhotoRollCameraObservations.snapshot(), foreground, storage)
    }

    companion object { internal const val PRIVATE_REQUIRED_BYTES = 64L * 1024 * 1024 }
}
