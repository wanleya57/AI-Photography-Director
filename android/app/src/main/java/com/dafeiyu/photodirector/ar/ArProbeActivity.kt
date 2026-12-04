package com.dafeiyu.photodirector.ar

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.dafeiyu.photodirector.R
import com.dafeiyu.photodirector.capture.StillRecord
import com.dafeiyu.photodirector.mode.HeadlessStillCapture

/**
 * A02/A03 探针界面：GLSurfaceView 显示 ARCore 背景，SharedCamera 拍 JPEG。
 *
 * 复审 F06 修正：handoff 不再用固定 600ms 延时，而是等 CameraDevice.onClosed 后
 * 才打开 Camera2，拍完再等 headless 的 onFinished 才重建 AR。
 */
class ArProbeActivity : Activity(), ArSharedCameraController.Listener {

    private lateinit var glView: GLSurfaceView
    private lateinit var statusView: TextView
    private lateinit var controller: ArSharedCameraController
    private var savedCount = 0

    private enum class HandoffState { IDLE, CLOSING_AR, CAMERA2_CAPTURE, RESTORING }
    private var handoffState = HandoffState.IDLE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 旋转测试入口：--es orient portrait|landscape（仅用于 PoC）
        when (intent?.getStringExtra("orient")) {
            "portrait" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "landscape" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            "reverseLandscape" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            "reversePortrait" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
        }
        setContentView(R.layout.activity_ar_probe)

        glView = findViewById(R.id.ar_surface)
        statusView = findViewById(R.id.ar_status)

        glView.setEGLContextClientVersion(2)
        glView.setPreserveEGLContextOnPause(true)
        controller = ArSharedCameraController(this, glView, this)
        glView.setRenderer(controller.renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        findViewById<Button>(R.id.btn_ar_capture).setOnClickListener { controller.captureStill() }
        findViewById<Button>(R.id.btn_ar_handoff).setOnClickListener {
            android.util.Log.i("ArProbe", "handoff button clicked")
            startHandoff()
        }
        findViewById<Button>(R.id.btn_ar_exclusive).apply {
            visibility = View.VISIBLE
            setOnClickListener { switchToExclusiveAr() }
        }
        findViewById<Button>(R.id.btn_ar_back).setOnClickListener {
            android.util.Log.i("ArProbe", "back button clicked")
            finish()
        }

        // 调试/自动化：--ez autoHandoff true，进入 6 秒后自动执行一次 handoff
        if (intent?.getBooleanExtra("autoHandoff", false) == true) {
            android.os.Handler(mainLooper).postDelayed({ startHandoff() }, 6000L)
        }

        if (!hasCameraPermission()) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    /** 释放 SharedCamera 并等待 onClosed 后切换到独占 ARCore（适用于不兼容 SharedCamera 的设备）。 */
    private fun switchToExclusiveAr() {
        if (handoffState != HandoffState.IDLE) return
        handoffState = HandoffState.CLOSING_AR
        val cameraId = controller.activeCameraId
        status("正在关闭 SharedCamera，切换到独占 AR…")
        controller.closeAsync {
            handoffState = HandoffState.IDLE
            if (isFinishing || isDestroyed) return@closeAsync
            startActivity(
                Intent(this, ExclusiveArActivity::class.java)
                    .putExtra("camera_id", cameraId)
            )
            finish()
        }
    }

    /**
     * A03 handoff：closeAsync 等 onClosed → Camera2 无预览拍一张 → onFinished → 重建 AR 会话。
     * 期间地图连续性不保证，恢复后视为新 epoch。
     */
    private fun startHandoff() {
        if (handoffState != HandoffState.IDLE) return
        handoffState = HandoffState.CLOSING_AR
        val cameraId = controller.activeCameraId
        android.util.Log.i("ArProbe", "startHandoff camera=$cameraId")
        status("Handoff：关闭 AR 会话，等待 onClosed…")
        controller.closeAsync {
            if (isFinishing || isDestroyed) {
                handoffState = HandoffState.IDLE
                return@closeAsync
            }
            handoffState = HandoffState.CAMERA2_CAPTURE
            status("AR 已关闭，开始 Camera2 still…")
            HeadlessStillCapture(
                this, cameraId, "AR_EXCLUSIVE_HANDOFF",
                object : HeadlessStillCapture.Listener {
                    override fun onStatus(text: String) = status(text)

                    override fun onSaved(record: StillRecord) {
                        val mb = String.format(java.util.Locale.US, "%.1f", record.sizeBytes / 1024.0 / 1024.0)
                        status(
                            "Handoff 已保存 ${record.file.name}\n" +
                                "${record.width}x${record.height}  ${mb}MB  ISO=${record.iso ?: "?"}"
                        )
                    }

                    override fun onError(code: String, message: String) {
                        status("Handoff 失败[$code] $message")
                    }

                    override fun onFinished() {
                        restoreAr()
                    }
                }
            ).capture()
        }
    }

    private fun restoreAr() {
        if (handoffState != HandoffState.CAMERA2_CAPTURE) return
        handoffState = HandoffState.RESTORING
        status("恢复 ARCore 会话（新 epoch，旧地图目标作废）…")
        controller.start()
        handoffState = HandoffState.IDLE
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转不重建 activity，避免同时存在两个相机 owner（F06）
        controller.onDisplayChanged()
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
        if (hasCameraPermission()) {
            controller.start()
        } else {
            status("需要 CAMERA 权限")
        }
    }

    override fun onPause() {
        handoffState = HandoffState.IDLE
        controller.stop()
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
        if (requestCode != REQ_CAMERA) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            controller.start()
        } else {
            status("CAMERA 权限被拒绝：AR 探针不启动")
        }
    }

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun status(text: String) {
        android.util.Log.d("ArProbeUI", "status hash=${hashCode()} text=$text")
        runOnUiThread { statusView.text = text }
    }

    override fun onStatus(text: String) {
        status(text)
    }

    override fun onCaptureSaved(record: StillRecord) {
        savedCount += 1
        val mb = String.format(java.util.Locale.US, "%.1f", record.sizeBytes / 1024.0 / 1024.0)
        status(
            "已保存 AR #$savedCount ${record.file.name}\n" +
                "request=${record.width}x${record.height} actual=${record.actualWidth}x${record.actualHeight} " +
                "${mb}MB match=${record.matchMethod}/valid=${record.matchValid}\n" +
                "sha256=${record.sha256.take(16)}…"
        )
    }

    override fun onCaptureFailed(captureId: String, code: String, message: String) {
        status("AR 拍照失败[$code] ${captureId.take(8)}: $message")
    }

    override fun onArError(code: String, message: String) {
        android.util.Log.e("ArProbeUI", "onArError hash=${hashCode()} code=$code msg=$message", Throwable("ArProbeErrorOrigin"))
        status("AR 错误[$code]: $message")
    }

    companion object {
        private const val REQ_CAMERA = 2001
    }
}
