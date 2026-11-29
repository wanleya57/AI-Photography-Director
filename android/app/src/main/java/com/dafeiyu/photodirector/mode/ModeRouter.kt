package com.dafeiyu.photodirector.mode

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import com.google.ar.core.ArCoreApk
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * A03：能力驱动的模式路由。
 *
 * 优先级（与 01/13 的 Beta 主线一致）：
 * 1. ARCore 可用 + 设备在 SharedCamera 白名单（真机 PoC-01 通过）→ SHARED_AR_NO_DEPTH
 * 2. ARCore 可用但未验证 SharedCamera → AR_EXCLUSIVE_HANDOFF
 * 3. 其他 → CAMERA2_ONLY
 *
 * 白名单目前以机型为键，只放已经在本机真机验证过的设备；正式版应改为
 * CapabilityProfile.verified_modes + 13 号 PoC 证据驱动，而不是硬编码。
 */
object ModeRouter {

    // 2026-11-28/29 realme GT7 真机验证：SharedCamera + 3840×2880 JPEG、50 张、旋转/遮挡/10 分钟长跑通过
    private val sharedArWhitelist = setOf("RMX6688")

    fun decide(context: Context): ModeDecision {
        val availability = runCatching {
            ArCoreApk.getInstance().checkAvailability(context).toString()
        }.getOrDefault("UNKNOWN_ERROR")

        val model = Build.MODEL ?: ""
        val fingerprint = Build.FINGERPRINT ?: ""
        val sdk = Build.VERSION.SDK_INT
        val cameraId = backCameraId(context)
        val timestampSource = timestampSource(context, cameraId)

        val arInstalled = availability == "SUPPORTED_INSTALLED"
        val whitelisted = sharedArWhitelist.contains(model)

        val mode = when {
            arInstalled && whitelisted -> CaptureMode.SHARED_AR_NO_DEPTH
            arInstalled -> CaptureMode.AR_EXCLUSIVE_HANDOFF
            else -> CaptureMode.CAMERA2_ONLY
        }

        val reasons = mutableListOf<String>()
        reasons += "ARCore availability = $availability"
        reasons += if (whitelisted) "机型 $model 在 SharedCamera 白名单" else "机型 $model 不在 SharedCamera 白名单"
        if (!arInstalled) reasons += "ARCore 不可用，关闭所有空间能力"
        if (mode != CaptureMode.CAMERA2_ONLY) reasons += "DepthMode = DISABLED（P0 固定）"

        val fallback = when (mode) {
            CaptureMode.SHARED_AR_NO_DEPTH -> "Camera2 handoff → CAMERA2_ONLY"
            CaptureMode.AR_EXCLUSIVE_HANDOFF -> "CAMERA2_ONLY"
            CaptureMode.CAMERA2_ONLY -> "无（基础模式）"
        }

        val row = linkedMapOf(
            "date" to utcNow(),
            "manufacturer" to (Build.MANUFACTURER ?: ""),
            "model" to model,
            "fingerprint" to fingerprint,
            "android_sdk" to sdk.toString(),
            "arcore_availability" to availability,
            "camera_id" to cameraId,
            "timestamp_source" to timestampSource,
            "shared_camera_verified" to if (whitelisted) "true" else "false",
            "chosen_mode" to mode.wire,
            "fallback" to fallback,
            "evidence" to "out/a02_runtime/ + out/a02_ar_smoke50/ + out/a02_physical/ + out/a02_longrun/"
        )

        return ModeDecision(mode, reasons, row)
    }

    /** 生成 `13` 号要求的 mode_matrix.csv（单行；后续可扩展为多机型）。 */
    fun buildModeMatrixCsv(decisions: List<ModeDecision>): String {
        val header = listOf(
            "date", "manufacturer", "model", "fingerprint", "android_sdk",
            "arcore_availability", "camera_id", "timestamp_source",
            "shared_camera_verified", "chosen_mode", "fallback", "evidence"
        )
        val sb = StringBuilder()
        sb.append(header.joinToString(",")).append('\n')
        for (d in decisions) {
            sb.append(header.joinToString(",") { escape(d.matrixRow[it] ?: "") }).append('\n')
        }
        return sb.toString()
    }

    fun writeModeMatrix(context: Context, decisions: List<ModeDecision>): File {
        val file = File(context.filesDir, "mode_matrix.csv")
        file.writeText(buildModeMatrixCsv(decisions))
        return file
    }

    fun capabilitySnapshot(context: Context): JSONObject {
        val d = decide(context)
        return JSONObject()
            .put("mode", d.mode.wire)
            .put("reasons", d.reasons.joinToString(" | "))
            .put("model", Build.MODEL)
            .put("sdk", Build.VERSION.SDK_INT)
    }

    private fun escape(v: String): String =
        if (v.contains(',') || v.contains('"')) "\"" + v.replace("\"", "\"\"") + "\"" else v

    fun backCameraId(context: Context): String {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        return try {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: "0"
        } catch (e: Exception) {
            "0"
        }
    }

    private fun timestampSource(context: Context, cameraId: String): String {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        return try {
            val ch = manager.getCameraCharacteristics(cameraId)
            if (ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            ) "REALTIME" else "UNKNOWN"
        } catch (e: Exception) {
            "UNKNOWN"
        }
    }

    private fun utcNow(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
}
