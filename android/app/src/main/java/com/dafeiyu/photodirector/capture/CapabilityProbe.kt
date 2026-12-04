package com.dafeiyu.photodirector.capture

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import com.dafeiyu.photodirector.ar.ArAvailability
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 设备能力探测（对应复审 F12）。
 *
 * 只描述“支持”，不宣称“已验证”：
 * - camera_permission 走实时 checkSelfPermission，不写死 GRANTED；
 * - arcore 记录服务版本与 availability；
 * - verified_modes 只来自 verification.json 的真实 run 证据；
 * - 没有后摄时 preferredCameraId 返回 null，调用方必须显式失败，不能用 "0" 顶替。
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
        var fallbackBack: String? = null

        for (id in manager.cameraIdList) {
            val ch = manager.getCameraCharacteristics(id)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val facing = ch.get(CameraCharacteristics.LENS_FACING)
            val size = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val active = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val level = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            val tsSource = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
            val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            val backwardCompatible = caps?.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE
            ) ?: true
            val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)
            val hasJpeg = jpegSizes != null && jpegSizes.isNotEmpty()

            val cam = JSONObject()
                .put("camera_id", id)
                .put("lens_facing", when (facing) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                    CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                    else -> "EXTERNAL"
                })
                .put("hardware_level", hardwareLevelName(level))
                .put("backward_compatible", backwardCompatible)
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
                .put("jpeg_sizes", stringSizes(jpegSizes))
                .put("yuv_sizes", stringSizes(map?.getOutputSizes(ImageFormat.YUV_420_888)))
                .put("preview_sizes", stringSizes(map?.getOutputSizes(android.view.SurfaceHolder::class.java)))

            cameras.put(cam)
            if (facing == CameraCharacteristics.LENS_FACING_BACK && hasJpeg) {
                if (preferred == null && backwardCompatible) {
                    preferred = id
                } else if (fallbackBack == null) {
                    fallbackBack = id
                }
            }
        }
        if (preferred == null) preferred = fallbackBack

        val verification = readVerification(context)
        val verifiedModes = JSONArray()
        if (verification != null &&
            verification.fingerprint == Build.FINGERPRINT &&
            verification.sharedCameraVerified
        ) {
            verifiedModes.put("SHARED_AR_NO_DEPTH")
        }

        root.put("schema_version", 3)
        root.put("device_session_id", "probe-" + System.currentTimeMillis())
        root.put("manufacturer", Build.MANUFACTURER)
        root.put("model", Build.MODEL)
        root.put("build_fingerprint", Build.FINGERPRINT)
        root.put("android_sdk", Build.VERSION.SDK_INT)
        root.put("arcore", arcoreInfo(context))
        root.put("app_version", appVersion(context))
        root.put("depth_enabled", false)
        root.put("camera_permission", permissionState(context))
        root.put("supported_modes", JSONArray(supportedModes(context)))
        root.put("verified_modes", verifiedModes)
        root.put("preferred_camera_id", preferred ?: JSONObject.NULL)
        root.put("cameras", cameras)
        root.put("probed_at_utc", utcNow())

        val dir = File(context.filesDir, "capability").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "capability-$stamp.json")
        file.writeText(root.toString(2))
        File(dir, "latest.json").writeText(root.toString(2))

        return Result(root, file, preferred)
    }

    /** 写入一次真机验证结论，供 ModeRouter 证据驱动地选择 SharedAR。 */
    fun writeVerification(
        context: Context,
        cameraId: String,
        runId: String,
        sharedCameraVerified: Boolean,
        evidence: String
    ): File {
        val dir = File(context.filesDir, "capability").apply { mkdirs() }
        val json = JSONObject()
            .put("fingerprint", Build.FINGERPRINT)
            .put("camera_id", cameraId)
            .put("verification_run_id", runId)
            .put("shared_camera_verified", sharedCameraVerified)
            .put("evidence", evidence)
            .put("verified_at_utc", utcNow())
        val file = File(dir, "verification.json")
        file.writeText(json.toString(2))
        return file
    }

    private fun readVerification(context: Context): ModeRouterVerification? {
        val file = File(File(context.filesDir, "capability"), "verification.json")
        if (!file.exists()) return null
        return runCatching {
            val json = JSONObject(file.readText())
            ModeRouterVerification(
                fingerprint = json.optString("fingerprint", ""),
                sharedCameraVerified = json.optBoolean("shared_camera_verified", false)
            )
        }.getOrNull()
    }

    private data class ModeRouterVerification(
        val fingerprint: String,
        val sharedCameraVerified: Boolean
    )

    private fun supportedModes(context: Context): List<String> {
        val modes = mutableListOf("CAMERA2_ONLY")
        val availability = runCatching {
            com.google.ar.core.ArCoreApk.getInstance().checkAvailability(context).name
        }.getOrDefault("UNKNOWN")
        if (availability == "SUPPORTED_INSTALLED") {
            modes.add("SHARED_AR_NO_DEPTH")
            modes.add("AR_EXCLUSIVE_HANDOFF")
        }
        return modes
    }

    private fun arcoreInfo(context: Context): JSONObject {
        val obj = JSONObject()
        val availability = runCatching {
            com.google.ar.core.ArCoreApk.getInstance().checkAvailability(context).name
        }.getOrDefault("UNKNOWN")
        obj.put("availability", availability)
        val serviceVersion = runCatching {
            context.packageManager.getPackageInfo("com.google.ar.core", 0).versionName
        }.getOrNull()
        obj.put("service_version", serviceVersion ?: JSONObject.NULL)
        return obj
    }

    @Suppress("DEPRECATION")
    private fun appVersion(context: Context): JSONObject = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        JSONObject().put("version_name", info.versionName).put("version_code", info.versionCode)
    }.getOrDefault(JSONObject())

    private fun permissionState(context: Context): String =
        if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            "GRANTED"
        } else {
            "DENIED"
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
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
}
