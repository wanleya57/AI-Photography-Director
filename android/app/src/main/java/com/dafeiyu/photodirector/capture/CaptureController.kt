package com.dafeiyu.photodirector.capture

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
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
import android.view.SurfaceHolder
import android.view.WindowManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Camera2-only 相机 actor（A01 主线；对应复审 F04/F06/F07/F13 的修正）。
 *
 * 不变量：
 * - 只有本类持有 CameraDevice / CameraCaptureSession；
 * - 所有相机调用都在单线程 handler 上；close 通过 onClosed 确认，不用固定 sleep 假装释放；
 * - 每个回调带 generation 守卫，旧会话回调不得污染新会话；
 * - 正式 still 同一时刻只有一个在途，图像与元数据按 SENSOR_TIMESTAMP 严格匹配；
 * - 预览按真实支持的尺寸出流，由 AspectRatioSurfaceView 等比显示，不做拉伸。
 */
class CaptureController(
    private val context: Context,
    private val cameraId: String,
    private val previewSurface: Surface,
    /** 视口像素尺寸，记录到状态文本；预览流固定选 4:3，避免 Camera2 scaler 非等比压缩 */
    private val viewWidthPx: Int,
    private val viewHeightPx: Int,
    private val listener: Listener
) {

    interface Listener {
        fun onStatus(text: String)
        fun onPreviewReady(previewWidth: Int, previewHeight: Int)
        fun onCaptureSaved(record: StillRecord)
        fun onCaptureFailed(captureId: String, code: String, message: String)
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraThread = HandlerThread("camera-actor").apply { start() }
    private val handler = Handler(cameraThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val writer = StillWriter(context)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var characteristics: CameraCharacteristics? = null
    private var previewRequest: CaptureRequest? = null

    private var jpegSize: Size = Size(1920, 1080)
    private var previewSize: Size = Size(1920, 1080)
    private var sensorOrientation = 0
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var sessionEpoch = 0L

    private val matcher get() = activeMatcher
    private var activeMatcher: StillCaptureMatcher = StillCaptureMatcher(0L)
    private var inflightPending: PendingCapture? = null
    private var precaptureId: String? = null
    private var precaptureTimeout: Runnable? = null

    private val generation = java.util.concurrent.atomic.AtomicInteger(0)
    private var closed = false
    private var closeCallback: (() -> Unit)? = null
    private var closeNotified = false

    val currentPreviewSize: Size get() = previewSize
    val currentJpegSize: Size get() = jpegSize

    fun start() {
        if (closed) return
        handler.post { openCamera() }
    }

    fun captureStill() {
        handler.post { startPrecapture() }
    }

    /** 旋转/窗口变化：不重建相机，只更新显示比例回调（F04/F06）。 */
    fun onDisplayChanged() {
        handler.post {
            if (closed) return@post
            val jpegRot = GeometryMath.jpegOrientationDegrees(
                sensorOrientation, displayRotationConstant(), isFrontFacing()
            )
            val display = GeometryMath.previewDisplaySize(
                previewSize.width, previewSize.height, jpegRot
            )
            mainHandler.post { listener.onPreviewReady(display[0], display[1]) }
        }
    }

    /**
     * 释放相机并等待 CameraDevice.onClosed。回调在主线程触发。
     * 找不到 onClosed（超时）时如实回调 false 语义由调用方从日志判断，不虚构成功。
     */
    fun closeAsync(onClosed: () -> Unit) {
        handler.post { doRelease(onClosed) }
    }

    /** 兼容旧调用：不等关闭确认，只发起释放。 */
    fun close() {
        handler.post { doRelease(null) }
    }

    // ---------------------------------------------------------------- open

    private fun openCamera() {
        if (closed) return
        val gen = generation.incrementAndGet()
        sessionEpoch = NEXT_EPOCH.incrementAndGet()
        activeMatcher = StillCaptureMatcher(sessionEpoch)
        try {
            val ch = manager.getCameraCharacteristics(cameraId)
            characteristics = ch
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            lensFacing = ch.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK

            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.map { intArrayOf(it.width, it.height) }
                ?: emptyList()
            val chosenJpeg = GeometryMath.chooseJpegSize(jpegSizes)
            if (chosenJpeg == null) {
                fail("CAPABILITY_UNAVAILABLE", "设备没有可用的 JPEG 输出尺寸")
                return
            }
            jpegSize = Size(chosenJpeg[0], chosenJpeg[1])

            val previewSizes = map?.getOutputSizes(SurfaceHolder::class.java)
                ?.map { intArrayOf(it.width, it.height) } ?: emptyList()
            // Camera2 的 scaler 不会为不同宽高比的输出自动保持像素为方形：
            // 选一个与视口同宽的尺寸（如 2624x1200）会把 4:3 传感器画面纵向压扁。
            // 预览统一选 4:3，再由 AspectRatioSurfaceView 等比 Fit/留黑，避免预览变形。
            val chosenPreview = GeometryMath.choosePreviewSize(previewSizes, 4, 3)
            if (chosenPreview == null) {
                fail("CAPABILITY_UNAVAILABLE", "设备没有可用的预览输出尺寸")
                return
            }
            previewSize = Size(chosenPreview[0], chosenPreview[1])

            reader = ImageReader.newInstance(
                jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2
            ).apply {
                setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
            }

            listener.onStatus(
                "打开相机 $cameraId，预览 ${previewSize.width}x${previewSize.height}，" +
                    "JPEG ${jpegSize.width}x${jpegSize.height}，" +
                    "viewport=${viewWidthPx}x${viewHeightPx}，epoch=$sessionEpoch"
            )
            manager.openCamera(cameraId, deviceCallback(gen), handler)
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

    private fun deviceCallback(gen: Int) = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (closed || gen != generation.get()) {
                camera.close()
                return
            }
            device = camera
            createSession(gen, camera)
        }

        override fun onClosed(camera: CameraDevice) {
            // 设备关闭完成的唯一证据
            if (device === camera) device = null
            notifyClosed()
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            if (device === camera) device = null
            if (gen == generation.get()) {
                fail("CAMERA_ERROR", "camera disconnected")
            }
            notifyClosed()
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            if (device === camera) device = null
            if (gen == generation.get()) {
                fail("CAMERA_ERROR", "camera onError=$error")
            }
            notifyClosed()
        }
    }

    private fun createSession(gen: Int, camera: CameraDevice) {
        val jpegReader = reader ?: return
        try {
            val outputs = listOf(previewSurface, jpegReader.surface)
            camera.createCaptureSession(outputs, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (closed || gen != generation.get()) {
                        s.close()
                        return
                    }
                    session = s
                    try {
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }
                        val built = req.build()
                        previewRequest = built
                        s.setRepeatingRequest(built, null, handler)
                        listener.onStatus(
                            "预览就绪（CAMERA2_ONLY）${previewSize.width}x${previewSize.height}"
                        )
                        mainHandler.post {
                            // 预览 buffer 是传感器坐标：按 JPEG_ORIENTATION 的 90/270 交换显示宽高。
                            // 不能用 display rotation 常量直接判断（ROTATION_0 是竖屏，恰好需要交换）。
                            val jpegRot = GeometryMath.jpegOrientationDegrees(
                                sensorOrientation, displayRotationConstant(), isFrontFacing()
                            )
                            val swap = GeometryMath.previewDisplaySize(
                                previewSize.width, previewSize.height, jpegRot
                            )
                            listener.onPreviewReady(swap[0], swap[1])
                        }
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

    /**
     * 3A 预捕获（F13）：先发 precapture 触发，等 AE 收敛（有 AF 的设备再等对焦），
     * 有界超时；无法收敛也显式记录并继续，不伪造成“已收敛”。
     */
    private fun startPrecapture(gen: Int = generation.get()) {
        val s = session ?: return fail("BACKPRESSURE", "相机尚未就绪")
        if (matcher.inFlight() || precaptureId != null) {
            listener.onCaptureFailed("-", "BACKPRESSURE", "已有在途拍摄")
            return
        }
        val ch = characteristics
        val hasAf = ch?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            ?.any { it != CaptureRequest.CONTROL_AF_MODE_OFF } == true
        val captureId = UUID.randomUUID().toString()
        precaptureId = captureId
        fun finish(ae: Int?, af: Int?) {
            if (precaptureId != captureId || gen != generation.get() || closed) return
            clearPrecapture()
            submitStill(gen, captureId, ae, af)
        }
        val aeRequest = runCatching {
            val req = device!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                if (hasAf) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                }
            }
            req.build()
        }.getOrNull()

        if (aeRequest == null) {
            finish(null, null)
            return
        }
        val callback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
            ) {
                val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                val af = result.get(CaptureResult.CONTROL_AF_STATE)
                val aeOk = ae == CaptureResult.CONTROL_AE_STATE_CONVERGED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                val afOk = !hasAf || af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                if (aeOk && afOk) finish(ae, af)
            }
        }
        try {
            val monitor = device!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                if (hasAf) set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            }.build()
            s.capture(aeRequest, null, handler)
            s.setRepeatingRequest(monitor, callback, handler)
            val timeout = Runnable {
                if (precaptureId == captureId) {
                    listener.onStatus("预捕获超时，按当前 3A 状态直接拍摄")
                    finish(null, null)
                }
            }
            precaptureTimeout = timeout
            handler.postDelayed(timeout, PRECAPTURE_TIMEOUT_NS / 1_000_000L)
        } catch (e: Exception) {
            clearPrecapture()
            listener.onCaptureFailed(captureId, "CAMERA_ERROR", e.message ?: "precapture failed")
        }
    }

    private fun clearPrecapture() {
        precaptureId = null
        precaptureTimeout?.let(handler::removeCallbacks)
        precaptureTimeout = null
    }

    private fun submitStill(gen: Int, captureId: String, aeState: Int?, afState: Int?) {
        if (closed || gen != generation.get()) return
        val s = session ?: return fail("BACKPRESSURE", "相机尚未就绪")
        val camera = device ?: return fail("BACKPRESSURE", "相机尚未就绪")
        val jpegReader = reader ?: return fail("BACKPRESSURE", "相机尚未就绪")

        val pending = PendingCapture(
            captureId = captureId,
            cameraId = cameraId,
            width = jpegReader.width,
            height = jpegReader.height,
            jpegOrientation = GeometryMath.jpegOrientationDegrees(
                sensorOrientation, displayRotationConstant(), isFrontFacing()
            ),
            captureMode = "CAMERA2_ONLY",
            sessionEpoch = sessionEpoch
        )
        pending.aeState = aeState
        pending.afState = afState
        if (!activeMatcher.begin(pending.captureId, System.nanoTime())) {
            listener.onCaptureFailed(pending.captureId, "BACKPRESSURE", "匹配器忙")
            return
        }
        inflightPending = pending

        try {
            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(jpegReader.surface)
                set(CaptureRequest.JPEG_ORIENTATION, pending.jpegOrientation)
                set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_CANCEL)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                setTag(pending.captureId)
            }
            s.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    if (gen != generation.get() || request.tag != pending.captureId) return
                    pending.sensorTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP)
                    pending.exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                    pending.iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                    pending.aeState = result.get(CaptureResult.CONTROL_AE_STATE) ?: pending.aeState
                    pending.afState = result.get(CaptureResult.CONTROL_AF_STATE) ?: pending.afState
                    pending.awbState = result.get(CaptureResult.CONTROL_AWB_STATE)
                    pending.resultDone = true
                    val ready = matcher.onResult(pending.captureId, pending.sensorTimestampNs)
                    if (ready) finishMatched()
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    if (gen != generation.get() || request.tag != pending.captureId) return
                    val outcome = matcher.forceUnknown(pending.captureId, "CAPTURE_FAILED")
                    if (outcome != null) finishUnknown(outcome)
                }
            }, handler)

            listener.onStatus("已提交 capture ${pending.captureId.take(8)}（epoch=$sessionEpoch）")
            handler.postDelayed({ onTimeout(pending.captureId) }, STILL_TIMEOUT_MS)
            // 拍完恢复预览 repeating（不带 precapture 触发）
            previewRequest?.let { runCatching { s.setRepeatingRequest(it, null, handler) } }
        } catch (e: Exception) {
            inflightPending = null
            matcher.forceUnknown(pending.captureId, "CAPTURE_EXCEPTION")
            listener.onCaptureFailed(pending.captureId, "CAMERA_ERROR", e.message ?: "capture failed")
        }
    }

    private fun onImageAvailable(r: ImageReader) {
        val image = try {
            r.acquireNextImage()
        } catch (t: Throwable) {
            null
        } ?: return

        val p = inflightPending
        if (r !== reader || closed || p == null || !matcher.inFlight()) {
            // 没有正式请求时不复制字节（F10：预览级 JPEG 不占应用层带宽）
            image.close()
            return
        }
        val imageTs = image.timestamp
        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } catch (t: Throwable) {
            null
        } finally {
            image.close()
        }
        if (bytes == null) return
        p.imageTimestampNs = imageTs
        val ready = matcher.onImage(imageTs, bytes)
        if (ready) finishMatched()
    }

    private fun finishMatched() {
        val outcome = matcher.pollComplete() ?: return
        val p = inflightPending ?: return
        p.bytes = outcome.bytes
        p.sensorTimestampNs = outcome.resultTimestampNs
        p.imageTimestampNs = outcome.imageTimestampNs
        p.matchMethod = outcome.method
        p.matchDeltaNs = outcome.deltaNs
        p.matchValid = outcome.valid
        p.matchReason = outcome.reason
        inflightPending = null
        val data = outcome.bytes
        if (data == null) {
            listener.onCaptureFailed(p.captureId, "UNKNOWN_OUTCOME", "匹配完成但无图像字节")
            return
        }
        writer.save(p, data, writerListener)
    }

    private fun finishUnknown(outcome: StillCaptureMatcher.Outcome) {
        val p = inflightPending ?: return
        inflightPending = null
        p.sensorTimestampNs = outcome.resultTimestampNs
        p.imageTimestampNs = outcome.imageTimestampNs
        p.matchMethod = outcome.method
        p.matchDeltaNs = outcome.deltaNs
        p.matchValid = false
        p.matchReason = outcome.reason
        val data = outcome.bytes
        if (data == null) {
            listener.onCaptureFailed(p.captureId, "UNKNOWN_OUTCOME", outcome.reason ?: "未取得可核对图像")
        } else {
            // 有图但时间戳未能证实：保留为 UNKNOWN_OUTCOME 证据，不当作正式原图
            writer.save(p, data, writerListener)
        }
    }

    private fun onTimeout(captureId: String) {
        val p = inflightPending ?: return
        if (p.captureId != captureId) return
        val outcome = matcher.forceUnknown(captureId, "CAPTURE_TIMEOUT")
        if (outcome != null) finishUnknown(outcome)
    }

    private val writerListener = object : StillWriter.Listener {
        override fun onSaved(record: StillRecord) {
            mainHandler.post { listener.onCaptureSaved(record) }
        }

        override fun onFailed(captureId: String, code: String, message: String) {
            mainHandler.post { listener.onCaptureFailed(captureId, code, message) }
        }
    }

    // --------------------------------------------------------------- release

    private fun doRelease(onClosed: (() -> Unit)?) {
        if (closed) {
            onClosed?.let { mainHandler.post(it) }
            return
        }
        closed = true
        generation.incrementAndGet()
        closeCallback = onClosed
        clearPrecapture()
        inflightPending?.let { p ->
            matcher.forceUnknown(p.captureId, "CAMERA_CLOSED")?.let { finishUnknown(it) }
        }
        runCatching { session?.stopRepeating() }
        runCatching { session?.abortCaptures() }
        runCatching { session?.close() }
        session = null
        runCatching { reader?.close() }
        reader = null
        val d = device
        device = null
        if (d == null) {
            cameraThread.quitSafely()
            notifyClosed()
        } else {
            runCatching { d.close() }
            // 不把固定 sleep 当释放证明；这里只是兜底清理线程，回调会显式标记超时
            handler.postDelayed({
                if (!closeNotified) {
                    cameraThread.quitSafely()
                    mainHandler.post {
                        if (!closeNotified) {
                            closeNotified = true
                            listener.onStatus("CAMERA_CLOSE_TIMEOUT：未收到 onClosed，按未知处理")
                            closeCallback?.invoke()
                            closeCallback = null
                        }
                    }
                }
            }, CLOSE_TIMEOUT_MS)
        }
    }

    private fun notifyClosed() {
        if (closeNotified) return
        closeNotified = true
        cameraThread.quitSafely()
        writer.close()
        val cb = closeCallback
        closeCallback = null
        mainHandler.post { cb?.invoke() }
    }

    // --------------------------------------------------------------- utils

    @Suppress("DEPRECATION")
    private fun displayRotationConstant(): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return wm.defaultDisplay.rotation
    }

    private fun isFrontFacing(): Boolean =
        lensFacing == CameraCharacteristics.LENS_FACING_FRONT

    private fun fail(code: String, message: String) {
        listener.onStatus("$code: $message")
        mainHandler.post { listener.onCaptureFailed("-", code, message) }
    }

    companion object {
        private val NEXT_EPOCH = java.util.concurrent.atomic.AtomicLong()
        private const val STILL_TIMEOUT_MS = 3000L
        private const val PRECAPTURE_TIMEOUT_NS = 1_200_000_000L
        private const val CLOSE_TIMEOUT_MS = 1500L
    }
}
