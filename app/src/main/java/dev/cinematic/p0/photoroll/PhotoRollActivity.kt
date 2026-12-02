package dev.cinematic.p0.photoroll

import android.os.Bundle
import android.content.ComponentCallbacks2
import androidx.lifecycle.ViewModelProvider
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.cinematic.p0.CaptureTheme
import dev.cinematic.p0.rawcapture.DevelopExecution

class PhotoRollActivity : ComponentActivity() {
    private var foreground by mutableStateOf(false)
    private var gpuTrimEpoch by mutableStateOf(0)
    internal val previewTrimEpoch: Int get() = gpuTrimEpoch
    private val gpuPublications = kotlinx.coroutines.flow.MutableStateFlow(dev.cinematic.p0.gpu.preview.GpuInputPublication())
    private lateinit var resourceObserver: PhotoRollResourceObserver
    private lateinit var renderer: ManualDevelopPhotoRollRenderer
    private lateinit var gpuOwner: GpuPhotoRollOwner
    private lateinit var previewCache: PhotoRollPreviewCache

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        gpuOwner = GpuPhotoRollOwner(assets)
        val repository = PhotoRollRepository(contentResolver, packageName)
        previewCache = ViewModelProvider(this)[PhotoRollPreviewCache::class.java]
        resourceObserver = PhotoRollResourceObserver(applicationContext, DevelopExecution::updateConditions,
            onPublication = { observation ->
                gpuPublications.value = dev.cinematic.p0.gpu.preview.GpuInputPublication(gpuPublications.value.sequence + 1, observation)
            })
        renderer = ManualDevelopPhotoRollRenderer(applicationContext, resourceObserver::snapshot, previewCache)
        setContent {
            CaptureTheme { PhotoRollScreen(repository, renderer, foreground, gpuPublications, gpuTrimEpoch, gpuOwner,
                importConditions = { resourceObserver.snapshot().developConditions(rendererAvailable = true) }, close = ::finish) }
        }
    }

    override fun onResume() {
        super.onResume()
        foreground = true; resourceObserver.foreground(true)
    }
    override fun onPause() { foreground = false; gpuOwner.exit(GpuPreviewExit.BACKGROUND); renderer.discardTransientInputs(); resourceObserver.foreground(false); super.onPause() }
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onLowMemory() { if (::gpuOwner.isInitialized) gpuOwner.exit(GpuPreviewExit.MEMORY_PRESSURE); if (::previewCache.isInitialized) previewCache.clear(); if (::renderer.isInitialized) renderer.discardTransientInputs(); gpuTrimEpoch++; super.onLowMemory() }
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onTrimMemory(level: Int) {
        if (::gpuOwner.isInitialized && level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            gpuOwner.exit(GpuPreviewExit.MEMORY_PRESSURE)
        // UI_HIDDEN is normal navigation, not a memory-pressure signal. Raw inputs still use their own policy.
        if (::previewCache.isInitialized && level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) previewCache.clear()
        if (::renderer.isInitialized) {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) renderer.discardTransientInputs()
            gpuTrimEpoch++
        }
        super.onTrimMemory(level)
    }
    override fun onDestroy() {
        if (::gpuOwner.isInitialized) gpuOwner.exit(GpuPreviewExit.ACTIVITY_DESTROYED)
        super.onDestroy()
    }
    override fun onStart() { super.onStart(); resourceObserver.start() }
    override fun onStop() { resourceObserver.stop(); super.onStop() }
}
