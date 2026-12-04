package com.dafeiyu.photodirector.guidance

/**
 * B-guidance #2/#3 & D-integration #1/#2:
 * - Maps structured GuidanceDecision into concise Chinese spoken phrases.
 * - Manages TTS queue flushing on target revision switch, cancellation, or urgent stop.
 * - Enforces speech consumption freshness (nowNs < validUntilNs) and round matching so
 *   expired or cancelled-round decisions never play stale voice cues.
 * - Enforces countdown readiness validity (validUntilNs, targetRevision, roundId) so stale
 *   or expired evidence immediately aborts countdown and never triggers shutter.
 */
data class SpeechCommand(
    val flushQueue: Boolean,
    val textToSpeak: String?,
    val validUntilNs: Long?,
    val targetRevision: Long,
    val frameId: String,
    val roundId: String = "round_1",
    val utteranceId: String? = null,
)

enum class CountdownAction {
    CONTINUE_OR_START,
    HOLD_WAIT,
    ABORT_COUNTDOWN,
}

data class CountdownCheckResult(
    val action: CountdownAction,
    val reason: String,
    val targetRevision: Long,
)

internal object SpeechPromptController {
    fun phraseFor(decision: GuidanceDecision): String = when (decision.cue) {
        GuidanceCue.MOVE_LEFT_A_BIT -> "往你左边挪一点"
        GuidanceCue.MOVE_RIGHT_A_BIT -> "往你右边挪一点"
        GuidanceCue.HOLD_STILL -> "停住，保持不动"
        GuidanceCue.ADJUST_POSE -> decision.poseHintDetail?.takeIf { it.isNotBlank() } ?: "请正对镜头微调一下姿势"
        GuidanceCue.OBSERVATION_MISSING -> "请站回画面中"
    }

    /**
     * Convert a GuidanceDecision into an explicit TTS queue command for D.
     * The owner supplies the elapsed time and active round at dispatch.
     */
    fun toSpeechCommand(
        decision: GuidanceDecision,
        nowNs: Long,
        activeRoundId: String,
    ): SpeechCommand {
        if (decision.roundId != activeRoundId) {
            return SpeechCommand(
                flushQueue = false,
                textToSpeak = null,
                validUntilNs = null,
                targetRevision = decision.targetRevision,
                frameId = decision.frameId,
                roundId = decision.roundId,
            )
        }
        val expiredForSpeech = decision.validUntilNs == null || nowNs >= decision.validUntilNs
        val text = if (decision.shouldSpeak && !expiredForSpeech) phraseFor(decision) else null
        return SpeechCommand(
            flushQueue = decision.flushSpeechQueue,
            textToSpeak = text,
            utteranceId = decision.utteranceId.takeIf { text != null },
            validUntilNs = decision.validUntilNs,
            targetRevision = decision.targetRevision,
            frameId = decision.frameId,
            roundId = decision.roundId,
        )
    }

    /** Verify whether D's active countdown may continue at nowNs for activeTargetRevision/activeRoundId. */
    fun checkCountdownValidity(
        latestDecision: GuidanceDecision?,
        activeTargetRevision: Long,
        nowNs: Long,
        countdownActive: Boolean,
        activeRoundId: String,
    ): CountdownCheckResult {
        if (latestDecision == null) {
            return CountdownCheckResult(
                if (countdownActive) CountdownAction.ABORT_COUNTDOWN else CountdownAction.HOLD_WAIT,
                "no_guidance_decision",
                activeTargetRevision,
            )
        }
        if (latestDecision.roundId != activeRoundId) {
            return CountdownCheckResult(
                CountdownAction.ABORT_COUNTDOWN,
                "round_changed",
                activeTargetRevision,
            )
        }
        if (latestDecision.targetRevision != activeTargetRevision) {
            return CountdownCheckResult(
                CountdownAction.ABORT_COUNTDOWN,
                "target_revision_changed",
                activeTargetRevision,
            )
        }
        if (latestDecision.abortCountdown || latestDecision.readiness == ReadinessState.UNKNOWN) {
            return CountdownCheckResult(
                CountdownAction.ABORT_COUNTDOWN,
                "evidence_invalidated:${latestDecision.reason}",
                activeTargetRevision,
            )
        }
        if (!latestDecision.ready || latestDecision.readiness != ReadinessState.READY) {
            return CountdownCheckResult(
                if (countdownActive) CountdownAction.ABORT_COUNTDOWN else CountdownAction.HOLD_WAIT,
                "not_ready:${latestDecision.reason}",
                activeTargetRevision,
            )
        }
        val validUntil = latestDecision.validUntilNs
        if (validUntil == null || nowNs >= validUntil) {
            return CountdownCheckResult(
                CountdownAction.ABORT_COUNTDOWN,
                "readiness_expired",
                activeTargetRevision,
            )
        }
        return CountdownCheckResult(
            CountdownAction.CONTINUE_OR_START,
            "ready_valid",
            activeTargetRevision,
        )
    }
}
