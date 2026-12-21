package dev.cinematic.p0.face

import android.content.Context
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate
import com.google.mlkit.vision.face.FaceDetection
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Explicit download request for the Play Services face detection model (design §5.2 rule 4, §7, §9 J2).
 * A NOT_READY detection stays NOT_READY: this only lets the user obtain the model and then retry the
 * detection. It never changes a face analysis result, the save check, or the detector owner.
 */
internal enum class FaceModelInstallPhase { NOT_REQUESTED, INSTALLING, INSTALLED, FAILED }

/** [progress] is a download fraction in [0, 1) while INSTALLING when the SDK reports sizes; null otherwise. */
internal data class FaceModelInstallState(
    val phase: FaceModelInstallPhase = FaceModelInstallPhase.NOT_REQUESTED,
    val progress: Float? = null,
)

/** Events reported by an install backend for one request. */
internal interface FaceModelInstallCallbacks {
    fun onProgress(fraction: Float?)
    fun onFinished(installed: Boolean)
}

/** Injectable boundary around ModuleInstallClient so the state transitions are JVM-testable. */
internal fun interface FaceModelInstallBackend {
    /** Starts one install request. May report on any thread; may throw if the request cannot be made. */
    fun start(context: Context?, callbacks: FaceModelInstallCallbacks)
}

/**
 * Process-wide state of the model install request. One request at a time; callbacks of an older request
 * are ignored. Never retried automatically: a new request starts only from [request].
 */
internal class FaceModelInstall(private val backend: FaceModelInstallBackend) {
    private val lock = Any()
    private var generation = 0L
    private val mutableState = MutableStateFlow(FaceModelInstallState())
    val state: StateFlow<FaceModelInstallState> = mutableState.asStateFlow()

    /** True when a new request was started. Ignored while a request is running. */
    fun request(context: Context?): Boolean {
        val mine = synchronized(lock) {
            if (mutableState.value.phase == FaceModelInstallPhase.INSTALLING) return false
            generation++
            mutableState.value = FaceModelInstallState(FaceModelInstallPhase.INSTALLING)
            generation
        }
        val callbacks = object : FaceModelInstallCallbacks {
            override fun onProgress(fraction: Float?) = update(mine) {
                FaceModelInstallState(FaceModelInstallPhase.INSTALLING, validFraction(fraction))
            }
            override fun onFinished(installed: Boolean) = update(mine) {
                FaceModelInstallState(if (installed) FaceModelInstallPhase.INSTALLED else FaceModelInstallPhase.FAILED)
            }
        }
        try {
            backend.start(context, callbacks)
        } catch (_: Exception) {
            callbacks.onFinished(installed = false)
        }
        return true
    }

    /**
     * A detection reported NOT_READY again after an install finished (e.g. Play services data was cleared):
     * offer the request again instead of claiming the model is present.
     */
    fun onDetectorNotReady() {
        synchronized(lock) {
            if (mutableState.value.phase == FaceModelInstallPhase.INSTALLED) {
                mutableState.value = FaceModelInstallState(FaceModelInstallPhase.NOT_REQUESTED)
            }
        }
    }

    private fun update(request: Long, next: () -> FaceModelInstallState) {
        synchronized(lock) {
            // Only the running request may move the state; a finished request reports nothing more.
            if (request != generation || mutableState.value.phase != FaceModelInstallPhase.INSTALLING) return
            mutableState.value = next()
        }
    }

    companion object {
        val shared: FaceModelInstall = FaceModelInstall(PlayFaceModelInstallBackend)

        internal fun validFraction(fraction: Float?): Float? =
            fraction?.takeIf { it.isFinite() && it >= 0f }?.coerceAtMost(MAX_PROGRESS)

        private const val MAX_PROGRESS = 0.99f
    }
}

/** What one ModuleInstallStatusUpdate means for the request; null keeps waiting without new progress. */
internal sealed interface FaceModelInstallEvent {
    data class Progress(val fraction: Float?) : FaceModelInstallEvent
    data class Finished(val installed: Boolean) : FaceModelInstallEvent
}

/** Play Services ModuleInstallClient request for the same optional module the detector checks. */
internal object PlayFaceModelInstallBackend : FaceModelInstallBackend {
    override fun start(context: Context?, callbacks: FaceModelInstallCallbacks) {
        val appContext = requireNotNull(context?.applicationContext) {
            "Module install requires an application Context"
        }
        val client = ModuleInstall.getClient(appContext)
        // The API object only names the module; it is closed once the request ends and never detects.
        val detector = FaceDetection.getClient()
        val done = AtomicBoolean(false)
        lateinit var listener: InstallStatusListener
        fun finish(installed: Boolean) {
            if (!done.compareAndSet(false, true)) return
            runCatching { client.unregisterListener(listener) }
            runCatching { detector.close() }
            callbacks.onFinished(installed)
        }
        listener = InstallStatusListener { update ->
            when (val event = mapUpdate(update.installState, update.progressInfo?.bytesDownloaded,
                update.progressInfo?.totalBytesToDownload)) {
                is FaceModelInstallEvent.Finished -> finish(event.installed)
                is FaceModelInstallEvent.Progress -> if (!done.get()) callbacks.onProgress(event.fraction)
                null -> Unit
            }
        }
        val request = ModuleInstallRequest.newBuilder().addApi(detector).setListener(listener).build()
        try {
            client.installModules(request)
                .addOnSuccessListener { response -> if (response.areModulesAlreadyInstalled()) finish(true) }
                .addOnFailureListener { finish(false) }
                .addOnCanceledListener { finish(false) }
        } catch (_: Exception) {
            finish(false)
        }
    }

    internal fun mapUpdate(installState: Int, bytesDownloaded: Long?, totalBytes: Long?): FaceModelInstallEvent? =
        when (installState) {
            ModuleInstallStatusUpdate.InstallState.STATE_COMPLETED -> FaceModelInstallEvent.Finished(installed = true)
            ModuleInstallStatusUpdate.InstallState.STATE_CANCELED,
            ModuleInstallStatusUpdate.InstallState.STATE_FAILED -> FaceModelInstallEvent.Finished(installed = false)
            ModuleInstallStatusUpdate.InstallState.STATE_DOWNLOADING -> FaceModelInstallEvent.Progress(
                if (bytesDownloaded != null && totalBytes != null && totalBytes > 0L && bytesDownloaded >= 0L)
                    bytesDownloaded.toFloat() / totalBytes.toFloat() else null)
            ModuleInstallStatusUpdate.InstallState.STATE_PENDING,
            ModuleInstallStatusUpdate.InstallState.STATE_INSTALLING,
            ModuleInstallStatusUpdate.InstallState.STATE_DOWNLOAD_PAUSED -> FaceModelInstallEvent.Progress(null)
            else -> null
        }
}
