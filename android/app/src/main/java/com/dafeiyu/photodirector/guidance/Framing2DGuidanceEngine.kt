package com.dafeiyu.photodirector.guidance

import kotlin.math.abs

/**
 * 2027-01-15 MVP primary on-device 2D standing guidance engine (Kotlin).
 *
 * Android frame decisions for LiveGuidance. The offline Python model replays the same boundary cases.
 *
 * Enforces:
 * 1. Subject-perspective left/right semantics (facing rear non-mirrored camera:
 *    image +x is subject's LEFT; image -x is subject's RIGHT; flipped if mirrored).
 * 2. Anatomical facing check (rs.x < ls.x on non-mirrored camera) + presence/valid checks.
 * 3. Raw target-box X and Y bounds check & raw jump override so EMA lag never carries stale READY.
 * 4. 4-condition stability window (minStableFrames, maxStableFrameGapNs, stableWindowNs,
 *    peak-to-peak maxStableJitterNorm) — blocks 600ms gaps and 0.465/0.535 oscillation while
 *    allowing 3 FPS stationary subjects to settle cleanly.
 * 5. Round cancellation lock (USER_CANCELLED blocks queued stale callbacks), single-flush on
 *    active->UNKNOWN transition, and non-urgent cue cooldown preventing 0.49/0.51 speech spam.
 */
internal class Framing2DGuidanceEngine(
    private val config: Framing2DConfig = Framing2DConfig(),
) {
    private data class StableSample(
        val timestampNs: Long,
        val centerX: Double,
        val centerY: Double,
    )

    private val horizontalGate = MvpHysteresisGate(
        MvpHysteresisConfig(
            enter = config.enterHorizontalErrorNorm,
            exit = config.exitHorizontalErrorNorm,
        )
    )

    private val cancelledRounds = HashSet<Pair<String, String>>()
    private var referenceSpan = 0.0
    private var activeMirror: Boolean? = null
    private var activeGeometryRevision: Long? = null
    private val stableSamples = ArrayList<StableSample>()

    private var activeSessionId: String? = null
    private var activeRoundId: String? = null
    private var activeCameraEpochId: String? = null
    private var activeClockId: String? = null
    private var activeTargetRevision: Long? = null
    private var lastFrameId: String? = null
    private var lastTimestampNs: Long? = null
    private var lastNowNs: Long? = null
    private var lastValidTimestampNs: Long? = null

    private var offCenterSinceNs: Long? = null
    private var previousMove: GuidanceCue? = null
    private var filteredErrorX: Double? = null
    private var lastSpokenCue: GuidanceCue? = null
    private var lastSpokenNowNs: Long? = null
    private var lastReadiness: ReadinessState = ReadinessState.UNKNOWN

    private fun clearTemporalFilterAndStability() {
        horizontalGate.reset()
        offCenterSinceNs = null
        previousMove = null
        filteredErrorX = null
        stableSamples.clear()
        lastValidTimestampNs = null
    }

    /** Explicitly cancel a session/round so queued callbacks for that round can never speak or ready. */
    fun cancelRound(sessionId: String, roundId: String) {
        if (sessionId.isNotBlank() && roundId.isNotBlank()) {
            cancelledRounds.add(sessionId to roundId)
        }
    }

    /** Explicit lifecycle reset (background, camera reopen, user cancel, target change). */
    fun reset(reason: GuidanceResetReason = GuidanceResetReason.MANUAL_RESET): GuidanceDecision {
        val rev = activeTargetRevision ?: -1L
        val prevSess = activeSessionId
        val prevRound = activeRoundId
        if (reason == GuidanceResetReason.USER_CANCELLED && !prevSess.isNullOrBlank() && !prevRound.isNullOrBlank()) {
            cancelledRounds.add(prevSess to prevRound)
        }
        val wasReady = lastReadiness == ReadinessState.READY
        clearTemporalFilterAndStability()
        activeSessionId = null
        activeRoundId = null
        activeCameraEpochId = null
        activeMirror = null
        activeGeometryRevision = null
        activeClockId = null
        activeTargetRevision = null
        lastFrameId = null
        lastTimestampNs = null
        lastNowNs = null
        lastSpokenCue = null
        lastSpokenNowNs = null
        lastReadiness = ReadinessState.UNKNOWN
        return GuidanceDecision(
            targetRevision = rev,
            frameId = "",
            cue = GuidanceCue.OBSERVATION_MISSING,
            readiness = ReadinessState.UNKNOWN,
            ready = false,
            validUntilNs = null,
            shouldSpeak = false,
            flushSpeechQueue = true,
            abortCountdown = wasReady || reason != GuidanceResetReason.MANUAL_RESET,
            reason = "reset:${reason.name.lowercase()}",
            roundId = prevRound ?: "round_1",
        )
    }

    private fun canSpeakCue(cue: GuidanceCue, nowNs: Long?, urgent: Boolean): Boolean {
        if (nowNs == null) return false
        if (urgent && lastSpokenCue != cue) return true
        val prevCue = lastSpokenCue
        val prevNs = lastSpokenNowNs
        if (prevCue == null || prevNs == null) return true
        return (nowNs - prevNs) >= config.cueCooldownNs
    }

    private fun failClosed(
        targetRevision: Long,
        frameId: String,
        reason: String,
        cue: GuidanceCue = GuidanceCue.OBSERVATION_MISSING,
        nowNs: Long? = null,
        forceFlush: Boolean = false,
        validUntilNs: Long? = null,
        roundId: String = "round_1",
    ): GuidanceDecision {
        val hadActiveGuidance = lastReadiness != ReadinessState.UNKNOWN
        clearTemporalFilterAndStability()
        val speak = validUntilNs != null && nowNs != null && nowNs < validUntilNs &&
            canSpeakCue(cue, nowNs, urgent = false)
        if (speak) {
            lastSpokenCue = cue
            lastSpokenNowNs = nowNs
        }
        lastReadiness = ReadinessState.UNKNOWN
        return GuidanceDecision(
            targetRevision = targetRevision,
            frameId = frameId,
            cue = cue,
            readiness = ReadinessState.UNKNOWN,
            ready = false,
            validUntilNs = validUntilNs,
            shouldSpeak = speak,
            flushSpeechQueue = forceFlush || hadActiveGuidance,
            abortCountdown = true,
            reason = reason,
            roundId = roundId,
        )
    }

    fun update(
        target: FramingTargetSpec,
        obs: BodyObservation2D,
        nowNs: Long,
        nowClockId: String,
    ): GuidanceDecision {
        if (!target.isValid()) {
            return failClosed(target.targetRevision, obs.frameId, "invalid_target", roundId = target.roundId)
        }
        if ((target.sessionId to target.roundId) in cancelledRounds || (obs.sessionId to obs.roundId) in cancelledRounds) {
            return failClosed(
                target.targetRevision,
                obs.frameId,
                "round_cancelled",
                nowNs = nowNs,
                forceFlush = false,
                roundId = target.roundId,
            )
        }
        if (obs.roundId != target.roundId) {
            return failClosed(
                target.targetRevision,
                obs.frameId,
                "round_mismatch",
                nowNs = nowNs,
                roundId = target.roundId,
            )
        }
        if (!target.standingZoneConfirmed) {
            return failClosed(target.targetRevision, obs.frameId, "standing_zone_unconfirmed", roundId = target.roundId)
        }
        if (obs.frameId.isBlank() || obs.cameraSessionEpochId.isBlank() || obs.clockId.isBlank() || nowClockId.isBlank()) {
            return failClosed(target.targetRevision, obs.frameId, "invalid_frame_or_clock", roundId = target.roundId)
        }
        if (obs.clockId != nowClockId) {
            return failClosed(target.targetRevision, obs.frameId, "clock_domain_mismatch", roundId = target.roundId)
        }
        if (obs.sessionId != target.sessionId) {
            return failClosed(target.targetRevision, obs.frameId, "session_mismatch", roundId = target.roundId)
        }

        val targetSwitched = activeTargetRevision != null && activeTargetRevision != target.targetRevision
        val sessionSwitched = activeSessionId != null && activeSessionId != target.sessionId
        val roundSwitched = activeRoundId != null && activeRoundId != target.roundId
        val cameraSwitched = activeCameraEpochId != null && activeCameraEpochId != obs.cameraSessionEpochId
        val clockSwitched = activeClockId != null && activeClockId != obs.clockId
        val contextSwitched = targetSwitched || sessionSwitched || roundSwitched || cameraSwitched || clockSwitched

        val sameEpoch = !cameraSwitched && !sessionSwitched && !roundSwitched
        val previousRevision = activeGeometryRevision
        if (obs.geometryRevision < 0 || (sameEpoch && previousRevision != null && obs.geometryRevision < previousRevision)) {
            return failClosed(target.targetRevision, obs.frameId, "stale_geometry_revision", roundId = target.roundId)
        }
        val geometryChanged = previousRevision != null &&
            (previousRevision != obs.geometryRevision || activeMirror != obs.imageHorizontallyMirrored)
        if (geometryChanged && !contextSwitched) {
            clearTemporalFilterAndStability()
            lastSpokenCue = null
            lastSpokenNowNs = null
        }
        if (contextSwitched) {
            clearTemporalFilterAndStability()
            lastSpokenCue = null
            lastSpokenNowNs = null
            lastFrameId = null
            lastTimestampNs = null
            lastNowNs = null
            lastReadiness = ReadinessState.UNKNOWN
        }
        activeSessionId = target.sessionId
        activeRoundId = target.roundId
        activeCameraEpochId = obs.cameraSessionEpochId
        activeMirror = obs.imageHorizontallyMirrored
        activeGeometryRevision = obs.geometryRevision
        activeClockId = obs.clockId
        activeTargetRevision = target.targetRevision

        if (lastNowNs != null && nowNs < lastNowNs!!) {
            return failClosed(target.targetRevision, obs.frameId, "monotonic_now_regression", nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
        }
        lastNowNs = nowNs

        if (obs.timestampNs < 0L || nowNs < obs.timestampNs || nowNs - obs.timestampNs >= config.maxFrameAgeNs) {
            return failClosed(target.targetRevision, obs.frameId, "frame_expired_or_future", nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
        }
        if (lastTimestampNs != null && (obs.timestampNs <= lastTimestampNs!! || obs.frameId == lastFrameId)) {
            return failClosed(target.targetRevision, obs.frameId, "duplicate_or_out_of_order_frame", nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
        }

        val prevValidNs = lastValidTimestampNs
        val longGapReset = prevValidNs != null && (obs.timestampNs - prevValidNs) > config.maxFrameGapNs
        if (longGapReset) {
            clearTemporalFilterAndStability()
        }
        lastTimestampNs = obs.timestampNs
        lastFrameId = obs.frameId

        val decisionValidUntil = minOf(
            obs.timestampNs + minOf(config.maxFrameAgeNs, Long.MAX_VALUE - obs.timestampNs),
            nowNs + minOf(config.readinessTtlNs, Long.MAX_VALUE - nowNs),
        )
        if (obs.coordinateSpace != CoordinateSpace.P_CANONICAL_NORM) {
            return failClosed(target.targetRevision, obs.frameId, "unsupported_coordinate_space", nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
        }
        if (!obs.orientationVerified) {
            return failClosed(target.targetRevision, obs.frameId, "orientation_unverified", nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
        }

        when (obs.subjectStatus) {
            SubjectCountStatus.NONE ->
                return failClosed(target.targetRevision, obs.frameId, obs.missingReason ?: "subject_missing", validUntilNs = decisionValidUntil, nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
            SubjectCountStatus.MULTIPLE ->
                return failClosed(target.targetRevision, obs.frameId, "multiple_subjects_detected", nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
            SubjectCountStatus.UNKNOWN ->
                return failClosed(target.targetRevision, obs.frameId, "subject_uniqueness_unknown", nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
            SubjectCountStatus.SINGLE_CONFIRMED -> Unit
        }

        val ls = obs.leftShoulder
        val rs = obs.rightShoulder
        if (ls == null || rs == null ||
            !ls.isFiniteAndInUnitBox(minPresence = config.minKeypointPresence) ||
            !rs.isFiniteAndInUnitBox(minPresence = config.minKeypointPresence) ||
            ls.visibility < config.minShoulderVisibility ||
            rs.visibility < config.minShoulderVisibility
        ) {
            return failClosed(target.targetRevision, obs.frameId, "shoulders_unreliable", nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
        }

        val margin = config.edgeMarginNorm
        if (ls.x < margin || ls.x > 1.0 - margin || rs.x < margin || rs.x > 1.0 - margin) {
            return failClosed(target.targetRevision, obs.frameId, "subject_near_frame_edge", nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
        }

        val shoulderSpan = abs(ls.x - rs.x)
        if (shoulderSpan < config.minShoulderSpanNorm) {
            return failClosed(
                target.targetRevision, obs.frameId, "shoulder_span_too_narrow_turned_or_far",
                cue = GuidanceCue.ADJUST_POSE, validUntilNs = decisionValidUntil, nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId,
            )
        }
        if (shoulderSpan > config.maxShoulderSpanNorm) {
            return failClosed(target.targetRevision, obs.frameId, "subject_too_close", nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
        }

        val facingCamera = if (!obs.imageHorizontallyMirrored) (rs.x < ls.x) else (rs.x > ls.x)
        if (!facingCamera) {
            return failClosed(
                target.targetRevision, obs.frameId, "subject_not_facing_camera_or_mirror_mismatch",
                cue = GuidanceCue.ADJUST_POSE, validUntilNs = decisionValidUntil, nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId,
            )
        }

        val shoulderCenterX = 0.5 * (ls.x + rs.x)
        val shoulderCenterY = 0.5 * (ls.y + rs.y)

        val lh = obs.leftHip
        val rh = obs.rightHip
        if (lh != null && rh != null &&
            lh.isFiniteAndInUnitBox(minPresence = config.minKeypointPresence) &&
            rh.isFiniteAndInUnitBox(minPresence = config.minKeypointPresence) &&
            lh.visibility >= config.minHipVisibility &&
            rh.visibility >= config.minHipVisibility
        ) {
            val hipCenterX = 0.5 * (lh.x + rh.x)
            val hipCenterY = 0.5 * (lh.y + rh.y)
            if (hipCenterY <= shoulderCenterY + config.minTorsoHeightNorm) {
                return failClosed(target.targetRevision, obs.frameId, "torso_geometry_inverted", nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
            }
            if (abs(hipCenterX - shoulderCenterX) > config.maxTorsoLateralDriftNorm) {
                return failClosed(target.targetRevision, obs.frameId, "torso_lateral_inconsistency", nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
            }
        }

        val rawErrorX = target.targetBox.centerX - shoulderCenterX
        lastValidTimestampNs = obs.timestampNs

        val inBoxX = shoulderCenterX in target.targetBox.left..target.targetBox.right
        val inBoxY = shoulderCenterY in target.targetBox.top..target.targetBox.bottom

        val prevFilt = filteredErrorX
        val filtErrorX = if (prevFilt == null || rawErrorX * prevFilt < 0.0) {
            horizontalGate.reset()
            rawErrorX
        } else {
            prevFilt + config.emaAlpha * (rawErrorX - prevFilt)
        }
        filteredErrorX = filtErrorX

        var moveActive = horizontalGate.update(abs(filtErrorX))
        if (abs(rawErrorX) <= config.exitHorizontalErrorNorm && inBoxX) {
            horizontalGate.reset()
            moveActive = false
        }
        if (abs(rawErrorX) <= config.exitHorizontalErrorNorm || prevFilt == null || prevFilt * rawErrorX < 0) offCenterSinceNs = null
        if (abs(rawErrorX) > config.exitHorizontalErrorNorm && offCenterSinceNs == null) offCenterSinceNs = obs.timestampNs
        val persistentOffset = offCenterSinceNs?.let { obs.timestampNs - it >= config.stableWindowNs } == true
        if (!inBoxX || abs(rawErrorX) >= config.enterHorizontalErrorNorm || persistentOffset) {
            moveActive = horizontalGate.update(config.enterHorizontalErrorNorm)
        }

        if (moveActive) {
            stableSamples.clear()
            val dirError = if (!inBoxX || abs(rawErrorX) >= config.enterHorizontalErrorNorm) rawErrorX else filtErrorX
            val needMoveImageRight = dirError > 0.0
            val cue = if (!obs.imageHorizontallyMirrored) {
                if (needMoveImageRight) GuidanceCue.MOVE_LEFT_A_BIT else GuidanceCue.MOVE_RIGHT_A_BIT
            } else {
                if (needMoveImageRight) GuidanceCue.MOVE_RIGHT_A_BIT else GuidanceCue.MOVE_LEFT_A_BIT
            }
            val directionReversed = (lastSpokenCue == GuidanceCue.MOVE_LEFT_A_BIT && cue == GuidanceCue.MOVE_RIGHT_A_BIT) ||
                (lastSpokenCue == GuidanceCue.MOVE_RIGHT_A_BIT && cue == GuidanceCue.MOVE_LEFT_A_BIT)
            val confirmedDirection = lastSpokenCue == null || previousMove == cue
            previousMove = cue
            val speak = confirmedDirection && canSpeakCue(cue, nowNs, urgent = false)
            if (speak) {
                lastSpokenCue = cue
                lastSpokenNowNs = nowNs
            }
            val wasReady = lastReadiness == ReadinessState.READY
            lastReadiness = ReadinessState.HOLD
            return GuidanceDecision(
                targetRevision = target.targetRevision,
                frameId = obs.frameId,
                cue = cue,
                readiness = ReadinessState.HOLD,
                ready = false,
                validUntilNs = decisionValidUntil,
                shouldSpeak = speak,
                flushSpeechQueue = contextSwitched || directionReversed || wasReady,
                abortCountdown = contextSwitched || wasReady,
                reason = if (longGapReset) {
                    "guiding_after_gap_reset"
                } else if (!inBoxX) {
                    "outside_target_box_x"
                } else {
                    "horizontal_adjustment_needed"
                },
                shoulderCenterX = shoulderCenterX,
                rawHorizontalErrorNorm = rawErrorX,
                continuousStableNs = 0L,
                roundId = target.roundId,
            )
        }

        previousMove = null
        if (!inBoxY) {
            stableSamples.clear()
            val speak = canSpeakCue(GuidanceCue.ADJUST_POSE, nowNs, urgent = false)
            if (speak) {
                lastSpokenCue = GuidanceCue.ADJUST_POSE
                lastSpokenNowNs = nowNs
            }
            val wasReady = lastReadiness == ReadinessState.READY
            lastReadiness = ReadinessState.HOLD
            return GuidanceDecision(
                targetRevision = target.targetRevision,
                frameId = obs.frameId,
                cue = GuidanceCue.ADJUST_POSE,
                readiness = ReadinessState.HOLD,
                ready = false,
                validUntilNs = decisionValidUntil,
                shouldSpeak = speak,
                flushSpeechQueue = contextSwitched || wasReady,
                abortCountdown = contextSwitched || wasReady,
                reason = "vertical_framing_out_of_box",
                shoulderCenterX = shoulderCenterX,
                rawHorizontalErrorNorm = rawErrorX,
                continuousStableNs = 0L,
                poseHintDetail = "请调整站位高度进入取景框内",
                roundId = target.roundId,
            )
        }

        if (target.requirePoseAssessment && obs.poseStatus == PoseAssessmentStatus.NOT_EVALUATED && !obs.poseAdjustmentNeeded) {
            return failClosed(target.targetRevision, obs.frameId, "pose_not_evaluated", forceFlush = contextSwitched, roundId = target.roundId)
        }

        if (obs.poseAdjustmentNeeded || obs.poseStatus == PoseAssessmentStatus.NEEDS_ADJUSTMENT) {
            stableSamples.clear()
            val speak = canSpeakCue(GuidanceCue.ADJUST_POSE, nowNs, urgent = false)
            if (speak) {
                lastSpokenCue = GuidanceCue.ADJUST_POSE
                lastSpokenNowNs = nowNs
            }
            val wasReady = lastReadiness == ReadinessState.READY
            lastReadiness = ReadinessState.HOLD
            return GuidanceDecision(
                targetRevision = target.targetRevision,
                frameId = obs.frameId,
                cue = GuidanceCue.ADJUST_POSE,
                readiness = ReadinessState.HOLD,
                ready = false,
                validUntilNs = decisionValidUntil,
                shouldSpeak = speak,
                flushSpeechQueue = contextSwitched || wasReady,
                abortCountdown = contextSwitched || wasReady,
                reason = "pose_adjustment_needed",
                shoulderCenterX = shoulderCenterX,
                rawHorizontalErrorNorm = rawErrorX,
                continuousStableNs = 0L,
                poseHintDetail = obs.poseAdjustmentHint,
                roundId = target.roundId,
            )
        }

        if (abs(rawErrorX) > config.exitHorizontalErrorNorm) {
            stableSamples.clear()
            val wasReady = lastReadiness == ReadinessState.READY
            lastReadiness = ReadinessState.HOLD
            return GuidanceDecision(
                targetRevision = target.targetRevision,
                frameId = obs.frameId,
                cue = GuidanceCue.HOLD_STILL,
                readiness = ReadinessState.HOLD,
                ready = false,
                validUntilNs = decisionValidUntil,
                shouldSpeak = false,
                flushSpeechQueue = contextSwitched || wasReady,
                abortCountdown = contextSwitched || wasReady,
                reason = "raw_error_outside_settle_band",
                shoulderCenterX = shoulderCenterX,
                rawHorizontalErrorNorm = rawErrorX,
                continuousStableNs = 0L,
                roundId = target.roundId,
            )
        }

        if (stableSamples.isNotEmpty() && (obs.timestampNs - stableSamples.last().timestampNs) > config.maxStableFrameGapNs) {
            stableSamples.clear()
        }
        if (stableSamples.isEmpty()) referenceSpan = shoulderSpan
        val scaleChanged = abs(shoulderSpan - referenceSpan) > referenceSpan * config.maxStableSpanChangeFraction
        stableSamples.add(StableSample(obs.timestampNs, shoulderCenterX, shoulderCenterY))
        while (stableSamples.size > config.minStableFrames &&
            (obs.timestampNs - stableSamples[1].timestampNs) >= config.stableWindowNs
        ) {
            stableSamples.removeAt(0)
        }

        var minX = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (s in stableSamples) {
            if (s.centerX < minX) minX = s.centerX
            if (s.centerX > maxX) maxX = s.centerX
            if (s.centerY < minY) minY = s.centerY
            if (s.centerY > maxY) maxY = s.centerY
        }
        val jitterExceeded = scaleChanged || (maxX - minX) > config.maxStableJitterNorm || (maxY - minY) > config.maxStableJitterNorm
        if (jitterExceeded) {
            referenceSpan = shoulderSpan
            stableSamples.clear()
            stableSamples.add(StableSample(obs.timestampNs, shoulderCenterX, shoulderCenterY))
        }

        val stableDuration = obs.timestampNs - stableSamples.first().timestampNs
        val urgentStop = lastSpokenCue == GuidanceCue.MOVE_LEFT_A_BIT || lastSpokenCue == GuidanceCue.MOVE_RIGHT_A_BIT
        val settled = stableSamples.size >= config.minStableFrames && stableDuration >= config.stableWindowNs
        // Once settled, D owns the countdown audio. A recurring HOLD would speak over the numbers.
        val speakHold = !settled && canSpeakCue(GuidanceCue.HOLD_STILL, nowNs, urgent = urgentStop)
        if (speakHold) {
            lastSpokenCue = GuidanceCue.HOLD_STILL
            lastSpokenNowNs = nowNs
        }

        val wasReady = lastReadiness == ReadinessState.READY
        if (!settled) {
            lastReadiness = ReadinessState.HOLD
            return GuidanceDecision(
                targetRevision = target.targetRevision,
                frameId = obs.frameId,
                cue = GuidanceCue.HOLD_STILL,
                readiness = ReadinessState.HOLD,
                ready = false,
                validUntilNs = decisionValidUntil,
                shouldSpeak = speakHold,
                flushSpeechQueue = contextSwitched || urgentStop || (wasReady && jitterExceeded),
                abortCountdown = contextSwitched || wasReady,
                reason = if (jitterExceeded) "subject_not_settled" else "stabilizing",
                shoulderCenterX = shoulderCenterX,
                rawHorizontalErrorNorm = rawErrorX,
                continuousStableNs = stableDuration,
                roundId = target.roundId,
            )
        }

        if (decisionValidUntil <= nowNs) {
            return failClosed(target.targetRevision, obs.frameId, "readiness_expired", nowNs = nowNs, forceFlush = contextSwitched, roundId = target.roundId)
        }
        lastReadiness = ReadinessState.READY
        return GuidanceDecision(
            targetRevision = target.targetRevision,
            frameId = obs.frameId,
            cue = GuidanceCue.HOLD_STILL,
            readiness = ReadinessState.READY,
            ready = true,
            validUntilNs = decisionValidUntil,
            shouldSpeak = speakHold,
            flushSpeechQueue = contextSwitched || urgentStop,
            abortCountdown = contextSwitched,
            reason = "ready_for_countdown_or_capture",
            shoulderCenterX = shoulderCenterX,
            rawHorizontalErrorNorm = rawErrorX,
            continuousStableNs = stableDuration,
            roundId = target.roundId,
        )
    }
}
