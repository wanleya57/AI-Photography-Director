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
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import com.dafeiyu.photodirector.capture.AssociationPolicy
import com.dafeiyu.photodirector.capture.GeometryMath
import com.dafeiyu.photodirector.capture.PendingCapture
import com.dafeiyu.photodirector.capture.StillCaptureMatcher
import com.dafeiyu.photodirector.capture.StillRecord
import com.dafeiyu.photodirector.capture.StillWriter
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.SharedCamera
import com.google.ar.core.TrackingState
import java.io.File
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs

/**
 * SharedCamera 采集控制器（A02/A03；按复审 F01/F02/F03/F06/F07/F08/F09/F10 重写关键路径）。
 *
 * 生命周期严格按官方 SharedCameraActivity：
 *   打开相机 → createCaptureSession（ARCore surfaces + 按需 JPEG still surface）
 *   → onConfigured：提交初始 repeating（TEMPLATE_RECORD，仅 ARCore surfaces，不含 JPEG）
 *   → onActive：切到 GL 线程单次 resume()（按 generation 互斥），成功后再注册 capture callback
 *   → 停止：先停新请求，GL 线程 pause/close，再关 Camera2，等 onClosed。
 *
 * 采集正确性：
 * - 正式 still 只允许一个在途，图像/结果按 SENSOR_TIMESTAMP 严格匹配；
 * - 没有正式请求时不复制 JPEG 字节；
 * - AR pose 关联要同时满足会话、tracking、时钟域、新鲜度和时间差，否则标无效并给 reason。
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
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cameraManager = activity.getSystemService(Activity.CAMERA_SERVICE) as CameraManager
    private val writer = StillWriter(activity)

    val backgroundRenderer = BackgroundRenderer()
    val renderer = object : GLSurfaceView.Renderer {
        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            backgroundRenderer.createOnGlThread()
            textureBoundSession = null
            session?.let { ensureTextureAndGeometryOnGlThread(it) }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES20.glViewport(0, 0, width, height)
            viewWidth = width
            viewHeight = height
            event("SURFACE ${width}x$height")
            // setDisplayGeometry 只接受 Surface.ROTATION_* 常量 0..3
            applyDisplayGeometryOnGlThread()
        }

        override fun onDrawFrame(gl: GL10?) {
            drawFrame()
        }
    }

    @Volatile private var session: Session? = null
    @Volatile private var sharedCamera: SharedCamera? = null
    private var textureBoundSession: Session? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequest: CaptureRequest? = null
    private var jpegReader: ImageReader? = null

    private var cameraId = "0"
    val activeCameraId: String get() = cameraId
    private var jpegSize = Size(1920, 1080)
    private var sensorOrientation = 0
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var timestampSource = "UNKNOWN"

    private var running = false
    private val resumeGate = SharedCameraResumeGate()
    private val stallTracker = CameraStreamStallTracker()
    @Volatile private var callbackRegistered = false
    @Volatile private var viewWidth = 0
    @Volatile private var viewHeight = 0
    private var lastRotationConstant = -1
    private var lastGeometryW = -1
    private var lastGeometryH = -1

    @Volatile private var stopping = false
    @Volatile private var inUpdate = false
    @Volatile private var sessionEpoch = 0L
    @Volatile private var generation = 0
    private val destroyed = AtomicBoolean(false)
    private var closeNotified = false
    private var closeCallback: (() -> Unit)? = null
    /** 发起 close 时的 generation；旧相机的迟到 onClosed 不得影响新 session。 */
    private var closingGeneration = -1

    // 统计（F08）：循环次数 ≠ 真实帧；只对非零且严格递增的 ARCore camera timestamp 计数
    private var loopFrames = 0
    @Volatile private var uniqueCameraTimestamps = 0L
    @Volatile private var lastCameraTimestamp = 0L
    @Volatile private var imagesAcquired = 0
    private var cpuImagesAcquired = 0
    private var cpuImagesFailed = 0
    @Volatile private var maxInflight = 0
    private var lastStatusAt = 0L
    private var lastDiagAt = 0L
    private var lastUpdateErrorAt = 0L
    private var framesAtLastStatus = 0
    @Volatile private var lastTracking = ""
    @Volatile private var lastTrackingFailure = ""
    private var lastUvValid = true
    private val cpuProbeRequested = AtomicBoolean(false)

    // 正式 still：单在途 + 严格时间戳匹配（F07）
    private var matcher = StillCaptureMatcher(0L)
    private var pending: PendingCapture? = null

    // 最近的 AR frame（供 still 关联，F09）；只保存时间戳、tracking 和本会话 epoch
    private data class ArFrameSample(
        val androidCameraTsNs: Long,
        val arTsNs: Long,
        val tracking: TrackingState,
        val epoch: Long,
        val receivedAtNs: Long
    )

    private val arFramesLock = Any()
    private val arFrames = ArrayDeque<ArFrameSample>()
    private val maxArFrames = 90

    // ------------------------------------------------------------------ 生命周期

    fun start() {
        if (running || destroyed.get()) return
        stopping = false
        closeNotified = false
        closeCallback = null
        when (val ar = ArAvailability.check(activity, false)) {
            is ArAvailability.Result.Installed -> {
                running = true
                cameraHandler.post { createArSession() }
            }
            is ArAvailability.Result.InstallRequested -> {
                listener.onStatus("ARCore 安装/更新已请求：${ar.reason}")
            }
            is ArAvailability.Result.Checking -> {
                listener.onStatus("ARCore 检查中：${ar.reason}（可稍后重试或继续 CAMERA2_ONLY）")
            }
            is ArAvailability.Result.Unsupported -> {
                listener.onStatus("AR 不可用：${ar.reason}（可继续用 CAMERA2_ONLY）")
            }
        }
    }

    /** 兼容旧调用：只发起停止，不等关闭确认。 */
    fun stop() {
        closeAsync(null)
    }

    /** 旋转/窗口变化：在 GL 线程更新 display geometry，不重建 session。 */
    fun onDisplayChanged() {
        glView.queueEvent {
            viewWidth = glView.width
            viewHeight = glView.height
            lastRotationConstant = -1
            applyDisplayGeometryOnGlThread()
        }
    }

    /** 停止并等待 CameraDevice.onClosed；回调在主线程，供 handoff 串行化使用。 */
    fun closeAsync(onClosed: (() -> Unit)?) {
        if (!running) {
            onClosed?.let { mainHandler.post(it) }
            return
        }
        running = false
        stopping = true
        closeCallback = onClosed
        val gen = generation
        closingGeneration = gen
        resumeGate.onStop(gen)
        val s = session
        val latch = CountDownLatch(1)
        // ARCore 的 pause/close 必须在 GL 线程（与 update/resume 同线程），否则 native SIGSEGV
        glView.queueEvent {
            if (textureBoundSession === s) textureBoundSession = null
            runCatching { s?.pause() }
            runCatching { s?.close() }
            latch.countDown()
        }
        cameraHandler.post {
            val glClosed = runCatching { latch.await(1500, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!glClosed) {
                event("GL_CLOSE_TIMEOUT inUpdate=$inUpdate")
                if (!inUpdate && !isGlThreadRunning()) {
                    // GL 线程已停：没有并发 update，允许在相机线程收尾
                    runCatching { s?.pause() }
                    runCatching { s?.close() }
                    event("AR_SESSION_CLOSED_ON_CAMERA_THREAD")
                }
            }
            runCatching { captureSession?.close() }
            captureSession = null
            previewRequest = null
            runCatching { jpegReader?.close() }
            jpegReader = null
            val d = cameraDevice
            cameraDevice = null
            session = null
            sharedCamera = null
            callbackRegistered = false
            pending = null
            synchronized(arFramesLock) { arFrames.clear() }
            event("STOP epoch=$sessionEpoch glClosed=$glClosed gen=$gen")
            if (d == null) {
                notifyClosed()
            } else {
                runCatching { d.close() }
                cameraHandler.postDelayed({
                    if (!closeNotified && generation == gen && closingGeneration == gen) {
                        closeNotified = true
                        event("CAMERA_CLOSE_TIMEOUT")
                        notifyClosedCallback()
                    }
                }, 1500L)
            }
        }
    }

    fun destroy() {
        destroyed.set(true)
        closeAsync {
            cameraThread.quitSafely()
            writer.close()
        }
    }

    private fun isGlThreadRunning(): Boolean = glView.isAttachedToWindow

    private fun notifyClosed() {
        if (closeNotified) return
        closeNotified = true
        notifyClosedCallback()
    }

    /** 只回调关闭完成，不退出线程：close 后对象仍可再次 start（handoff 需要）。 */
    private fun notifyClosedCallback() {
        val cb = closeCallback
        closeCallback = null
        mainHandler.post { cb?.invoke() }
    }

    // ------------------------------------------------------------------ session

    private fun createArSession() {
        if (destroyed.get() || stopping) return
        try {
            val gen = generation + 1
            generation = gen
            sessionEpoch = gen.toLong()
            resumeGate.onNewSession(gen)
            matcher = StillCaptureMatcher(sessionEpoch)
            pending = null
            imagesAcquired = 0
            maxInflight = 0
            uniqueCameraTimestamps = 0L
            lastCameraTimestamp = 0L
            lastTracking = ""
            lastTrackingFailure = ""
            synchronized(arFramesLock) { arFrames.clear() }
            val s = Session(activity, EnumSet.of(Session.Feature.SHARED_CAMERA))
            session = s
            // 不强制改 CameraConfig（F02）：默认配置优先，换配置在部分设备会持续 PAUSED
            s.configure(
                Config(s).apply {
                    depthMode = Config.DepthMode.DISABLED
                    focusMode = Config.FocusMode.AUTO
                    updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                    lightEstimationMode = Config.LightEstimationMode.AMBIENT_INTENSITY
                    planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                }
            )
            val arConfig = s.cameraConfig
            cameraId = arConfig.cameraId

            val ch = cameraManager.getCameraCharacteristics(cameraId)
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            lensFacing = ch.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK
            timestampSource =
                if (ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                ) "REALTIME" else "UNKNOWN"

            val jpegChoices = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.JPEG)?.map { intArrayOf(it.width, it.height) }
                ?: emptyList()
            val pick = GeometryMath.chooseJpegSize(jpegChoices)
            if (pick == null) {
                fail("CAPABILITY_UNAVAILABLE", "没有可用的 JPEG 输出尺寸")
                return
            }
            jpegSize = Size(pick[0], pick[1])

            jpegReader = ImageReader.newInstance(
                jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2
            ).apply {
                setOnImageAvailableListener({ r -> onImageAvailable(r) }, cameraHandler)
            }

            val shared = s.sharedCamera
            sharedCamera = shared
            // 仅把持续流式 app surface 告诉 ARCore；按需高清 JPEG 绝不加入 setAppSurfaces，
            // 否则 ARCore 的重复请求会以 30fps 编码满分辨率 JPEG，导致高通 CamX 等 HAL 在 3-4 帧后死锁。
            shared.setAppSurfaces(cameraId, emptyList())

            // 新 session 必须在 GL 线程强制重绑相机纹理并重发 display geometry：
            // 旧 session 的去重状态不能复用，否则恢复后的 epoch 拿不到 UV 变换，表现为黑屏 + GEOMETRY_UNAVAILABLE。
            glView.queueEvent {
                if (session !== s || generation != gen || stopping || destroyed.get()) return@queueEvent
                resetGlCountersForNewSession()
                textureBoundSession = null
                lastRotationConstant = -1
                lastGeometryW = -1
                lastGeometryH = -1
                ensureTextureAndGeometryOnGlThread(s)
            }

            event(
                "OPEN epoch=$sessionEpoch camera=$cameraId " +
                    "arTexture=${arConfig.textureSize.width}x${arConfig.textureSize.height} " +
                    "arImage=${arConfig.imageSize.width}x${arConfig.imageSize.height} " +
                    "jpeg=${jpegSize.width}x${jpegSize.height} depth=DISABLED ts=$timestampSource"
            )
            listener.onStatus(
                "AR 会话 epoch=$sessionEpoch camera=$cameraId " +
                    "ar=${arConfig.textureSize.width}x${arConfig.textureSize.height} " +
                    "jpeg=${jpegSize.width}x${jpegSize.height} depth=DISABLED"
            )

            val wrapped = shared.createARDeviceStateCallback(createDeviceCallback(gen), cameraHandler)
            cameraManager.openCamera(cameraId, wrapped, cameraHandler)
        } catch (e: Exception) {
            fail("AR_SESSION_FAILED", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun resetGlCountersForNewSession() {
        loopFrames = 0
        framesAtLastStatus = 0
        lastStatusAt = 0L
        lastDiagAt = 0L
        lastUpdateErrorAt = 0L
        lastUvValid = true
        uniqueCameraTimestamps = 0L
        lastCameraTimestamp = 0L
        stallTracker.reset(android.os.SystemClock.elapsedRealtime())
    }

    private fun ensureTextureAndGeometryOnGlThread(s: Session) {
        val texId = backgroundRenderer.textureId
        if (texId != -1 && textureBoundSession !== s) {
            runCatching {
                s.setCameraTextureName(texId)
                textureBoundSession = s
            }.onFailure { e ->
                Log.w(TAG, "setCameraTextureName failed: ${e.message}")
            }
        }
        applyDisplayGeometryOnGlThread()
    }

    private fun applyDisplayGeometryOnGlThread() {
        val s = session ?: return
        if (viewWidth <= 0 || viewHeight <= 0) return
        val rot = displayRotationConstant()
        if (rot == lastRotationConstant && viewWidth == lastGeometryW && viewHeight == lastGeometryH) return
        lastRotationConstant = rot
        lastGeometryW = viewWidth
        lastGeometryH = viewHeight
        runCatching { s.setDisplayGeometry(rot, viewWidth, viewHeight) }
        event("DISPLAY_GEOMETRY rotConst=$rot surface=${viewWidth}x$viewHeight")
    }

    // ------------------------------------------------------------------ camera

    private fun createDeviceCallback(gen: Int) = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (destroyed.get() || stopping || generation != gen) {
                camera.close()
                return
            }
            cameraDevice = camera
            event("DEVICE_OPENED epoch=$gen")
            createCaptureSession(camera, gen)
        }

        override fun onClosed(camera: CameraDevice) {
            if (cameraDevice === camera) cameraDevice = null
            event("DEVICE_CLOSED gen=$gen")
            // 只有当前 close 事务对应的相机才允许唤醒 handoff/停止回调；
            // 旧相机的迟到 onClosed 在新 session 开始后必须被丢弃。
            if (closingGeneration == gen && generation == gen) notifyClosed()
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            if (cameraDevice === camera) cameraDevice = null
            if (generation == gen) {
                fail("AR_CAMERA_DISCONNECTED", "camera disconnected")
                notifyClosed()
            }
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            if (cameraDevice === camera) cameraDevice = null
            if (generation == gen) {
                fail("AR_CAMERA_ERROR", "camera onError=$error")
                notifyClosed()
            }
        }
    }

    private fun createCaptureSession(camera: CameraDevice, gen: Int) {
        val shared = sharedCamera ?: return
        val reader = jpegReader ?: return
        if (destroyed.get() || stopping || generation != gen) return
        try {
            val plan = SharedCameraSurfacePlan.build(
                arCoreSurfaces = shared.arCoreSurfaces,
                stillJpegSurface = reader.surface,
            )
            shared.setAppSurfaces(cameraId, plan.appStreamingSurfaces)

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            plan.repeatingTargets.forEach { builder.addTarget(it) }
            previewRequest = builder.build()

            val wrapped = shared.createARSessionStateCallback(createSessionCallback(gen), cameraHandler)
            @Suppress("DEPRECATION")
            camera.createCaptureSession(plan.sessionOutputs, wrapped, cameraHandler)
            event(
                "SESSION_CREATING outputs=${plan.sessionOutputs.size} " +
                    "repeating=${plan.repeatingTargets.size} appStreaming=${plan.appStreamingSurfaces.size}"
            )
        } catch (e: Exception) {
            fail("AR_SESSION_CONFIG_FAILED", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun createSessionCallback(gen: Int) = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            if (destroyed.get() || stopping || generation != gen) {
                runCatching { session.close() }
                return
            }
            captureSession = session
            if (!resumeGate.onConfigured(gen)) return
            try {
                // 官方流程：onConfigured 提交仅含 ARCore surfaces 的初始 repeating；此时还不 resume
                previewRequest?.let {
                    session.setRepeatingRequest(it, metadataCallback, cameraHandler)
                }
                event("CONFIGURED repeating=true epoch=$gen")
                listener.onStatus("AR 相机已配置，等待 onActive…")
            } catch (e: Exception) {
                fail("AR_PREVIEW_FAILED", e.message ?: e.javaClass.simpleName)
            }
        }

        override fun onActive(session: CameraCaptureSession) {
            if (destroyed.get() || stopping || generation != gen) return
            if (!resumeGate.onActive(gen)) return
            event("ACTIVE epoch=$gen")
            // 统一调度到 GL 线程单次 resume，与 setCameraTextureName / update / pause / close 同线程串行。
            glView.queueEvent { resumeArCoreOnGlThread(gen) }
            glView.requestRender()
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
            if (generation != gen) return
            fail("AR_SESSION_CONFIG_FAILED", "createCaptureSession 配置失败")
        }
    }

    /** F01：resume 只能在同一 generation 的 onActive 之后、GL 线程上执行一次，成功后再注册 capture callback。 */
    private fun resumeArCoreOnGlThread(expectedGen: Int) {
        if (stopping || destroyed.get()) return
        val s = session ?: return
        val shared = sharedCamera ?: return
        if (!resumeGate.tryAcquireResume(expectedGen)) return
        try {
            ensureTextureAndGeometryOnGlThread(s)
            s.resume()
            if (!resumeGate.markResumed(expectedGen)) return
            stallTracker.reset(android.os.SystemClock.elapsedRealtime())
            shared.setCaptureCallback(metadataCallback, cameraHandler)
            callbackRegistered = true
            event("RESUME epoch=$expectedGen callback=registered")
            listener.onStatus("ARCore 已 resume（epoch=$expectedGen），等待 tracking")
        } catch (e: Exception) {
            resumeGate.markResumeFailed(expectedGen)
            fail("AR_RESUME_FAILED", e.message ?: e.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------ render

    private fun drawFrame() {
        if (stopping || destroyed.get()) return
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val gen = generation
        val s = session ?: return
        if (!resumeGate.isConfiguredAndActive(gen)) return
        ensureTextureAndGeometryOnGlThread(s)
        if (!resumeGate.isResumed(gen)) {
            if (resumeGate.isReadyToResume(gen)) {
                resumeArCoreOnGlThread(gen)
            }
            if (!resumeGate.isResumed(gen)) return
        }
        val frame: Frame = try {
            inUpdate = true
            s.update()
        } catch (e: Exception) {
            val nowErr = android.os.SystemClock.elapsedRealtime()
            if (nowErr - lastUpdateErrorAt >= 2000L) {
                lastUpdateErrorAt = nowErr
                val msg = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "session.update failed (epoch=$gen): $msg")
                event("UPDATE_ERROR epoch=$gen err=$msg")
            }
            return
        } finally {
            inUpdate = false
        }
        val now = android.os.SystemClock.elapsedRealtime()
        loopFrames++
        val camTs = frame.androidCameraTimestamp
        if (stallTracker.onCameraTimestamp(camTs, now)) {
            uniqueCameraTimestamps++
            lastCameraTimestamp = camTs
        }
        val stall = stallTracker.check(now)
        if (stall.newlyStalled) {
            Log.w(
                TAG,
                "AR camera stream stalled epoch=$gen uniqueCamTs=${stall.uniqueTimestamps} " +
                    "silentMs=${stall.silentMs} images=$imagesAcquired"
            )
            event(
                "STALL epoch=$gen uniqueCamTs=${stall.uniqueTimestamps} " +
                    "silentMs=${stall.silentMs} images=$imagesAcquired"
            )
        }
        val tracking = frame.camera.trackingState
        val failure = frame.camera.trackingFailureReason?.name ?: ""
        if (tracking.name != lastTracking || failure != lastTrackingFailure) {
            lastTracking = tracking.name
            lastTrackingFailure = failure
            event("TRACKING ${tracking.name} failure=$failure epoch=$gen")
        }
        val sample = ArFrameSample(
            androidCameraTsNs = camTs,
            arTsNs = frame.timestamp,
            tracking = tracking,
            epoch = sessionEpoch,
            receivedAtNs = android.os.SystemClock.elapsedRealtimeNanos()
        )
        synchronized(arFramesLock) {
            arFrames.addLast(sample)
            while (arFrames.size > maxArFrames) arFrames.removeFirst()
        }

        // F08：按需真正取一张 CPU image 并立刻关闭，验证 CPU 图像通路
        if (cpuProbeRequested.compareAndSet(true, false)) {
            try {
                val cpuImage = frame.acquireCameraImage()
                cpuImage.close()
                cpuImagesAcquired++
            } catch (t: Throwable) {
                cpuImagesFailed++
            }
        }

        try {
            backgroundRenderer.draw(frame)
        } catch (t: Throwable) {
            Log.e(TAG, "background draw failed", t)
        }
        val uv = if (backgroundRenderer.lastUv.isBlank()) null else
            backgroundRenderer.lastUv.split(',').mapNotNull { it.toFloatOrNull() }?.toFloatArray()
        val uvOk = GeometryMath.isFiniteUv(uv)
        if (uvOk != lastUvValid) {
            lastUvValid = uvOk
            event("UV_OK=$uvOk rotConst=$lastRotationConstant surface=${viewWidth}x$viewHeight")
        }
        if (!uvOk) {
            listener.onStatus("GEOMETRY_UNAVAILABLE：ARCore UV 无效，暂停 AR overlay/hit-test")
        }

        if (now - lastStatusAt > 500) {
            val fps = if (lastStatusAt == 0L) 0f
            else (loopFrames - framesAtLastStatus) * 1000f / (now - lastStatusAt).toFloat()
            framesAtLastStatus = loopFrames
            lastStatusAt = now
            if (stall.stalled) {
                listener.onStatus(
                    "AR 相机流停滞（${stall.silentMs / 1000}s 无新帧）| uniqueCamTs=$uniqueCameraTimestamps | " +
                        "epoch=$sessionEpoch | 可点“独占 AR”回退或“返回”"
                )
            } else {
                listener.onStatus(
                    "AR $tracking | loop ${"%.1f".format(fps)}/s | uniqueCamTs=$uniqueCameraTimestamps | " +
                        "jpeg=${jpegSize.width}x${jpegSize.height} | epoch=$sessionEpoch"
                )
            }
            // 诊断文件写盘移出 GL 线程，并限频到 2s（F10）
            if (now - lastDiagAt > 2000) {
                lastDiagAt = now
                writeDiagnostics(fps)
            }
        }
    }

    private fun writeDiagnostics(fps: Float) {
        val text = "run_epoch=$sessionEpoch\n" +
            "tracking=$lastTracking\n" +
            "tracking_failure=$lastTrackingFailure\n" +
            "loop_frames=$loopFrames\n" +
            "loop_fps=${"%.2f".format(fps)}\n" +
            "unique_camera_timestamps=$uniqueCameraTimestamps\n" +
            "last_camera_timestamp_ns=$lastCameraTimestamp\n" +
            "images_acquired=$imagesAcquired max_inflight=$maxInflight\n" +
            "cpu_images_acquired=$cpuImagesAcquired cpu_images_failed=$cpuImagesFailed\n" +
            "rot_const=$lastRotationConstant surface=${viewWidth}x${viewHeight}\n" +
            "uv_ok=$lastUvValid uv=${backgroundRenderer.lastUv.take(120)}\n" +
            "camera=$cameraId jpeg=${jpegSize.width}x${jpegSize.height}\n" +
            "timestamp_source=$timestampSource\n" +
            "received_at_ms=${System.currentTimeMillis()}\n"
        cameraHandler.post {
            runCatching { File(activity.filesDir, "ar_diag.txt").writeText(text) }
        }
    }

    // ----------------------------------------------------------------- capture

    fun captureStill() {
        cameraHandler.post { doCapture() }
    }

    private fun doCapture() {
        val s = captureSession
        val d = cameraDevice
        val r = jpegReader
        if (s == null || d == null || r == null || !resumeGate.isResumed(generation)) {
            listener.onCaptureFailed("-", "BACKPRESSURE", "AR 相机尚未就绪")
            return
        }
        if (pending != null) {
            listener.onCaptureFailed("-", "BACKPRESSURE", "已有在途拍摄")
            return
        }
        val p = PendingCapture(
            captureId = UUID.randomUUID().toString(),
            cameraId = cameraId,
            width = r.width,
            height = r.height,
            jpegOrientation = GeometryMath.jpegOrientationDegrees(
                sensorOrientation, displayRotationConstant(), lensFacing == CameraCharacteristics.LENS_FACING_FRONT
            ),
            captureMode = "SHARED_AR_NO_DEPTH",
            sessionEpoch = sessionEpoch
        )
        if (!matcher.begin(p.captureId, System.nanoTime())) {
            listener.onCaptureFailed(p.captureId, "BACKPRESSURE", "匹配器忙")
            return
        }
        pending = p
        try {
            val req = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(r.surface)
                set(CaptureRequest.JPEG_ORIENTATION, p.jpegOrientation)
                set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                setTag(p.captureId)
            }
            s.capture(req.build(), metadataCallback, cameraHandler)
            listener.onStatus("已提交 AR still ${p.captureId.take(8)} epoch=$sessionEpoch")
            cameraHandler.postDelayed({ onTimeout(p.captureId) }, STILL_TIMEOUT_MS)
        } catch (e: Exception) {
            matcher.forceUnknown(p.captureId, "CAPTURE_EXCEPTION")
            pending = null
            listener.onCaptureFailed(p.captureId, "AR_CAPTURE_REJECTED", e.message ?: e.javaClass.simpleName)
        }
    }

    private val metadataCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val tag = request.tag as? String
            if (tag != null) {
                val p = pending
                if (p != null && p.captureId == tag) {
                    p.sensorTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP)
                    p.exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                    p.iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                    p.aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                    p.afState = result.get(CaptureResult.CONTROL_AF_STATE)
                    p.resultDone = true
                    p.arAndroidCameraTsNs = lastCameraTimestamp.takeIf { it > 0 }
                    p.arFrameTsNs = synchronized(arFramesLock) { arFrames.lastOrNull()?.arTsNs }
                    associateArPose(p)
                    if (matcher.onResult(p.captureId, p.sensorTimestampNs)) finishMatched()
                }
            }
            glView.requestRender()
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: android.hardware.camera2.CaptureFailure
        ) {
            val tag = request.tag as? String ?: return
            if (pending?.captureId != tag) return
            matcher.forceUnknown(tag, "CAPTURE_FAILED")?.let { finishUnknown(it) }
        }
    }

    /** F09：只有同会话、TRACKING、同钟域、pose 新鲜且在窗口内才允许标 valid。 */
    private fun associateArPose(p: PendingCapture) {
        val stillTs = p.sensorTimestampNs
        if (stillTs == null) {
            p.arAssociationValid = false
            p.arAssociationReason = "NO_RESULT_TIMESTAMP"
            return
        }
        val candidate = synchronized(arFramesLock) {
            arFrames
                .filter { it.epoch == p.sessionEpoch && it.androidCameraTsNs > 0 }
                .minByOrNull { abs(stillTs - it.androidCameraTsNs) }
        }
        if (candidate == null) {
            p.arAssociationValid = false
            p.arAssociationReason = "NO_AR_FRAME"
            return
        }
        val delta = stillTs - candidate.androidCameraTsNs
        p.arAndroidCameraTsNs = candidate.androidCameraTsNs
        p.arFrameTsNs = candidate.arTsNs
        p.stillMinusArCamNs = delta
        p.arFrameAgeNs = android.os.SystemClock.elapsedRealtimeNanos() - candidate.receivedAtNs
        p.arTrackingState = candidate.tracking.name
        val fresh = android.os.SystemClock.elapsedRealtimeNanos() - candidate.receivedAtNs <= 200_000_000L
        val decision = AssociationPolicy.decide(
            AssociationPolicy.Context(
                sameSessionEpoch = candidate.epoch == p.sessionEpoch && p.sessionEpoch == sessionEpoch,
                trackingTrusted = candidate.tracking == TrackingState.TRACKING,
                sameClockDomain = timestampSource == "REALTIME" && candidate.androidCameraTsNs > 0,
                poseFresh = fresh,
                deltaNs = delta
            )
        )
        p.arAssociationValid = decision.valid
        p.arAssociationReason = decision.reason
    }

    private fun onImageAvailable(reader: ImageReader) {
        if (pending == null || !matcher.inFlight()) {
            // 无正式请求：排空队列并及时关闭，不复制字节（F10）
            while (true) {
                val stale = try {
                    reader.acquireNextImage()
                } catch (t: Throwable) {
                    null
                } ?: break
                imagesAcquired++
                stale.close()
            }
            return
        }
        val image = try {
            reader.acquireNextImage()
        } catch (t: Throwable) {
            null
        } ?: return
        imagesAcquired++
        maxInflight = maxOf(maxInflight, 1)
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
        val p = pending ?: return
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
        if (!writer.save(p, data, writerListener)) {
            // 背压已通过 writer 回调报告
        }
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
            listener.onCaptureFailed(p.captureId, "UNKNOWN_OUTCOME", outcome.reason ?: "未取得可核对图像")
        } else {
            writer.save(p, data, writerListener)
        }
    }

    private fun onTimeout(captureId: String) {
        if (pending?.captureId != captureId) return
        matcher.forceUnknown(captureId, "CAPTURE_TIMEOUT")?.let { finishUnknown(it) }
    }

    private val writerListener = object : StillWriter.Listener {
        override fun onSaved(record: StillRecord) {
            mainHandler.post { listener.onCaptureSaved(record) }
        }

        override fun onFailed(captureId: String, code: String, message: String) {
            mainHandler.post { listener.onCaptureFailed(captureId, code, message) }
        }
    }

    // ------------------------------------------------------------------ utils

    fun requestCpuImageProbe() {
        cpuProbeRequested.set(true)
    }

    private fun event(text: String) {
        runCatching {
            File(activity.filesDir, "ar_events.log").appendText(
                "${System.currentTimeMillis()} $text\n"
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun displayRotationConstant(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display?.let { return it.rotation }
        }
        val wm = activity.getSystemService(Activity.WINDOW_SERVICE) as WindowManager
        return wm.defaultDisplay?.rotation ?: Surface.ROTATION_0
    }

    private fun fail(code: String, message: String) {
        listener.onStatus("$code: $message")
        mainHandler.post { listener.onArError(code, message) }
    }

    companion object {
        private const val STILL_TIMEOUT_MS = 4000L
    }
}
