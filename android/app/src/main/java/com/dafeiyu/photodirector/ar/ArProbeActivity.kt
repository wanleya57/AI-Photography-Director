package com.dafeiyu.photodirector.ar

import android.Manifest
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.MotionEvent
import android.widget.Toast
import android.widget.Button
import android.widget.TextView
import com.dafeiyu.photodirector.R
import com.dafeiyu.photodirector.mode.HeadlessStillCapture
import com.dafeiyu.photodirector.capture.StillRecord

/**
 * A02 探针界面：GLSurfaceView 显示 ARCore 背景，SharedCamera 拍 JPEG。
 * 该页面用于 PoC-01 及显式启用的 PoC-02 取证。
 */
class ArProbeActivity : Activity(), ArSharedCameraController.Listener {

    private lateinit var glView: GLSurfaceView
    private lateinit var statusView: TextView
    private lateinit var controller: ArSharedCameraController
    private var savedCount = 0
    private var handoffRunning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 旋转测试入口：--es orient portrait|landscape（仅用于 PoC）
        when (intent?.getStringExtra("orient")) {
            "portrait" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "landscape" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        setContentView(R.layout.activity_ar_probe)

        glView = findViewById(R.id.ar_surface)
        statusView = findViewById(R.id.ar_status)

        glView.setEGLContextClientVersion(2)
        glView.setPreserveEGLContextOnPause(true)
        // 调试参数：adb shell am start ... --ei rot 0 --ez swap true
        val rot = intent?.getIntExtra("rot", -1) ?: -1
        val swap = intent?.getBooleanExtra("swap", false) ?: false
        val poc02OptIn = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("poc02", false) == true
        val poc02Exclusive = poc02OptIn && intent?.getBooleanExtra("poc02Exclusive", false) == true
        controller = ArSharedCameraController(this, glView, this, rot, swap, poc02OptIn, poc02Exclusive)
        glView.setRenderer(controller.renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        // Debug-only manual marker annotation. Hold the camera still between tap and next frame.
        if (poc02OptIn) {
            Toast.makeText(this, "PoC-02: hold camera and marker still before and after tap.",
                Toast.LENGTH_LONG).show()
            glView.setOnTouchListener { view, event ->
                if (event.action == MotionEvent.ACTION_UP) {
                    val id = controller.requestPoc02Sample(event.x, event.y, view.width, view.height,
                        event.eventTime)
                    if (id != null) Toast.makeText(this, "PoC-02 queued: $id", Toast.LENGTH_SHORT).show()
                    view.performClick()
                }
                true
            }
        }

        findViewById<Button>(R.id.btn_ar_capture).setOnClickListener { controller.captureStill() }
        findViewById<Button>(R.id.btn_ar_handoff).setOnClickListener {
            android.util.Log.i("ArProbe", "handoff button clicked")
            startHandoff()
        }
        if (poc02Exclusive) {
            findViewById<Button>(R.id.btn_ar_capture).isEnabled = false
            findViewById<Button>(R.id.btn_ar_handoff).isEnabled = false
        }
        findViewById<Button>(R.id.btn_ar_back).setOnClickListener {
            android.util.Log.i("ArProbe", "back button clicked")
            finish()
        }

        // 调试/自动化：--ez autoHandoff true，进入 6 秒后自动执行一次 handoff
        if (!poc02Exclusive && intent?.getBooleanExtra("autoHandoff", false) == true) {
            android.os.Handler(mainLooper).postDelayed({ startHandoff() }, 6000L)
        }

        if (!hasCameraPermission()) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    /**
     * A03 handoff：暂停 ARCore、释放相机 → Camera2 无预览拍一张 → 重新创建 AR 会话。
     * 期间空间地图连续性不保证，恢复后视为新 epoch。
     */
    private fun startHandoff() {
        if (handoffRunning) return
        handoffRunning = true
        val cameraId = controller.activeCameraId
        android.util.Log.i("ArProbe", "startHandoff camera=$cameraId")
        status("Handoff：暂停 AR、释放相机…")
        controller.stop()
        android.os.Handler(mainLooper).postDelayed({
            HeadlessStillCapture(
                this, cameraId, "AR_EXCLUSIVE_HANDOFF",
                object : HeadlessStillCapture.Listener {
                    override fun onStatus(text: String) = status(text)

                    override fun onSaved(record: StillRecord) {
                        val mb = String.format(java.util.Locale.US, "%.1f", record.sizeBytes / 1024.0 / 1024.0)
                        status(
                            "Handoff 已保存 ${record.file.name}\n" +
                                "${record.width}x${record.height}  ${mb}MB  ISO=${record.iso}"
                        )
                        restoreAr()
                    }

                    override fun onError(code: String, message: String) {
                        status("Handoff 失败[$code] $message")
                        restoreAr()
                    }
                }
            ).capture()
        }, 600L)
    }

    private fun restoreAr() {
        status("恢复 ARCore 会话（新 epoch，旧地图目标作废）…")
        controller.start()
        handoffRunning = false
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
                "${record.width}x${record.height}  ${mb}MB  ISO=${record.iso}  " +
                "sha256=${record.sha256.take(16)}…"
        )
    }

    override fun onCaptureFailed(captureId: String, code: String, message: String) {
        status("AR 拍照失败[$code] ${captureId.take(8)}: $message")
    }

    override fun onArError(code: String, message: String) {
        status("AR 错误[$code]: $message")
    }

    companion object {
        private const val REQ_CAMERA = 2001
    }
}
