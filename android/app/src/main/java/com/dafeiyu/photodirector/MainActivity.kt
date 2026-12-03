package com.dafeiyu.photodirector

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.view.SurfaceHolder
import android.widget.Button
import android.widget.TextView
import com.dafeiyu.photodirector.ar.ArProbeActivity
import com.dafeiyu.photodirector.capture.CapabilityProbe
import com.dafeiyu.photodirector.capture.CaptureController
import com.dafeiyu.photodirector.capture.StillRecord
import com.dafeiyu.photodirector.mode.ModeRouterActivity
import com.dafeiyu.photodirector.ui.AspectRatioSurfaceView
import java.util.Locale

/**
 * A01 的最小演示界面：
 * 申请权限 -> 能力探测 -> SurfaceView 预览 -> 单张 JPEG -> 私有目录落盘 + SHA-256 + index.jsonl。
 */
class MainActivity : Activity(), CaptureController.Listener {

    private lateinit var previewView: AspectRatioSurfaceView
    private lateinit var statusView: TextView
    private lateinit var captureButton: Button

    private var controller: CaptureController? = null
    private var preferredCameraId: String? = null
    private var surfaceReady = false
    private var savedCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 仅调试测试入口：--es orient portrait|landscape|reversePortrait|reverseLandscape
        when (intent?.getStringExtra("orient")) {
            "portrait" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "landscape" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            "reversePortrait" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            "reverseLandscape" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        }
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.preview)
        statusView = findViewById(R.id.status)
        captureButton = findViewById(R.id.btn_capture)
        captureButton.isEnabled = false

        captureButton.setOnClickListener { controller?.captureStill() }
        findViewById<Button>(R.id.btn_probe).setOnClickListener { runProbe() }
        findViewById<Button>(R.id.btn_ar).setOnClickListener {
            startActivity(Intent(this, ArProbeActivity::class.java))
        }
        findViewById<Button>(R.id.btn_mode).setOnClickListener {
            startActivity(Intent(this, ModeRouterActivity::class.java))
        }

        previewView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                startIfPossible()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                // A05 会在这里处理 display geometry 变化；A01 先不重建 session。
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                captureButton.isEnabled = false
                controller?.close()
                controller = null
            }
        })

        if (hasCameraPermission()) {
            runProbe()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_CAMERA) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            runProbe()
        } else {
            status("相机权限被拒绝：不打开相机、不崩溃（A01 验收项）")
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 屏幕旋转不重建 activity，避免旧 controller 未关闭又开新相机（F06）
        controller?.onDisplayChanged()
    }

    override fun onResume() {
        super.onResume()
        // 用户可能在系统设置里补授权后返回；此时重新探测并尝试开相机。
        if (hasCameraPermission() && preferredCameraId == null) {
            runProbe()
        } else {
            startIfPossible()
        }
    }

    override fun onPause() {
        // 离开页面立即释放相机，避免和 ArProbeActivity 抢 CameraDevice
        controller?.close()
        controller = null
        captureButton.isEnabled = false
        super.onPause()
    }

    override fun onDestroy() {
        controller?.close()
        controller = null
        super.onDestroy()
    }

    // ------------------------------------------------------------- actions

    private fun runProbe() {
        status("能力探测中…")
        Thread {
            val result = runCatching { CapabilityProbe.probe(this) }
            runOnUiThread {
                result.onSuccess { r ->
                    preferredCameraId = r.preferredCameraId
                    status(
                        "能力报告 ${r.file.name}\n" +
                            "后摄ID=${r.preferredCameraId ?: "无"}；点“拍照”提交 still"
                    )
                    startIfPossible()
                }.onFailure { e ->
                    status("能力探测失败：${e.message}")
                }
            }
        }.start()
    }

    private fun startIfPossible() {
        if (!surfaceReady || controller != null || !hasCameraPermission()) return
        val id = preferredCameraId ?: return
        val vw = previewView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val vh = previewView.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val c = CaptureController(
            this, id, previewView.holder.surface,
            vw.coerceAtLeast(1), vh.coerceAtLeast(1),
            this
        )
        controller = c
        c.start()
    }

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun status(text: String) {
        runOnUiThread { statusView.text = text }
    }

    // ------------------------------------------------------------ listener

    override fun onStatus(text: String) {
        runOnUiThread { statusView.text = text }
    }

    override fun onPreviewReady(previewWidth: Int, previewHeight: Int) {
        runOnUiThread {
            previewView.setAspectRatio(previewWidth, previewHeight)
            captureButton.isEnabled = true
        }
    }

    override fun onCaptureSaved(record: StillRecord) {
        savedCount += 1
        val mb = String.format(Locale.US, "%.1f", record.sizeBytes / 1024.0 / 1024.0)
        runOnUiThread {
            statusView.text = "已保存 #$savedCount ${record.file.name}\n" +
                "request=${record.width}x${record.height} actual=${record.actualWidth}x${record.actualHeight} " +
                "${mb}MB ISO=${record.iso ?: "?"}\n" +
                "match=${record.matchMethod} valid=${record.matchValid} index=${record.indexState}\n" +
                "sha256=${record.sha256.take(16)}…"
        }
    }

    override fun onCaptureFailed(captureId: String, code: String, message: String) {
        runOnUiThread {
            statusView.text = "失败[$code] ${captureId.take(8)}: $message"
        }
    }

    companion object {
        private const val REQ_CAMERA = 1001
    }
}
