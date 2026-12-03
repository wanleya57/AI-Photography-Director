package com.dafeiyu.photodirector.ar

import android.app.Activity
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import com.dafeiyu.photodirector.capture.GeometryMath
import com.dafeiyu.photodirector.capture.PendingCapture
import com.dafeiyu.photodirector.capture.StillRecord
import com.dafeiyu.photodirector.capture.StillWriter
import com.dafeiyu.photodirector.capture.YuvToJpeg
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * 独占 ARCore 适配器（复审 F05）。
 *
 * 与 SharedCamera 路径的区别：使用普通 Session（非 SharedCamera），ARCore 自己持有相机；
 * 空间帧与 CPU image 来自同一 ARCore Frame，不另开 Camera2。需要高清 still 时，
 * 由调用方走 handoff：本类先 closeAsync(true) 确认 GL 线程 pause/close 完成，
 * 再交给 HeadlessStillCapture；Camera2 onClosed 后重新 start()，epoch+1，旧地图目标作废。
 *
 * 关闭没有 CameraDevice.onClosed 可用：只有 GL 线程 pause/close 的完成 ack 才算证据，
 * 超时如实返回 false，不假装已释放。
 */
class ArExclusiveController(
    private val activity: Activity,
    private val glView: GLSurfaceView,
    private val cameraId: String,
    private val listener: Listener
) {

    interface Listener {
        fun onStatus(text: String)
        fun onCpuSaved(record: StillRecord)
        fun onCpuFailed(captureId: String, code: String, message: String)
        fun onArError(code: String, message: String)
    }

    private val thread = HandlerThread("exclusive-ar").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val writer = StillWriter(activity)
    private val manager = activity.getSystemService(Activity.CAMERA_SERVICE) as CameraManager
    private val renderer = BackgroundRenderer()

    private var session: Session? = null
    private var running = false
    private var epoch = 0L
    private var frameCount = 0L
    private var uniqueFrameTs = 0L
    private var lastFrameTs = 0L
    private var tracking = "UNKNOWN"
    private var failureReason = ""
    private var poseValid = false
    private var sensorOrientation = 0
    private var frontFacing = false
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastRotation = -1
    @Volatile private var resumed = false

    private val cpuRequested = AtomicBoolean(false)
    private var cpuRequestAtMs = 0L
    private var cpuAttempts = 0

    private val glRenderer = object : GLSurfaceView.Renderer {
        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            renderer.createOnGlThread()
            session?.setCameraTextureName(renderer.textureId)
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES20.glViewport(0, 0, width, height)
            lastWidth = width
            lastHeight = height
            lastRotation = -1
            val s = session
            if (running && !resumed && s != null) {
                // 首次 onResume 早于 surface 时不能 resume(0,0)；等真实 surface 就绪再启动取帧。
                glView.queueEvent {
                    runCatching {
                        if (renderer.textureId != -1) s.setCameraTextureName(renderer.textureId)
                    }
                    runCatching { s.setDisplayGeometry(rotationConstant(), width, height) }
                    runCatching { s.resume() }
                    resumed = true
                    trace("AR_RESUME_AFTER_SURFACE", "epoch=$epoch ${width}x$height")
                }
            } else {
                applyGeometry()
            }
        }

        override fun onDrawFrame(gl: GL10?) {
            drawFrame()
        }
    }

    fun renderer(): GLSurfaceView.Renderer = glRenderer

    fun start() {
        if (running) return
        when (val ar = ArAvailability.check(activity, false)) {
            is ArAvailability.Result.Installed -> {
                try {
                    val s = Session(activity)
                    val config = Config(s).apply {
                        depthMode = Config.DepthMode.DISABLED
                        updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                        focusMode = Config.FocusMode.AUTO
                    }
                    s.configure(config)
                    session = s
                    epoch += 1
                    running = true
                    resumed = false
                    cpuRequested.set(false)
                    cpuAttempts = 0
                    val ch = manager.getCameraCharacteristics(cameraId)
                    sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                    frontFacing = ch.get(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_FRONT
                    val rotation = rotationConstant()
                    lastRotation = -1
                    val w0 = if (lastWidth > 0) lastWidth else glView.width
                    val h0 = if (lastHeight > 0) lastHeight else glView.height
                    glView.queueEvent {
                        if (w0 <= 0 || h0 <= 0) {
                            // surface 还没就绪；交给 onSurfaceChanged 启动，避免 setDisplayGeometry(0,0)。
                            trace("AR_WAIT_SURFACE", "epoch=$epoch rotation=$rotation ${w0}x$h0")
                        } else {
                            // 新 session 必须重新绑定 GL 相机纹理并 resume；只 configure 不会恢复取帧。
                            runCatching {
                                if (renderer.textureId != -1) s.setCameraTextureName(renderer.textureId)
                            }
                            runCatching { s.setDisplayGeometry(rotation, w0, h0) }
                            runCatching { s.resume() }
                            resumed = true
                            trace("AR_RESUME", "epoch=$epoch rotation=$rotation ${w0}x$h0")
                        }
                    }
                    listener.onStatus("独占 ARCore 已启动 epoch=$epoch（普通 Session，非 SharedCamera）")
                } catch (t: Throwable) {
                    listener.onArError("AR_EXCLUSIVE_START_FAILED", t.message ?: t.javaClass.simpleName)
                    runCatching { session?.close() }
                    session = null
                    running = false
                }
            }
            is ArAvailability.Result.InstallRequested -> listener.onStatus("ARCore 安装/更新已请求：${ar.reason}")
            is ArAvailability.Result.Checking -> listener.onStatus("ARCore 检查中：${ar.reason}")
            is ArAvailability.Result.Unsupported -> listener.onStatus("AR 不可用：${ar.reason}")
        }
    }

    /** 关闭并等待 GL 线程 ack；true 才代表 pause/close 已执行完成。 */
    fun closeAsync(onClosed: (Boolean) -> Unit) {
        if (!running) {
            main.post { onClosed(false) }
            return
        }
        running = false
        resumed = false
        cpuRequested.set(false)
        val s = session
        val latch = CountDownLatch(1)
        glView.queueEvent {
            runCatching { s?.pause() }
            runCatching { s?.close() }
            latch.countDown()
            trace("AR_GL_CLOSED", "epoch=$epoch")
        }
        handler.post {
            val ok = runCatching { latch.await(2000, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            session = null
            trace("AR_CLOSE_ACK", "epoch=$epoch ok=$ok")
            main.post { onClosed(ok) }
        }
    }

    fun stop() = closeAsync { }

    fun destroy() {
        closeAsync {
            thread.quitSafely()
            writer.close()
        }
    }

    fun onDisplayChanged() {
        glView.queueEvent {
            lastWidth = glView.width
            lastHeight = glView.height
            lastRotation = -1
            applyGeometry()
        }
    }

    fun captureCpuStill() {
        if (!running) {
            main.post { listener.onCpuFailed("-", "AR_NOT_RUNNING", "AR 会话未启动") }
            return
        }
        if (tracking != "TRACKING" || !poseValid) {
            main.post {
                listener.onCpuFailed("-", "AR_NOT_TRACKING", "tracking=$tracking poseValid=$poseValid")
            }
            return
        }
        cpuAttempts = 0
        cpuRequestAtMs = System.currentTimeMillis()
        cpuRequested.set(true)
        listener.onStatus("已请求 ARCore CPU image（独占路径，不打开 Camera2）")
    }

    // ------------------------------------------------------------- rendering

    private fun drawFrame() {
        val s = session ?: return
        if (!running) return
        // start() 可能在 surface 就绪前创建 session；resume 之前 update 会抛异常。
        if (!resumed) return
        val frame = try {
            s.update()
        } catch (t: Throwable) {
            listener.onArError("AR_UPDATE_FAILED", t.message ?: t.javaClass.simpleName)
            return
        }
        frameCount += 1
        val camTs = runCatching { frame.androidCameraTimestamp }.getOrDefault(-1L)
        if (camTs > 0 && camTs > lastFrameTs) {
            uniqueFrameTs += 1
            lastFrameTs = camTs
        }
        val camera = frame.camera
        tracking = camera.trackingState.name
        failureReason = runCatching { camera.trackingFailureReason.name }.getOrDefault("NONE")
        poseValid = camera.trackingState == TrackingState.TRACKING &&
            runCatching { camera.pose.translation.all { it.isFinite() } }.getOrDefault(false)

        if (frameCount % 60L == 1L) {
            trace(
                "AR_FRAME",
                "epoch=$epoch loops=$frameCount uniqueTs=$uniqueFrameTs tracking=$tracking " +
                    "failure=$failureReason poseValid=$poseValid camTs=$camTs"
            )
        }

        drawBackground(frame)

        if (cpuRequested.get() && tracking == "TRACKING") {
            tryCaptureCpuImage(frame)
        }
        if (cpuRequested.get() && System.currentTimeMillis() - cpuRequestAtMs > 2500) {
            cpuRequested.set(false)
            main.post {
                listener.onCpuFailed("-", "AR_CPU_IMAGE_TIMEOUT", "2.5s 内未取得 CPU image（attempts=$cpuAttempts）")
            }
        }
    }

    private fun drawBackground(frame: com.google.ar.core.Frame) {
        try {
            renderer.draw(frame)
        } catch (t: Throwable) {
            // 背景绘制失败不影响 tracking/CPU image；UV 有限性由 renderer.lastUvValid 记录
        }
    }

    private fun tryCaptureCpuImage(frame: com.google.ar.core.Frame) {
        cpuAttempts += 1
        val image = try {
            frame.acquireCameraImage()
        } catch (t: Throwable) {
            return
        }
        val ts = image.timestamp
        val yuv = try {
            YuvToJpeg.copyFrom(image)
        } finally {
            image.close()
        }
        if (yuv == null) {
            cpuRequested.set(false)
            main.post { listener.onCpuFailed("-", "AR_CPU_IMAGE_FORMAT", "不是 YUV_420_888") }
            return
        }
        cpuRequested.set(false)
        val arTs = frame.timestamp
        val arCamTs = runCatching { frame.androidCameraTimestamp }.getOrDefault(-1L)
        val epochAtCapture = epoch
        handler.post {
            val bytes = YuvToJpeg.encode(yuv)
            if (bytes == null) {
                main.post { listener.onCpuFailed("-", "AR_CPU_ENCODE_FAILED", "YUV→JPEG 失败") }
                return@post
            }
            val p = PendingCapture(
                captureId = UUID.randomUUID().toString(),
                cameraId = cameraId,
                width = yuv.width,
                height = yuv.height,
                jpegOrientation = GeometryMath.jpegOrientationDegrees(
                    sensorOrientation, rotationConstant(), frontFacing
                ),
                captureMode = "AR_EXCLUSIVE_CPU",
                sessionEpoch = epochAtCapture,
                sensorTimestampNs = ts,
                imageTimestampNs = ts,
                matchMethod = "AR_CPU_IMAGE_DIRECT",
                matchValid = true,
                matchReason = "SAME_AR_FRAME_CPU_IMAGE",
                arAndroidCameraTsNs = arCamTs.takeIf { it > 0 },
                arFrameTsNs = arTs,
                arAssociationValid = true,
                arAssociationReason = "SAME_AR_FRAME",
                arTrackingState = tracking
            )
            p.bytes = bytes
            writer.save(p, bytes, object : StillWriter.Listener {
                override fun onSaved(record: StillRecord) {
                    main.post { listener.onCpuSaved(record) }
                }

                override fun onFailed(captureId: String, code: String, message: String) {
                    main.post { listener.onCpuFailed(captureId, code, message) }
                }
            })
        }
    }

    // ---------------------------------------------------------------- utils

    private fun applyGeometry() {
        val s = session ?: return
        val rotation = rotationConstant()
        if (rotation == lastRotation && lastWidth == lastGeometryW && lastHeight == lastGeometryH) return
        lastRotation = rotation
        lastGeometryW = lastWidth
        lastGeometryH = lastHeight
        runCatching { s.setDisplayGeometry(rotation, lastWidth, lastHeight) }
    }

    private var lastGeometryW = -1
    private var lastGeometryH = -1

    @Suppress("DEPRECATION")
    private fun rotationConstant(): Int {
        val wm = activity.getSystemService(Activity.WINDOW_SERVICE) as WindowManager
        return wm.defaultDisplay.rotation
    }

    private fun trace(event: String, detail: String) {
        runCatching {
            val dir = File(activity.filesDir, "exclusive_ar").apply { mkdirs() }
            val obj = JSONObject()
                .put("at", utcNow())
                .put("event", event)
                .put("detail", detail)
            File(dir, "trace.jsonl").appendText(obj.toString() + "\n")
        }
    }

    private fun utcNow(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())

    fun statusLine(): String =
        "epoch=$epoch loops=$frameCount uniqueTs=$uniqueFrameTs tracking=$tracking " +
            "failure=$failureReason poseValid=$poseValid"
}
