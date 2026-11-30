package com.dafeiyu.photodirector.mode

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import com.dafeiyu.photodirector.capture.PendingCapture
import com.dafeiyu.photodirector.capture.StillRecord
import com.dafeiyu.photodirector.capture.StillWriter
import java.util.UUID

/**
 * A03 handoff / Camera2-only 的一次性 still：
 * 不建预览 surface，只开 JPEG ImageReader，拍完即关相机。
 *
 * 典型用法：AR 引导结束 → 释放 ARCore（另一个控制器 stop）→ 调本类拍一张 → 再恢复 AR。
 * 这样不依赖 SharedCamera 的高分辨率 JPEG 组合，是最稳的 fallback。
 */
class HeadlessStillCapture(
    private val context: Context,
    private val cameraId: String,
    private val captureMode: String,
    private val listener: Listener
) {

    interface Listener {
        fun onStatus(text: String)
        fun onSaved(record: StillRecord)
        fun onError(code: String, message: String)
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("headless-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val writer = StillWriter(context)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var pending: PendingCapture? = null
    private var sensorOrientation = 0
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var finished = false

    fun capture() {
        handler.post { open() }
    }

    private fun open() {
        try {
            val ch = manager.getCameraCharacteristics(cameraId)
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            lensFacing = ch.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK
            val size = pickJpegSize(ch)
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ r -> onImage(r) }, handler)
            }
            listener.onStatus("headless 打开相机 $cameraId ${size.width}x${size.height}")
            manager.openCamera(cameraId, deviceCallback, handler)
        } catch (e: Exception) {
            fail("CAMERA_ERROR", e.message ?: e.javaClass.simpleName)
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            device = camera
            val r = reader ?: return fail("CAMERA_ERROR", "reader null")
            try {
                camera.createCaptureSession(listOf(r.surface), sessionCallback, handler)
            } catch (e: Exception) {
                fail("CAMERA_ERROR", e.message ?: e.javaClass.simpleName)
            }
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            if (device === camera) device = null
            fail("CAMERA_ERROR", "disconnected")
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            if (device === camera) device = null
            fail("CAMERA_ERROR", "onError=$error")
        }
    }

    private val sessionCallback = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(s: CameraCaptureSession) {
            session = s
            val camera = device ?: return fail("CAMERA_ERROR", "device null")
            val r = reader ?: return fail("CAMERA_ERROR", "reader null")
            val p = PendingCapture(
                captureId = UUID.randomUUID().toString(),
                cameraId = cameraId,
                width = r.width,
                height = r.height,
                jpegOrientation = computeJpegOrientation(),
                captureMode = captureMode
            )
            pending = p
            try {
                val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(r.surface)
                    set(CaptureRequest.JPEG_ORIENTATION, p.jpegOrientation)
                    set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                    setTag(p.captureId)
                }
                s.capture(req.build(), metadataCallback, handler)
                handler.postDelayed({ timeout(p.captureId) }, 5000L)
            } catch (e: Exception) {
                fail("CAMERA_ERROR", e.message ?: e.javaClass.simpleName)
            }
        }

        override fun onConfigureFailed(s: CameraCaptureSession) {
            fail("CAPABILITY_UNAVAILABLE", "createCaptureSession 配置失败")
        }
    }

    private val metadataCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val p = pending ?: return
            if (request.tag != p.captureId) return
            p.sensorTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
            p.exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            p.iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            p.resultDone = true
            maybeFinish()
        }
    }

    private fun onImage(reader: ImageReader) {
        val image = try {
            reader.acquireNextImage()
        } catch (t: Throwable) {
            null
        } ?: return
        val p = pending
        if (p == null || p.bytes != null) {
            image.close()
            return
        }
        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } catch (t: Throwable) {
            image.close()
            fail("CAMERA_ERROR", "读取 JPEG 失败")
            return
        }
        image.close()
        p.bytes = bytes
        maybeFinish()
    }

    private fun maybeFinish() {
        val p = pending ?: return
        val b = p.bytes ?: return
        if (!p.resultDone || finished) return
        finished = true
        writer.save(p, b) { record ->
            if (record == null) {
                listener.onError("PERSIST_FAILED", "落盘失败")
            } else {
                listener.onSaved(record)
            }
            closeQuietly()
        }
    }

    private fun timeout(captureId: String) {
        if (finished) return
        fail("UNKNOWN_OUTCOME", "5s 内未完成 $captureId，不自动重拍")
    }

    private fun fail(code: String, message: String) {
        if (finished) return
        finished = true
        listener.onError(code, message)
        closeQuietly()
    }

    private fun closeQuietly() {
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        session = null
        device = null
        reader = null
        thread.quitSafely()
    }

    private fun pickJpegSize(ch: CameraCharacteristics): Size {
        val sizes = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
        if (sizes.isNullOrEmpty()) return Size(1920, 1080)
        val capped = sizes.filter { it.width.toLong() * it.height <= 12_000_000L }
        return (if (capped.isNotEmpty()) capped else sizes.toList())
            .maxByOrNull { it.width.toLong() * it.height } ?: Size(1920, 1080)
    }

    private fun computeJpegOrientation(): Int {
        val rotation = physicalDisplayRotationDegrees()
        return if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation + rotation) % 360
        } else {
            (sensorOrientation - rotation + 360) % 360
        }
    }

    @Suppress("DEPRECATION")
    private fun physicalDisplayRotationDegrees(): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return when (wm.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }
}
