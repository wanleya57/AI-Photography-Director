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
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.SharedCamera
import com.google.ar.core.TrackingState
import java.util.EnumSet
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.os.SystemClock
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
    private val listener: Listener,
    private val rotationOverride: Int = -1,
    private val swapDims: Boolean = false,
    poc02OptIn: Boolean = false,
    poc02ExclusiveOptIn: Boolean = false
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
    private val poc02Enabled = poc02OptIn &&
        (activity.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private val poc02Exclusive = poc02Enabled && poc02ExclusiveOptIn
    private val poc02CameraMode = if (poc02Exclusive) "ARCORE_EXCLUSIVE" else "SHARED_CAMERA"
    private val poc02 = Poc02Sampler(java.io.File(activity.filesDir, "poc02.jsonl"))
    private val poc02Lock = Any()
    private val poc02Handler = Handler(activity.mainLooper)
    private var poc02Pending: Poc02Sampler.Tap? = null
    private var poc02Displayed: Poc02Sampler.Snapshot? = null
    private var poc02Epoch = "unstarted"
    private var poc02CameraId = "unknown"
    private var poc02Active = false
    private var poc02ArHighWater = 0L
    private var poc02CameraHighWater = 0L
    private var poc02ObservedNs = 0L
    private var poc02NewFrames = 0L
    private var poc02RepeatedFrames = 0L
    private var poc02InvalidOrderFrames = 0L
    private var poc02SurfaceRevision = 0L

    fun requestPoc02Sample(x: Float, y: Float, width: Int, height: Int, eventUptimeMs: Long): String? {
        if (!poc02Enabled) return null
        val receivedNs = SystemClock.elapsedRealtimeNanos()
        synchronized(poc02Lock) {
            val tap = Poc02Sampler.Tap(x, y, width, height, poc02Epoch, poc02CameraId, poc02Displayed,
                receivedNs, eventUptimeMs, cameraMode = poc02CameraMode)
            val rejection = when {
                !poc02Active || stopping -> "SESSION_UNAVAILABLE"
                poc02Pending != null -> "BUSY"
                else -> poc02.initialRejection(tap)
            }
            if (rejection != null) {
                recordPoc02(tap, null, null, rejection)
                return null
            }
            poc02Pending = tap
            poc02Handler.postDelayed({
                synchronized(poc02Lock) {
                    if (poc02Pending === tap) finishPoc02(null, null, "TAP_EXPIRED")
                }
            }, Poc02Sampler.MAX_WAIT_NS / 1_000_000L)
            return tap.id
        }
    }

    // All request claims and JSONL writes are serialized by poc02Lock.
    private fun finishPoc02(frame: Frame?, processed: Poc02Sampler.Snapshot?, unavailable: String? = null) {
        val tap = poc02Pending ?: return
        poc02Pending = null
        recordPoc02(tap, frame, processed, unavailable)
    }

    private fun closePoc02(reason: String) {
        if (!poc02Enabled) return
        synchronized(poc02Lock) {
            poc02Active = false
            finishPoc02(null, null, reason)
            poc02Displayed = null
        }
    }

    private fun recordPoc02(tap: Poc02Sampler.Tap, frame: Frame?,
                            processed: Poc02Sampler.Snapshot?, unavailable: String? = null) {
        try {
            val result = poc02.record(tap, frame, processed, unavailable, if (frame != null) session else null)
            Log.i(TAG, "PoC-02 terminal: $result")
            activity.runOnUiThread {
                android.widget.Toast.makeText(activity, result, android.widget.Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Log.e(TAG, "PoC-02 terminal WRITE_FAILED: ${tap.id}", e)
            activity.runOnUiThread {
                android.widget.Toast.makeText(activity, "PoC-02 write failed: ${tap.id}",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    val backgroundRenderer = BackgroundRenderer()
    val renderer = object : GLSurfaceView.Renderer {
        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            if (poc02Enabled) synchronized(poc02Lock) {
                poc02SurfaceRevision++
                poc02Displayed = null
                finishPoc02(null, null, "SURFACE_CHANGED")
            }
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            backgroundRenderer.createOnGlThread()
            backgroundRenderer.debugGradient = false
            session?.setCameraTextureName(backgroundRenderer.textureId)
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            if (poc02Enabled) synchronized(poc02Lock) {
                poc02SurfaceRevision++
                poc02Displayed = null
                finishPoc02(null, null, "SURFACE_CHANGED")
            }
            GLES20.glViewport(0, 0, width, height)
            viewWidth = width
            viewHeight = height
            runCatching {
                java.io.File(activity.filesDir, "ar_events.log").appendText(
                    "${System.currentTimeMillis()} SURFACE ${width}x$height\n"
                )
            }
            // 尺寸变化后重新探测正确的 display rotation
            rotIdx = 0
            rotLocked = false
            if (!poc02Enabled) session?.setDisplayGeometry(surfaceRotation(displayRotationDegrees()), width, height)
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
    private val rotCandidates = intArrayOf(0, 90, 270, 180)
    private var rotIdx = 0
    private var rotLocked = false

    private var frameCount = 0
    private var framesAtLastStatus = 0
    private var lastStatusAt = 0L

    // 烟测/长时间运行统计
    private var imagesAcquired = 0
    private var maxInflight = 0
    private var lastTrackingName = ""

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
        closePoc02("SESSION_STOPPED")
        val s = session
        // ARCore 的 pause/close 必须在 GL 线程（与 update 同线程），否则 native 会 SIGSEGV
        val latch = CountDownLatch(1)
        glView.queueEvent {
            if (poc02Enabled) runCatching { poc02.closeSpatial() }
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
            val s = if (poc02Exclusive) Session(activity)
                else Session(activity, EnumSet.of(Session.Feature.SHARED_CAMERA))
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
            if (poc02Enabled) synchronized(poc02Lock) {
                poc02Epoch = UUID.randomUUID().toString()
                poc02CameraId = cameraId
                poc02Active = true
                poc02Displayed = null
                poc02ArHighWater = 0L
                poc02CameraHighWater = 0L
                poc02ObservedNs = 0L
                poc02NewFrames = 0L
                poc02RepeatedFrames = 0L
                poc02InvalidOrderFrames = 0L
            }

            if (poc02Exclusive) {
                if (backgroundRenderer.textureId != -1) {
                    s.setCameraTextureName(backgroundRenderer.textureId)
                }
                cameraConfigured = true
                listener.onStatus("PoC-02 ARCore exclusive: camera=$cameraId depth=DISABLED")
                return
            }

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
            if (!poc02Enabled && viewWidth > 0 && viewHeight > 0) {
                s.setDisplayGeometry(surfaceRotation(displayRotationDegrees()), viewWidth, viewHeight)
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
        val physicalRotation = if (poc02Enabled) physicalDisplayRotationDegrees() else -1
        val rotation = if (poc02Enabled && rotationOverride < 0) physicalRotation else displayRotationDegrees()
        val epoch = if (poc02Enabled) synchronized(poc02Lock) { poc02Epoch } else null
        if (viewWidth > 0 && viewHeight > 0) {
            val w = if (swapDims) viewHeight else viewWidth
            val h = if (swapDims) viewWidth else viewHeight
            s.setDisplayGeometry(surfaceRotation(rotation), w, h)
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
        val updateStartedNs = if (poc02Enabled) SystemClock.elapsedRealtimeNanos() else 0L
        val frame = try {
            s.update()
        } catch (e: Exception) {
            if (poc02Enabled) synchronized(poc02Lock) {
                poc02Displayed = null
                poc02.breakSpatialContinuity(lastArTsNs, "SESSION_UPDATE_ERROR")
            }
            return
        }
        frameCount++
        lastArTsNs = frame.timestamp
        lastArCamTsNs = frame.androidCameraTimestamp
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

        var rendered = false
        try {
            backgroundRenderer.draw(frame)
            val err = GLES20.glGetError()
            if (err != 0) Log.e(TAG, "GL error after background draw: $err")
            rendered = err == 0
        } catch (t: Throwable) {
            Log.e(TAG, "background draw failed", t)
        }

        if (poc02Enabled) {
            try {
                observePoc02(s, frame, epoch, updateStartedNs, rotation, physicalRotation, rendered)
            } catch (e: Exception) {
                Log.e(TAG, "PoC-02 frame observation failed", e)
                synchronized(poc02Lock) {
                    if (epoch == poc02Epoch) {
                        poc02Displayed = null
                        finishPoc02(null, null, "FRAME_OBSERVATION_ERROR")
                    }
                }
            }
        }

        // 自动探测 display rotation：当前候选得到 NaN 就换下一个；成功即锁定
        if (!poc02Enabled && rotationOverride < 0 && !rotLocked) {
            if (backgroundRenderer.lastUvValid) {
                rotLocked = true
                Log.i(TAG, "display rotation locked: ${rotCandidates[rotIdx]}")
            } else if (rotIdx < rotCandidates.lastIndex) {
                rotIdx++
                Log.i(TAG, "try display rotation: ${rotCandidates[rotIdx]}")
            } else {
                rotLocked = true
                Log.w(TAG, "no valid display rotation; keep fixed UV fallback")
            }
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
                    if (poc02Exclusive) "PoC-02 exclusive" else "jpeg=${jpegSize.width}x${jpegSize.height}"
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
                val poc02Diagnostics = if (poc02Enabled) synchronized(poc02Lock) {
                    "trackingFailureReason=${cam.trackingFailureReason}\n" +
                        "poc02CameraMode=$poc02CameraMode\n" +
                        "poc02NewFrames=$poc02NewFrames repeated=$poc02RepeatedFrames " +
                        "invalidOrder=$poc02InvalidOrderFrames\n" +
                        "poc02ArHighWater=$poc02ArHighWater cameraHighWater=$poc02CameraHighWater\n" +
                        "poc02LastNewFrameAgeMs=${if (poc02ObservedNs > 0L) (SystemClock.elapsedRealtimeNanos() - poc02ObservedNs) / 1_000_000L else -1L}\n"
                } else ""
                java.io.File(activity.filesDir, "ar_diag.txt").writeText(
                    "tracking=$tracking\nframes=$frameCount\nfps=$fps\n" +
                        "texture=${backgroundRenderer.textureId}\n" +
                        "rot=$rotation vw=$viewWidth vh=$viewHeight\n" +
                        "dispChanged=${frame.hasDisplayGeometryChanged()}\n" +
                        "img=${iiDim[0]}x${iiDim[1]} fx=${iif[0]} fy=${iif[1]} " +
                        "cx=${iip[0]} cy=${iip[1]}\n" +
                        "tex=${tiDim[0]}x${tiDim[1]} fx=${tif[0]} fy=${tif[1]} " +
                        "cx=${tip[0]} cy=${tip[1]}\n" +
                        "arTs=${frame.timestamp} camTs=${frame.androidCameraTimestamp}\n" +
                        "images=$imagesAcquired maxInflight=$maxInflight\n" +
                        "uv=${backgroundRenderer.lastUv}\n" + poc02Diagnostics
                )
            }
        }
    }

    private fun observePoc02(s: Session, frame: Frame, epoch: String?, updateStartedNs: Long,
                             rotation: Int, physicalRotation: Int, rendered: Boolean) {
        synchronized(poc02Lock) {
            if (!poc02Active || stopping || session !== s || epoch != poc02Epoch) return
            val arNs = frame.timestamp
            val cameraNs = frame.androidCameraTimestamp
            val now = SystemClock.elapsedRealtimeNanos()
            val strictlyNew = arNs > poc02ArHighWater && cameraNs > poc02CameraHighWater &&
                arNs > 0L && cameraNs > 0L
            val repeated = arNs > 0L && cameraNs > 0L &&
                arNs == poc02ArHighWater && cameraNs == poc02CameraHighWater &&
                poc02Displayed?.orderValid == true
            when {
                strictlyNew -> {
                    poc02ObservedNs = now
                    poc02NewFrames++
                }
                repeated -> poc02RepeatedFrames++
                else -> poc02InvalidOrderFrames++
            }
            poc02ArHighWater = maxOf(arNs, poc02ArHighWater)
            poc02CameraHighWater = maxOf(cameraNs, poc02CameraHighWater)
            val camera = frame.camera
            val tracking = camera.trackingState
            // Diagnostic errors must not interrupt the original sampling path.
            runCatching {
                if (strictlyNew) poc02.observeSpatial(frame, poc02Epoch)
                else if (!repeated) poc02.breakSpatialContinuity(arNs)
            }.onFailure {
                poc02.breakSpatialContinuity(arNs, "SPATIAL_OBSERVATION_ERROR")
                Log.e(TAG, "PoC-02 spatial observation failed", it)
            }
            val geometry = Poc02Sampler.Geometry(viewWidth, viewHeight, rotation, physicalRotation,
                poc02SurfaceRevision, swapDims)
            val current = Poc02Sampler.Snapshot(arNs, cameraNs, poc02ObservedNs, now, geometry,
                tracking.name, if (rendered) backgroundRenderer.evidenceUv() else null,
                if (tracking == TrackingState.TRACKING) camera.pose else null, strictlyNew || repeated,
                updateStartedNs, rendered, backgroundRenderer.lastUv)
            val tap = poc02Pending
            if (tap != null) {
                when {
                    now - tap.queuedNs >= Poc02Sampler.MAX_WAIT_NS ->
                        finishPoc02(null, current, "TAP_EXPIRED")
                    geometry != tap.displayed?.geometry ->
                        finishPoc02(null, current, "VIEW_MAPPING_CHANGED")
                    updateStartedNs >= tap.queuedNs && !current.orderValid ->
                        finishPoc02(null, current, "FRAME_ORDER_INVALID")
                    updateStartedNs >= tap.queuedNs && strictlyNew ->
                        finishPoc02(frame, current)
                }
            }
            // GL draw has returned; GLSurfaceView swaps buffers outside this callback.
            poc02Displayed = current
        }
    }

    // ---------------------------------------------------------------- capture

    fun captureStill() {
        if (poc02Exclusive) return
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

    private fun displayRotationDegrees(): Int {
        if (rotationOverride >= 0) return when (rotationOverride) {
            0, 90, 180, 270 -> rotationOverride
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> -1
        }
        return rotCandidates[rotIdx]
    }

    private fun surfaceRotation(degrees: Int): Int = when (degrees) {
        90 -> Surface.ROTATION_90
        180 -> Surface.ROTATION_180
        270 -> Surface.ROTATION_270
        else -> Surface.ROTATION_0
    }

    private fun fail(code: String, message: String) {
        closePoc02(code)
        listener.onStatus("$code: $message")
        listener.onArError(code, message)
    }
}
