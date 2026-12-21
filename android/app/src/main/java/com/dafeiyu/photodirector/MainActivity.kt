package com.dafeiyu.photodirector

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.view.SurfaceHolder
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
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
import com.dafeiyu.photodirector.director.CloudPreviewHttpTransport
import com.dafeiyu.photodirector.director.CloudPreviewStatus
import com.dafeiyu.photodirector.director.CloudPreviewWorkspace
import com.dafeiyu.photodirector.director.DirectorMode
import com.dafeiyu.photodirector.director.DirectorUiState
import com.dafeiyu.photodirector.director.GuidedCaptureOrchestrator
import com.dafeiyu.photodirector.director.PreviewAssetStore
import com.dafeiyu.photodirector.guidance.CustomTargetBoxMapper
import com.dafeiyu.photodirector.mode.ModeRouterActivity
import com.dafeiyu.photodirector.ui.AspectRatioSurfaceView
import com.dafeiyu.photodirector.ui.FramingOverlayView
import com.dafeiyu.photodirector.vision.FaceEvidence
import com.dafeiyu.photodirector.vision.FaceEyeEvidenceBackend
import com.dafeiyu.photodirector.vision.FaceEyeEvidenceEvaluator
import com.dafeiyu.photodirector.vision.MediaPipeEyeEvidenceDetector
import com.dafeiyu.photodirector.vision.MediaPipePoseDetector
import com.dafeiyu.photodirector.vision.OnDevicePoseObserver
import com.dafeiyu.photodirector.vision.RegisteredModelFaceEyeBackend
import com.dafeiyu.photodirector.vision.RegisteredModelPoseBackend
import com.dafeiyu.photodirector.vision.ShotEvidence
import com.dafeiyu.photodirector.vision.TechnicalShotSelector
import com.dafeiyu.photodirector.vision.UprightCropRect
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Camera2-only 主入口（兼顾 A01 手动拍照与 2027-01-15 MVP 2D 语音站位引导闭环）：
 *   Camera2 持续 YUV 分析帧 -> C OnDevicePoseObserver (fail-closed) -> B LiveGuidance
 *   -> D GuidedCaptureOrchestrator (中文 TTS + 3-2-1 倒数 + 叠加取景框 + 技术选片)
 *   -> 单在途防串图 JPEG 回执；并集成全身照导入、空景快照与即插即用云预览工作区。
 */
class MainActivity : Activity(), CaptureController.Listener {

    private lateinit var previewView: AspectRatioSurfaceView
    private lateinit var framingOverlayView: FramingOverlayView
    private lateinit var statusView: TextView
    private lateinit var guidanceBanner: TextView
    private lateinit var captureButton: Button
    private lateinit var guideToggleButton: Button
    private lateinit var switchTargetButton: Button
    private lateinit var timedFallbackButton: Button
    private lateinit var exportTrialButton: Button
    private lateinit var pickSubjectButton: Button
    private lateinit var snapSceneButton: Button
    private lateinit var cloudPreviewButton: Button
    private lateinit var shotRankButton: Button
    private lateinit var cloudPreviewCard: LinearLayout
    private lateinit var cloudPreviewImage: ImageView
    private lateinit var cloudPreviewMeta: TextView

    private lateinit var poseObserver: OnDevicePoseObserver
    private lateinit var eyeEvidenceBackend: FaceEyeEvidenceBackend
    private lateinit var orchestrator: GuidedCaptureOrchestrator
    private lateinit var previewAssetStore: PreviewAssetStore
    private lateinit var cloudWorkspace: CloudPreviewWorkspace
    private lateinit var cloudTransport: CloudPreviewHttpTransport

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "director-io-worker").apply { isDaemon = true }
    }
    private val pendingSceneSnapshot = AtomicBoolean(false)

    private var controller: CaptureController? = null
    private var preferredCameraId: String? = null
    private var surfaceReady = false
    private var analysisStreamActive = false
    private var latestGeometryRevision = 0L
    private var savedCount = 0
    private var ttsStatusSummary = "TTS 初始化中…"
    @Volatile private var lastHeadRoiHint: UprightCropRect? = null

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
        framingOverlayView = findViewById(R.id.framing_overlay)
        statusView = findViewById(R.id.status)
        statusView.movementMethod = ScrollingMovementMethod()
        guidanceBanner = findViewById(R.id.guidance_banner)
        captureButton = findViewById(R.id.btn_capture)
        guideToggleButton = findViewById(R.id.btn_guide_toggle)
        switchTargetButton = findViewById(R.id.btn_switch_target)
        timedFallbackButton = findViewById(R.id.btn_timed_fallback)
        exportTrialButton = findViewById(R.id.btn_export_trial)
        pickSubjectButton = findViewById(R.id.btn_pick_subject)
        snapSceneButton = findViewById(R.id.btn_snap_scene)
        cloudPreviewButton = findViewById(R.id.btn_cloud_preview)
        shotRankButton = findViewById(R.id.btn_shot_rank)
        cloudPreviewCard = findViewById(R.id.cloud_preview_card)
        cloudPreviewImage = findViewById(R.id.cloud_preview_image)
        cloudPreviewMeta = findViewById(R.id.cloud_preview_meta)

        captureButton.isEnabled = false
        guideToggleButton.isEnabled = false
        timedFallbackButton.isEnabled = false
        snapSceneButton.isEnabled = false

        val sessionId = "sess-${UUID.randomUUID().toString().take(8)}"
        previewAssetStore = PreviewAssetStore(this)
        cloudWorkspace = CloudPreviewWorkspace(sessionId)
        cloudTransport = CloudPreviewHttpTransport(previewAssetStore.dir())

        val modelsDir = File(filesDir, "models")
        val modelFile = File(modelsDir, "pose_landmarker_full.task")
        val mpDetector = MediaPipePoseDetector(this)
        poseObserver = OnDevicePoseObserver(
            RegisteredModelPoseBackend(
                modelFile = modelFile,
                runtimeDetector = { file, frame -> mpDetector.detect(file, frame) },
                onClose = { mpDetector.close() },
            )
        )
        val faceModelFile = File(modelsDir, "face_landmarker.task")
        val mpEyeDetector = MediaPipeEyeEvidenceDetector(this)
        eyeEvidenceBackend = RegisteredModelFaceEyeBackend(
            modelFile = faceModelFile,
            runtimeDetector = { file, jpeg, hint -> mpEyeDetector.detectFromJpeg(file, jpeg, hint) },
            onClose = { mpEyeDetector.close() },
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
            sessionId = sessionId,
            speechSink = speechSink,
            captureGateway = captureGateway,
            onStateChanged = { renderGuidanceState(it) },
        )
        renderGuidanceState(orchestrator.state)

        framingOverlayView.onTapNormalized = { nx, ny ->
            val box = CustomTargetBoxMapper.fromTap(nx, ny, orchestrator.state.standingZone)
            orchestrator.selectCustomTargetBox(box)
            cloudWorkspace.onTargetChanged()
            hideCloudPreviewCardIfCleared()
        }

        captureButton.setOnClickListener { controller?.captureStill() }
        guideToggleButton.setOnClickListener {
            if (orchestrator.state.mode == DirectorMode.IDLE) {
                orchestrator.startGuidedRound()
            } else {
                orchestrator.cancelByUser()
            }
        }
        switchTargetButton.setOnClickListener {
            orchestrator.cycleTargetPresetAndPose()
            cloudWorkspace.onTargetChanged()
            hideCloudPreviewCardIfCleared()
        }
        timedFallbackButton.setOnClickListener { orchestrator.startTimedFallbackCapture() }
        exportTrialButton.setOnClickListener { exportTrialLogs() }
        pickSubjectButton.setOnClickListener { launchSubjectPhotoPicker() }
        snapSceneButton.setOnClickListener { armSceneSnapshot() }
        cloudPreviewButton.setOnClickListener { requestCloudPreview() }
        shotRankButton.setOnClickListener { showShotRanking() }
        findViewById<Button>(R.id.btn_close_cloud_preview).setOnClickListener {
            cloudWorkspace.clearDisplayedPreview()
            cloudPreviewCard.visibility = View.GONE
        }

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
                analysisStreamActive = false
                captureButton.isEnabled = false
                guideToggleButton.isEnabled = false
                timedFallbackButton.isEnabled = false
                snapSceneButton.isEnabled = false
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

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_SUBJECT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        status("正在导入本人全身照…")
        ioExecutor.execute {
            val res = runCatching { previewAssetStore.importSubjectPhoto(this, uri) }
            runOnUiThread {
                res.onSuccess { asset ->
                    cloudWorkspace.setSubjectPhoto(asset)
                    hideCloudPreviewCardIfCleared()
                    status(
                        "已导入全身照 ${asset.assetId}（${asset.width}x${asset.height}）\n" +
                            "文件=${File(asset.filePath).name}；固定机位后点「拍空景」即可准备云预览"
                    )
                    renderGuidanceState(orchestrator.state)
                }.onFailure { e ->
                    status("导入全身照失败：${e.message}")
                }
            }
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
        pendingSceneSnapshot.set(false)
        orchestrator.onBackgrounded()
        controller?.close()
        controller = null
        analysisStreamActive = false
        captureButton.isEnabled = false
        guideToggleButton.isEnabled = false
        timedFallbackButton.isEnabled = false
        snapSceneButton.isEnabled = false
        super.onPause()
    }

    override fun onDestroy() {
        orchestrator.shutdown()
        poseObserver.close()
        runCatching { ioExecutor.execute { eyeEvidenceBackend.close() } }
        ioExecutor.shutdown()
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
                            "后摄ID=${r.preferredCameraId ?: "无"}；可点画面移框、点「开始引导」或「选全身照/拍空景」"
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
        val geoRev = bundle.frame.geometry.mappingToCanonical.mappingRevision
        val epoch = bundle.frame.cameraSessionEpochId
        val captureSceneNow = pendingSceneSnapshot.compareAndSet(true, false)
        val yuvForScene = if (captureSceneNow) bundle.frame.yuvFrame else null
        val rotForScene = bundle.frame.geometry.orientationDegrees

        if (captureSceneNow) {
            if (yuvForScene != null) {
                ioExecutor.execute {
                    val res = runCatching {
                        previewAssetStore.saveSceneSnapshot(
                            yuvFrame = yuvForScene,
                            rotationDegreesCw = rotForScene,
                            cameraEpochId = epoch,
                            geometryRevision = geoRev,
                        )
                    }
                    runOnUiThread {
                        res.onSuccess { asset ->
                            cloudWorkspace.setSceneSnapshot(asset)
                            hideCloudPreviewCardIfCleared()
                            status(
                                "已拍空景快照 ${asset.assetId}（${asset.width}x${asset.height}）\n" +
                                    "文件=${File(asset.filePath).name}；接下来可点「云预览」或「开始引导」"
                            )
                            renderGuidanceState(orchestrator.state)
                        }.onFailure { e ->
                            status("拍空景失败：${e.message}")
                        }
                    }
                }
            } else {
                runOnUiThread { status("拍空景失败：当前分析帧不含 YUV 像素数据") }
            }
        }

        runOnUiThread {
            if (geoRev != latestGeometryRevision) {
                latestGeometryRevision = geoRev
                cloudWorkspace.onCameraOrGeometryChanged(epoch, geoRev)
                hideCloudPreviewCardIfCleared()
            }
            val round = orchestrator.activeGuidanceRound()
            if (round == null) {
                lease.close()
                return@runOnUiThread
            }
            poseObserver.submitWithMeta(bundle, round, lease) { submittedRound, observation, latencyNs, lightingState ->
                runOnUiThread {
                    orchestrator.onObservation(submittedRound, observation, latencyNs, lightingState)
                }
            }
        }
    }

    private fun launchSubjectPhotoPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_SUBJECT)
        }.onFailure { e ->
            status("无法打开系统相册选择器：${e.message}")
        }
    }

    private fun armSceneSnapshot() {
        if (!analysisStreamActive || orchestrator.state.cameraEpochId.isNullOrBlank()) {
            status("分析流未就绪，暂无法拍摄空景参考快照")
            return
        }
        pendingSceneSnapshot.set(true)
        status("正在采集当前固定机位空景快照…")
    }

    private fun requestCloudPreview() {
        val epoch = orchestrator.state.cameraEpochId
        if (epoch.isNullOrBlank()) {
            status("相机尚未就绪，暂无法发起云端预览")
            return
        }
        val st = orchestrator.state
        val req = cloudWorkspace.beginRequest(
            targetBox = st.activeTargetBox,
            poseTemplateId = st.poseTemplate.id,
            poseTemplateVersion = st.poseTemplate.version,
            cameraEpochId = epoch,
            geometryRevision = latestGeometryRevision,
        )
        if (req == null) {
            status(cloudWorkspace.state.statusDetail)
            return
        }
        val subjectFile = File(cloudWorkspace.state.subjectPhoto!!.filePath)
        val sceneFile = File(cloudWorkspace.state.sceneSnapshot!!.filePath)
        status("云预览请求 rev=${req.requestRevision} 提交中…")
        ioExecutor.execute {
            val resp = cloudTransport.submit(req, subjectFile, sceneFile)
            runOnUiThread {
                val decision = cloudWorkspace.onResponse(resp)
                val ws = cloudWorkspace.state
                if (decision.displayable && !ws.displayedPreviewPath.isNullOrBlank()) {
                    val bmp = BitmapFactory.decodeFile(ws.displayedPreviewPath)
                    if (bmp != null) {
                        cloudPreviewImage.setImageBitmap(bmp)
                        cloudPreviewMeta.text = buildString {
                            append("模型=${ws.latestModelSummary ?: "?"} | rev=${resp.requestRevision}")
                            if (ws.latestStageMs.isNotEmpty()) {
                                append(" | ")
                                append(ws.latestStageMs.entries.joinToString(" ") { "${it.key}=${it.value}ms" })
                            }
                        }
                        cloudPreviewCard.visibility = View.VISIBLE
                    }
                } else {
                    cloudPreviewCard.visibility = View.GONE
                }
                val extraHint = if (resp.status == CloudPreviewStatus.UNCONFIGURED) {
                    "\n契约已落盘：${cloudTransport.latestContractFile().name}；接云端时在 preview_assets/cloud_endpoint.txt 填 1 行 URL 即可"
                } else {
                    ""
                }
                status("${ws.statusDetail}$extraHint")
                renderGuidanceState(orchestrator.state)
            }
        }
    }

    private fun showShotRanking() {
        val ranked = orchestrator.rankedSessionShots()
        if (ranked.isEmpty()) {
            val capturesDir = File(filesDir, "captures")
            val recentJpegs = capturesDir.listFiles { f -> f.isFile && f.name.endsWith(".jpg", ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                ?.take(6)
                .orEmpty()
            if (recentJpegs.isEmpty()) {
                status("技术选片：暂无已保存成片（拍照或自动引导拍摄后可在此按构图/眼部/清晰度/曝光排序）")
                return
            }
            status("正在用高分辨率头部 ROI 评估最近 ${recentJpegs.size} 张历史成片…")
            ioExecutor.execute {
                val evidences = recentJpegs.map { file ->
                    val q = runCatching { previewAssetStore.evaluateSavedStillQuality(file) }.getOrNull()
                    val face = runCatching { eyeEvidenceBackend.detect(file, hintHeadRoi = null) }
                        .getOrElse { FaceEvidence() }
                    ShotEvidence(
                        frameId = file.nameWithoutExtension,
                        compositionOk = false,
                        face = face,
                        blurLaplacianVar = q?.blurLaplacianVar,
                        clipHigh = q?.clipHigh,
                        clipLow = q?.clipLow,
                        filePath = file.absolutePath,
                        displayName = file.name,
                    )
                }
                val histRanked = TechnicalShotSelector.rankFrames(evidences)
                val lines = histRanked.map { r ->
                    "#${r.rank} ${r.displayName ?: r.frameId.take(8)} [${r.reasons.joinToString(", ")}]"
                }
                status(
                    "历史成片选片（最近 ${histRanked.size} 张，眼部 > 清晰度 > 曝光｜${eyeEvidenceBackend.statusDescription()}）：\n" +
                        lines.joinToString("\n")
                )
            }
            return
        }
        val lines = ranked.take(6).map { r ->
            "#${r.rank} ${r.displayName ?: r.frameId.take(8)} [${r.reasons.joinToString(", ")}]"
        }
        status(
            "技术选片（共 ${ranked.size} 张，构图 > 眼部 > 清晰度 > 曝光｜${eyeEvidenceBackend.statusDescription()}）：\n" +
                lines.joinToString("\n")
        )
    }

    private fun hideCloudPreviewCardIfCleared() {
        if (cloudWorkspace.state.displayedPreviewPath == null) {
            cloudPreviewCard.visibility = View.GONE
        }
    }

    private fun exportTrialLogs() {
        val (traceCsv, startsCsv) = orchestrator.exportTrialCsvs()
        val observationsJsonl = orchestrator.exportObservationJsonl()
        val obsCount = orchestrator.observationRecorder.size()
        val summary = orchestrator.recorder.summarize()
        val outDir = File(filesDir, "trials").apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val traceFile = File(outDir, "trial_${stamp}.csv")
        val startsFile = File(outDir, "trial_${stamp}_utterances.csv")
        val obsFile = File(outDir, "trial_${stamp}_observations.jsonl")
        runCatching {
            traceFile.writeText(traceCsv)
            startsFile.writeText(startsCsv)
            obsFile.writeText(observationsJsonl)
        }.onSuccess {
            status(
                "已导出试拍日志：${traceFile.name} + ${obsFile.name}\n" +
                    "frames=${summary.totalFrames} obs=$obsCount spoken=${summary.spokenCueCount}/" +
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
            val ws = cloudWorkspace.state
            val assetHint = buildString {
                append("全身照=").append(if (ws.subjectPhoto != null) "已选" else "未选")
                append(" 空景=").append(
                    when {
                        ws.sceneSnapshot == null -> "未拍"
                        ws.sceneSnapshotStale -> "过期"
                        else -> "就绪"
                    }
                )
                if (orchestrator.sessionShotCount() > 0) {
                    append(" 选片=").append(orchestrator.sessionShotCount()).append("张")
                }
            }
            val targetName = if (state.isCustomTargetBox) {
                "自定义框 / ${state.poseTemplate.displayName}"
            } else {
                "${state.preset.name} / ${state.poseTemplate.displayName}"
            }
            guidanceBanner.text =
                "${state.statusText}$fallbackHint\n" +
                "目标=$targetName (rev=${state.targetRevision}) | $assetHint\n" +
                "$ttsStatusSummary | ${poseObserver.statusDescription()}"

            state.latestObservation?.let { obs ->
                val ls = obs.leftShoulder
                val rs = obs.rightShoulder
                if (ls != null && rs != null && ls.valid && rs.valid) {
                    lastHeadRoiHint = FaceEyeEvidenceEvaluator.buildHeadRoiFromShoulders(
                        leftShoulderX = ls.x,
                        leftShoulderY = ls.y,
                        rightShoulderX = rs.x,
                        rightShoulderY = rs.y,
                    )
                }
            }

            framingOverlayView.updateOverlay(
                standingZone = state.standingZone,
                targetBox = state.activeTargetBox,
                observation = state.latestObservation,
                decision = state.latestDecision,
                countdownRemainingSec = state.countdownRemainingSec,
                label = "${state.poseTemplate.displayName}（点画面可移框）",
                custom = state.isCustomTargetBox,
            )
        }
    }

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun status(text: String) {
        runOnUiThread {
            statusView.text = text
            statusView.scrollTo(0, 0)
        }
    }

    // ------------------------------------------------------------ listener

    override fun onStatus(text: String) {
        runOnUiThread { statusView.text = text }
    }

    override fun onPreviewReady(previewWidth: Int, previewHeight: Int) {
        runOnUiThread {
            previewView.setAspectRatio(previewWidth, previewHeight)
            framingOverlayView.setAspectRatio(previewWidth, previewHeight)
            captureButton.isEnabled = true
        }
    }

    override fun onCameraEpochReady(cameraEpochId: String, clockId: String, analysisActive: Boolean) {
        runOnUiThread {
            analysisStreamActive = analysisActive
            guideToggleButton.isEnabled = true
            timedFallbackButton.isEnabled = true
            snapSceneButton.isEnabled = analysisActive
            orchestrator.onCameraEpochReady(cameraEpochId)
            cloudWorkspace.onCameraOrGeometryChanged(cameraEpochId, latestGeometryRevision)
            hideCloudPreviewCardIfCleared()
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
        val roiHint = lastHeadRoiHint
        ioExecutor.execute {
            val quality = runCatching { previewAssetStore.evaluateSavedStillQuality(record.file) }.getOrNull()
            val faceEvidence = runCatching { eyeEvidenceBackend.detect(record.file, hintHeadRoi = roiHint) }
                .getOrElse { FaceEvidence() }
            runOnUiThread {
                orchestrator.recordShotForSelection(record, quality, faceEvidence = faceEvidence)
                renderGuidanceState(orchestrator.state)
            }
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
        private const val REQ_PICK_SUBJECT = 1002
    }
}
