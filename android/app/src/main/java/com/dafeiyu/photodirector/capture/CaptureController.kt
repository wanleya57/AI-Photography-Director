package com.dafeiyu.photodirector.capture

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import android.view.WindowManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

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
    private val listener: Listener,
    /** 可选持续 YUV_420_888 低分辨率分析帧监听（单在途丢帧背压，不阻塞预览/JPEG）。 */
    private val analysisListener: FrameBundleListener? = null,
    /** 本次 App 进程的本地设备会话 ID；只用于本地 FrameBundle，不跨进程复用。 */
    private val deviceSessionId: String = "ds-${UUID.randomUUID()}",
) {

    interface Listener {
        fun onStatus(text: String)
        fun onPreviewReady(previewWidth: Int, previewHeight: Int)
        fun onCaptureSaved(record: StillRecord)
        fun onCaptureFailed(captureId: String, code: String, message: String)
        fun onCameraEpochReady(cameraEpochId: String, clockId: String, analysisActive: Boolean) {}
        fun onCaptureDuplicate(captureId: String, knownCode: String, message: String) {
            onCaptureFailed(captureId, knownCode, message)
        }
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraThread = HandlerThread("camera-actor").apply { start() }
    private val handler = Handler(cameraThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val writer = StillWriter(context)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var analysisReader: ImageReader? = null
    private var analysisSurfaceAttached = false
    private var characteristics: CameraCharacteristics? = null
    private var previewRequest: CaptureRequest? = null

    private var jpegSize: Size = Size(1920, 1080)
    private var previewSize: Size = Size(1920, 1080)
    private var analysisSize: Size? = null
    private var sensorOrientation = 0
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var repeatingAfMode: Int? = null
    private var supportsAutoAfTrigger = false
    private var supportsAePrecapture = true
    private var nativeAspectW = 4
    private var nativeAspectH = 3
    private var sensorClockId = CameraClockIds.CAMERA_UNKNOWN
    private var activeCalibration: CalibrationProfile? = null
    @Volatile private var activeEpochId: String? = null
    private var sessionEpoch = 0L

    /** A05：只按 SENSOR_TIMESTAMP 精确匹配的 CaptureResult 快照。 */
    private val timingBuffer = CaptureTimingBuffer()
    private val timingExactHits = AtomicLong(0L)
    private val timingMisses = AtomicLong(0L)

    private val captureResultCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            captureTimingSnapshot(result)?.let { timingBuffer.record(it) }
        }
    }

    private val matcher get() = activeMatcher
    private var activeMatcher: StillCaptureMatcher = StillCaptureMatcher(0L)
    private var inflightPending: PendingCapture? = null
    private var stillTimeoutRunnable: Runnable? = null
    private val precapture = PrecaptureGate { handler.removeCallbacks(it) }
    private val arbiter = CaptureRequestArbiter()

    private val analysisLeaseGate = ImageLeaseGate()
    private var loggedAnalysisBundles = 0
    private val droppedAnalysisFrames = AtomicLong(0L)
    private val analysisFrameSeq = AtomicLong(0L)
    private val geometryRevision = AtomicLong(0L)

    private val generation = java.util.concurrent.atomic.AtomicInteger(0)
    private var closed = false
    private var closeCallback: (() -> Unit)? = null
    private var closeNotified = false

    val currentPreviewSize: Size get() = previewSize
    val currentJpegSize: Size get() = jpegSize
    val currentAnalysisSize: Size? get() = analysisSize
    fun activeCameraEpochId(): String? = activeEpochId
    fun droppedAnalysisFrameCount(): Long = droppedAnalysisFrames.get()
    fun analysisLeaseSnapshot(): ImageLeaseTracker.Snapshot = analysisLeaseGate.snapshot()

    fun start() {
        if (closed) return
        handler.post { openCamera() }
    }

    /** 兼容原有手动拍照入口：在当前相机 epoch 上分配唯一请求 ID 并走单在途仲裁。 */
    fun captureStill() {
        handler.post {
            val epoch = activeEpochId
            if (closed || epoch == null) {
                dispatchCaptureFailed("-", "BACKPRESSURE", "相机尚未就绪")
                return@post
            }
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val req = AuthorizedCaptureRequest(
                captureRequestId = UUID.randomUUID().toString(),
                roundId = "manual",
                expectedCameraEpochId = epoch,
                validUntilNs = nowNs + MANUAL_AUTH_TTL_NS,
                clockId = CameraClockIds.ANDROID_ELAPSED_REALTIME,
                evidenceMode = "MANUAL",
            )
            handleAuthorizedCapture(req)
        }
    }

    /** D 侧授权自动拍摄入口：严格校对 requestId 幂等、epoch、时钟域与有效期。 */
    fun captureAuthorizedStill(request: AuthorizedCaptureRequest) {
        handler.post { handleAuthorizedCapture(request) }
    }

    /** 取消尚未提交到硬件快门的授权拍摄请求；若已提交则等待原请求 ID 对账回执。 */
    fun cancelAuthorizedStill(captureRequestId: String, reason: String = "用户取消") {
        handler.post {
            when (arbiter.cancelBeforeSubmit(captureRequestId, reason)) {
                CaptureRequestArbiter.CancelResult.CANCELLED_PRE_SUBMIT -> {
                    if (precapture.complete(captureRequestId)) {
                        previewRequest?.let { req ->
                            runCatching { session?.setRepeatingRequest(req, captureResultCallback, handler) }
                        }
                    }
                    dispatchCaptureFailed(captureRequestId, "USER_CANCELLED", reason)
                }
                CaptureRequestArbiter.CancelResult.ALREADY_SUBMITTED_WAIT_RECEIPT -> {
                    dispatchStatus("请求 ${captureRequestId.take(8)} 已提交硬件，等待原请求回执对账")
                }
                CaptureRequestArbiter.CancelResult.ALREADY_TERMINAL -> Unit
            }
        }
    }

    private fun handleAuthorizedCapture(request: AuthorizedCaptureRequest) {
        val decision = arbiter.tryAccept(
            request = request,
            activeCameraEpochId = activeEpochId,
            nowNs = SystemClock.elapsedRealtimeNanos(),
            activeClockId = CameraClockIds.ANDROID_ELAPSED_REALTIME,
            cameraClosed = closed || session == null,
        )
        when (decision) {
            CaptureRequestArbiter.AcceptDecision.Accepted -> {
                startPrecapture(generation.get(), request.captureRequestId)
            }
            is CaptureRequestArbiter.AcceptDecision.Duplicate -> {
                dispatchCaptureDuplicate(request.captureRequestId, decision.code, decision.message)
            }
            is CaptureRequestArbiter.AcceptDecision.Rejected -> {
                dispatchCaptureFailed(request.captureRequestId, decision.code, decision.message)
            }
        }
    }

    /** 旋转/窗口变化：不重建相机，递增 geometryRevision 并更新显示比例回调（F04/F06）。 */
    fun onDisplayChanged() {
        handler.post {
            if (closed) return@post
            geometryRevision.incrementAndGet()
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
        activeEpochId = "cam-$cameraId-epoch-$sessionEpoch"
        geometryRevision.incrementAndGet()
        activeMatcher = StillCaptureMatcher(sessionEpoch)
        timingBuffer.clear()
        timingExactHits.set(0L)
        timingMisses.set(0L)
        try {
            val ch = manager.getCameraCharacteristics(cameraId)
            characteristics = ch
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            lensFacing = ch.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK
            activeCalibration = CalibrationProfiles.forDevice(
                model = Build.MODEL,
                cameraId = cameraId,
                sensorOrientation = sensorOrientation,
            )
            val tsSource = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
            sensorClockId = if (tsSource == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) {
                CameraClockIds.ANDROID_ELAPSED_REALTIME
            } else {
                CameraClockIds.CAMERA_UNKNOWN
            }

            val afModes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            repeatingAfMode = GeometryMath.chooseRepeatingAfMode(afModes)
            supportsAutoAfTrigger = GeometryMath.supportsAutoAfTrigger(afModes)
            val aeModes = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
            supportsAePrecapture = aeModes == null || aeModes.any { it != CaptureRequest.CONTROL_AE_MODE_OFF }

            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.map { intArrayOf(it.width, it.height) }
                ?: emptyList()
            val chosenJpeg = GeometryMath.chooseJpegSize(jpegSizes)
            if (chosenJpeg == null) {
                fail("CAPABILITY_UNAVAILABLE", "设备没有可用的 JPEG 输出尺寸")
                return
            }
            jpegSize = Size(chosenJpeg[0], chosenJpeg[1])

            val active = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val nativeAspect = GeometryMath.chooseNativeAspect(
                active?.width() ?: 0,
                active?.height() ?: 0,
                jpegSize.width,
                jpegSize.height,
            )
            nativeAspectW = nativeAspect[0]
            nativeAspectH = nativeAspect[1]

            val previewSizes = map?.getOutputSizes(SurfaceHolder::class.java)
                ?.map { intArrayOf(it.width, it.height) } ?: emptyList()
            // Camera2 的 scaler 不会为不同宽高比的输出自动保持像素为方形：
            // 预览统一按设备传感器原生宽高比（如 4:3/16:9/3:2）选取，再由 AspectRatioSurfaceView 等比 Fit。
            val chosenPreview = GeometryMath.choosePreviewSize(previewSizes, nativeAspectW, nativeAspectH)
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

            analysisSurfaceAttached = false
            analysisSize = null
            if (analysisListener != null) {
                val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
                    ?.map { intArrayOf(it.width, it.height) } ?: emptyList()
                val chosenAnalysis = GeometryMath.chooseAnalysisSize(
                    yuvSizes, jpegSize.width, jpegSize.height, GeometryMath.DEFAULT_MAX_ANALYSIS_PIXELS
                )
                if (chosenAnalysis != null) {
                    val sz = Size(chosenAnalysis[0], chosenAnalysis[1])
                    analysisSize = sz
                    analysisReader = ImageReader.newInstance(
                        sz.width, sz.height, ImageFormat.YUV_420_888, 2
                    ).apply {
                        setOnImageAvailableListener({ r -> onAnalysisImageAvailable(r, gen) }, handler)
                    }
                }
            }

            val analysisDesc = analysisSize?.let { "${it.width}x${it.height}" } ?: "off"
            dispatchStatus(
                "打开相机 $cameraId，预览 ${previewSize.width}x${previewSize.height}，" +
                    "JPEG ${jpegSize.width}x${jpegSize.height}，分析 $analysisDesc，" +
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

    private fun createSession(gen: Int, camera: CameraDevice, includeAnalysis: Boolean = analysisReader != null) {
        val jpegReader = reader ?: return
        val yuvReader = if (includeAnalysis) analysisReader else null
        val outputs = buildList {
            add(previewSurface)
            add(jpegReader.surface)
            if (yuvReader != null) add(yuvReader.surface)
        }
        try {
            camera.createCaptureSession(outputs, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (closed || gen != generation.get()) {
                        s.close()
                        return
                    }
                    session = s
                    analysisSurfaceAttached = yuvReader != null
                    try {
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurface)
                            if (yuvReader != null) addTarget(yuvReader.surface)
                            repeatingAfMode?.let { set(CaptureRequest.CONTROL_AF_MODE, it) }
                        }
                        val built = req.build()
                        previewRequest = built
                        s.setRepeatingRequest(built, captureResultCallback, handler)
                        val modeLabel = if (analysisSurfaceAttached) {
                            "预览+分析就绪 ${previewSize.width}x${previewSize.height} / YUV ${analysisSize?.width}x${analysisSize?.height}"
                        } else {
                            "预览就绪（仅手动拍摄）${previewSize.width}x${previewSize.height}"
                        }
                        dispatchStatus(modeLabel)
                        val epochSnapshot = activeEpochId ?: "cam-$cameraId-epoch-$sessionEpoch"
                        val clockSnapshot = sensorClockId
                        val analysisSnapshot = analysisSurfaceAttached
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
                            listener.onCameraEpochReady(epochSnapshot, clockSnapshot, analysisSnapshot)
                        }
                    } catch (e: Exception) {
                        fail("CAMERA_ERROR", "startPreview: ${e.message}")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (includeAnalysis) {
                        Log.w(
                            TAG,
                            "3-surface session failed (camera=$cameraId preview=$previewSize " +
                                "jpeg=$jpegSize analysis=$analysisSize); falling back to preview+JPEG"
                        )
                        runCatching { analysisReader?.close() }
                        analysisReader = null
                        analysisSize = null
                        analysisSurfaceAttached = false
                        createSession(gen, camera, includeAnalysis = false)
                    } else {
                        fail("CAPABILITY_UNAVAILABLE", "createCaptureSession 配置失败")
                    }
                }
            }, handler)
        } catch (e: CameraAccessException) {
            fail("CAMERA_ERROR", "createSession: ${e.message}")
        } catch (e: IllegalArgumentException) {
            if (includeAnalysis) {
                Log.w(TAG, "3-surface combo rejected (${e.message}); falling back to preview+JPEG")
                runCatching { analysisReader?.close() }
                analysisReader = null
                analysisSize = null
                analysisSurfaceAttached = false
                createSession(gen, camera, includeAnalysis = false)
            } else {
                fail("CAPABILITY_UNAVAILABLE", "surface 组合不被支持: ${e.message}")
            }
        } catch (e: Exception) {
            fail("CAMERA_ERROR", "createSession: ${e.message}")
        }
    }

    private fun onAnalysisImageAvailable(r: ImageReader, gen: Int) {
        val image = try {
            r.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return
        val consumer = analysisListener
        val epoch = activeEpochId
        if (r !== analysisReader || closed || gen != generation.get() || consumer == null || epoch == null) {
            image.close()
            return
        }
        if (analysisLeaseGate.isBusy()) {
            // 上一帧消费者尚未释放：latest-only，直接丢新帧，不复制 YUV。
            droppedAnalysisFrames.incrementAndGet()
            image.close()
            return
        }
        val timingResult = timingBuffer.findExact(image.timestamp)
        if (timingResult != null) {
            timingExactHits.incrementAndGet()
        } else {
            timingMisses.incrementAndGet()
        }
        val frame = try {
            buildAnalysisFrame(image, epoch)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to extract analysis frame: ${t.message}")
            null
        } finally {
            image.close()
        }
        if (frame == null) return
        val lease = analysisLeaseGate.tryAcquire(frame.frameId)
        if (lease == null) {
            droppedAnalysisFrames.incrementAndGet()
            return
        }
        val bundle = buildFrameBundle(frame, timingResult)
        if (loggedAnalysisBundles < MAX_LOGGED_ANALYSIS_BUNDLES) {
            loggedAnalysisBundles += 1
            Log.i(
                TAG,
                "FRAME_BUNDLE ${bundle.logSummary()} lease=${analysisLeaseGate.snapshot().asLog()}"
            )
            Log.i(
                TAG,
                "FRAME_TIMING exact=${timingResult != null} sensor_start=" +
                    "${bundle.timing.sensorExposureStartNs ?: "null"} " +
                    "exposure=${bundle.timing.exposureDurationNs ?: "null"} " +
                    "skew=${bundle.timing.rollingShutterSkewNs ?: "null"} " +
                    "iso=${bundle.timing.iso ?: "null"}"
            )
        }
        try {
            consumer.onAnalysisFrame(bundle, lease)
        } catch (t: Throwable) {
            lease.close()
            Log.w(TAG, "FrameBundleListener threw: ${t.message}")
        }
    }

    private fun buildFrameBundle(
        frame: AnalysisFrame,
        captureResult: FrameTimingMapper.CaptureResultSnapshot?,
    ): FrameBundle {
        val timing = FrameTimingMapper.map(
            FrameTimingMapper.TimingInput(
                imageTimeNs = frame.timestampNs,
                clockId = frame.clockId,
                captureResult = captureResult,
            )
        )
        return FrameBundle.from(
            frame = frame,
            deviceSessionId = deviceSessionId,
            calibrationEpochId = frame.geometry.calibrationEpochId
                ?: "cal-none-$sessionEpoch",
            captureMode = FrameCaptureModes.CAMERA2_ONLY,
            observationPurpose = ObservationPurposes.ANALYSIS,
            associations = FrameAssociations.imageOnly(frame.timestampNs),
            timing = timing,
        )
    }

    private fun buildAnalysisFrame(image: Image, epochId: String): AnalysisFrame {
        val seq = analysisFrameSeq.incrementAndGet()
        val width = image.width
        val height = image.height
        val displayRot = displayRotationConstant()
        val orientationDeg = GeometryMath.jpegOrientationDegrees(
            sensorOrientation, displayRot, isFrontFacing()
        )
        val rev = geometryRevision.get()
        val canonicalDims = GeometryMath.previewDisplaySize(
            jpegSize.width, jpegSize.height, orientationDeg
        )
        val imageId = "ana-$epochId-$seq"
        val yuv = YuvToJpeg.copyFrom(image)
        val canonicalLabel = if (
            kotlin.math.abs(jpegSize.width * 3 - jpegSize.height * 4) <= jpegSize.height / 20
        ) {
            "STILL_JPEG_4_3"
        } else {
            "STILL_JPEG_${jpegSize.width}x${jpegSize.height}"
        }
        val geometry = ImageGeometryMapper.map(
            ImageGeometryMapper.Request(
                imageId = imageId,
                width = width,
                height = height,
                stillWidth = jpegSize.width,
                stillHeight = jpegSize.height,
                sensorOrientation = sensorOrientation,
                displayRotationConstant = displayRot,
                frontFacing = isFrontFacing(),
                mirrored = false, // docs/A_geometry_contract_qa.md Q5: raw Camera2 YUV is un-mirrored.
                mirrorSource = "NONE",
                mappingRevision = rev,
                canonicalWidth = canonicalDims[0],
                canonicalHeight = canonicalDims[1],
                canonicalSource = canonicalLabel,
                calibration = activeCalibration,
            )
        )
        return AnalysisFrame(
            frameId = "f-$epochId-$seq",
            cameraId = cameraId,
            cameraSessionEpochId = epochId,
            timestampNs = image.timestamp,
            clockId = sensorClockId,
            geometry = geometry,
            lumaBytes = null,
            yuvFrame = yuv,
            droppedBeforeCount = droppedAnalysisFrames.get(),
        )
    }

    /**
     * 把 Camera2 CaptureResult 的曝光元数据转成纯 Kotlin 快照；不在这里做匹配。
     * SENSOR_TIMESTAMP 缺失时返回 null，不伪造 sensor exposure start。
     */
    private fun captureTimingSnapshot(
        result: TotalCaptureResult,
    ): FrameTimingMapper.CaptureResultSnapshot? {
        val sensorTimestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return null
        return FrameTimingMapper.CaptureResultSnapshot(
            sensorTimestampNs = sensorTimestamp,
            exposureDurationNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            rollingShutterSkewNs = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
            iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
            aeState = aeStateName(result.get(CaptureResult.CONTROL_AE_STATE)),
            afState = afStateName(result.get(CaptureResult.CONTROL_AF_STATE)),
            awbState = awbStateName(result.get(CaptureResult.CONTROL_AWB_STATE)),
        )
    }

    private fun aeStateName(value: Int?): String? = when (value) {
        null -> null
        CaptureResult.CONTROL_AE_STATE_CONVERGED -> "CONVERGED"
        CaptureResult.CONTROL_AE_STATE_LOCKED -> "LOCKED"
        CaptureResult.CONTROL_AE_STATE_PRECAPTURE -> "PRECAPTURE"
        CaptureResult.CONTROL_AE_STATE_SEARCHING -> "SEARCHING"
        CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED -> "FLASH_REQUIRED"
        CaptureResult.CONTROL_AE_STATE_INACTIVE -> "INACTIVE"
        else -> "UNKNOWN_$value"
    }

    private fun afStateName(value: Int?): String? = when (value) {
        null -> null
        CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "PASSIVE_FOCUSED"
        CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "PASSIVE_UNFOCUSED"
        CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> "FOCUSED_LOCKED"
        CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "NOT_FOCUSED_LOCKED"
        CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "PASSIVE_SCAN"
        CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> "ACTIVE_SCAN"
        CaptureResult.CONTROL_AF_STATE_INACTIVE -> "INACTIVE"
        else -> "UNKNOWN_$value"
    }

    private fun awbStateName(value: Int?): String? = when (value) {
        null -> null
        CaptureResult.CONTROL_AWB_STATE_CONVERGED -> "CONVERGED"
        CaptureResult.CONTROL_AWB_STATE_LOCKED -> "LOCKED"
        CaptureResult.CONTROL_AWB_STATE_SEARCHING -> "SEARCHING"
        CaptureResult.CONTROL_AWB_STATE_INACTIVE -> "INACTIVE"
        else -> "UNKNOWN_$value"
    }

    // -------------------------------------------------------------- capture

    /**
     * 3A 预捕获（F13）：先发 precapture 触发，等 AE 收敛（有 AF 的设备再等对焦），
     * 有界超时；无法收敛也显式记录并继续，不伪造成“已收敛”。
     */
    private fun startPrecapture(gen: Int, captureId: String) {
        val s = session
        if (s == null) {
            arbiter.recordFailed(captureId, "BACKPRESSURE", "相机尚未就绪")
            dispatchCaptureFailed(captureId, "BACKPRESSURE", "相机尚未就绪")
            return
        }
        if (matcher.inFlight() || precapture.busy) {
            arbiter.recordFailed(captureId, "BACKPRESSURE", "已有在途拍摄")
            dispatchCaptureFailed(captureId, "BACKPRESSURE", "已有在途拍摄")
            return
        }
        val hasAf = supportsAutoAfTrigger
        if (!supportsAePrecapture && !hasAf) {
            submitStill(gen, captureId, null, null)
            return
        }
        fun finish(ae: Int?, af: Int?, timedOut: Boolean = false) {
            if (gen != generation.get() || closed || !precapture.complete(captureId)) return
            if (timedOut) dispatchStatus("预捕获超时，按当前 3A 状态直接拍摄")
            submitStill(gen, captureId, ae, af)
        }
        val timeout = Runnable { finish(null, null, timedOut = true) }
        precapture.begin(captureId, timeout)
        val yuvSurface = if (analysisSurfaceAttached) analysisReader?.surface else null
        val aeRequest = runCatching {
            val req = device!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                if (yuvSurface != null) addTarget(yuvSurface)
                if (supportsAePrecapture) {
                    set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                }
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
                val aeOk = !supportsAePrecapture || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                val afOk = !hasAf || af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                if (aeOk && afOk) finish(ae, af)
            }
        }
        try {
            val monitor = device!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                if (yuvSurface != null) addTarget(yuvSurface)
                if (hasAf) set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            }.build()
            s.capture(aeRequest, null, handler)
            s.setRepeatingRequest(monitor, callback, handler)
            handler.postDelayed(timeout, PRECAPTURE_TIMEOUT_NS / 1_000_000L)
        } catch (e: Exception) {
            if (precapture.complete(captureId)) {
                val msg = e.message ?: "precapture failed"
                arbiter.recordFailed(captureId, "CAMERA_ERROR", msg)
                dispatchCaptureFailed(captureId, "CAMERA_ERROR", msg)
            }
        }
    }

    private fun submitStill(gen: Int, captureId: String, aeState: Int?, afState: Int?) {
        if (closed || gen != generation.get()) return
        val s = session
        val camera = device
        val jpegReader = reader
        if (s == null || camera == null || jpegReader == null) {
            arbiter.recordFailed(captureId, "BACKPRESSURE", "相机尚未就绪")
            dispatchCaptureFailed(captureId, "BACKPRESSURE", "相机尚未就绪")
            return
        }
        if (!arbiter.markSubmittedToHardware(captureId)) {
            return
        }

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
            arbiter.recordFailed(pending.captureId, "BACKPRESSURE", "匹配器忙")
            dispatchCaptureFailed(pending.captureId, "BACKPRESSURE", "匹配器忙")
            return
        }
        inflightPending = pending

        try {
            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(jpegReader.surface)
                set(CaptureRequest.JPEG_ORIENTATION, pending.jpegOrientation)
                set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                if (supportsAePrecapture) {
                    set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_CANCEL)
                }
                repeatingAfMode?.let { set(CaptureRequest.CONTROL_AF_MODE, it) }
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

            dispatchStatus("已提交 capture ${pending.captureId.take(8)}（epoch=$sessionEpoch）")
            clearStillTimeout()
            val timeoutTask = Runnable { onTimeout(pending.captureId) }
            stillTimeoutRunnable = timeoutTask
            handler.postDelayed(timeoutTask, STILL_TIMEOUT_MS)
            // 拍完恢复预览 repeating（不带 precapture 触发）
            previewRequest?.let { runCatching { s.setRepeatingRequest(it, captureResultCallback, handler) } }
        } catch (e: Exception) {
            clearStillTimeout()
            inflightPending = null
            matcher.forceUnknown(pending.captureId, "CAPTURE_EXCEPTION")
            val msg = e.message ?: "capture failed"
            arbiter.recordFailed(pending.captureId, "CAMERA_ERROR", msg)
            dispatchCaptureFailed(pending.captureId, "CAMERA_ERROR", msg)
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
        clearStillTimeout()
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
            arbiter.recordFailed(p.captureId, "UNKNOWN_OUTCOME", "匹配完成但无图像字节")
            dispatchCaptureFailed(p.captureId, "UNKNOWN_OUTCOME", "匹配完成但无图像字节")
            return
        }
        writer.save(p, data, writerListener)
    }

    private fun finishUnknown(outcome: StillCaptureMatcher.Outcome) {
        val p = inflightPending ?: return
        clearStillTimeout()
        inflightPending = null
        p.sensorTimestampNs = outcome.resultTimestampNs
        p.imageTimestampNs = outcome.imageTimestampNs
        p.matchMethod = outcome.method
        p.matchDeltaNs = outcome.deltaNs
        p.matchValid = false
        p.matchReason = outcome.reason
        val data = outcome.bytes
        if (data == null) {
            val msg = outcome.reason ?: "未取得可核对图像"
            arbiter.recordFailed(p.captureId, "UNKNOWN_OUTCOME", msg)
            dispatchCaptureFailed(p.captureId, "UNKNOWN_OUTCOME", msg)
        } else {
            // 有图但时间戳未能证实：保留为 UNKNOWN_OUTCOME 证据，不当作正式原图
            writer.save(p, data, writerListener)
        }
    }

    private fun clearStillTimeout() {
        stillTimeoutRunnable?.let(handler::removeCallbacks)
        stillTimeoutRunnable = null
    }

    private fun onTimeout(captureId: String) {
        val p = inflightPending ?: return
        if (p.captureId != captureId) return
        val outcome = matcher.forceUnknown(captureId, "CAPTURE_TIMEOUT")
        if (outcome != null) finishUnknown(outcome)
    }

    private val writerListener = object : StillWriter.Listener {
        override fun onSaved(record: StillRecord) {
            handler.post { arbiter.recordSaved(record.captureId, record.file.name, record.matchValid) }
            mainHandler.post { listener.onCaptureSaved(record) }
        }

        override fun onFailed(captureId: String, code: String, message: String) {
            handler.post { arbiter.recordFailed(captureId, code, message) }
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
        activeEpochId = null
        analysisSurfaceAttached = false
        analysisLeaseGate.stopAccepting()
        Log.i(
            TAG,
            "ANALYSIS_LEASE_STATS close ${analysisLeaseGate.snapshot().asLog()} " +
                "dropped=${droppedAnalysisFrames.get()}"
        )
        Log.i(
            TAG,
            "FRAME_TIMING_STATS close exact=${timingExactHits.get()} " +
                "miss=${timingMisses.get()} buffered=${timingBuffer.size()}"
        )
        generation.incrementAndGet()
        closeCallback = onClosed
        clearStillTimeout()
        precapture.cancel()?.let { id ->
            arbiter.recordFailed(id, "CAMERA_CLOSED", "相机在正式快门提交前关闭")
            dispatchCaptureFailed(id, "CAMERA_CLOSED", "相机在正式快门提交前关闭")
        }
        inflightPending?.let { p ->
            matcher.forceUnknown(p.captureId, "CAMERA_CLOSED")?.let { finishUnknown(it) }
        }
        arbiter.releaseOnCameraClose()
        runCatching { session?.stopRepeating() }
        runCatching { session?.abortCaptures() }
        runCatching { session?.close() }
        session = null
        runCatching { analysisReader?.close() }
        analysisReader = null
        analysisSize = null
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
                    mainHandler.post {
                        listener.onStatus("CAMERA_CLOSE_TIMEOUT：未收到 onClosed，按未知处理")
                    }
                    notifyClosed()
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { context.display?.rotation }.getOrNull()?.let { return it }
        }
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return wm.defaultDisplay.rotation
    }

    private fun isFrontFacing(): Boolean =
        lensFacing == CameraCharacteristics.LENS_FACING_FRONT

    private fun dispatchStatus(text: String) {
        mainHandler.post { listener.onStatus(text) }
    }

    private fun dispatchCaptureFailed(captureId: String, code: String, message: String) {
        mainHandler.post { listener.onCaptureFailed(captureId, code, message) }
    }

    private fun dispatchCaptureDuplicate(captureId: String, knownCode: String, message: String) {
        mainHandler.post { listener.onCaptureDuplicate(captureId, knownCode, message) }
    }

    private fun fail(code: String, message: String) {
        dispatchStatus("$code: $message")
        dispatchCaptureFailed("-", code, message)
    }

    companion object {
        private const val TAG = "CaptureController"
        private val NEXT_EPOCH = java.util.concurrent.atomic.AtomicLong()
        private const val STILL_TIMEOUT_MS = 3000L
        private const val PRECAPTURE_TIMEOUT_NS = 1_200_000_000L
        private const val MANUAL_AUTH_TTL_NS = 5_000_000_000L
        private const val CLOSE_TIMEOUT_MS = 1500L
        private const val MAX_LOGGED_ANALYSIS_BUNDLES = 3
    }
}
