package com.dafeiyu.photodirector.guidance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Framing2DGuidanceEngineTest {
    private fun target(
        rev: Long = 1L,
        box: NormalizedBox = NormalizedBox(0.30, 0.15, 0.70, 0.85),
        roundId: String = "round_1",
    ) = FramingTargetSpec(
        sessionId = "sess_1",
        targetRevision = rev,
        targetBox = box,
        poseTemplateId = "half_body_front_a",
        poseTemplateVersion = "v1",
        standingZoneConfirmed = true,
        roundId = roundId,
    )

    private fun obs(
        frameId: String,
        tsNs: Long,
        centerX: Double,
        centerY: Double = 0.35,
        mirrored: Boolean = false,
        facingCamera: Boolean = true,
        includeHips: Boolean = false,
        hipCenterX: Double = centerX,
        hipCenterY: Double = 0.65,
        visibility: Double = 0.95,
        presence: Double = 1.0,
        kpValid: Boolean = true,
        subjectStatus: SubjectCountStatus = SubjectCountStatus.SINGLE_CONFIRMED,
        poseAdjust: Boolean = false,
        roundId: String = "round_1",
    ): BodyObservation2D {
        val halfSpan = 0.10
        val rsX = if (!mirrored) {
            if (facingCamera) centerX - halfSpan else centerX + halfSpan
        } else {
            if (facingCamera) centerX + halfSpan else centerX - halfSpan
        }
        val lsX = if (!mirrored) {
            if (facingCamera) centerX + halfSpan else centerX - halfSpan
        } else {
            if (facingCamera) centerX - halfSpan else centerX + halfSpan
        }
        return BodyObservation2D(
            sessionId = "sess_1",
            cameraSessionEpochId = "cam_1",
            frameId = frameId,
            timestampNs = tsNs,
            clockId = "mono_0",
            coordinateSpace = CoordinateSpace.P_CANONICAL_NORM,
            orientationVerified = true,
            poseStatus = PoseAssessmentStatus.SATISFIED,
            imageHorizontallyMirrored = mirrored,
            subjectStatus = subjectStatus,
            leftShoulder = Keypoint2D(lsX, centerY, visibility, presence = presence, valid = kpValid),
            rightShoulder = Keypoint2D(rsX, centerY, visibility, presence = presence, valid = kpValid),
            leftHip = if (includeHips) Keypoint2D(hipCenterX + 0.08, hipCenterY, 0.90, presence = 0.95, valid = true) else null,
            rightHip = if (includeHips) Keypoint2D(hipCenterX - 0.08, hipCenterY, 0.90, presence = 0.95, valid = true) else null,
            poseAdjustmentNeeded = poseAdjust,
            poseAdjustmentHint = if (poseAdjust) "把右肩放松一点" else null,
            roundId = roundId,
        )
    }

    @Test
    fun subjectPerspectiveDirectionHandlesNonMirroredAndMirrored() {
        val engine = Framing2DGuidanceEngine()
        val t = target()
        val d1 = engine.update(t, obs("f1", 1_000_000_000L, centerX = 0.35, mirrored = false), 1_020_000_000L, "mono_0")
        assertEquals(GuidanceCue.MOVE_LEFT_A_BIT, d1.cue)
        assertTrue(d1.shouldSpeak)
        assertNotNull(d1.validUntilNs)

        val engineMirrored = Framing2DGuidanceEngine()
        val d2 = engineMirrored.update(t, obs("f1", 1_000_000_000L, centerX = 0.35, mirrored = true), 1_020_000_000L, "mono_0")
        assertEquals(GuidanceCue.MOVE_RIGHT_A_BIT, d2.cue)
    }

    @Test
    fun rejectsBackTurnedSubjectAndInvertedTorsoButAcceptsMissingHips() {
        val engine = Framing2DGuidanceEngine()
        val t = target()
        val back = engine.update(t, obs("f1", 1_000_000_000L, 0.35, facingCamera = false), 1_010_000_000L, "mono_0")
        assertEquals(ReadinessState.UNKNOWN, back.readiness)
        assertEquals(GuidanceCue.ADJUST_POSE, back.cue)

        val badTorso = engine.update(t, obs("f2", 1_100_000_000L, 0.50, includeHips = true, hipCenterY = 0.30), 1_110_000_000L, "mono_0")
        assertEquals(ReadinessState.UNKNOWN, badTorso.readiness)

        // Missing hips (upper-body only) reaches READY after >= 3 continuous frames spanning 450ms
        val d3 = engine.update(t, obs("f3", 2_000_000_000L, 0.50, includeHips = false), 2_010_000_000L, "mono_0")
        assertEquals(ReadinessState.HOLD, d3.readiness)
        val d3b = engine.update(t, obs("f3b", 2_250_000_000L, 0.50, includeHips = false), 2_260_000_000L, "mono_0")
        assertEquals(ReadinessState.HOLD, d3b.readiness)
        val d4 = engine.update(t, obs("f4", 2_500_000_000L, 0.50, includeHips = false), 2_510_000_000L, "mono_0")
        assertEquals(ReadinessState.READY, d4.readiness)
        assertTrue(d4.ready)
        assertNotNull(d4.validUntilNs)
    }

    @Test
    fun targetRevisionChangeFlushesSpeechAndAbortsCountdown() {
        val engine = Framing2DGuidanceEngine()
        val t1 = target(rev = 1L)
        engine.update(t1, obs("f1", 1_000_000_000L, 0.50), 1_010_000_000L, "mono_0")
        engine.update(t1, obs("f1b", 1_250_000_000L, 0.50), 1_260_000_000L, "mono_0")
        val ready = engine.update(t1, obs("f2", 1_500_000_000L, 0.50), 1_510_000_000L, "mono_0")
        assertTrue(ready.ready)

        val t2 = target(rev = 2L)
        val afterSwitch = engine.update(t2, obs("f3", 1_600_000_000L, 0.50), 1_610_000_000L, "mono_0")
        assertFalse(afterSwitch.ready)
        assertEquals(2L, afterSwitch.targetRevision)
        assertTrue(afterSwitch.flushSpeechQueue)
        assertTrue(afterSwitch.abortCountdown)
    }

    @Test
    fun handlesLateFramesSubjectExitAndLongGapRecovery() {
        val engine = Framing2DGuidanceEngine()
        val t = target()
        val late = engine.update(t, obs("f1", 1_000_000_000L, 0.50), 1_500_000_000L, "mono_0")
        assertEquals(ReadinessState.UNKNOWN, late.readiness)
        assertTrue(late.abortCountdown)

        val ok1 = engine.update(t, obs("f2", 2_000_000_000L, 0.50), 2_010_000_000L, "mono_0")
        assertEquals(ReadinessState.HOLD, ok1.readiness)

        val gone = engine.update(t, obs("f3", 2_100_000_000L, 0.50, subjectStatus = SubjectCountStatus.NONE), 2_110_000_000L, "mono_0")
        assertEquals(ReadinessState.UNKNOWN, gone.readiness)
        assertTrue(gone.abortCountdown)

        val rec = engine.update(t, obs("f4", 4_000_000_000L, 0.50), 4_010_000_000L, "mono_0")
        assertFalse(rec.ready)
        assertEquals(ReadinessState.HOLD, rec.readiness)
    }

    @Test
    fun cooldownSuppressesSpamButUrgentStopSpeaksImmediately() {
        val engine = Framing2DGuidanceEngine()
        val t = target()
        val d1 = engine.update(t, obs("f1", 1_000_000_000L, 0.35), 1_010_000_000L, "mono_0")
        assertTrue(d1.shouldSpeak)
        val d2 = engine.update(t, obs("f2", 1_200_000_000L, 0.36), 1_210_000_000L, "mono_0")
        assertEquals(GuidanceCue.MOVE_LEFT_A_BIT, d2.cue)
        assertFalse(d2.shouldSpeak)

        val d3 = engine.update(t, obs("f3", 1_300_000_000L, 0.50), 1_310_000_000L, "mono_0")
        assertEquals(GuidanceCue.HOLD_STILL, d3.cue)
        assertTrue(d3.shouldSpeak)
        assertTrue(d3.flushSpeechQueue)
    }

    @Test
    fun gptRedTeamCounterexamplesOutOfBoxJumpAndOscillationNeverReady() {
        // CE2-1: shoulder Y = 0.98 outside [0.15, 0.85]
        val engY = Framing2DGuidanceEngine()
        val t = target()
        for (i in 0 until 6) {
            val ts = (i + 1) * 100_000_000L
            assertFalse(engY.update(t, obs("y$i", ts, 0.50, centerY = 0.98), ts + 10_000_000L, "mono_0").ready)
        }

        // CE2-2: narrow box [0.49, 0.51], shoulder X = 0.53
        val engX = Framing2DGuidanceEngine()
        val narrow = target(box = NormalizedBox(0.49, 0.15, 0.51, 0.85))
        for (i in 0 until 6) {
            val ts = (i + 1) * 100_000_000L
            assertFalse(engX.update(narrow, obs("x$i", ts, 0.53), ts + 10_000_000L, "mono_0").ready)
        }

        // CE2-3: sudden jump from 0.50 to 0.40 revokes READY immediately
        val engJump = Framing2DGuidanceEngine()
        for (i in 0 until 6) {
            val ts = (i + 1) * 100_000_000L
            engJump.update(t, obs("j$i", ts, 0.50), ts + 10_000_000L, "mono_0")
        }
        val jump = engJump.update(t, obs("j_jump", 700_000_000L, 0.40), 710_000_000L, "mono_0")
        assertFalse(jump.ready)
        assertTrue(jump.abortCountdown)

        // CE2-4: oscillating 0.465 / 0.535 every 100ms never settles READY
        val engOsc = Framing2DGuidanceEngine()
        val xs = doubleArrayOf(0.465, 0.535, 0.465, 0.535, 0.465, 0.535)
        for (i in xs.indices) {
            val ts = (i + 1) * 100_000_000L
            assertFalse(engOsc.update(t, obs("o$i", ts, xs[i]), ts + 10_000_000L, "mono_0").ready)
        }
    }

    @Test
    fun gptRedTeam600msGapRejectedWhile3FpsStationaryReachesReady() {
        val t = target()
        // 600ms unobserved gap
        val engGap = Framing2DGuidanceEngine()
        assertFalse(engGap.update(t, obs("g1", 100_000_000L, 0.50), 110_000_000L, "mono_0").ready)
        assertFalse(engGap.update(t, obs("g2", 700_000_000L, 0.50), 710_000_000L, "mono_0").ready)

        // 3 FPS (333ms) + 120ms inference reaches READY at 666ms
        val eng3 = Framing2DGuidanceEngine()
        var firstReadyMs: Long? = null
        for (i in 0 until 10) {
            val ts = i * 333_000_000L
            val d = eng3.update(t, obs("s$i", ts, 0.50), ts + 120_000_000L, "mono_0")
            if (d.ready && firstReadyMs == null) firstReadyMs = ts / 1_000_000L
        }
        assertEquals(666L, firstReadyMs)
    }

    @Test
    fun gptRedTeamCancelRoundLockSingleFlushAndRev2MultipleParity() {
        val t1 = target(rev = 1L)
        val t2 = target(rev = 2L)

        // 10 consecutive NONEs flush at most once
        val engNone = Framing2DGuidanceEngine()
        engNone.update(t1, obs("f0", 100_000_000L, 0.35), 110_000_000L, "mono_0")
        var flushes = 0
        for (i in 0 until 10) {
            val ts = (i + 2) * 100_000_000L
            val d = engNone.update(t1, obs("n$i", ts, 0.35, subjectStatus = SubjectCountStatus.NONE), ts + 10_000_000L, "mono_0")
            if (d.flushSpeechQueue) flushes += 1
        }
        assertTrue(flushes <= 1)

        // USER_CANCELLED blocks queued callback for same round
        val engCancel = Framing2DGuidanceEngine()
        engCancel.update(t1, obs("c1", 100_000_000L, 0.35), 110_000_000L, "mono_0")
        engCancel.reset(GuidanceResetReason.USER_CANCELLED)
        val afterCancel = engCancel.update(t1, obs("c2", 150_000_000L, 0.35), 160_000_000L, "mono_0")
        assertFalse(afterCancel.shouldSpeak)
        assertEquals("round_cancelled", afterCancel.reason)

        // rev1 move -> rev2 first frame MULTIPLE flushes speech queue (Python/Kotlin parity)
        val engParity = Framing2DGuidanceEngine()
        engParity.update(t1, obs("p1", 100_000_000L, 0.35), 110_000_000L, "mono_0")
        val mult = engParity.update(t2, obs("p2", 200_000_000L, 0.35, subjectStatus = SubjectCountStatus.MULTIPLE), 210_000_000L, "mono_0")
        assertTrue(mult.flushSpeechQueue)
    }

    @Test
    fun geometryRevisionAndMirrorChangeFlushStaleSpeechAndCountdown() {
        val t = target()
        // Case 1: geometryRevision bump while READY must flush countdown speech
        val eng = Framing2DGuidanceEngine()
        lateinit var last: GuidanceDecision
        for (i in 0 until 6) {
            val ts = (i + 1) * 100_000_000L
            last = eng.update(t, obs("g$i", ts, 0.50), ts + 10_000_000L, "mono_0")
        }
        assertTrue(last.ready)
        val revBumped = eng.update(
            t,
            obs("g_rev", 700_000_000L, 0.50).copy(geometryRevision = 1L),
            710_000_000L,
            "mono_0",
        )
        assertFalse(revBumped.ready)
        assertTrue(revBumped.abortCountdown)
        assertTrue(revBumped.flushSpeechQueue)

        // Case 2: mirror flip while speaking directional cue must flush stale opposite speech
        val eng2 = Framing2DGuidanceEngine()
        val d1 = eng2.update(t, obs("m0", 100_000_000L, 0.35, mirrored = false), 110_000_000L, "mono_0")
        assertEquals(GuidanceCue.MOVE_LEFT_A_BIT, d1.cue)
        assertTrue(d1.shouldSpeak)
        val d2 = eng2.update(t, obs("m1", 200_000_000L, 0.35, mirrored = true), 210_000_000L, "mono_0")
        assertEquals(GuidanceCue.MOVE_RIGHT_A_BIT, d2.cue)
        assertTrue(d2.flushSpeechQueue)
    }
}
