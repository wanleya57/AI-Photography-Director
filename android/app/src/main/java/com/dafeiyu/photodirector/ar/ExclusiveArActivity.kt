package com.dafeiyu.photodirector.ar

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import com.dafeiyu.photodirector.R
import com.dafeiyu.photodirector.capture.StillRecord
import com.dafeiyu.photodirector.mode.HeadlessStillCapture
import com.dafeiyu.photodirector.mode.ModeRouter

/**
 * 独占 ARCore 回退探针（复审 F05）。
 *
 * 真实链路：普通 ARCore Session（非 SharedCamera）→ tracking 可用 → CPU image still
 * 或 handoff：确认 AR pause/close 完成 → Camera2 still → 等 onClosed → 新 Session（epoch+1）。
 * 任一步失败都显式停在失败状态，不把按钮名当证据。
 */
class ExclusiveArActivity : Activity(), ArExclusiveController.Listener {

    private lateinit var glView: GLSurfaceView
    private lateinit var statusView: TextView
    private lateinit var controller: ArExclusiveController
    private var state = State.IDLE
    private var savedCount = 0

    private enum class State { IDLE, AR_RUNNING, CLOSING_AR, CAMERA2, RESTORING }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ar_probe)
        glView = findViewById(R.id.ar_surface)
        statusView = findViewById(R.id.ar_status)

        glView.setEGLContextClientVersion(2)
        glView.setPreserveEGLContextOnPause(true)
        val cameraId = intent?.getStringExtra("camera_id") ?: ModeRouter.backCameraIdOrNull(this)
        if (cameraId == null) {
            finish()
            return
        }
        controller = ArExclusiveController(this, glView, cameraId, this)
        glView.setRenderer(controller.renderer())
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        findViewById<Button>(R.id.btn_ar_capture).apply {
            text = "CPU 拍照（独占）"
            setOnClickListener { controller.captureCpuStill() }
        }
        findViewById<Button>(R.id.btn_ar_handoff).apply {
            text = "Handoff→Camera2"
            setOnClickListener { startHandoff(cameraId) }
        }
        findViewById<Button>(R.id.btn_ar_back).apply {
            text = "返回"
            setOnClickListener { finish() }
        }

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
        if (hasCamera() && state == State.IDLE) {
            controller.start()
            state = State.AR_RUNNING
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        controller.onDisplayChanged()
    }

    override fun onPause() {
        // handoff 过程中不打断；其余情况停 AR，避免后台占用相机
        if (state == State.AR_RUNNING) {
            state = State.IDLE
            controller.stop()
        }
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        controller.destroy()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            controller.start()
            state = State.AR_RUNNING
        }
    }

    private fun startHandoff(cameraId: String) {
        if (state != State.AR_RUNNING) {
            status("当前状态 $state 不能 handoff")
            return
        }
        state = State.CLOSING_AR
        status("Handoff 1/3：关闭独占 AR，等待 GL 线程 pause/close 确认…")
        controller.closeAsync { ok ->
            if (!ok) {
                state = State.IDLE
                status(
                    "AR_CLOSE_TIMEOUT：未取得 GL 线程关闭确认，取消 Camera2（不盲开）。\n" +
                        "可返回后重试；本次不产生 capture。"
                )
                return@closeAsync
            }
            state = State.CAMERA2
            status("Handoff 2/3：AR 已确认关闭，Camera2 still…")
            HeadlessStillCapture(
                this, cameraId, "AR_EXCLUSIVE_HANDOFF",
                object : HeadlessStillCapture.Listener {
                    override fun onStatus(text: String) = status(text)

                    override fun onSaved(record: StillRecord) {
                        val mb = String.format(java.util.Locale.US, "%.1f", record.sizeBytes / 1024.0 / 1024.0)
                        status(
                            "Handoff 已保存 ${record.file.name}\n" +
                                "request=${record.width}x${record.height} actual=${record.actualWidth}x${record.actualHeight} " +
                                "${mb}MB ISO=${record.iso ?: "?"} match=${record.matchMethod}/${record.matchValid}"
                        )
                    }

                    override fun onError(code: String, message: String) {
                        status("Handoff Camera2 失败[$code] $message\nAR 保持关闭；可重试或退 CAMERA2_ONLY")
                    }

                    override fun onFinished() {
                        state = State.RESTORING
                        status("Handoff 3/3：Camera2 已关闭，重建独占 AR（新 epoch）…")
                        controller.start()
                        state = State.AR_RUNNING
                        status("AR 已重建：新 session，旧地图目标作废（见 trace.jsonl）")
                    }
                }
            ).capture()
        }
    }

    private fun hasCamera(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun status(text: String) {
        runOnUiThread { statusView.text = text }
    }

    override fun onStatus(text: String) {
        status(text + "\n" + controller.statusLine())
    }

    override fun onCpuSaved(record: StillRecord) {
        savedCount += 1
        status(
            "CPU 图像已保存 #$savedCount ${record.file.name}\n" +
                "${record.actualWidth}x${record.actualHeight} ${record.sizeBytes / 1024}KB\n" +
                "epoch=${record.sessionEpoch} match=${record.matchMethod}/${record.matchValid}"
        )
    }

    override fun onCpuFailed(captureId: String, code: String, message: String) {
        status("CPU 拍照失败[$code] $message")
    }

    override fun onArError(code: String, message: String) {
        status("AR 错误[$code] $message")
    }

    companion object {
        private const val REQ_CAMERA = 4001
    }
}
