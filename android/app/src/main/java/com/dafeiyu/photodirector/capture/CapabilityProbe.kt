package com.dafeiyu.photodirector.capture

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 设备能力探测，输出字段对齐 11 号 CapabilityProfile 的本地子集。
 * 只描述"支持"，不宣称"已验证"：verified_modes 由白名单 PoC 回填。
 */
object CapabilityProbe {

    data class Result(
        val json: JSONObject,
        val file: File,
        val preferredCameraId: String?
    )

    fun probe(context: Context): Result {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val root = JSONObject()
        val cameras = JSONArray()
        var preferred: String? = null

        for (id in manager.cameraIdList) {
            val ch = manager.getCameraCharacteristics(id)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val facing = ch.get(CameraCharacteristics.LENS_FACING)
            val size = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val active = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val level = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            val tsSource = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)

            val cam = JSONObject()
                .put("camera_id", id)
                .put("lens_facing", when (facing) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                    CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                    else -> "EXTERNAL"
                })
                .put("hardware_level", hardwareLevelName(level))
                .put("sensor_orientation", ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
                .put("timestamp_source", if (tsSource == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME)
                    "REALTIME" else "UNKNOWN")
                .put("flash_available", ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false)
                .put("physical_size_mm", size?.let { JSONObject().put("w", it.width).put("h", it.height) })
                .put("active_array", active?.let {
                    JSONObject().put("left", it.left).put("top", it.top)
                        .put("right", it.right).put("bottom", it.bottom)
                })
                .put("focal_lengths_mm", JSONArray(focal?.toList() ?: emptyList<Float>()))
                .put("jpeg_sizes", stringSizes(map?.getOutputSizes(ImageFormat.JPEG)))
                .put("yuv_sizes", stringSizes(map?.getOutputSizes(ImageFormat.YUV_420_888)))
                .put("verified_modes", JSONArray())

            cameras.put(cam)
            if (preferred == null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                preferred = id
            }
        }

        root.put("schema_version", 2)
        root.put("device_session_id", "w1-probe-" + System.currentTimeMillis())
        root.put("manufacturer", Build.MANUFACTURER)
        root.put("model", Build.MODEL)
        root.put("build_fingerprint", Build.FINGERPRINT)
        root.put("android_sdk", Build.VERSION.SDK_INT)
        root.put("arcore_probe", "NOT_IMPLEMENTED_W1")
        root.put("depth_enabled", false)
        root.put("camera_permission", "GRANTED")
        root.put("supported_modes", JSONArray(listOf("CAMERA2_ONLY")))
        root.put("cameras", cameras)
        root.put("probed_at_utc", utcNow())

        val dir = File(context.filesDir, "capability").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "capability-$stamp.json")
        file.writeText(root.toString(2))
        File(dir, "latest.json").writeText(root.toString(2))

        return Result(root, file, preferred)
    }

    private fun hardwareLevelName(level: Int?): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "UNKNOWN"
    }

    private fun stringSizes(sizes: Array<android.util.Size>?): JSONArray {
        val arr = JSONArray()
        sizes?.forEach { arr.put("${it.width}x${it.height}") }
        return arr
    }

    private fun utcNow(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(Date())
}
