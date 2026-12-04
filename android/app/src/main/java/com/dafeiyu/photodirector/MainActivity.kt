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
import com.dafeiyu.photodirector.capture.AuthorizedCaptureRequest
import com.dafeiyu.photodirector.capture.CameraClockIds
import com.dafeiyu.photodirector.capture.CapabilityProbe
import com.dafeiyu.photodirector.capture.CaptureController
import com.dafeiyu.photodirector.capture.FrameBundle
import com.dafeiyu.photodirector.capture.ImageLease
import com.dafeiyu.photodirector.capture.StillRecord
import com.dafeiyu.photodirector.director.AndroidTtsSpeechSink
import com.dafeiyu.photodirector.director.CaptureGateway
import com.dafeiyu.photodirector.director.DirectorMode
import com.dafeiyu.photodirector.director.DirectorUiState
import com.dafeiyu.photodirector.director.GuidedCaptureOrchestrator
import com.dafeiyu.photodirector.mode.ModeRouterActivity
import com.dafeiyu.photodirector.ui.AspectRatioSurfaceView
import com.dafeiyu.photodirector.vision.MediaPipePoseDetector
import com.dafeiyu.photodirector.vision.OnDevicePoseObserver
import com.dafeiyu.photodirector.vision.RegisteredModelPoseBackend
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Camera2-only 主入口（兼顾 A01 手动拍照与 2027-01-15 MVP 2D 语音站位引导闭环）：
 *   Camera2 持续 YUV 分析帧 -> C OnDevicePoseObserver (fail-closed) -> B LiveGuidance
 *   -> D GuidedCaptureOrchestrator (中文 TTS + 3-2-1 倒数) -> 单在途防串图 JPEG 回执。
 */
class MainActivity : Activity(), CaptureController.Listener {

    private lateinit var previewView: AspectRatioSurfaceView
    private lateinit var statusView: TextView
    private lateinit var guidanceBanner: TextView
    private lateinit var captureButton: Button
    private lateinit var guideToggleButton: Button
    private lateinit var switchTargetButton: Button
    private lateinit var timedFallbackButton: Button
    private lateinit var exportTrialButton: Button

    private lateinit var poseObserver: OnDevicePoseObserver
    private lateinit var orchestrator: GuidedCaptureOrchestrator

    private var controller: CaptureController? = null
    private var preferredCameraId: String? = null
    private var surfaceReady = false
    private var savedCount = 0
    private var ttsStatusSummary = "TTS 初始化中…"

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
        guidanceBanner = findViewById(R.id.guidance_banner)
        captureButton = findViewById(R.id.btn_capture)
        guideToggleButton = findViewById(R.id.btn_guide_toggle)
        switchTargetButton = findViewById(R.id.btn_switch_target)
        timedFallbackButton = findViewById(R.id.btn_timed_fallback)
        exportTrialButton = findViewById(R.id.btn_export_trial)

        captureButton.isEnabled = false
        guideToggleButton.isEnabled = false
        timedFallbackButton.isEnabled = false

        val modelFile = File(File(filesDir, "models"), "pose_landmarker_full.task")
        val mpDetector = MediaPipePoseDetector(this)
        poseObserver = OnDevicePoseObserver(
            RegisteredModelPoseBackend(
                modelFile = modelFile,
                runtimeDetector = { file, frame -> mpDetector.detect(file, frame) },
                onClose = { mpDetector.close() },
            )
        )
        val speechSink = AndroidTtsSpeechSink(this) { _, detail ->
            ttsStatusSummary = detail
            renderGuidanceState(orchestrator.state)
        }
        val captureGateway = object : CaptureGateway {
            override fun submitAuthorized(request: AuthorizedCaptureRequest) {
                val active = controller
                if (active == null) {
                    orchestrator.onCaptureFailed(request.captureRequestId, "CAMERA_CLOSED", "相机尚未就绪")
                    return
                }
                active.captureAuthorizedStill(request)
            }

            override fun cancelAuthorized(captureRequestId: String, reason: String) {
                controller?.cancelAuthorizedStill(captureRequestId, reason)
            }
        }
        orchestrator = GuidedCaptureOrchestrator(
            sessionId = "sess-${UUID.randomUUID().toString().take(8)}",
            speechSink = speechSink,
            captureGateway = captureGateway,
            onStateChanged = { renderGuidanceState(it) },
        )
        renderGuidanceState(orchestrator.state)

        captureButton.setOnClickListener { controller?.captureStill() }
        guideToggleButton.setOnClickListener {
            if (orchestrator.state.mode == DirectorMode.IDLE) {
                orchestrator.startGuidedRound()
            } else {
                orchestrator.cancelByUser()
            }
        }
        switchTargetButton.setOnClickListener { orchestrator.cycleTargetPresetAndPose() }
        timedFallbackButton.setOnClickListener { orchestrator.startTimedFallbackCapture() }
        exportTrialButton.setOnClickListener { exportTrialLogs() }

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
                controller?.onDisplayChanged()
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                captureButton.isEnabled = false
                guideToggleButton.isEnabled = false
                timedFallbackButton.isEnabled = false
                orchestrator.onBackgrounded()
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
        // 用户可能在系统设置里补授权后返回；回到前台须重新手动确认开始引导（不自动续跑旧倒数）。
        if (hasCameraPermission() && preferredCameraId == null) {
            runProbe()
        } else {
            startIfPossible()
        }
    }

    override fun onPause() {
        // 离开页面立即撤销引导/倒数并释放相机，避免旧结果触发新拍摄或与 ArProbeActivity 抢占。
        orchestrator.onBackgrounded()
        controller?.close()
        controller = null
        captureButton.isEnabled = false
        guideToggleButton.isEnabled = false
        timedFallbackButton.isEnabled = false
        super.onPause()
    }

    override fun onDestroy() {
        orchestrator.shutdown()
        poseObserver.close()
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
                            "后摄ID=${r.preferredCameraId ?: "无"}；点“开始引导”或“拍照”"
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
            context = this,
            cameraId = id,
            previewSurface = previewView.holder.surface,
            viewWidthPx = vw.coerceAtLeast(1),
            viewHeightPx = vh.coerceAtLeast(1),
            listener = this,
            analysisListener = { bundle, lease -> dispatchAnalysisFrame(bundle, lease) },
        )
        controller = c
        c.start()
    }

    private fun dispatchAnalysisFrame(bundle: FrameBundle, lease: ImageLease) {
        runOnUiThread {
            val round = orchestrator.activeGuidanceRound()
            if (round == null) {
                lease.close()
                return@runOnUiThread
            }
            poseObserver.submit(bundle, round, lease) { submittedRound, observation ->
                runOnUiThread {
                    orchestrator.onObservation(submittedRound, observation)
                }
            }
        }
    }

    private fun exportTrialLogs() {
        val (traceCsv, startsCsv) = orchestrator.exportTrialCsvs()
        val summary = orchestrator.recorder.summarize()
        val outDir = File(filesDir, "trials").apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val traceFile = File(outDir, "trial_${stamp}.csv")
        val startsFile = File(outDir, "trial_${stamp}_utterances.csv")
        runCatching {
            traceFile.writeText(traceCsv)
            startsFile.writeText(startsCsv)
        }.onSuccess {
            status(
                "已导出试拍日志：${traceFile.name}\n" +
                    "frames=${summary.totalFrames} spoken=${summary.spokenCueCount}/" +
                    "started=${summary.actuallySpokenCount} rev=${summary.directionReversalCount}"
            )
        }.onFailure { e ->
            status("导出试拍日志失败：${e.message}")
        }
    }

    private fun renderGuidanceState(state: DirectorUiState) {
        runOnUiThread {
            val running = state.mode != DirectorMode.IDLE
            guideToggleButton.text = if (running) "取消" else "开始引导"
            val fallbackHint = if (state.timedFallbackSuggested) " [建议定时单拍]" else ""
            guidanceBanner.text =
                "${state.statusText}$fallbackHint\n" +
                "目标=${state.preset.name} / ${state.poseTemplate.displayName} (rev=${state.targetRevision}) | " +
                "$ttsStatusSummary\n" +
                poseObserver.statusDescription()
        }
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

    override fun onCameraEpochReady(cameraEpochId: String, clockId: String, analysisActive: Boolean) {
        runOnUiThread {
            guideToggleButton.isEnabled = true
            timedFallbackButton.isEnabled = true
            orchestrator.onCameraEpochReady(cameraEpochId)
            when {
                !analysisActive ->
                    status("提示：当前设备三路分析流已降级为预览+JPEG，仅支持手动或定时单拍（clock=$clockId）")
                clockId == CameraClockIds.CAMERA_UNKNOWN ->
                    status("提示：当前设备相机时间戳域为 UNKNOWN，实时 2D 引导已按安全策略暂停，可使用「定时单拍」或「拍照」")
            }
        }
    }

    override fun onCaptureSaved(record: StillRecord) {
        savedCount += 1
        val mb = String.format(Locale.US, "%.1f", record.sizeBytes / 1024.0 / 1024.0)
        runOnUiThread {
            orchestrator.onCaptureSaved(record)
            statusView.text = "已保存 #$savedCount ${record.file.name}\n" +
                "request=${record.width}x${record.height} actual=${record.actualWidth}x${record.actualHeight} " +
                "${mb}MB ISO=${record.iso ?: "?"}\n" +
                "match=${record.matchMethod} valid=${record.matchValid} index=${record.indexState}\n" +
                "sha256=${record.sha256.take(16)}…"
        }
    }

    override fun onCaptureFailed(captureId: String, code: String, message: String) {
        runOnUiThread {
            orchestrator.onCaptureFailed(captureId, code, message)
            statusView.text = "失败[$code] ${captureId.take(8)}: $message"
        }
    }

    override fun onCaptureDuplicate(captureId: String, knownCode: String, message: String) {
        runOnUiThread {
            orchestrator.onCaptureDuplicate(captureId, knownCode, message)
            statusView.text = "重复请求[$knownCode] ${captureId.take(8)}: $message"
        }
    }

    companion object {
        private const val REQ_CAMERA = 1001
    }
}
