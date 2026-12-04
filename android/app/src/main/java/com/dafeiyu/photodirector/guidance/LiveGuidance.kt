package com.dafeiyu.photodirector.guidance

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

internal interface GuidanceTimer {
    fun nowNs(): Long
    fun postAt(deadlineNs: Long, task: Runnable)
    fun remove(task: Runnable)
}

private class AndroidGuidanceTimer : GuidanceTimer {
    private val handler = Handler(Looper.getMainLooper())

    init {
        check(Looper.myLooper() == handler.looper) { "Use LiveGuidance on the main thread" }
    }

    override fun nowNs() = SystemClock.elapsedRealtimeNanos()

    override fun postAt(deadlineNs: Long, task: Runnable) {
        val remaining = (deadlineNs - nowNs()).coerceAtLeast(0L)
        val wholeMs = remaining / 1_000_000L
        handler.postDelayed(task, wholeMs + if (remaining % 1_000_000L == 0L) 0L else 1L)
    }

    override fun remove(task: Runnable) = handler.removeCallbacks(task)
}

/** Capture this handle when submitting a frame to vision, before the asynchronous callback. */
class GuidanceRound internal constructor(
    val target: FramingTargetSpec,
    val cameraEpochId: String,
    internal val startedAtNs: Long,
)

/** Identifies one uninterrupted READY interval. A later interval gets a different permit. */
class CountdownPermit internal constructor(internal val round: GuidanceRound)

/** Android entry point. Camera and vision callbacks are serialized on the main thread. */
class LiveGuidance internal constructor(
    private val config: Framing2DConfig,
    private val clockId: String,
    private val timer: GuidanceTimer,
    private val onDecision: (GuidanceRound, GuidanceDecision) -> Unit,
) {
    constructor(config: Framing2DConfig, clockId: String, onDecision: (GuidanceRound, GuidanceDecision) -> Unit) :
        this(config, clockId, AndroidGuidanceTimer(), onDecision)

    private val owner = Thread.currentThread()
    private var active: GuidanceRound? = null
    private var engine = Framing2DGuidanceEngine(config)
    private var latest: GuidanceDecision? = null
    private var pendingSpeech: GuidanceDecision? = null
    private var audioSource: GuidanceDecision? = null
    private var freshSinceNs: Long? = null
    private var permit: CountdownPermit? = null
    private var timeout: Runnable? = null

    init {
        require(clockId.isNotBlank())
    }

    fun start(target: FramingTargetSpec, cameraEpochId: String): GuidanceRound {
        checkOwner()
        require(target.isValid() && cameraEpochId.isNotBlank())
        val oldRound = active
        val round = GuidanceRound(target, cameraEpochId, timer.nowNs())
        active = round
        val revoked = oldRound?.let { closeOutputs(it, GuidanceResetReason.TARGET_CHANGED) }
        engine = Framing2DGuidanceEngine(config)
        if (oldRound != null && revoked != null) onDecision(oldRound, revoked)
        return round
    }

    fun reset(reason: GuidanceResetReason) {
        checkOwner()
        val round = active ?: return
        active = null
        onDecision(round, closeOutputs(round, reason))
    }

    private fun closeOutputs(round: GuidanceRound, reason: GuidanceResetReason): GuidanceDecision {
        clearTimeout()
        latest = null
        freshSinceNs = null
        pendingSpeech = null
        audioSource = null
        permit = null
        return engine.reset(reason).copy(targetRevision = round.target.targetRevision, roundId = round.target.roundId)
    }

    fun update(round: GuidanceRound, obs: BodyObservation2D) {
        checkOwner()
        if (active !== round || obs.sessionId != round.target.sessionId || obs.roundId != round.target.roundId) return
        if (obs.cameraSessionEpochId != round.cameraEpochId) {
            reset(GuidanceResetReason.CAMERA_REOPENED)
            return
        }
        if (obs.clockId == clockId && obs.timestampNs < round.startedAtNs) return
        currentDecision(round) // Revoke an expired permit even if the Handler task was delayed.
        if (active !== round) return
        val now = timer.nowNs()
        val decision = engine.update(round.target, obs, now, clockId)
        if (decision.readiness != ReadinessState.UNKNOWN && freshSinceNs == null) freshSinceNs = now
        val coveredNs = freshSinceNs?.let { now - it } ?: 0L
        if (decision.ready && coveredNs < config.stableWindowNs) {
            // Isolated READY observations cannot sustain a spoken countdown through a blind interval.
            publish(round, decision.copy(ready = false, readiness = ReadinessState.HOLD,
                abortCountdown = true, reason = "insufficient_fresh_coverage"))
        } else {
            publish(round, decision)
        }
    }

    fun currentDecision(round: GuidanceRound): GuidanceDecision? {
        checkOwner()
        if (active !== round) return null
        val previous = latest ?: return null
        if (previous.validUntilNs?.let { timer.nowNs() >= it } == true) {
            // Expire consumer permissions. Keep an already-playing OBSERVATION_MISSING prompt intact
            // when no countdown is active so repeated NONE/missing intervals do not truncate speech.
            val flushOnExpiry = permit != null || previous.cue != GuidanceCue.OBSERVATION_MISSING
            publish(round, previous.copy(
                cue = GuidanceCue.OBSERVATION_MISSING, readiness = ReadinessState.UNKNOWN, ready = false,
                validUntilNs = null, shouldSpeak = false, flushSpeechQueue = flushOnExpiry, abortCountdown = true,
                reason = "evidence_expired", continuousStableNs = 0L, poseHintDetail = null,
            ))
        }
        return if (active === round) latest else null
    }

    /** Only the pending, still-current utterance may be taken, once, immediately before dispatch. */
    fun takeSpeech(round: GuidanceRound, decision: GuidanceDecision): SpeechCommand? {
        currentDecision(round) ?: return null
        if (pendingSpeech !== decision) return null
        pendingSpeech = null
        return SpeechPromptController.toSpeechCommand(decision, timer.nowNs(), round.target.roundId)
            .takeIf { it.textToSpeak != null }?.copy(flushQueue = false)
    }

    fun countdownPermit(round: GuidanceRound): CountdownPermit? {
        currentDecision(round) ?: return null
        return permit
    }

    /** The camera owner also checks its active epoch and request authorization when it commits. */
    fun canCapture(candidate: CountdownPermit, currentCameraEpochId: String): Boolean {
        checkOwner()
        if (active !== candidate.round) return false
        if (currentCameraEpochId != candidate.round.cameraEpochId) {
            reset(GuidanceResetReason.CAMERA_REOPENED)
            return false
        }
        return countdownPermit(candidate.round) === candidate
    }

    private fun publish(round: GuidanceRound, decision: GuidanceDecision) {
        clearTimeout()
        if (decision.readiness == ReadinessState.UNKNOWN) freshSinceNs = null
        val revokingPermit = permit != null &&
            (decision.abortCountdown || !decision.ready || decision.readiness != ReadinessState.READY)
        val flush = revokingPermit || (audioSource?.let {
            decision.flushSpeechQueue || it.cue != decision.cue || it.poseHintDetail != decision.poseHintDetail
        } ?: false)
        if (flush) {
            pendingSpeech = null
            audioSource = null
        }
        val result = decision.copy(
            flushSpeechQueue = flush,
            utteranceId = if (decision.shouldSpeak) java.util.UUID.randomUUID().toString() else null,
        )
        latest = result
        if (result.shouldSpeak) {
            pendingSpeech = result
            audioSource = result
        }
        val action = SpeechPromptController.checkCountdownValidity(
            result, round.target.targetRevision, timer.nowNs(), permit != null, round.target.roundId,
        ).action
        if (action != CountdownAction.CONTINUE_OR_START) permit = null
        else if (permit == null) permit = CountdownPermit(round)
        result.validUntilNs?.let { until ->
            val task = object : Runnable {
                override fun run() {
                    if (active !== round || latest !== result) return
                    if (timer.nowNs() < until) timer.postAt(until, this)
                    else currentDecision(round)
                }
            }
            timeout = task
            timer.postAt(until, task)
        }
        onDecision(round, result)
    }

    private fun clearTimeout() {
        timeout?.let(timer::remove)
        timeout = null
    }

    private fun checkOwner() = check(Thread.currentThread() === owner) { "Use the guidance owner thread" }
}
