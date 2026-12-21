package com.dafeiyu.photodirector.director

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.dafeiyu.photodirector.capture.AuthorizedCaptureRequest
import com.dafeiyu.photodirector.capture.CameraClockIds
import com.dafeiyu.photodirector.capture.StillRecord
import com.dafeiyu.photodirector.guidance.BodyObservation2D
import com.dafeiyu.photodirector.guidance.CountdownPermit
import com.dafeiyu.photodirector.guidance.Framing2DConfig
import com.dafeiyu.photodirector.guidance.FramingPreset
import com.dafeiyu.photodirector.guidance.FramingTargetSpec
import com.dafeiyu.photodirector.guidance.GuidanceDecision
import com.dafeiyu.photodirector.guidance.GuidanceResetReason
import com.dafeiyu.photodirector.guidance.GuidanceRound
import com.dafeiyu.photodirector.guidance.GuidanceTimer
import com.dafeiyu.photodirector.guidance.GuidanceTrialRecorder
import com.dafeiyu.photodirector.guidance.LiveGuidance
import com.dafeiyu.photodirector.guidance.NormalizedBox
import com.dafeiyu.photodirector.guidance.StandingZoneNorm
import com.dafeiyu.photodirector.guidance.TargetBoxRecommender
import com.dafeiyu.photodirector.vision.EyeState
import com.dafeiyu.photodirector.vision.FaceEvidence
import com.dafeiyu.photodirector.vision.HalfBodyPoseAssessor
import com.dafeiyu.photodirector.vision.LumaQuality
import com.dafeiyu.photodirector.vision.ObservationExportRecorder
import com.dafeiyu.photodirector.vision.PoseTemplateSpec
import com.dafeiyu.photodirector.vision.ShotEvidence
import com.dafeiyu.photodirector.vision.ShotRanking
import com.dafeiyu.photodirector.vision.TechnicalShotSelector
import java.util.UUID

interface SpeechSink {
    fun flush()
    fun speak(text: String, utteranceId: String, onStarted: (startedAtNs: Long) -> Unit)
    fun shutdown() {}
}

interface CaptureGateway {
    fun submitAuthorized(request: AuthorizedCaptureRequest)
    fun cancelAuthorized(captureRequestId: String, reason: String = "用户取消")
}

internal interface OrchestratorScheduler : GuidanceTimer {
    fun postDelayed(delayMs: Long, task: Runnable)
}

internal class MainLooperScheduler : OrchestratorScheduler {
    private val handler = Handler(Looper.getMainLooper())

    override fun nowNs(): Long = SystemClock.elapsedRealtimeNanos()

    override fun postAt(deadlineNs: Long, task: Runnable) {
        val remaining = (deadlineNs - nowNs()).coerceAtLeast(0L)
        val wholeMs = remaining / 1_000_000L
        handler.postDelayed(task, wholeMs + if (remaining % 1_000_000L == 0L) 0L else 1L)
    }

    override fun postDelayed(delayMs: Long, task: Runnable) {
        handler.postDelayed(task, delayMs.coerceAtLeast(0L))
    }

    override fun remove(task: Runnable) {
        handler.removeCallbacks(task)
    }
}

enum class DirectorMode {
    IDLE,
    GUIDED_ON_DEVICE,
    TIMED_FALLBACK,
}

data class DirectorUiState(
    val mode: DirectorMode = DirectorMode.IDLE,
    val cameraEpochId: String? = null,
    val preset: FramingPreset = FramingPreset.CENTER_HALF_BODY,
    val poseTemplate: PoseTemplateSpec = HalfBodyPoseAssessor.FRONT_RELAXED,
    val targetRevision: Long = 0L,
    val roundId: String? = null,
    val countdownRemainingSec: Int? = null,
    val pendingCaptureRequestId: String? = null,
    val timedFallbackSuggested: Boolean = false,
    val latestDecision: GuidanceDecision? = null,
    val statusText: String = "待命：点击「开始引导」进入 2D 语音站位引导",
    val standingZone: StandingZoneNorm = StandingZoneNorm(0.15, 0.85, confirmed = true),
    val activeTargetBox: NormalizedBox = NormalizedBox(0.30, 0.14, 0.70, 0.86),
    val isCustomTargetBox: Boolean = false,
    val latestObservation: BodyObservation2D? = null,
    val recommendedShotSummary: String? = null,
)

/**
 * D-layer end-to-end MVP session orchestrator (strictly single-threaded on the owner/main thread):
 *   A AnalysisFrame -> C BodyObservation2D -> B LiveGuidance -> Chinese TTS + 3-2-1 countdown
 *   -> AuthorizedCaptureRequest -> single Camera2 owner -> StillRecord receipt reconciliation.
 */
class GuidedCaptureOrchestrator internal constructor(
    private val sessionId: String,
    private val speechSink: SpeechSink,
    private val captureGateway: CaptureGateway,
    private val scheduler: OrchestratorScheduler,
    config: Framing2DConfig = Framing2DConfig(),
    private val clockId: String = CameraClockIds.ANDROID_ELAPSED_REALTIME,
    private val countdownSeconds: Int = 3,
    private val countdownStepMs: Long = 1000L,
    private val standingZone: StandingZoneNorm = StandingZoneNorm(0.15, 0.85, confirmed = true),
    private val requirePoseAssessment: Boolean = true,
    private val onStateChanged: (DirectorUiState) -> Unit = {},
) {
    constructor(
        sessionId: String,
        speechSink: SpeechSink,
        captureGateway: CaptureGateway,
        config: Framing2DConfig = Framing2DConfig(),
        requirePoseAssessment: Boolean = true,
        onStateChanged: (DirectorUiState) -> Unit = {},
    ) : this(
        sessionId = sessionId,
        speechSink = speechSink,
        captureGateway = captureGateway,
        scheduler = MainLooperScheduler(),
        config = config,
        requirePoseAssessment = requirePoseAssessment,
        onStateChanged = onStateChanged,
    )

    init {
        require(sessionId.isNotBlank()) { "sessionId must be non-blank" }
        require(countdownSeconds >= 1) { "countdownSeconds must be >= 1" }
        require(countdownStepMs >= 1L) { "countdownStepMs must be >= 1ms" }
    }

    private class ActiveGuidedCountdown(
        val round: GuidanceRound,
        val permit: CountdownPermit,
        var pendingTask: Runnable? = null,
        var remainingSec: Int = 0,
    )

    private val recommender = TargetBoxRecommender()
    val recorder = GuidanceTrialRecorder()
    val observationRecorder = ObservationExportRecorder()

    private val presets = listOf(
        FramingPreset.CENTER_HALF_BODY,
        FramingPreset.RULE_OF_THIRDS_LEFT,
        FramingPreset.RULE_OF_THIRDS_RIGHT,
    )
    private val templates = HalfBodyPoseAssessor.DEFAULT_TEMPLATES
    private var presetIndex = 0
    private var templateIndex = 0
    private var customTargetBox: NormalizedBox? = null

    private var roundSeq = 0L
    private var activeCameraEpochId: String? = null
    private var activeRound: GuidanceRound? = null
    private var activeTarget: FramingTargetSpec? = null
    private var activeMode: DirectorMode = DirectorMode.IDLE
    private var activeCountdown: ActiveGuidedCountdown? = null
    private var fallbackTask: Runnable? = null
    private var fallbackRemainingSec: Int? = null
    private var pendingCaptureRequestId: String? = null
    private var suppressNextResetFlush = false
    private var currentObsTimestampNs: Long? = null
    private var lastObsTimestampNs: Long = 0L
    private var latestObservation: BodyObservation2D? = null
    private val trackedRequestIds = LinkedHashSet<String>()
    private val requestCompositionOk = HashMap<String, Boolean>()
    private val sessionShots = LinkedHashMap<String, ShotEvidence>()

    var state: DirectorUiState = DirectorUiState(
        standingZone = standingZone,
        activeTargetBox = previewBoxForPreset(FramingPreset.CENTER_HALF_BODY),
    )
        private set

    private val live = LiveGuidance(config, clockId, scheduler) { round, decision ->
        handleLiveDecision(round, decision)
    }

    fun activeGuidanceRound(): GuidanceRound? =
        if (activeMode == DirectorMode.GUIDED_ON_DEVICE && pendingCaptureRequestId == null) activeRound else null

    /** Update active camera epoch; changing epoch revokes any in-flight round/countdown immediately. */
    fun onCameraEpochReady(cameraEpochId: String) {
        val previous = activeCameraEpochId
        if (previous != null && previous != cameraEpochId && activeMode != DirectorMode.IDLE) {
            cancelInternal(GuidanceResetReason.CAMERA_REOPENED, "相机会话已切换，旧引导与倒数已撤销")
        }
        activeCameraEpochId = cameraEpochId
        updateState(cameraEpochId = cameraEpochId)
    }

    /** Start a fresh user-confirmed on-device 2D guidance round. */
    fun startGuidedRound(): GuidanceRound? {
        val epoch = activeCameraEpochId
        if (epoch.isNullOrBlank()) {
            updateState(statusText = "相机尚未就绪，暂无法开始引导")
            return null
        }
        cancelFallbackCountdown(flushSpeech = true)
        cancelGuidedCountdown(flushSpeech = false)
        cancelPendingCapture("开始新一轮引导")

        val roundId = "round_${++roundSeq}"
        val target = buildTarget(roundId)
        activeTarget = target
        activeMode = DirectorMode.GUIDED_ON_DEVICE
        latestObservation = null
        val round = live.start(target, epoch)
        activeRound = round
        updateState(
            mode = DirectorMode.GUIDED_ON_DEVICE,
            cameraEpochId = epoch,
            preset = presets[presetIndex],
            poseTemplate = templates[templateIndex],
            targetRevision = target.targetRevision,
            roundId = roundId,
            countdownRemainingSec = null,
            pendingCaptureRequestId = null,
            timedFallbackSuggested = false,
            latestDecision = null,
            activeTargetBox = target.targetBox,
            isCustomTargetBox = customTargetBox != null,
            latestObservation = null,
            statusText = "引导已开始（${target.poseTemplateId} / rev=${target.targetRevision}），请面向镜头站入框内",
        )
        return round
    }

    /** Cycle framing preset / pose template; clears custom box, increments targetRevision, and aborts old countdown. */
    fun cycleTargetPresetAndPose(): FramingTargetSpec? {
        val nextTemplate = (templateIndex + 1) % templates.size
        templateIndex = nextTemplate
        if (nextTemplate == 0) {
            presetIndex = (presetIndex + 1) % presets.size
        }
        return switchTarget(presets[presetIndex], templates[templateIndex])
    }

    /** Switch framing preset or pose template with monotonic targetRevision. */
    fun switchTarget(preset: FramingPreset, template: PoseTemplateSpec): FramingTargetSpec? {
        presetIndex = presets.indexOf(preset).takeIf { it >= 0 } ?: 0
        templateIndex = templates.indexOfFirst { it.id == template.id }.takeIf { it >= 0 } ?: 0
        customTargetBox = null
        val epoch = activeCameraEpochId
        if (activeMode == DirectorMode.GUIDED_ON_DEVICE && !epoch.isNullOrBlank()) {
            cancelGuidedCountdown(flushSpeech = true)
            cancelPendingCapture("切换目标/姿势")
            val roundId = activeTarget?.roundId ?: "round_${++roundSeq}"
            val nextTarget = buildTarget(roundId)
            activeTarget = nextTarget
            latestObservation = null
            val round = live.start(nextTarget, epoch)
            activeRound = round
            updateState(
                preset = preset,
                poseTemplate = template,
                targetRevision = nextTarget.targetRevision,
                roundId = roundId,
                countdownRemainingSec = null,
                pendingCaptureRequestId = null,
                timedFallbackSuggested = false,
                latestDecision = null,
                activeTargetBox = nextTarget.targetBox,
                isCustomTargetBox = false,
                latestObservation = null,
                statusText = "已切换目标 ${preset.name} / ${template.displayName}（rev=${nextTarget.targetRevision}），旧倒数已中止",
            )
            return nextTarget
        }
        updateState(
            preset = preset,
            poseTemplate = template,
            activeTargetBox = previewBoxForPreset(preset),
            isCustomTargetBox = false,
            statusText = "已选择 ${preset.name} / ${template.displayName}，点击「开始引导」生效",
        )
        return null
    }

    /**
     * Select a user-tapped custom target box inside [standingZone].
     * When guiding is active, monotonically bumps targetRevision and immediately aborts any active countdown.
     */
    fun selectCustomTargetBox(customBox: NormalizedBox): FramingTargetSpec? {
        require(customBox.centerX in standingZone.minX..standingZone.maxX) {
            "Custom target box center lies outside confirmed standing zone"
        }
        customTargetBox = customBox
        val epoch = activeCameraEpochId
        if (activeMode == DirectorMode.GUIDED_ON_DEVICE && !epoch.isNullOrBlank()) {
            cancelGuidedCountdown(flushSpeech = true)
            cancelPendingCapture("切换自定义目标框")
            val roundId = activeTarget?.roundId ?: "round_${++roundSeq}"
            val nextTarget = buildTarget(roundId)
            activeTarget = nextTarget
            latestObservation = null
            val round = live.start(nextTarget, epoch)
            activeRound = round
            updateState(
                targetRevision = nextTarget.targetRevision,
                roundId = roundId,
                countdownRemainingSec = null,
                pendingCaptureRequestId = null,
                timedFallbackSuggested = false,
                latestDecision = null,
                activeTargetBox = nextTarget.targetBox,
                isCustomTargetBox = true,
                latestObservation = null,
                statusText = "已切换自定义站位框（rev=${nextTarget.targetRevision}），旧倒数已中止",
            )
            return nextTarget
        }
        updateState(
            activeTargetBox = customBox,
            isCustomTargetBox = true,
            statusText = "已点选自定义站位框，点击「开始引导」生效",
        )
        return null
    }

    /** Feed one C BodyObservation2D bound to the GuidanceRound captured at frame submission. */
    fun onObservation(
        round: GuidanceRound,
        observation: BodyObservation2D,
        observationLatencyNs: Long = 0L,
        lightingState: String = "UNKNOWN",
    ) {
        if (activeMode != DirectorMode.GUIDED_ON_DEVICE || activeRound !== round) return
        if (pendingCaptureRequestId != null) return
        observationRecorder.record(observation, observationLatencyNs, lightingState)
        latestObservation = observation
        currentObsTimestampNs = observation.timestampNs
        lastObsTimestampNs = observation.timestampNs
        try {
            live.update(round, observation)
        } finally {
            currentObsTimestampNs = null
        }
    }

    /**
     * Explicit user-confirmed timed single-shot fallback (B_MVP_2D_INTEGRATION.md: used when device FPS
     * triggers insufficient_fresh_coverage or pose weight is not installed).
     */
    fun startTimedFallbackCapture(seconds: Int = countdownSeconds): Boolean {
        val epoch = activeCameraEpochId
        if (epoch.isNullOrBlank()) {
            updateState(statusText = "相机尚未就绪，无法启动定时单拍")
            return false
        }
        if (pendingCaptureRequestId != null) {
            updateState(statusText = "已有在途拍摄，请等待落盘结果")
            return false
        }
        val clampedSec = seconds.coerceAtLeast(1)
        if (activeRound != null) {
            cancelGuidedCountdown(flushSpeech = false)
            live.reset(GuidanceResetReason.MANUAL_RESET)
            activeRound = null
        }
        cancelFallbackCountdown(flushSpeech = false)
        speechSink.flush()

        val roundId = "timed_${++roundSeq}"
        activeMode = DirectorMode.TIMED_FALLBACK
        fallbackRemainingSec = clampedSec
        updateState(
            mode = DirectorMode.TIMED_FALLBACK,
            roundId = roundId,
            countdownRemainingSec = clampedSec,
            timedFallbackSuggested = false,
            statusText = "定时单拍倒数：$clampedSec 秒（可随时取消）",
        )
        scheduleFallbackTick(roundId, epoch, clampedSec)
        return true
    }

    fun cancelByUser() {
        cancelInternal(GuidanceResetReason.USER_CANCELLED, "已取消当前引导/倒数")
    }

    fun onBackgrounded() {
        cancelInternal(GuidanceResetReason.BACKGROUNDED, "应用切后台，已停止引导并撤销待触发快门")
    }

    fun onCaptureSaved(record: StillRecord) {
        if (record.captureId !in trackedRequestIds) return
        val wasActivePending = pendingCaptureRequestId == record.captureId
        if (wasActivePending) {
            pendingCaptureRequestId = null
        }
        if (record.matchValid && record.persistenceState != "UNKNOWN_OUTCOME") {
            recordShotForSelection(record, quality = null)
            if (wasActivePending) {
                finishRoundAfterCapture()
                speechSink.speak("拍好了", "done-${record.captureId}") { _ -> }
            }
            val label = if (wasActivePending) "拍好了" else "已对账迟到回执"
            updateState(
                mode = if (wasActivePending) DirectorMode.IDLE else activeMode,
                countdownRemainingSec = null,
                pendingCaptureRequestId = pendingCaptureRequestId,
                statusText = "$label：${record.file.name}（${record.actualWidth}x${record.actualHeight}, match=${record.matchMethod}）",
            )
        } else {
            if (wasActivePending) {
                finishRoundAfterCapture()
            }
            updateState(
                mode = if (wasActivePending) DirectorMode.IDLE else activeMode,
                countdownRemainingSec = null,
                pendingCaptureRequestId = pendingCaptureRequestId,
                statusText = "拍摄结果未知（${record.persistenceState} / ${record.matchReason ?: "未验证"}）：${record.file.name}",
            )
        }
    }

    /**
     * Records or updates technical shot-selection evidence for any saved still (guided, timed, or manual).
     * Strictly honors C's `selection.py` rule: never fabricates `EyeState.OPEN` without an eye detector.
     */
    fun recordShotForSelection(
        record: StillRecord,
        quality: LumaQuality?,
        compositionOkOverride: Boolean? = null,
        faceEvidence: FaceEvidence = FaceEvidence(EyeState.UNKNOWN, reason = "LOW_CONFIDENCE"),
    ): ShotRanking? {
        val compOk = compositionOkOverride
            ?: (requestCompositionOk[record.captureId] == true && record.matchValid)
        sessionShots[record.captureId] = ShotEvidence(
            frameId = record.captureId,
            compositionOk = compOk,
            face = faceEvidence,
            blurLaplacianVar = quality?.blurLaplacianVar,
            clipHigh = quality?.clipHigh,
            clipLow = quality?.clipLow,
            filePath = record.file.absolutePath,
            displayName = record.file.name,
        )
        val top = TechnicalShotSelector.recommend(sessionShots.values.toList())
        val summary = top?.let {
            "推荐 #1 ${it.displayName ?: it.frameId.take(8)}（${it.reasons.joinToString(", ")}）"
        }
        updateState(recommendedShotSummary = summary)
        return top
    }

    fun rankedSessionShots(): List<ShotRanking> =
        TechnicalShotSelector.rankFrames(sessionShots.values.toList())

    fun sessionShotCount(): Int = sessionShots.size

    fun onCaptureFailed(captureId: String, code: String, message: String) {
        if (captureId !in trackedRequestIds && captureId != pendingCaptureRequestId) return
        val wasPending = pendingCaptureRequestId == captureId
        if (wasPending) {
            pendingCaptureRequestId = null
            if (activeMode == DirectorMode.TIMED_FALLBACK) {
                activeMode = DirectorMode.IDLE
            } else if (activeMode == DirectorMode.GUIDED_ON_DEVICE && code != "USER_CANCELLED") {
                finishRoundAfterCapture()
            }
        }
        updateState(
            mode = activeMode,
            countdownRemainingSec = null,
            pendingCaptureRequestId = pendingCaptureRequestId,
            statusText = "拍摄未完成[$code]：${captureId.take(8)} - $message",
        )
    }

    fun onCaptureDuplicate(captureId: String, knownCode: String, message: String) {
        if (captureId !in trackedRequestIds) return
        updateState(statusText = "重复请求已拦截[$knownCode]：$message")
    }

    fun exportTrialCsvs(): Pair<String, String> = recorder.toCsv() to recorder.utteranceStartsCsv()

    fun exportObservationJsonl(): String = observationRecorder.toJsonl()

    fun shutdown() {
        cancelInternal(GuidanceResetReason.MANUAL_RESET, "已退出引导")
        speechSink.shutdown()
    }

    // -------------------------------------------------------------- internals

    private fun buildTarget(roundId: String): FramingTargetSpec {
        val template = templates[templateIndex]
        val custom = customTargetBox
        val spec = if (custom != null) {
            recommender.selectCustomBox(
                sessionId = sessionId,
                standingZone = standingZone,
                customBox = custom,
                poseTemplateId = template.id,
                poseTemplateVersion = template.version,
                roundId = roundId,
            )
        } else {
            recommender.recommend(
                sessionId = sessionId,
                standingZone = standingZone,
                preset = presets[presetIndex],
                poseTemplateId = template.id,
                poseTemplateVersion = template.version,
                roundId = roundId,
            )
        }
        return spec.copy(requirePoseAssessment = requirePoseAssessment)
    }

    private fun previewBoxForPreset(preset: FramingPreset): NormalizedBox {
        val halfW = 0.20
        val desiredCenterX = when (preset) {
            FramingPreset.CENTER_HALF_BODY -> 0.50
            FramingPreset.RULE_OF_THIRDS_LEFT -> 0.38
            FramingPreset.RULE_OF_THIRDS_RIGHT -> 0.62
        }
        val minCenter = maxOf(standingZone.minX, 0.05 + halfW)
        val maxCenter = minOf(standingZone.maxX, 0.95 - halfW)
        val cx = if (maxCenter >= minCenter) desiredCenterX.coerceIn(minCenter, maxCenter) else 0.50
        return NormalizedBox(left = cx - halfW, top = 0.14, right = cx + halfW, bottom = 0.86)
    }

    private fun handleLiveDecision(round: GuidanceRound, decision: GuidanceDecision) {
        val nowNs = scheduler.nowNs()
        val obsTs = currentObsTimestampNs ?: lastObsTimestampNs
        if (decision.frameId.isNotBlank()) {
            recorder.record(obsTs, nowNs, decision)
        }

        val isCurrentRound = activeMode == DirectorMode.GUIDED_ON_DEVICE && activeRound === round
        val hadCountdown = activeCountdown != null
        val permit = if (isCurrentRound) live.countdownPermit(round) else null

        if (!isCurrentRound || decision.abortCountdown || permit == null) {
            cancelGuidedCountdown(flushSpeech = false)
        }

        val countdownRevoked = hadCountdown && activeCountdown == null
        val shouldFlush = !suppressNextResetFlush && (decision.flushSpeechQueue || countdownRevoked)
        if (shouldFlush) {
            speechSink.flush()
        }

        if (!isCurrentRound) return

        val cmd = live.takeSpeech(round, decision)
        if (cmd?.textToSpeak != null && cmd.utteranceId != null) {
            val uttId = cmd.utteranceId
            speechSink.speak(cmd.textToSpeak, uttId) { startedAtNs ->
                recorder.recordUtteranceStarted(round.target.roundId, decision.frameId, uttId, startedAtNs)
            }
        }

        val lowFps = decision.reason == "insufficient_fresh_coverage"
        if (permit != null && pendingCaptureRequestId == null) {
            val currentCd = activeCountdown
            if (currentCd == null || currentCd.permit !== permit) {
                startGuidedCountdown(round, permit)
            }
        }

        val cdDisplay = activeCountdown?.remainingSec
        val status = when {
            cdDisplay != null -> "构图稳定，倒数中：$cdDisplay（${decision.reason}）"
            lowFps -> "检测帧率偏低（insufficient_fresh_coverage），可点击「定时单拍」继续"
            decision.reason.startsWith("pose_model_") || decision.reason == "pose_runtime_not_bundled" ->
                "端侧姿态模型未就绪（${decision.reason}），可点击「定时单拍」或手动拍照"
            else -> "引导：${decision.cue.name} / ${decision.readiness.name}（${decision.reason}）"
        }
        updateState(
            countdownRemainingSec = cdDisplay,
            timedFallbackSuggested = lowFps || state.timedFallbackSuggested && !decision.ready,
            latestDecision = decision,
            latestObservation = latestObservation,
            statusText = status,
        )
    }

    private fun startGuidedCountdown(round: GuidanceRound, permit: CountdownPermit) {
        cancelGuidedCountdown(flushSpeech = false)
        val cd = ActiveGuidedCountdown(round = round, permit = permit, remainingSec = countdownSeconds)
        activeCountdown = cd
        speakCountdownStep(round.target.roundId, countdownSeconds)
        scheduleNextGuidedTick(cd, countdownSeconds - 1)
    }

    private fun scheduleNextGuidedTick(cd: ActiveGuidedCountdown, nextSec: Int) {
        val task = Runnable {
            if (activeCountdown !== cd) return@Runnable
            val epoch = activeCameraEpochId
            if (activeMode != DirectorMode.GUIDED_ON_DEVICE ||
                activeRound !== cd.round ||
                epoch.isNullOrBlank() ||
                !live.canCapture(cd.permit, epoch)
            ) {
                cancelGuidedCountdown(flushSpeech = true)
                updateState(countdownRemainingSec = null, statusText = "倒数已中止：取景证据失效或会话变更")
                return@Runnable
            }
            if (nextSec > 0) {
                cd.remainingSec = nextSec
                speakCountdownStep(cd.round.target.roundId, nextSec)
                updateState(countdownRemainingSec = nextSec, statusText = "构图稳定，倒数中：$nextSec")
                scheduleNextGuidedTick(cd, nextSec - 1)
            } else {
                val latest = live.currentDecision(cd.round)
                val validUntil = latest?.validUntilNs
                if (validUntil == null || scheduler.nowNs() >= validUntil || !live.canCapture(cd.permit, epoch)) {
                    cancelGuidedCountdown(flushSpeech = true)
                    updateState(countdownRemainingSec = null, statusText = "倒数结束时证据已过期，取消拍摄")
                    return@Runnable
                }
                activeCountdown = null
                val reqId = UUID.randomUUID().toString()
                pendingCaptureRequestId = reqId
                trackedRequestIds.add(reqId)
                requestCompositionOk[reqId] = true
                updateState(
                    countdownRemainingSec = null,
                    pendingCaptureRequestId = reqId,
                    statusText = "正在拍摄 ${reqId.take(8)}…",
                )
                captureGateway.submitAuthorized(
                    AuthorizedCaptureRequest(
                        captureRequestId = reqId,
                        roundId = cd.round.target.roundId,
                        expectedCameraEpochId = epoch,
                        validUntilNs = validUntil,
                        clockId = clockId,
                        evidenceMode = "ON_DEVICE",
                    )
                )
            }
        }
        cd.pendingTask = task
        scheduler.postDelayed(countdownStepMs, task)
    }

    private fun scheduleFallbackTick(roundId: String, epoch: String, currentSec: Int) {
        speakCountdownStep(roundId, currentSec)
        val task = Runnable {
            if (activeMode != DirectorMode.TIMED_FALLBACK || activeCameraEpochId != epoch) {
                cancelFallbackCountdown(flushSpeech = true)
                return@Runnable
            }
            val next = currentSec - 1
            if (next > 0) {
                fallbackRemainingSec = next
                updateState(countdownRemainingSec = next, statusText = "定时单拍倒数：$next 秒（可随时取消）")
                scheduleFallbackTick(roundId, epoch, next)
            } else {
                fallbackTask = null
                fallbackRemainingSec = null
                val reqId = UUID.randomUUID().toString()
                pendingCaptureRequestId = reqId
                trackedRequestIds.add(reqId)
                requestCompositionOk[reqId] = false
                updateState(
                    countdownRemainingSec = null,
                    pendingCaptureRequestId = reqId,
                    statusText = "定时单拍提交中 ${reqId.take(8)}…",
                )
                captureGateway.submitAuthorized(
                    AuthorizedCaptureRequest(
                        captureRequestId = reqId,
                        roundId = roundId,
                        expectedCameraEpochId = epoch,
                        validUntilNs = scheduler.nowNs() + TIMED_FALLBACK_AUTH_TTL_NS,
                        clockId = clockId,
                        evidenceMode = "TIMED_FALLBACK",
                    )
                )
            }
        }
        fallbackTask = task
        scheduler.postDelayed(countdownStepMs, task)
    }

    private fun speakCountdownStep(roundId: String, sec: Int) {
        val word = when (sec) {
            3 -> "三"
            2 -> "二"
            1 -> "一"
            else -> sec.toString()
        }
        speechSink.speak(word, "cd-$roundId-$sec-${scheduler.nowNs()}") { _ -> }
    }

    private fun cancelGuidedCountdown(flushSpeech: Boolean) {
        val cd = activeCountdown ?: return
        activeCountdown = null
        cd.pendingTask?.let(scheduler::remove)
        cd.pendingTask = null
        if (flushSpeech) {
            speechSink.flush()
        }
    }

    private fun cancelFallbackCountdown(flushSpeech: Boolean) {
        val task = fallbackTask
        fallbackTask = null
        fallbackRemainingSec = null
        if (task != null) {
            scheduler.remove(task)
            if (flushSpeech) speechSink.flush()
        }
    }

    private fun cancelPendingCapture(reason: String) {
        val id = pendingCaptureRequestId ?: return
        pendingCaptureRequestId = null
        captureGateway.cancelAuthorized(id, reason)
    }

    private fun cancelInternal(reason: GuidanceResetReason, statusText: String) {
        cancelGuidedCountdown(flushSpeech = false)
        cancelFallbackCountdown(flushSpeech = false)
        cancelPendingCapture(statusText)
        val hadRound = activeRound != null
        activeMode = DirectorMode.IDLE
        activeRound = null
        latestObservation = null
        if (hadRound) {
            live.reset(reason)
        }
        speechSink.flush()
        updateState(
            mode = DirectorMode.IDLE,
            countdownRemainingSec = null,
            pendingCaptureRequestId = null,
            timedFallbackSuggested = false,
            latestObservation = null,
            statusText = statusText,
        )
    }

    private fun finishRoundAfterCapture() {
        cancelGuidedCountdown(flushSpeech = false)
        cancelFallbackCountdown(flushSpeech = false)
        activeMode = DirectorMode.IDLE
        if (activeRound != null) {
            suppressNextResetFlush = true
            try {
                live.reset(GuidanceResetReason.MANUAL_RESET)
            } finally {
                suppressNextResetFlush = false
            }
            activeRound = null
        }
    }

    private fun updateState(
        mode: DirectorMode = state.mode,
        cameraEpochId: String? = state.cameraEpochId,
        preset: FramingPreset = state.preset,
        poseTemplate: PoseTemplateSpec = state.poseTemplate,
        targetRevision: Long = state.targetRevision,
        roundId: String? = state.roundId,
        countdownRemainingSec: Int? = state.countdownRemainingSec,
        pendingCaptureRequestId: String? = state.pendingCaptureRequestId,
        timedFallbackSuggested: Boolean = state.timedFallbackSuggested,
        latestDecision: GuidanceDecision? = state.latestDecision,
        statusText: String = state.statusText,
        activeTargetBox: NormalizedBox = state.activeTargetBox,
        isCustomTargetBox: Boolean = state.isCustomTargetBox,
        latestObservation: BodyObservation2D? = state.latestObservation,
        recommendedShotSummary: String? = state.recommendedShotSummary,
    ) {
        state = DirectorUiState(
            mode = mode,
            cameraEpochId = cameraEpochId,
            preset = preset,
            poseTemplate = poseTemplate,
            targetRevision = targetRevision,
            roundId = roundId,
            countdownRemainingSec = countdownRemainingSec,
            pendingCaptureRequestId = pendingCaptureRequestId,
            timedFallbackSuggested = timedFallbackSuggested,
            latestDecision = latestDecision,
            statusText = statusText,
            standingZone = standingZone,
            activeTargetBox = activeTargetBox,
            isCustomTargetBox = isCustomTargetBox,
            latestObservation = latestObservation,
            recommendedShotSummary = recommendedShotSummary,
        )
        onStateChanged(state)
    }

    companion object {
        private const val TIMED_FALLBACK_AUTH_TTL_NS = 2_000_000_000L
    }
}
