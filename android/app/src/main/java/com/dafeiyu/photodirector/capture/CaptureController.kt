package com.dafeiyu.photodirector.capture

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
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
import java.util.LinkedHashMap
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

    private val inflight = LinkedHashMap<String, PendingCapture>()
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
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        session = null
        device = null
        reader = null
        inflight.clear()
        cameraThread.quitSafely()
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
        if (s == null || camera == null || jpegReader == null) {
            listener.onCaptureFailed("-", "BACKPRESSURE", "相机尚未就绪")
            return
        }
        if (inflight.size >= 2) {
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
        inflight[pending.captureId] = pending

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
                    val p = inflight[id] ?: return
                    p.sensorTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
                    p.exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                    p.iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                    p.resultDone = true
                    maybeFinish(p)
                }
            }, handler)

            listener.onStatus("已提交 capture ${pending.captureId.take(8)}")
            handler.postDelayed({ onResultTimeout(pending.captureId) }, 2500L)
        } catch (e: CameraAccessException) {
            inflight.remove(pending.captureId)
            listener.onCaptureFailed(pending.captureId, "CAMERA_ERROR", e.message ?: "capture failed")
        } catch (e: Exception) {
            inflight.remove(pending.captureId)
            listener.onCaptureFailed(pending.captureId, "CAMERA_ERROR", e.message ?: "capture failed")
        }
    }

    private fun onImageAvailable(r: ImageReader) {
        val image = try {
            r.acquireNextImage()
        } catch (t: Throwable) {
            null
        } ?: return

        val pending = inflight.values.firstOrNull { it.bytes == null }
        if (pending == null) {
            image.close()
            return
        }
        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } catch (t: Throwable) {
            image.close()
            inflight.remove(pending.captureId)
            listener.onCaptureFailed(pending.captureId, "CAMERA_ERROR", "读取 JPEG 字节失败")
            return
        }
        image.close()
        pending.bytes = bytes
        maybeFinish(pending)
    }

    private fun maybeFinish(p: PendingCapture) {
        val b = p.bytes
        if (b == null || !p.resultDone) return
        inflight.remove(p.captureId)
        writer.save(p, b) { record ->
            if (record == null) {
                listener.onCaptureFailed(p.captureId, "CAMERA_ERROR", "落盘失败")
            } else {
                listener.onCaptureSaved(record)
            }
        }
    }

    private fun onResultTimeout(captureId: String) {
        val p = inflight[captureId] ?: return
        if (p.bytes != null) {
            // 有图无元数据：保存但显式标记时间戳未知（不伪造 0 的含义由字段本身承担）
            if (!p.resultDone) {
                p.resultDone = true
                maybeFinish(p)
            }
            return
        }
        inflight.remove(captureId)
        listener.onCaptureFailed(captureId, "UNKNOWN_OUTCOME", "2.5s 内未收到 JPEG，不自动重拍")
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
