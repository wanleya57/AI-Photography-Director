package com.dafeiyu.photodirector.mode

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import com.dafeiyu.photodirector.ar.ArAvailability
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 能力驱动的模式路由（A03；按复审 F05/F12 改为证据驱动）。
 *
 * 决策不再按机型硬编码，而是读 `files/capability/verification.json`：
 * 只有 fingerprint + camera_id + 本次 run 的证据一致时，才把 SHARED_AR_NO_DEPTH 标为已验证；
 * 否则降级为 AR_EXCLUSIVE_HANDOFF（真正独占回退）或 CAMERA2_ONLY。
 */
object ModeRouter {

    data class Verification(
        val fingerprint: String,
        val cameraId: String,
        val runId: String,
        val sharedCameraVerified: Boolean,
        val evidence: String
    )

    fun decide(context: Context): ModeDecision {
        val availability = runCatching {
            ArAvailability.describe(context)
        }.getOrDefault("UNKNOWN_ERROR")

        val model = Build.MODEL ?: ""
        val fingerprint = Build.FINGERPRINT ?: ""
        val sdk = Build.VERSION.SDK_INT
        val cameraId = backCameraIdOrNull(context) ?: ""
        val timestampSource = timestampSource(context, cameraId)

        val availabilityEnum = runCatching {
            com.google.ar.core.ArCoreApk.getInstance().checkAvailability(context).name
        }.getOrDefault(availability)

        val arInstalled = availabilityEnum == "SUPPORTED_INSTALLED"
        val verification = readVerification(context)
        val verified = arInstalled && verification != null &&
            verification.sharedCameraVerified &&
            verification.fingerprint == fingerprint &&
            verification.cameraId == cameraId

        val mode = when {
            verified -> CaptureMode.SHARED_AR_NO_DEPTH
            arInstalled -> CaptureMode.AR_EXCLUSIVE_HANDOFF
            else -> CaptureMode.CAMERA2_ONLY
        }

        val reasons = mutableListOf<String>()
        reasons += "ARCore availability = $availabilityEnum"
        reasons += if (verification == null) {
            "没有 verification.json：SharedCamera 未被证据验证"
        } else {
            "verification: run=${verification.runId} fpMatch=${verification.fingerprint == fingerprint} " +
                "cameraMatch=${verification.cameraId == cameraId} shared=${verification.sharedCameraVerified}"
        }
        if (!arInstalled) reasons += "ARCore 不可用：关闭空间能力"
        if (mode == CaptureMode.AR_EXCLUSIVE_HANDOFF) {
            reasons += "独占回退（AR_HANDOFF）：普通 ARCore Session → 释放确认 → Camera2 → 恢复；需真机 trace 验证"
        }
        if (mode != CaptureMode.CAMERA2_ONLY) reasons += "DepthMode = DISABLED（P0 固定）"

        val fallback = when (mode) {
            CaptureMode.SHARED_AR_NO_DEPTH -> "AR handoff → CAMERA2_ONLY"
            CaptureMode.AR_EXCLUSIVE_HANDOFF -> "CAMERA2_ONLY"
            CaptureMode.CAMERA2_ONLY -> "无（基础模式）"
        }

        val row = linkedMapOf(
            "date" to utcNow(),
            "manufacturer" to (Build.MANUFACTURER ?: ""),
            "model" to model,
            "fingerprint" to fingerprint,
            "android_sdk" to sdk.toString(),
            "arcore_availability" to availabilityEnum,
            "camera_id" to cameraId,
            "timestamp_source" to timestampSource,
            "shared_camera_verified" to if (verified) "true" else "false",
            "verification_run_id" to (verification?.runId ?: ""),
            "chosen_mode" to mode.wire,
            "fallback" to fallback,
            "evidence" to (verification?.evidence ?: "NONE")
        )

        return ModeDecision(mode, reasons, row)
    }

    fun readVerification(context: Context): Verification? {
        val file = File(File(context.filesDir, "capability"), "verification.json")
        if (!file.exists()) return null
        return runCatching {
            val json = JSONObject(file.readText())
            Verification(
                fingerprint = json.optString("fingerprint", ""),
                cameraId = json.optString("camera_id", ""),
                runId = json.optString("verification_run_id", ""),
                sharedCameraVerified = json.optBoolean("shared_camera_verified", false),
                evidence = json.optString("evidence", "")
            )
        }.getOrNull()
    }

    /** 生成 `13` 号要求的 mode_matrix.csv（单行；后续可扩展为多机型）。 */
    fun buildModeMatrixCsv(decisions: List<ModeDecision>): String {
        val header = listOf(
            "date", "manufacturer", "model", "fingerprint", "android_sdk",
            "arcore_availability", "camera_id", "timestamp_source",
            "shared_camera_verified", "verification_run_id",
            "chosen_mode", "fallback", "evidence"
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

    /** 没有可用后摄返回 null，优先选择 BACKWARD_COMPATIBLE 且支持 JPEG 的后摄，避开纯景深/红外副摄。 */
    fun backCameraIdOrNull(context: Context): String? {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        return try {
            var fallback: String? = null
            for (id in manager.cameraIdList) {
                val ch = manager.getCameraCharacteristics(id)
                if (ch.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val hasJpeg = map?.getOutputSizes(android.graphics.ImageFormat.JPEG)?.isNotEmpty() == true
                if (!hasJpeg) continue
                val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                val backward = caps?.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE
                ) ?: true
                if (backward) return id
                if (fallback == null) fallback = id
            }
            fallback
        } catch (e: Exception) {
            null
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
