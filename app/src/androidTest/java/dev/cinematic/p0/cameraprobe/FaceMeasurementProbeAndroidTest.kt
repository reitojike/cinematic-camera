package dev.cinematic.p0.cameraprobe

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.ImageReader
import android.opengl.EGL14
import android.opengl.GLES20
import android.os.BatteryManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Camera2 のプレビューと静止画を計測する。比較対象の照明ごとに実行し、次の実行前に JPEG を回収する。
 * 実行件数が 0 件の run は測定結果として扱わず、ハーネス不成立と判定する。
 */
@RunWith(AndroidJUnit4::class)
class FaceMeasurementProbeAndroidTest {
    private data class Condition(
        val name: String,
        val faceMode: Int,
        val facePriority: Boolean = false,
        val still: Boolean = false,
        val faceRegion: Boolean = false,
    ) {
        val controlMode get() = if (facePriority) CameraMetadata.CONTROL_MODE_USE_SCENE_MODE
            else CameraMetadata.CONTROL_MODE_AUTO
        val sceneMode get() = if (facePriority) CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY
            else CameraMetadata.CONTROL_SCENE_MODE_DISABLED
    }

    private data class Frame(val arrivalNs: Long, val sensorNs: Long, val faceMode: Int?, val faces: Int)
    private data class Jpeg(val arrivalNs: Long, val bytes: ByteArray)

    @Test
    fun measuresFaceStatisticsAndStillCapture() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            "Grant CAMERA to ${context.packageName} before running this probe"
        }
        val manager = requireNotNull(context.getSystemService(CameraManager::class.java))
        val output = File(requireNotNull(context.getExternalFilesDir(null)), "face_measure")
        check(output.isDirectory || output.mkdirs())
        val thread = HandlerThread("face-measurement").apply { start() }
        val handler = Handler(thread.looper)
        try {
            val cameras = manager.cameraIdList.map { it to manager.getCameraCharacteristics(it) }
                .filter { (_, info) ->
                    info.get(CameraCharacteristics.LENS_FACING) in listOf(
                        CameraCharacteristics.LENS_FACING_FRONT, CameraCharacteristics.LENS_FACING_BACK,
                    )
                }
            check(cameras.isNotEmpty()) { "No front or back camera" }
            for ((id, info) in cameras) {
                measureCamera(context, manager, id, info, output, handler)
            }
        } finally {
            thread.quitSafely()
            thread.join(2_000)
        }
    }

    private fun measureCamera(
        context: Context, manager: CameraManager, id: String, info: CameraCharacteristics,
        output: File, handler: Handler,
    ) {
        val faceModes = info.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
        val sceneModes = info.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
        val distortionModes = info.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)
        val distortionMode = CameraMetadata.DISTORTION_CORRECTION_MODE_FAST
            .takeIf { distortionModes?.contains(it) == true }
        val maxAeRegions = info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        val streamMap = requireNotNull(info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP))
        val previewSize = chooseSize(streamMap.getOutputSizes(SurfaceTexture::class.java), Size(640, 480))
        val jpegSize = chooseSize(streamMap.getOutputSizes(ImageFormat.JPEG), Size(1920, 1080))
        val conditions = listOf(OFF, SIMPLE, FULL).flatMap { mode ->
            listOf(Condition("preview", mode), Condition("preview", mode, facePriority = true))
        } + listOf(
            Condition("C0", OFF, still = true),
            Condition("C2", if (faceModes?.contains(SIMPLE) == true) SIMPLE else FULL,
                facePriority = true, still = true),
            Condition("C3", FULL, still = true, faceRegion = true),
        )
        openCamera(manager, id, handler).use { camera ->
            val preview = onHandler(handler) { PreviewSurface(previewSize, handler) }
            try {
                for (condition in conditions) {
                    val record = JSONObject()
                        .put("cameraId", id)
                        .put("lensFacing", info.get(CameraCharacteristics.LENS_FACING))
                        .put("condition", condition.name)
                        .put("requestedFaceMode", condition.faceMode)
                        .put("controlMode", condition.controlMode)
                        .put("sceneMode", condition.sceneMode)
                        .put("aeMode", CameraMetadata.CONTROL_AE_MODE_ON)
                        .put("previewSize", previewSize.toString())
                        .put("jpegSize", if (condition.still) jpegSize.toString() else JSONObject.NULL)
                        .put("aeRegion", JSONObject.NULL)
                        .put("distortionCorrectionMode", distortionMode ?: JSONObject.NULL)
                        .put("previewWindowMs", if (condition.still) 2_000 else 7_000)
                        .put("requestedCaptures", if (condition.still) 5 else 0)
                    val skip = when {
                        condition.facePriority &&
                            sceneModes?.contains(condition.sceneMode) != true -> "face_priority_not_advertised"
                        condition.faceMode != OFF &&
                            faceModes?.contains(condition.faceMode) != true -> "face_mode_not_advertised"
                        condition.faceRegion && maxAeRegions < 1 -> "ae_regions_unavailable"
                        else -> null
                    }
                    if (skip != null) {
                        Log.i(TAG, record.put("status", "skipped").put("reason", skip).toString())
                        continue
                    }
                    try {
                        measureCondition(context, camera, info, condition, preview.surface, jpegSize,
                            output, handler, record, distortionMode)
                        record.put("status", "ok")
                    } catch (failure: Exception) {
                        record.put("status", "failed").put("error", failure.toString().take(200))
                        throw failure
                    } finally {
                        Log.i(TAG, record.toString())
                    }
                }
            } finally {
                onHandler(handler) { preview.close() }
            }
        }
    }

    private fun measureCondition(
        context: Context, camera: CameraDevice, info: CameraCharacteristics, condition: Condition,
        preview: Surface, jpegSize: Size, output: File, handler: Handler, record: JSONObject,
        distortionMode: Int?,
    ) {
        val reader = if (condition.still) {
            ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
        } else null
        val pendingJpeg = AtomicReference<CompletableFuture<Jpeg>?>(null)
        val latencies = mutableListOf<Double>()
        val files = mutableListOf<String>()
        record.put("before", powerSnapshot(context))
        try {
            reader?.setOnImageAvailableListener({ source ->
                val arrival = SystemClock.elapsedRealtimeNanos()
                val pending = pendingJpeg.get()
                try {
                    source.acquireNextImage()?.use { image ->
                        if (pending != null) {
                            val buffer = image.planes[0].buffer
                            val bytes = ByteArray(buffer.remaining())
                            buffer.get(bytes)
                            pending.complete(Jpeg(arrival, bytes))
                        }
                    }
                } catch (failure: Exception) {
                    pending?.completeExceptionally(failure)
                }
            }, handler)
            val surfaces = listOfNotNull(preview, reader?.surface)
            createSession(camera, surfaces, handler).use { session ->
                val firstFrame = CompletableFuture<Unit>()
                val frames = ConcurrentLinkedQueue<Frame>()
                val latestFace = AtomicReference<Rect?>()
                val callback = object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
                    ) {
                        val faces = result.get(CaptureResult.STATISTICS_FACES)
                        faces?.maxByOrNull { it.bounds.width().toLong() * it.bounds.height() }
                            ?.let { latestFace.set(Rect(it.bounds)) }
                        val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                        frames.add(Frame(SystemClock.elapsedRealtimeNanos(), timestamp,
                            result.get(CaptureResult.STATISTICS_FACE_DETECT_MODE), faces?.size ?: 0))
                        firstFrame.complete(Unit)
                    }
                }
                session.setRepeatingRequest(request(camera, CameraDevice.TEMPLATE_PREVIEW,
                    condition, listOf(preview), null, distortionMode), callback, handler)
                firstFrame.await()
                val start = SystemClock.elapsedRealtimeNanos()
                SystemClock.sleep(if (condition.still) 2_000 else 7_000)
                val end = SystemClock.elapsedRealtimeNanos()
                val measured = frames.filter { it.arrivalNs in start..end }
                recordFrames(record, measured)

                if (reader != null) {
                    val region = if (condition.faceRegion) {
                        val active = requireNotNull(info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE))
                        val face = latestFace.get()?.let(::Rect)?.takeIf { it.intersect(active) && !it.isEmpty }
                        val bounds = face ?: Rect(
                            active.left + active.width() / 4, active.top + active.height() / 4,
                            active.right - active.width() / 4, active.bottom - active.height() / 4,
                        )
                        record.put("aeRegionSource", if (face == null) "center_fallback" else "detected_face")
                        record.put("aeRegion", JSONArray(listOf(bounds.left, bounds.top, bounds.width(),
                            bounds.height(), MeteringRectangle.METERING_WEIGHT_MAX)))
                        MeteringRectangle(bounds, MeteringRectangle.METERING_WEIGHT_MAX)
                    } else null
                    if (region != null) {
                        session.setRepeatingRequest(request(camera, CameraDevice.TEMPLATE_PREVIEW,
                            condition, listOf(preview), region, distortionMode), null, handler)
                        SystemClock.sleep(1_000)
                    }
                    val still = request(camera, CameraDevice.TEMPLATE_STILL_CAPTURE,
                        condition, surfaces, region, distortionMode)
                    repeat(5) { index ->
                        val pending = CompletableFuture<Jpeg>()
                        pendingJpeg.set(pending)
                        val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureFailed(
                                session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure,
                            ) {
                                pending.completeExceptionally(IllegalStateException("Capture failed: ${failure.reason}"))
                            }
                        }
                        val sent = SystemClock.elapsedRealtimeNanos()
                        session.capture(still, captureCallback, handler)
                        val jpeg = pending.await()
                        pendingJpeg.set(null)
                        latencies.add((jpeg.arrivalNs - sent) / NS_PER_MS)
                        check(jpeg.bytes.isNotEmpty()) { "Empty JPEG" }
                        val file = File(output, "camera_${camera.id}_${condition.name}_${index + 1}.jpg")
                        file.writeBytes(jpeg.bytes)
                        files.add(file.absolutePath)
                    }
                }
                session.stopRepeating()
            }
        } finally {
            pendingJpeg.set(null)
            reader?.close()
            record.put("after", powerSnapshot(context))
                .put("captureMs", JSONArray(latencies))
                .put("captureMedianMs", median(latencies.sorted()) ?: JSONObject.NULL)
                .put("jpegFiles", JSONArray(files))
        }
    }

    private fun request(
        camera: CameraDevice, template: Int, condition: Condition, surfaces: List<Surface>,
        region: MeteringRectangle?, distortionMode: Int?,
    ): CaptureRequest = camera.createCaptureRequest(template).apply {
        surfaces.forEach { addTarget(it) }
        set(CaptureRequest.CONTROL_MODE, condition.controlMode)
        set(CaptureRequest.CONTROL_SCENE_MODE, condition.sceneMode)
        set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        distortionMode?.let { set(CaptureRequest.DISTORTION_CORRECTION_MODE, it) }
        set(CaptureRequest.CONTROL_AE_REGIONS, region?.let { arrayOf(it) })
        set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, condition.faceMode)
    }.build()

    private fun recordFrames(record: JSONObject, frames: List<Frame>) {
        val intervals = frames.map { it.sensorNs }.distinct().sorted().zipWithNext { first, second ->
            (second - first) / NS_PER_MS
        }.sorted()
        record.put("frameCount", frames.size)
            .put("frameIntervalMedianMs", median(intervals) ?: JSONObject.NULL)
            .put("frameIntervalP95Ms", intervals.takeIf { it.isNotEmpty() }
                ?.let { it[ceil(it.size * 0.95).toInt() - 1] } ?: JSONObject.NULL)
            .put("effectiveFps", if (intervals.isEmpty()) JSONObject.NULL else 1000.0 / intervals.average())
            .put("resultFaceModes", JSONArray(frames.map { it.faceMode ?: JSONObject.NULL }.distinct()))
            .put("faceCountMax", frames.maxOfOrNull { it.faces } ?: JSONObject.NULL)
            .put("faceCountMean", if (frames.isEmpty()) JSONObject.NULL else frames.map { it.faces }.average())
        check(intervals.isNotEmpty()) { "Fewer than two distinct sensor timestamps" }
    }

    private fun median(sorted: List<Double>): Double? =
        if (sorted.isEmpty()) null else (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2

    private fun powerSnapshot(context: Context): JSONObject {
        val battery = context.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
        val thermal = runCatching { context.getSystemService(PowerManager::class.java)?.currentThermalStatus }
            .getOrNull()
        return JSONObject().put("batteryPercent", battery ?: JSONObject.NULL)
            .put("thermalStatus", thermal ?: JSONObject.NULL)
    }

    private fun chooseSize(sizes: Array<Size>, target: Size): Size =
        sizes.firstOrNull { it == target } ?: sizes
            .filter { it.width <= target.width && it.height <= target.height }
            .maxByOrNull { it.width * it.height } ?: sizes.minBy { it.width * it.height }

    @android.annotation.SuppressLint("MissingPermission")
    private fun openCamera(manager: CameraManager, id: String, handler: Handler): CameraDevice {
        val ready = CompletableFuture<CameraDevice>()
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (!ready.complete(camera)) camera.close()
            }
            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                ready.completeExceptionally(IllegalStateException("Camera disconnected"))
            }
            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                ready.completeExceptionally(IllegalStateException("Camera error: $error"))
            }
        }, handler)
        return awaitResource(ready)
    }

    @Suppress("DEPRECATION")
    private fun createSession(
        camera: CameraDevice, surfaces: List<Surface>, handler: Handler,
    ): CameraCaptureSession {
        val ready = CompletableFuture<CameraCaptureSession>()
        camera.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!ready.complete(session)) session.close()
            }
            override fun onConfigureFailed(session: CameraCaptureSession) {
                session.close()
                ready.completeExceptionally(IllegalStateException("Session configuration failed"))
            }
        }, handler)
        return awaitResource(ready)
    }

    private fun <T : AutoCloseable> awaitResource(ready: CompletableFuture<T>): T {
        try {
            return ready.await()
        } catch (failure: Exception) {
            ready.thenAccept { it.close() }
            ready.cancel(false)
            throw failure
        }
    }

    private fun <T> CompletableFuture<T>.await(): T = get(10, TimeUnit.SECONDS)

    private fun <T> onHandler(handler: Handler, action: () -> T): T {
        val result = CompletableFuture<T>()
        check(handler.post {
            try {
                result.complete(action())
            } catch (failure: Throwable) {
                result.completeExceptionally(failure)
            }
        })
        return result.await()
    }

    /** EGL コンテキストをコールバックスレッドに持ち、プレビューのバッファを消費する。 */
    private class PreviewSurface(size: Size, handler: Handler) : AutoCloseable {
        private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val context: android.opengl.EGLContext
        private val buffer: android.opengl.EGLSurface
        private val texture: SurfaceTexture
        val surface: Surface

        init {
            check(display != EGL14.EGL_NO_DISPLAY)
            check(EGL14.eglInitialize(display, null, 0, null, 0))
            var createdContext = EGL14.EGL_NO_CONTEXT
            var createdBuffer = EGL14.EGL_NO_SURFACE
            var createdTexture: SurfaceTexture? = null
            try {
                val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
                val count = IntArray(1)
                check(EGL14.eglChooseConfig(display, intArrayOf(
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
                ), 0, configs, 0, 1, count, 0) && count[0] > 0)
                createdContext = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
                check(createdContext != EGL14.EGL_NO_CONTEXT)
                createdBuffer = EGL14.eglCreatePbufferSurface(display, configs[0],
                    intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
                check(createdBuffer != EGL14.EGL_NO_SURFACE)
                check(EGL14.eglMakeCurrent(display, createdBuffer, createdBuffer, createdContext))
                val names = IntArray(1)
                GLES20.glGenTextures(1, names, 0)
                check(names[0] != 0)
                createdTexture = SurfaceTexture(names[0])
                createdTexture.setDefaultBufferSize(size.width, size.height)
                createdTexture.setOnFrameAvailableListener({ it.updateTexImage() }, handler)
                texture = createdTexture
                surface = Surface(texture)
                context = createdContext
                buffer = createdBuffer
            } catch (failure: Throwable) {
                createdTexture?.release()
                releaseEgl(createdContext, createdBuffer)
                throw failure
            }
        }

        override fun close() {
            texture.setOnFrameAvailableListener(null)
            surface.release()
            texture.release()
            releaseEgl(context, buffer)
        }

        private fun releaseEgl(context: android.opengl.EGLContext, buffer: android.opengl.EGLSurface) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (buffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, buffer)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
            EGL14.eglReleaseThread()
        }
    }

    private companion object {
        const val TAG = "FACE_MEASUREMENT"
        const val OFF = CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
        const val SIMPLE = CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
        const val FULL = CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
        const val NS_PER_MS = 1_000_000.0
    }
}
