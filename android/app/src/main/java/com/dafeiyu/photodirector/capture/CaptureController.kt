package com.dafeiyu.photodirector.capture

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A01 的最小相机 actor：
 * - 单线程 HandlerThread 持有 CameraDevice / CameraCaptureSession，禁止其它线程直接调用相机；
 * - 预览 + JPEG ImageReader 一个 session；
 * - 每次拍照一个唯一 capture_id，回调按 tag 关联，落盘在 StillWriter 单线程完成。
 *
 * 注意：本类目前只实现 CAMERA2_ONLY 主路径；SharedCamera / handoff 在 A02/A03 接入。
 */
class CaptureController(
    private val context: Context,
    private val cameraId: String,
    private val previewSurface: Surface,
    private val listener: Listener
) {

    interface Listener {
        fun onStatus(text: String)
        fun onPreviewReady()
        fun onCaptureSaved(record: StillRecord)
        fun onCaptureFailed(captureId: String, code: String, message: String)
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraThread = HandlerThread("camera-actor").apply { start() }
    private val handler = Handler(cameraThread.looper)
    private val writer = StillWriter(context)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var characteristics: CameraCharacteristics? = null

    private var jpegSize: Size = Size(1920, 1080)
    private var sensorOrientation = 0
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK

    private val matcher = StillCaptureMatcher(NEXT_EPOCH.incrementAndGet())
    private var inflight: PendingCapture? = null
    private val isClosed = AtomicBoolean(false)

    fun start() {
        if (isClosed.get()) return
        handler.post { openCamera() }
    }

    fun captureStill() {
        handler.post { doCapture() }
    }

    /**
     * 立即释放硬件资源（可在 UI 线程调用）。
     * CameraDevice/Session/Reader 的 close 都是线程安全的；字段置空后，仍排队的 handler 任务会因空检查退出。
     */
    fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        handler.post {
            inflight?.let { finishUnknown(it.captureId, "CAMERA_CLOSED") }
            runCatching { session?.stopRepeating() }
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            session = null
            device = null
            reader = null
            cameraThread.quitSafely()
        }
    }

    // ---------------------------------------------------------------- open

    private fun openCamera() {
        if (isClosed.get()) return
        try {
            val ch = manager.getCameraCharacteristics(cameraId)
            characteristics = ch
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            lensFacing = ch.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK
            jpegSize = pickJpegSize(ch)

            reader = ImageReader.newInstance(
                jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2
            ).apply {
                setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
            }

            listener.onStatus("打开相机 $cameraId，JPEG ${jpegSize.width}x${jpegSize.height}")
            manager.openCamera(cameraId, deviceCallback, handler)
        } catch (e: CameraAccessException) {
            fail("CAMERA_ERROR", "openCamera: ${e.message}")
        } catch (e: SecurityException) {
            fail("UNAUTHORIZED", "openCamera: ${e.message}")
        } catch (e: IllegalArgumentException) {
            fail("CAPABILITY_UNAVAILABLE", "openCamera: ${e.message}")
        } catch (e: Exception) {
            fail("CAMERA_ERROR", "openCamera: ${e.message}")
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (isClosed.get()) {
                camera.close()
                return
            }
            device = camera
            createSession()
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            if (device === camera) device = null
            fail("CAMERA_ERROR", "camera disconnected")
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            if (device === camera) device = null
            fail("CAMERA_ERROR", "camera onError=$error")
        }
    }

    private fun createSession() {
        val camera = device ?: return
        val jpegReader = reader ?: return
        try {
            val outputs = listOf(previewSurface, jpegReader.surface)
            camera.createCaptureSession(outputs, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (isClosed.get()) {
                        s.close()
                        return
                    }
                    session = s
                    try {
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurface)
                        }
                        s.setRepeatingRequest(req.build(), null, handler)
                        listener.onStatus("预览就绪（CAMERA2_ONLY）")
                        listener.onPreviewReady()
                    } catch (e: Exception) {
                        fail("CAMERA_ERROR", "startPreview: ${e.message}")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    fail("CAPABILITY_UNAVAILABLE", "createCaptureSession 配置失败")
                }
            }, handler)
        } catch (e: CameraAccessException) {
            fail("CAMERA_ERROR", "createSession: ${e.message}")
        } catch (e: IllegalArgumentException) {
            fail("CAPABILITY_UNAVAILABLE", "surface 组合不被支持: ${e.message}")
        } catch (e: Exception) {
            fail("CAMERA_ERROR", "createSession: ${e.message}")
        }
    }

    // -------------------------------------------------------------- capture

    private fun doCapture() {
        val s = session
        val camera = device
        val jpegReader = reader
        if (isClosed.get() || s == null || camera == null || jpegReader == null) {
            listener.onCaptureFailed("-", "BACKPRESSURE", "相机尚未就绪")
            return
        }
        if (matcher.inFlight()) {
            listener.onCaptureFailed("-", "BACKPRESSURE", "在途拍摄已满，稍后再试")
            return
        }

        val pending = PendingCapture(
            captureId = UUID.randomUUID().toString(),
            cameraId = cameraId,
            width = jpegReader.width,
            height = jpegReader.height,
            jpegOrientation = computeJpegOrientation(),
            captureMode = "CAMERA2_ONLY"
        )
        check(matcher.begin(pending.captureId, pending.requestedAtNs))
        inflight = pending

        try {
            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(jpegReader.surface)
                set(CaptureRequest.JPEG_ORIENTATION, pending.jpegOrientation)
                set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                setTag(pending.captureId)
            }
            s.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val id = request.tag as? String ?: return
                    val p = inflight ?: return
                    if (p.captureId != id || isClosed.get()) return
                    p.sensorTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
                    p.exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                    p.iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                    if (matcher.onResult(id, result.get(CaptureResult.SENSOR_TIMESTAMP))) finishMatched()
                }

                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    val id = request.tag as? String ?: return
                    finishUnknown(id, "CAPTURE_FAILED")
                }
            }, handler)

            listener.onStatus("已提交 capture ${pending.captureId.take(8)}")
            handler.postDelayed({ finishUnknown(pending.captureId, "CAPTURE_TIMEOUT") }, 2500L)
        } catch (e: Exception) {
            finishUnknown(pending.captureId, "CAPTURE_EXCEPTION")
        }
    }

    private fun onImageAvailable(r: ImageReader) {
        val image = try { r.acquireNextImage() } catch (_: IllegalStateException) { null } ?: return
        image.use {
            if (r !== reader || isClosed.get() || !matcher.inFlight()) return
            val buffer = it.planes[0].buffer
            val data = ByteArray(buffer.remaining())
            buffer.get(data)
            if (matcher.onImage(it.timestamp, data)) finishMatched()
        }
    }

    private fun finishMatched() {
        val result = matcher.pollComplete() ?: return
        val p = checkNotNull(inflight)
        check(result.captureId == p.captureId)
        inflight = null
        writer.save(p, checkNotNull(result.bytes)) { record ->
            if (record == null) listener.onCaptureFailed(p.captureId, "PERSIST_FAILED", "落盘失败")
            else listener.onCaptureSaved(record)
        }
    }

    private fun finishUnknown(id: String, reason: String) {
        if (matcher.forceUnknown(id, reason) == null) return
        inflight = null
        listener.onCaptureFailed(id, "UNKNOWN_OUTCOME", reason)
    }

    private companion object {
        val NEXT_EPOCH = java.util.concurrent.atomic.AtomicLong()
    }

    // --------------------------------------------------------------- utils

    private fun pickJpegSize(ch: CameraCharacteristics): Size {
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.JPEG)
        if (sizes.isNullOrEmpty()) return Size(1920, 1080)
        val capped = sizes.filter { it.width.toLong() * it.height <= 12_000_000L }
        val pool = if (capped.isNotEmpty()) capped else sizes.toList()
        return pool.maxByOrNull { it.width.toLong() * it.height } ?: Size(1920, 1080)
    }

    private fun computeJpegOrientation(): Int {
        val rotation = displayRotationDegrees()
        return if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation + rotation) % 360
        } else {
            (sensorOrientation - rotation + 360) % 360
        }
    }

    @Suppress("DEPRECATION")
    private fun displayRotationDegrees(): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return when (wm.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun fail(code: String, message: String) {
        listener.onStatus("$code: $message")
        listener.onCaptureFailed("-", code, message)
    }
}
