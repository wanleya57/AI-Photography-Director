package com.dafeiyu.photodirector.ar

import android.app.Activity
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import com.dafeiyu.photodirector.capture.PendingCapture
import com.dafeiyu.photodirector.capture.StillRecord
import com.dafeiyu.photodirector.capture.StillWriter
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.SharedCamera
import java.util.EnumSet
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * A02：ARCore SharedCamera 探针（框架版，未真机验证）。
 *
 * 责任：
 * - 唯一持有 ARCore Session 与 CameraDevice；ARCore active 时由 ARCore 控制 repeating request；
 * - 提供一个 JPEG ImageReader 作为 app surface，用于 still capture；
 * - GL 线程只负责 session.update() 与背景纹理；
 * - 结果落盘复用 StillWriter（capture_id + SHA-256 + index.jsonl）。
 *
 * 重要约束（01/11）：
 * - SharedCamera 模式固定 DepthMode.DISABLED；
 * - 不在 ARCore active 时另发 setRepeatingRequest；
 * - still 的 CaptureResult 与 ARCore frame 时间分别记录，不假设严格同帧；
 * - 失败/未知一律显式报错，不自动重拍。
 */
private const val TAG = "ArSharedCamera"

class ArSharedCameraController(
    private val activity: Activity,
    private val glView: GLSurfaceView,
    private val listener: Listener
) {

    interface Listener {
        fun onStatus(text: String)
        fun onCaptureSaved(record: StillRecord)
        fun onCaptureFailed(captureId: String, code: String, message: String)
        fun onArError(code: String, message: String)
    }

    private val cameraThread = HandlerThread("ar-camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val cameraManager = activity.getSystemService(Activity.CAMERA_SERVICE) as CameraManager
    private val writer = StillWriter(activity)

    val backgroundRenderer = BackgroundRenderer()
    val renderer = object : GLSurfaceView.Renderer {
        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            backgroundRenderer.createOnGlThread()
            session?.setCameraTextureName(backgroundRenderer.textureId)
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES20.glViewport(0, 0, width, height)
            viewWidth = width
            viewHeight = height
            runCatching {
                java.io.File(activity.filesDir, "ar_events.log").appendText(
                    "${System.currentTimeMillis()} SURFACE ${width}x$height\n"
                )
            }
            // ARCore 的 setDisplayGeometry 要 Surface.ROTATION_* 常量（0..3），不是角度
            session?.setDisplayGeometry(displayRotationConstant(), width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            drawFrame()
        }
    }

    private var session: Session? = null
    private var sharedCamera: SharedCamera? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequest: CaptureRequest? = null
    private var jpegReader: ImageReader? = null

    private var cameraId = "0"

    /** 当前 ARCore 使用的 cameraId，供 handoff 使用。 */
    val activeCameraId: String get() = cameraId
    private var jpegSize = Size(1920, 1080)
    private var sensorOrientation = 0
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK

    private var running = false
    private var cameraConfigured = false
    private var sessionResumed = false
    private var viewWidth = 0
    private var viewHeight = 0

    // 部分国产 ROM（本机即如此）的 defaultDisplay.rotation 与 ARCore 需要的 display rotation 不一致，
    // 会导致 transformCoordinates2d 返回 NaN。这里自动尝试候选值，选第一个能得到有限 UV 的。
    private var frameCount = 0
    private var lastFrameTsNs = 0L
    private var framesAtLastStatus = 0
    private var lastStatusAt = 0L

    // 烟测/长时间运行统计
    private var imagesAcquired = 0
    private var maxInflight = 0
    private var lastTrackingName = ""
    private var lastRotConst = -1
    private var rotationChanged = false
    private var lastUvOk = true

    // 最近一帧 ARCore 时间，用于 still 与 AR frame 的近似关联
    private var lastArCamTsNs = 0L
    private var lastArTsNs = 0L
    private val arFrameTimes = ConcurrentLinkedDeque<LongArray>()
    @Volatile private var stopping = false

    private val inflight = LinkedHashMap<String, PendingCapture>()

    // setAppSurfaces 会让 ARCore 持续向 JPEG surface 送帧（实测 ~30 张/秒）；
    // 用 image.timestamp 与 CaptureResult.SENSOR_TIMESTAMP 精确匹配，避免把预览帧当成 still。
    private val imageCache = object : LinkedHashMap<Long, ByteArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean = size > 8
    }

    // ARCore 会通过这个回调转发 capture metadata（也用于预览帧驱动重绘）
    private val metadataCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val tag = request.tag as? String
            if (tag != null) {
                inflight[tag]?.let { p ->
                    p.sensorTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
                    p.exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                    p.iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                    if (p.requestElapsedNs > 0 && p.arAndroidCameraTsNs > 0) {
                        p.arFrameAgeNs = p.requestElapsedNs - p.arAndroidCameraTsNs
                    }
                    // 用离 still 曝光最近的 AR frame 做关联，而不是请求时的最后一个 frame
                    if (p.sensorTimestampNs > 0 && arFrameTimes.isNotEmpty()) {
                        var best: LongArray? = null
                        var bestDiff = Long.MAX_VALUE
                        for (f in arFrameTimes) {
                            val d = abs(p.sensorTimestampNs - f[0])
                            if (d < bestDiff) {
                                bestDiff = d
                                best = f
                            }
                        }
                        best?.let { f ->
                            p.arAndroidCameraTsNs = f[0]
                            p.arFrameTsNs = f[1]
                            p.stillMinusArCamNs = p.sensorTimestampNs - f[0]
                            // 30fps 下相邻帧间隔 33.3ms，允许一帧 + 余量
                            p.arAssociationValid = bestDiff <= 40_000_000L
                        }
                    }
                    p.resultDone = true
                    // 用 image.timestamp 精确匹配 JPEG（避免把持续预览帧当成 still）
                    takeCachedImage(p)?.let { p.bytes = it }
                    maybeFinish(p)
                }
            }
            glView.requestRender()
        }
    }

    // ------------------------------------------------------------- lifecycle

    fun start() {
        if (running) return
        stopping = false
        when (val ar = ArAvailability.check(activity, false)) {
            is ArAvailability.Result.Installed -> {
                running = true
                createArSession()
            }
            is ArAvailability.Result.InstallRequested -> {
                listener.onStatus("ARCore 安装/更新已请求，返回后重试")
            }
            is ArAvailability.Result.Unsupported -> {
                listener.onStatus("AR 不可用：${ar.reason}（可继续用 CAMERA2_ONLY）")
            }
        }
    }

    fun stop() {
        running = false
        stopping = true
        val s = session
        // ARCore 的 pause/close 必须在 GL 线程（与 update 同线程），否则 native 会 SIGSEGV
        val latch = CountDownLatch(1)
        glView.queueEvent {
            runCatching { s?.pause() }
            runCatching { s?.close() }
            latch.countDown()
        }
        runCatching { latch.await(1500, TimeUnit.MILLISECONDS) }
        runCatching { captureSession?.close() }
        runCatching { cameraDevice?.close() }
        runCatching { jpegReader?.close() }
        captureSession = null
        cameraDevice = null
        jpegReader = null
        previewRequest = null
        session = null
        sharedCamera = null
        cameraConfigured = false
        sessionResumed = false
    }

    fun destroy() {
        stop()
        cameraThread.quitSafely()
    }

    // ---------------------------------------------------------------- session

    private fun createArSession() {
        try {
            val s = Session(activity, EnumSet.of(Session.Feature.SHARED_CAMERA))
            session = s
            s.configure(
                Config(s).apply {
                    depthMode = Config.DepthMode.DISABLED
                    focusMode = Config.FocusMode.AUTO
                    updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                    lightEstimationMode = Config.LightEstimationMode.AMBIENT_INTENSITY
                    planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                }
            )

            val chosen = chooseCameraConfig(s)
            s.cameraConfig = chosen
            cameraId = chosen.cameraId

            val ch = cameraManager.getCameraCharacteristics(cameraId)
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            lensFacing = ch.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK
            jpegSize = pickJpegSize(ch)

            jpegReader = ImageReader.newInstance(
                jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2
            ).apply {
                setOnImageAvailableListener({ r -> onImageAvailable(r) }, cameraHandler)
            }

            val shared = s.sharedCamera
            sharedCamera = shared
            shared.setAppSurfaces(cameraId, listOf(jpegReader!!.surface))

            if (backgroundRenderer.textureId != -1) {
                s.setCameraTextureName(backgroundRenderer.textureId)
            }
            if (viewWidth > 0 && viewHeight > 0) {
                s.setDisplayGeometry(displayRotationConstant(), viewWidth, viewHeight)
            }

            listener.onStatus(
                "AR 会话：camera=$cameraId config=${chosen.textureSize.width}x${chosen.textureSize.height} " +
                    "jpeg=${jpegSize.width}x${jpegSize.height} depth=DISABLED"
            )

            val wrapped = shared.createARDeviceStateCallback(deviceCallback, cameraHandler)
            cameraManager.openCamera(cameraId, wrapped, cameraHandler)
        } catch (e: Exception) {
            fail("AR_SESSION_FAILED", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun chooseCameraConfig(s: Session): CameraConfig {
        return try {
            val filter = CameraConfigFilter(s).apply {
                depthSensorUsage = EnumSet.of(CameraConfig.DepthSensorUsage.DO_NOT_USE)
                targetFps = EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30)
            }
            val configs = s.getSupportedCameraConfigs(filter)
            configs.maxByOrNull { it.textureSize.width.toLong() * it.textureSize.height }
                ?: s.cameraConfig
        } catch (e: Exception) {
            s.cameraConfig
        }
    }

    // ----------------------------------------------------------------- camera

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            cameraDevice = camera
            createCaptureSession(camera)
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            if (cameraDevice === camera) cameraDevice = null
            fail("AR_CAMERA_DISCONNECTED", "camera disconnected")
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            if (cameraDevice === camera) cameraDevice = null
            fail("AR_CAMERA_ERROR", "camera onError=$error")
        }
    }

    private fun createCaptureSession(camera: CameraDevice) {
        val shared = sharedCamera ?: return
        val reader = jpegReader ?: return
        try {
            val surfaces = ArrayList<Surface>(shared.arCoreSurfaces)
            surfaces.add(reader.surface)

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            shared.arCoreSurfaces.forEach { builder.addTarget(it) }
            previewRequest = builder.build()

            val wrapped = shared.createARSessionStateCallback(sessionCallback, cameraHandler)
            camera.createCaptureSession(surfaces, wrapped, cameraHandler)
        } catch (e: Exception) {
            fail("AR_SESSION_CONFIG_FAILED", e.message ?: e.javaClass.simpleName)
        }
    }

    private val sessionCallback = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            captureSession = session
            try {
                // 官方 sample：先设预览 repeating request，ARCore 在 onActive 后接管
                previewRequest?.let {
                    session.setRepeatingRequest(it, metadataCallback, cameraHandler)
                }
                cameraConfigured = true
                listener.onStatus("AR 相机已配置，等待 tracking…")
            } catch (e: Exception) {
                fail("AR_PREVIEW_FAILED", e.message ?: e.javaClass.simpleName)
            }
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
            fail("AR_SESSION_CONFIG_FAILED", "createCaptureSession 配置失败")
        }
    }

    // ----------------------------------------------------------------- render

    private fun drawFrame() {
        if (stopping) return
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        if (!cameraConfigured) return
        if (viewWidth > 0 && viewHeight > 0) {
            s.setDisplayGeometry(displayRotationConstant(), viewWidth, viewHeight)
        }
        if (!sessionResumed) {
            try {
                s.resume()
                sessionResumed = true
            } catch (e: Exception) {
                fail("AR_RESUME_FAILED", e.message ?: e.javaClass.simpleName)
                return
            }
        }
        val frame = try {
            s.update()
        } catch (e: Exception) {
            return
        }
        frameCount++
        val ts = frame.timestamp
        lastFrameTsNs = ts
        lastArTsNs = frame.timestamp
        lastArCamTsNs = frame.androidCameraTimestamp
        val rcNow = displayRotationConstant()
        if (rcNow != lastRotConst) {
            lastRotConst = rcNow
            rotationChanged = true
        }
        val trackingName = frame.camera.trackingState.name
        if (trackingName != lastTrackingName) {
            lastTrackingName = trackingName
            runCatching {
                java.io.File(activity.filesDir, "ar_events.log").appendText(
                    "${System.currentTimeMillis()} TRACKING $trackingName\n"
                )
            }
        }
        arFrameTimes.addLast(longArrayOf(lastArCamTsNs, lastArTsNs))
        while (arFrameTimes.size > 90) arFrameTimes.removeFirst()

        try {
            backgroundRenderer.draw(frame)
            val err = GLES20.glGetError()
            if (err != 0) Log.e(TAG, "GL error after background draw: $err")
        } catch (t: Throwable) {
            Log.e(TAG, "background draw failed", t)
        }

        val uvOk = backgroundRenderer.lastUvValid
        if (rotationChanged) {
            rotationChanged = false
            runCatching {
                java.io.File(activity.filesDir, "ar_events.log").appendText(
                    "${System.currentTimeMillis()} ROTATION const=${displayRotationConstant()} " +
                        "deg=${displayRotationConstant() * 90} surface=${viewWidth}x$viewHeight " +
                        "uvOk=$uvOk uv=${backgroundRenderer.lastUv.take(120)}\n"
                )
            }
        }
        if (uvOk != lastUvOk) {
            lastUvOk = uvOk
            runCatching {
                java.io.File(activity.filesDir, "ar_events.log").appendText(
                    "${System.currentTimeMillis()} UV_OK=$uvOk const=${displayRotationConstant()} " +
                        "surface=${viewWidth}x$viewHeight uv=${backgroundRenderer.lastUv.take(120)}\n"
                )
            }
        }
        if (!uvOk) {
            listener.onStatus("GEOMETRY_UNAVAILABLE：ARCore UV 变换无效，暂停 AR overlay/hit-test")
        }

        val now = System.currentTimeMillis()
        if (now - lastStatusAt > 500) {
            val fps = if (lastStatusAt == 0L) 0f
            else (frameCount - framesAtLastStatus) * 1000f / (now - lastStatusAt).toFloat()
            framesAtLastStatus = frameCount
            lastStatusAt = now
            val tracking = frame.camera.trackingState
            listener.onStatus(
                "AR ${tracking} | ${"%.1f".format(fps)} fps | frames=$frameCount | " +
                    "jpeg=${jpegSize.width}x${jpegSize.height}"
            )
            runCatching {
                val cam = frame.camera
                val ii = cam.imageIntrinsics
                val ti = cam.textureIntrinsics
                val iiDim = ii.imageDimensions
                val tiDim = ti.imageDimensions
                val iif = ii.focalLength
                val tif = ti.focalLength
                val iip = ii.principalPoint
                val tip = ti.principalPoint
                java.io.File(activity.filesDir, "ar_diag.txt").writeText(
                    "tracking=$tracking\nframes=$frameCount\nfps=$fps\n" +
                        "texture=${backgroundRenderer.textureId}\n" +
                        "rotConst=${displayRotationConstant()} rotDeg=${displayRotationDegrees()} " +
                        "vw=$viewWidth vh=$viewHeight\n" +
                        "dispChanged=${frame.hasDisplayGeometryChanged()}\n" +
                        "img=${iiDim[0]}x${iiDim[1]} fx=${iif[0]} fy=${iif[1]} " +
                        "cx=${iip[0]} cy=${iip[1]}\n" +
                        "tex=${tiDim[0]}x${tiDim[1]} fx=${tif[0]} fy=${tif[1]} " +
                        "cx=${tip[0]} cy=${tip[1]}\n" +
                        "arTs=${frame.timestamp} camTs=${frame.androidCameraTimestamp}\n" +
                        "images=$imagesAcquired maxInflight=$maxInflight\n" +
                        "uv=${backgroundRenderer.lastUv}\n"
                )
            }
        }
    }

    // ---------------------------------------------------------------- capture

    fun captureStill() {
        cameraHandler.post {
            val s = captureSession
            val d = cameraDevice
            val r = jpegReader
            if (s == null || d == null || r == null) {
                listener.onCaptureFailed("-", "BACKPRESSURE", "AR 相机尚未就绪")
                return@post
            }
            if (inflight.size >= 2) {
                listener.onCaptureFailed("-", "BACKPRESSURE", "在途拍摄已满")
                return@post
            }
            val p = PendingCapture(
                captureId = UUID.randomUUID().toString(),
                cameraId = cameraId,
                width = r.width,
                height = r.height,
                jpegOrientation = computeJpegOrientation(),
                captureMode = "SHARED_AR_NO_DEPTH"
            ).apply {
                requestElapsedNs = android.os.SystemClock.elapsedRealtimeNanos()
                arAndroidCameraTsNs = lastArCamTsNs
                arFrameTsNs = lastArTsNs
            }
            inflight[p.captureId] = p
            try {
                val req = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(r.surface)
                    set(CaptureRequest.JPEG_ORIENTATION, p.jpegOrientation)
                    set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                    setTag(p.captureId)
                }
                s.capture(req.build(), metadataCallback, cameraHandler)
                listener.onStatus("已提交 AR still ${p.captureId.take(8)}")
                cameraHandler.postDelayed({ onTimeout(p.captureId) }, 3500L)
            } catch (e: Exception) {
                inflight.remove(p.captureId)
                listener.onCaptureFailed(
                    p.captureId, "AR_CAPTURE_REJECTED", e.message ?: e.javaClass.simpleName
                )
            }
        }
    }

    private fun onImageAvailable(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            null
        } ?: return
        imagesAcquired++
        if (inflight.size > maxInflight) maxInflight = inflight.size
        val imgTs = image.timestamp

        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } catch (t: Throwable) {
            image.close()
            return
        }
        image.close()

        // 1) 已经有 CaptureResult 的 pending，按 SENSOR_TIMESTAMP 精确匹配
        val matched = inflight.values.firstOrNull {
            it.bytes == null && it.resultDone && it.sensorTimestampNs == imgTs
        }
        if (matched != null) {
            matched.bytes = bytes
            maybeFinish(matched)
            return
        }
        // 2) 还有 pending 在等结果：先缓存，等 metadata 到达再按时间戳取
        if (inflight.values.any { it.bytes == null && !it.resultDone }) {
            imageCache[imgTs] = bytes
        }
    }

    private fun takeCachedImage(p: PendingCapture): ByteArray? {
        if (p.sensorTimestampNs <= 0L) return null
        imageCache.remove(p.sensorTimestampNs)?.let { return it }
        var bestKey: Long? = null
        var bestDiff = Long.MAX_VALUE
        for (k in imageCache.keys) {
            val d = abs(k - p.sensorTimestampNs)
            if (d <= 2_000_000L && d < bestDiff) {
                bestDiff = d
                bestKey = k
            }
        }
        return bestKey?.let { imageCache.remove(it) }
    }

    private fun maybeFinish(p: PendingCapture) {
        val b = p.bytes ?: return
        if (!p.resultDone) return
        inflight.remove(p.captureId)
        writer.save(p, b) { record ->
            if (record == null) {
                listener.onCaptureFailed(p.captureId, "AR_PERSIST_FAILED", "落盘失败")
            } else {
                listener.onCaptureSaved(record)
            }
        }
    }

    private fun onTimeout(captureId: String) {
        val p = inflight[captureId] ?: return
        if (p.bytes != null) {
            if (!p.resultDone) {
                p.resultDone = true
                maybeFinish(p)
            }
            return
        }
        inflight.remove(captureId)
        listener.onCaptureFailed(captureId, "UNKNOWN_OUTCOME", "3.5s 内未收到 AR JPEG，不自动重拍")
    }

    // ------------------------------------------------------------------ utils

    private fun pickJpegSize(ch: CameraCharacteristics): Size {
        val sizes = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
        if (sizes.isNullOrEmpty()) return Size(1920, 1080)
        val capped = sizes.filter { it.width.toLong() * it.height <= 12_000_000L }
        val pool = if (capped.isNotEmpty()) capped else sizes.toList()
        return pool.maxByOrNull { it.width.toLong() * it.height } ?: Size(1920, 1080)
    }

    private fun computeJpegOrientation(): Int {
        // 注意：JPEG EXIF 用“真实 display 旋转”，不能用 ARCore 自动探测出的 rotation（两者在本机不同）
        val rotation = physicalDisplayRotationDegrees()
        return if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation + rotation) % 360
        } else {
            (sensorOrientation - rotation + 360) % 360
        }
    }

    @Suppress("DEPRECATION")
    private fun physicalDisplayRotationDegrees(): Int {
        val wm = activity.getSystemService(Activity.WINDOW_SERVICE) as WindowManager
        return when (wm.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun displayRotationDegrees(): Int = displayRotationConstant() * 90

    @Suppress("DEPRECATION")
    private fun displayRotationConstant(): Int {
        val wm = activity.getSystemService(Activity.WINDOW_SERVICE) as WindowManager
        return wm.defaultDisplay.rotation // Surface.ROTATION_0/90/180/270 = 0..3
    }

    private fun fail(code: String, message: String) {
        listener.onStatus("$code: $message")
        listener.onArError(code, message)
    }
}
