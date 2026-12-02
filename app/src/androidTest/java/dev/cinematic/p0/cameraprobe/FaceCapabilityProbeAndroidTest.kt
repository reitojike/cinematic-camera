package dev.cinematic.p0.cameraprobe

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 撮影を行わず、Camera2 が公開する静的な顔検出・測光能力を記録する。 */
@RunWith(AndroidJUnit4::class)
class FaceCapabilityProbeAndroidTest {
    @Test fun dumpsFaceCapabilitiesForListedCameras() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = requireNotNull(context.getSystemService(CameraManager::class.java))
        val cameraIds = manager.cameraIdList
        assertTrue("CameraManager must expose at least one camera", cameraIds.isNotEmpty())

        for (cameraId in cameraIds) {
            val characteristics = manager.getCameraCharacteristics(cameraId)
            val faceModes = characteristics.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
            val sceneModes = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
            val capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            val isLogical = capabilities?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            val record = JSONObject()
                .put("cameraId", cameraId)
                .put("LENS_FACING", characteristics.get(CameraCharacteristics.LENS_FACING) ?: JSONObject.NULL)
                .put("INFO_SUPPORTED_HARDWARE_LEVEL",
                    characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: JSONObject.NULL)
                .put("STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES", namedModes(faceModes, faceModeNames))
                .put("STATISTICS_INFO_MAX_FACE_COUNT",
                    characteristics.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: JSONObject.NULL)
                .put("CONTROL_AVAILABLE_SCENE_MODES", namedModes(sceneModes, sceneModeNames))
                .put("CONTROL_MAX_REGIONS_AE", characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: JSONObject.NULL)
                .put("CONTROL_MAX_REGIONS_AF", characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: JSONObject.NULL)
                .put("CONTROL_AE_AVAILABLE_MODES", intArray(characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)))
                .put("REQUEST_AVAILABLE_CAPABILITIES", intArray(capabilities))
                .put("physicalCameraIds", if (isLogical == true) {
                    JSONArray(characteristics.physicalCameraIds.sorted())
                } else {
                    JSONObject.NULL
                })
            Log.i(TAG, record.toString())

            // A missing scene-mode key leaves support unknown.
            val facePriority = JSONObject()
                .put("cameraId", cameraId)
                .put("CONTROL_SCENE_MODE_FACE_PRIORITY", CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY)
                .put("advertised", sceneModes?.contains(CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY) ?: JSONObject.NULL)
            Log.i(TAG, facePriority.toString())
        }
    }

    private fun namedModes(values: IntArray?, names: Map<Int, String>): Any =
        values?.let { modes ->
            JSONArray(modes.map { value ->
                JSONObject().put("value", value).put("name", names[value] ?: "UNKNOWN")
            })
        } ?: JSONObject.NULL

    private fun intArray(values: IntArray?): Any =
        values?.let { JSONArray(it.toList()) } ?: JSONObject.NULL

    companion object {
        private const val TAG = "FACE_CAPABILITY"

        private val faceModeNames = mapOf(
            CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF to "OFF",
            CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE to "SIMPLE",
            CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL to "FULL",
        )

        private val sceneModeNames = mapOf(
            CameraMetadata.CONTROL_SCENE_MODE_DISABLED to "DISABLED",
            CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY to "FACE_PRIORITY",
            CameraMetadata.CONTROL_SCENE_MODE_ACTION to "ACTION",
            CameraMetadata.CONTROL_SCENE_MODE_PORTRAIT to "PORTRAIT",
            CameraMetadata.CONTROL_SCENE_MODE_LANDSCAPE to "LANDSCAPE",
            CameraMetadata.CONTROL_SCENE_MODE_NIGHT to "NIGHT",
            CameraMetadata.CONTROL_SCENE_MODE_NIGHT_PORTRAIT to "NIGHT_PORTRAIT",
            CameraMetadata.CONTROL_SCENE_MODE_THEATRE to "THEATRE",
            CameraMetadata.CONTROL_SCENE_MODE_BEACH to "BEACH",
            CameraMetadata.CONTROL_SCENE_MODE_SNOW to "SNOW",
            CameraMetadata.CONTROL_SCENE_MODE_SUNSET to "SUNSET",
            CameraMetadata.CONTROL_SCENE_MODE_STEADYPHOTO to "STEADYPHOTO",
            CameraMetadata.CONTROL_SCENE_MODE_FIREWORKS to "FIREWORKS",
            CameraMetadata.CONTROL_SCENE_MODE_SPORTS to "SPORTS",
            CameraMetadata.CONTROL_SCENE_MODE_PARTY to "PARTY",
            CameraMetadata.CONTROL_SCENE_MODE_CANDLELIGHT to "CANDLELIGHT",
            CameraMetadata.CONTROL_SCENE_MODE_BARCODE to "BARCODE",
            CameraMetadata.CONTROL_SCENE_MODE_HIGH_SPEED_VIDEO to "HIGH_SPEED_VIDEO",
            CameraMetadata.CONTROL_SCENE_MODE_HDR to "HDR",
        )
    }
}
