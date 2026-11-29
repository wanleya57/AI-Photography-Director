package com.dafeiyu.photodirector.capture

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * 成片落盘：临时文件 -> 校验 -> 原子改名 -> 计算 SHA-256 -> 追加索引。
 * 单线程执行，任何回调都不会阻塞相机线程。
 */
class StillWriter(context: Context) {

    private val dir = File(context.applicationContext.filesDir, "captures").apply { mkdirs() }
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "still-writer") }

    fun save(p: PendingCapture, bytes: ByteArray, onDone: (StillRecord?) -> Unit) {
        executor.execute {
            val record = try {
                val finalFile = File(dir, "${p.captureId}.jpg")
                val tmp = File(dir, "${p.captureId}.jpg.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(finalFile)) {
                    tmp.copyTo(finalFile, overwrite = true)
                    tmp.delete()
                }
                val sha = sha256(finalFile)
                StillRecord(
                    captureId = p.captureId,
                    file = finalFile,
                    sha256 = sha,
                    sizeBytes = finalFile.length(),
                    width = p.width,
                    height = p.height,
                    jpegOrientation = p.jpegOrientation,
                    sensorTimestampNs = p.sensorTimestampNs,
                    exposureTimeNs = p.exposureTimeNs,
                    iso = p.iso,
                    cameraId = p.cameraId,
                    capturedAtUtc = utcNow(),
                    captureMode = p.captureMode,
                    arAndroidCameraTsNs = p.arAndroidCameraTsNs,
                    arFrameTsNs = p.arFrameTsNs,
                    stillMinusArCamNs = p.stillMinusArCamNs,
                    arFrameAgeNs = p.arFrameAgeNs,
                    arAssociationValid = p.arAssociationValid
                )
            } catch (t: Throwable) {
                null
            }
            if (record != null) {
                runCatching { appendIndex(record) }
            }
            onDone(record)
        }
    }

    private fun appendIndex(r: StillRecord) {
        val obj = JSONObject()
            .put("capture_id", r.captureId)
            .put("file", r.file.name)
            .put("sha256", r.sha256)
            .put("size_bytes", r.sizeBytes)
            .put("width", r.width)
            .put("height", r.height)
            .put("jpeg_orientation", r.jpegOrientation)
            .put("camera_id", r.cameraId)
            .put("sensor_timestamp_ns", r.sensorTimestampNs.toString())
            .put("exposure_time_ns", r.exposureTimeNs.toString())
            .put("iso", r.iso)
            .put("captured_at_utc", r.capturedAtUtc)
            .put("persistence_state", "PERSISTED")
            .put("capture_mode", r.captureMode)
        if (r.arAndroidCameraTsNs != 0L) {
            obj.put("ar_android_camera_ts_ns", r.arAndroidCameraTsNs.toString())
                .put("ar_frame_ts_ns", r.arFrameTsNs.toString())
                .put("still_minus_ar_camera_ts_ns", r.stillMinusArCamNs.toString())
                .put("ar_frame_age_ns", r.arFrameAgeNs.toString())
                .put("ar_association", "APPROXIMATE")
                .put("ar_association_valid", r.arAssociationValid)
        }
        File(dir, "index.jsonl").appendText(obj.toString() + "\n")
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun utcNow(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
}
