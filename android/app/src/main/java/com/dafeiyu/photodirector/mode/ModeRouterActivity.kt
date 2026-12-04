package com.dafeiyu.photodirector.mode

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import com.dafeiyu.photodirector.R
import com.dafeiyu.photodirector.ar.ArProbeActivity
import com.dafeiyu.photodirector.ar.ExclusiveArActivity
import com.dafeiyu.photodirector.capture.StillRecord

/**
 * A03 模式路由页：展示当前设备决策，并提供三种采集路径的入口。
 * - SharedAR：进入 A02 探针
 * - Handoff：HeadlessStillCapture（AR 释放后 Camera2 拍一张）
 * - Camera2-only：HeadlessStillCapture
 */
class ModeRouterActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var decision: ModeDecision

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mode_router)

        statusView = findViewById(R.id.mode_status)
        decision = ModeRouter.decide(this)

        findViewById<Button>(R.id.btn_mode_shared).setOnClickListener {
            startActivity(Intent(this, ArProbeActivity::class.java))
        }
        findViewById<Button>(R.id.btn_mode_handoff).setOnClickListener {
            // 复审 F05：进入真正的独占 ARCore 探针；按钮名不产生 capture 证据
            val id = ModeRouter.backCameraIdOrNull(this)
            if (id == null) {
                status("没有可用后摄：AR handoff 不可用（不假设 cameraId=0）")
                return@setOnClickListener
            }
            startActivity(
                Intent(this, ExclusiveArActivity::class.java)
                    .putExtra("camera_id", id)
                    .putExtra("decision_mode", decision.mode.wire)
            )
        }
        findViewById<Button>(R.id.btn_mode_camera2).setOnClickListener {
            runHeadless(CaptureMode.CAMERA2_ONLY)
        }
        findViewById<Button>(R.id.btn_mode_export).setOnClickListener {
            val f = ModeRouter.writeModeMatrix(this, listOf(decision))
            status("mode_matrix 已写入：\n${f.absolutePath}\n\n" + statusView.text)
        }
        findViewById<Button>(R.id.btn_mode_back).setOnClickListener { finish() }

        renderDecision()

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        // 从 AR 探针返回后重新评估（ARCore 会话可能重建）
        decision = ModeRouter.decide(this)
        renderDecision()
    }

    private fun renderDecision() {
        val reasons = decision.reasons.joinToString("\n  • ", prefix = "  • ")
        status(
            "设备：${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} " +
                "(SDK ${android.os.Build.VERSION.SDK_INT})\n" +
                "决策模式：${decision.mode.wire}\n" +
                "原因：\n$reasons\n\n" +
                "可用操作：\n" +
                "  • SharedAR 探针：验证/使用 SharedCamera\n" +
                "  • Handoff：独占 AR 探针（真实释放→Camera2→恢复，trace 可查）\n" +
                "  • Camera2-only：基础高清拍照"
        )
    }

    private fun runHeadless(mode: CaptureMode) {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            status("需要 CAMERA 权限")
            return
        }
        val cameraId = ModeRouter.backCameraIdOrNull(this)
        if (cameraId == null) {
            status("没有可用后摄，无法拍摄")
            return
        }
        status("开始 ${mode.wire} 拍摄…")
        HeadlessStillCapture(this, cameraId, mode.wire, object : HeadlessStillCapture.Listener {
            override fun onStatus(text: String) = status(text)

            override fun onSaved(record: StillRecord) {
                val mb = String.format(java.util.Locale.US, "%.1f", record.sizeBytes / 1024.0 / 1024.0)
                status(
                    "已保存 [${record.captureMode}]\n" +
                        "${record.file.name}\n" +
                        "request=${record.width}x${record.height} actual=${record.actualWidth}x${record.actualHeight} " +
                        "${mb}MB ISO=${record.iso ?: "?"}\n" +
                        "sha256=${record.sha256.take(16)}…"
                )
            }

            override fun onError(code: String, message: String) {
                status("拍摄失败[$code] $message")
            }

            override fun onFinished() {
                // 一次性拍摄已确认关闭设备；不需要额外动作
            }
        }).capture()
    }

    private fun status(text: String) {
        runOnUiThread { statusView.text = text }
    }

    companion object {
        private const val REQ_CAMERA = 3001
    }
}
