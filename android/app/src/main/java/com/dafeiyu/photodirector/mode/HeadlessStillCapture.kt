package com.dafeiyu.photodirector.mode

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import com.dafeiyu.photodirector.capture.GeometryMath
import com.dafeiyu.photodirector.capture.PendingCapture
import com.dafeiyu.photodirector.capture.StillCaptureMatcher
import com.dafeiyu.photodirector.capture.StillRecord
import com.dafeiyu.photodirector.capture.StillWriter
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 无预览的一次性 still（handoff / Camera2-only 共用；对应复审 F06/F07/F11/F13）。
 *
 * 变化：
 * - 增加一个小尺寸 YUV 流做 3A 预捕获，JPEG 只在正式快门时出一张；
 * - 图像与结果按 SENSOR_TIMESTAMP 严格匹配，超时一律 UNKNOWN；
 * - 关闭以 CameraDevice.onClosed 为准，回调 onFinished 后才允许上层重建 AR；
 * - 每个回调带 generation 守卫，晚到回调不影响新会话。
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
        /** 设备已确认关闭（onClosed）或从未打开；handoff 以此作为恢复 AR 的信号。 */
        fun onFinished()
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("headless-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val writer = StillWriter(context)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var analysisReader: ImageReader? = null
    private var pending: PendingCapture? = null
    private val matcher = StillCaptureMatcher(System.currentTimeMillis())
    private var sensorOrientation = 0
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var hasAf = false

    private val finished = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private var closeNotified = false
    private var precaptureRunning = false

    fun capture() {
        handler.post { open() }
    }

    private fun open() {
        try {
            val ch = manager.getCameraCharacteristics(cameraId)
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            lensFacing = ch.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK
            hasAf = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                ?.any { it != CaptureRequest.CONTROL_AF_MODE_OFF } == true

            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val jpegChoices = map?.getOutputSizes(ImageFormat.JPEG)
                ?.map { intArrayOf(it.width, it.height) } ?: emptyList()
            val chosen = GeometryMath.chooseJpegSize(jpegChoices)
            if (chosen == null) {
                fail("CAPABILITY_UNAVAILABLE", "设备没有可用的 JPEG 输出尺寸")
                return
            }
            val size = Size(chosen[0], chosen[1])
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ r -> onImage(r) }, handler)
            }
            val yuvChoices = map?.getOutputSizes(ImageFormat.YUV_420_888)
                ?.map { intArrayOf(it.width, it.height) } ?: emptyList()
            val yuvPick = GeometryMath.choosePreviewSize(yuvChoices, 4, 3, maxPixels = 700_000L)
            analysisReader = yuvPick?.let {
                ImageReader.newInstance(it[0], it[1], ImageFormat.YUV_420_888, 2).apply {
                    setOnImageAvailableListener({ r ->
                        runCatching { r.acquireLatestImage()?.close() }
                    }, handler)
                }
            }
            listener.onStatus("headless 打开相机 $cameraId ${size.width}x${size.height}")
            manager.openCamera(cameraId, deviceCallback, handler)
        } catch (e: Exception) {
            fail("CAMERA_ERROR", e.message ?: e.javaClass.simpleName)
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (released.get()) {
                camera.close()
                return
            }
            device = camera
            val r = reader ?: return fail("CAMERA_ERROR", "reader null")
            val outputs = buildList {
                add(r.surface)
                analysisReader?.let { add(it.surface) }
            }
            try {
                camera.createCaptureSession(outputs, sessionCallback, handler)
            } catch (e: Exception) {
                fail("CAMERA_ERROR", e.message ?: e.javaClass.simpleName)
            }
        }

        override fun onClosed(camera: CameraDevice) {
            if (device === camera) device = null
            notifyClosed()
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            if (device === camera) device = null
            fail("CAMERA_ERROR", "disconnected")
            notifyClosed()
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            if (device === camera) device = null
            fail("CAMERA_ERROR", "onError=$error")
            notifyClosed()
        }
    }

    private val sessionCallback = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(s: CameraCaptureSession) {
            session = s
            startPrecapture()
        }

        override fun onConfigureFailed(s: CameraCaptureSession) {
            fail("CAPABILITY_UNAVAILABLE", "createCaptureSession 配置失败")
        }
    }

    /** F13：用 YUV 流做有界 3A 预捕获；无 YUV 流时直接拍并在记录里标低置信。 */
    private fun startPrecapture() {
        val s = session ?: return fail("CAMERA_ERROR", "session null")
        val camera = device ?: return fail("CAMERA_ERROR", "device null")
        val analysis = analysisReader
        if (analysis == null) {
            submitStill(null, null)
            return
        }
        val request = try {
            camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(analysis.surface)
                set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                if (hasAf) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                }
            }.build()
        } catch (e: Exception) {
            submitStill(null, null)
            return
        }
        precaptureRunning = true
        val startNs = System.nanoTime()
        try {
            s.setRepeatingRequest(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                    val af = result.get(CaptureResult.CONTROL_AF_STATE)
                    val aeOk = ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                        ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                    val afOk = !hasAf || af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                        af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                    val elapsed = System.nanoTime() - startNs
                    if ((aeOk && afOk) || elapsed > PRECAPTURE_TIMEOUT_NS) {
                        if (precaptureRunning) {
                            precaptureRunning = false
                            submitStill(ae, af)
                        }
                    }
                }
            }, handler)
            handler.postDelayed({
                if (precaptureRunning) {
                    precaptureRunning = false
                    submitStill(null, null)
                }
            }, PRECAPTURE_TIMEOUT_NS / 1_000_000L + 100)
        } catch (e: Exception) {
            precaptureRunning = false
            submitStill(null, null)
        }
    }

    private fun submitStill(aeState: Int?, afState: Int?) {
        val s = session ?: return fail("CAMERA_ERROR", "session null")
        val camera = device ?: return fail("CAMERA_ERROR", "device null")
        val r = reader ?: return fail("CAMERA_ERROR", "reader null")
        val p = PendingCapture(
            captureId = UUID.randomUUID().toString(),
            cameraId = cameraId,
            width = r.width,
            height = r.height,
            jpegOrientation = GeometryMath.jpegOrientationDegrees(
                sensorOrientation, displayRotationConstant(), lensFacing == CameraCharacteristics.LENS_FACING_FRONT
            ),
            captureMode = captureMode,
            sessionEpoch = matcher.sessionEpoch
        )
        p.aeState = aeState
        p.afState = afState
        if (!matcher.begin(p.captureId, System.nanoTime())) {
            fail("BACKPRESSURE", "匹配器忙")
            return
        }
        pending = p
        try {
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(r.surface)
                set(CaptureRequest.JPEG_ORIENTATION, p.jpegOrientation)
                set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_CANCEL)
                setTag(p.captureId)
            }
            s.capture(request.build(), metadataCallback, handler)
            handler.postDelayed({ timeout(p.captureId) }, STILL_TIMEOUT_MS)
        } catch (e: Exception) {
            matcher.forceUnknown(p.captureId, "CAPTURE_EXCEPTION")
            fail("CAMERA_ERROR", e.message ?: e.javaClass.simpleName)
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
            p.sensorTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP)
            p.exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            p.iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            p.aeState = result.get(CaptureResult.CONTROL_AE_STATE) ?: p.aeState
            p.afState = result.get(CaptureResult.CONTROL_AF_STATE) ?: p.afState
            p.awbState = result.get(CaptureResult.CONTROL_AWB_STATE)
            p.resultDone = true
            if (matcher.onResult(p.captureId, p.sensorTimestampNs)) finishMatched()
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure
        ) {
            val p = pending ?: return
            if (request.tag != p.captureId) return
            matcher.forceUnknown(p.captureId, "CAPTURE_FAILED")?.let { finishUnknown(it) }
        }
    }

    private fun onImage(reader: ImageReader) {
        val image = try {
            reader.acquireNextImage()
        } catch (t: Throwable) {
            null
        } ?: return
        val p = pending
        if (p == null || !matcher.inFlight()) {
            image.close()
            return
        }
        val ts = image.timestamp
        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } catch (t: Throwable) {
            null
        } finally {
            image.close()
        }
        if (bytes == null) return
        p.imageTimestampNs = ts
        if (matcher.onImage(ts, bytes)) finishMatched()
    }

    private fun finishMatched() {
        val outcome = matcher.pollComplete() ?: return
        val p = pending ?: return
        p.bytes = outcome.bytes
        p.sensorTimestampNs = outcome.resultTimestampNs
        p.imageTimestampNs = outcome.imageTimestampNs
        p.matchMethod = outcome.method
        p.matchDeltaNs = outcome.deltaNs
        p.matchValid = true
        p.matchReason = null
        pending = null
        val data = outcome.bytes ?: return
        writer.save(p, data, object : StillWriter.Listener {
            override fun onSaved(record: StillRecord) {
                if (finished.compareAndSet(false, true)) {
                    mainHandler.post { listener.onSaved(record) }
                }
                release()
            }

            override fun onFailed(captureId: String, code: String, message: String) {
                if (finished.compareAndSet(false, true)) {
                    mainHandler.post { listener.onError(code, message) }
                }
                release()
            }
        })
    }

    private fun finishUnknown(outcome: StillCaptureMatcher.Outcome) {
        val p = pending ?: return
        pending = null
        p.sensorTimestampNs = outcome.resultTimestampNs
        p.imageTimestampNs = outcome.imageTimestampNs
        p.matchMethod = outcome.method
        p.matchDeltaNs = outcome.deltaNs
        p.matchValid = false
        p.matchReason = outcome.reason
        val data = outcome.bytes
        if (data == null) {
            failWithTerminal("UNKNOWN_OUTCOME", outcome.reason ?: "未取得可核对图像")
        } else {
            // 保留证据文件，但索引标 UNKNOWN_OUTCOME，不当作正式原图
            writer.save(p, data, object : StillWriter.Listener {
                override fun onSaved(record: StillRecord) {
                    if (finished.compareAndSet(false, true)) {
                        mainHandler.post { listener.onError("UNKNOWN_OUTCOME", record.file.name) }
                    }
                    release()
                }

                override fun onFailed(captureId: String, code: String, message: String) {
                    if (finished.compareAndSet(false, true)) {
                        mainHandler.post { listener.onError(code, message) }
                    }
                    release()
                }
            })
        }
    }

    private fun timeout(captureId: String) {
        if (pending?.captureId != captureId) return
        matcher.forceUnknown(captureId, "CAPTURE_TIMEOUT")?.let { finishUnknown(it) }
    }

    private fun failWithTerminal(code: String, message: String) {
        if (finished.compareAndSet(false, true)) {
            mainHandler.post { listener.onError(code, message) }
        }
        release()
    }

    private fun fail(code: String, message: String) {
        if (finished.get()) return
        failWithTerminal(code, message)
    }

    private fun release() {
        if (!released.compareAndSet(false, true)) return
        runCatching { session?.stopRepeating() }
        runCatching { session?.abortCaptures() }
        runCatching { session?.close() }
        session = null
        runCatching { reader?.close() }
        runCatching { analysisReader?.close() }
        reader = null
        analysisReader = null
        val d = device
        device = null
        if (d == null) {
            notifyClosed()
        } else {
            runCatching { d.close() }
            handler.postDelayed({
                if (!closeNotified) {
                    closeNotified = true
                    listener.onStatus("HEADLESS_CLOSE_TIMEOUT：未收到 onClosed")
                    mainHandler.post { listener.onFinished() }
                    thread.quitSafely()
                }
            }, CLOSE_TIMEOUT_MS)
        }
    }

    private fun notifyClosed() {
        if (closeNotified) return
        closeNotified = true
        thread.quitSafely()
        writer.close()
        mainHandler.post { listener.onFinished() }
    }

    @Suppress("DEPRECATION")
    private fun displayRotationConstant(): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return wm.defaultDisplay.rotation
    }

    companion object {
        private const val STILL_TIMEOUT_MS = 4000L
        private const val PRECAPTURE_TIMEOUT_NS = 1_200_000_000L
        private const val CLOSE_TIMEOUT_MS = 1500L
    }
}
