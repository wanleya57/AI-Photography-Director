package com.dafeiyu.photodirector.capture

import android.content.Context
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 成片落盘（对应复审 F10/F11）。
 *
 * 与旧实现的差异：
 * 1) 有界：同时排队任务数和排队字节数都有上限，超限显式返回 false（背压），不无界堆积；
 * 2) 可验证：写盘后校验长度、SHA-256，并用 BitmapFactory 解码 bounds 得到真实像素尺寸；
 * 3) 不掩盖失败：rename 失败不再 copyTo 覆盖，索引写失败会显式落到 FILE_ONLY_INDEX_FAILED；
 * 4) 可关闭：close() 后拒绝新任务并等待执行器结束。
 *
 * 写盘与索引是两个资源，不宣称跨资源原子；索引失败时保留原图并写复核队列。
 */
class StillWriter(
    context: Context,
    private val maxQueuedTasks: Int = 4,
    private val maxQueuedBytes: Long = 64L * 1024 * 1024
) {

    interface Listener {
        fun onSaved(record: StillRecord)
        fun onFailed(captureId: String, code: String, message: String)
    }

    private val dir = File(context.applicationContext.filesDir, "captures").apply { mkdirs() }
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "still-writer") }
    private val queuedTasks = AtomicInteger(0)
    private val queuedBytes = AtomicLong(0L)
    private val closed = AtomicBoolean(false)

    fun pendingBytes(): Long = queuedBytes.get()

    fun pendingTasks(): Int = queuedTasks.get()

    /** 提交一次落盘；返回 false 表示背压/已关闭，调用方必须显式报 BACKPRESSURE。 */
    fun save(pending: PendingCapture, bytes: ByteArray, listener: Listener): Boolean {
        if (closed.get()) {
            listener.onFailed(pending.captureId, "WRITER_CLOSED", "落盘器已关闭")
            return false
        }
        if (queuedTasks.get() >= maxQueuedTasks || queuedBytes.get() + bytes.size > maxQueuedBytes) {
            listener.onFailed(
                pending.captureId,
                "BACKPRESSURE",
                "落盘队列已满（tasks=${queuedTasks.get()}, bytes=${queuedBytes.get()}）"
            )
            return false
        }
        queuedTasks.incrementAndGet()
        queuedBytes.addAndGet(bytes.size.toLong())
        try {
            executor.execute {
                try {
                    val record = persist(pending, bytes)
                    if (record == null) {
                        listener.onFailed(pending.captureId, "PERSIST_FAILED", "写盘/校验失败")
                    } else {
                        listener.onSaved(record)
                    }
                } finally {
                    queuedTasks.decrementAndGet()
                    queuedBytes.addAndGet(-bytes.size.toLong())
                }
            }
            return true
        } catch (e: RejectedExecutionException) {
            queuedTasks.decrementAndGet()
            queuedBytes.addAndGet(-bytes.size.toLong())
            listener.onFailed(pending.captureId, "WRITER_CLOSED", "落盘器已关闭")
            return false
        }
    }

    fun close() {
        closed.set(true)
        executor.shutdown()
    }

    // ------------------------------------------------------------------ core

    private fun persist(p: PendingCapture, bytes: ByteArray): StillRecord? {
        val finalFile = File(dir, "${p.captureId}.jpg")
        val tmp = File(dir, "${p.captureId}.jpg.tmp")
        try {
            if (finalFile.exists()) {
                // 重复 capture_id：不覆盖既有原图
                return null
            }
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (tmp.length() != bytes.size.toLong()) {
                tmp.delete()
                return null
            }
            if (!tmp.renameTo(finalFile)) {
                // 同目录 rename 失败：保持失败，不 copyTo 覆盖出半成品
                tmp.delete()
                return null
            }
            val sha = sha256(finalFile)
            val actual = decodeBounds(finalFile)
            if (actual == null || actual[0] <= 0 || actual[1] <= 0) {
                // 不可解码的文件不能算正式原图
                finalFile.delete()
                return null
            }
            var record = StillRecord(
                captureId = p.captureId,
                file = finalFile,
                sha256 = sha,
                sizeBytes = finalFile.length(),
                width = p.width,
                height = p.height,
                actualWidth = actual[0],
                actualHeight = actual[1],
                jpegOrientation = p.jpegOrientation,
                sensorTimestampNs = p.sensorTimestampNs,
                imageTimestampNs = p.imageTimestampNs,
                matchMethod = p.matchMethod,
                matchDeltaNs = p.matchDeltaNs,
                matchValid = p.matchValid,
                matchReason = p.matchReason,
                exposureTimeNs = p.exposureTimeNs,
                iso = p.iso,
                aeState = p.aeState,
                afState = p.afState,
                cameraId = p.cameraId,
                capturedAtUtc = utcNow(),
                captureMode = p.captureMode,
                sessionEpoch = p.sessionEpoch,
                persistenceState = if (p.matchValid) "PERSISTED" else "UNKNOWN_OUTCOME",
                indexState = "APPENDED",
                arAndroidCameraTsNs = p.arAndroidCameraTsNs,
                arFrameTsNs = p.arFrameTsNs,
                stillMinusArCamNs = p.stillMinusArCamNs,
                arFrameAgeNs = p.arFrameAgeNs,
                arAssociationValid = p.arAssociationValid,
                arAssociationReason = p.arAssociationReason,
                arTrackingState = p.arTrackingState
            )
            val indexed = appendIndex(record)
            if (!indexed) {
                record = record.copy(
                    indexState = "FAILED",
                    persistenceState = "FILE_ONLY_INDEX_FAILED"
                )
                runCatching {
                    File(dir, "index_failed.jsonl")
                        .appendText(indexJson(record).toString() + "\n")
                }
            }
            return record
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            return null
        }
    }

    private fun appendIndex(r: StillRecord): Boolean = synchronized(INDEX_LOCK) {
        return try {
            File(dir, "index.jsonl").appendText(indexJson(r).toString() + "\n")
            true
        } catch (t: Throwable) {
            false
        }
    }

    private fun indexJson(r: StillRecord): JSONObject {
        val obj = JSONObject()
            .put("capture_id", r.captureId)
            .put("file", r.file.name)
            .put("sha256", r.sha256)
            .put("size_bytes", r.sizeBytes)
            .put("width", r.width)
            .put("height", r.height)
            .put("actual_width", r.actualWidth)
            .put("actual_height", r.actualHeight)
            .put("jpeg_orientation", r.jpegOrientation)
            .put("camera_id", r.cameraId)
            .put("capture_mode", r.captureMode)
            .put("camera_session_epoch", r.sessionEpoch)
            .put("match_method", r.matchMethod)
            .put("match_valid", r.matchValid)
            .put("persistence_state", r.persistenceState)
            .put("index_state", r.indexState)
            .put("captured_at_utc", r.capturedAtUtc)
        putNullableLong(obj, "sensor_timestamp_ns", r.sensorTimestampNs)
        putNullableLong(obj, "image_timestamp_ns", r.imageTimestampNs)
        putNullableLong(obj, "match_delta_ns", r.matchDeltaNs)
        putNullableLong(obj, "exposure_time_ns", r.exposureTimeNs)
        r.matchReason?.let { obj.put("match_reason", it) }
        r.iso?.let { obj.put("iso", it) }
        r.aeState?.let { obj.put("ae_state", it) }
        r.afState?.let { obj.put("af_state", it) }
        putNullableLong(obj, "ar_android_camera_ts_ns", r.arAndroidCameraTsNs)
        putNullableLong(obj, "ar_frame_ts_ns", r.arFrameTsNs)
        putNullableLong(obj, "still_minus_ar_camera_ts_ns", r.stillMinusArCamNs)
        putNullableLong(obj, "ar_frame_age_ns", r.arFrameAgeNs)
        if (r.arAndroidCameraTsNs != null) {
            obj.put("ar_association", "TIME_WINDOW")
            obj.put("ar_association_valid", r.arAssociationValid)
            r.arAssociationReason?.let { obj.put("ar_association_reason", it) }
        }
        r.arTrackingState?.let { obj.put("ar_tracking_state", it) }
        return obj
    }

    private fun putNullableLong(obj: JSONObject, key: String, value: Long?) {
        if (value != null) obj.put(key, value.toString())
    }

    private fun decodeBounds(file: File): IntArray? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        return intArrayOf(opts.outWidth, opts.outHeight)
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

    companion object {
        private val INDEX_LOCK = Any()
    }
}
