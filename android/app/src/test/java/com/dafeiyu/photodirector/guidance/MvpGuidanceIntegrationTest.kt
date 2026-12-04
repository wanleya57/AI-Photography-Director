package com.dafeiyu.photodirector.guidance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MvpGuidanceIntegrationTest {
    @Test
    fun targetBoxRecommenderClampsInsideStandingZoneAndBumpsMonotonicRevision() {
        val recommender = TargetBoxRecommender(initialRevision = 10L)
        val zone = StandingZoneNorm(minX = 0.35, maxX = 0.65, confirmed = true)

        val t1 = recommender.recommend("s1", zone, FramingPreset.CENTER_HALF_BODY, "pose_front", "v1", roundId = "r1")
        assertEquals(11L, t1.targetRevision)
        assertEquals("r1", t1.roundId)
        assertEquals(0.50, t1.targetBox.centerX, 1e-9)

        val t2 = recommender.recommend("s1", zone, FramingPreset.RULE_OF_THIRDS_RIGHT, "pose_side_a", "v2", roundId = "r2")
        assertEquals(12L, t2.targetRevision)
        assertTrue(t2.targetBox.centerX in zone.minX..zone.maxX)

        var rejected = false
        try {
            recommender.selectCustomBox("s1", zone, NormalizedBox(0.05, 0.2, 0.25, 0.8), "pose_front", "v1")
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun speechAndCountdownGuardAbortOnExpiryRoundOrRevisionChange() {
        val readyDecision = GuidanceDecision(
            targetRevision = 2L,
            frameId = "f10",
            cue = GuidanceCue.HOLD_STILL,
            readiness = ReadinessState.READY,
            ready = true,
            validUntilNs = 2_000_000_000L,
            shouldSpeak = true,
            flushSpeechQueue = true,
            abortCountdown = false,
            reason = "ready_for_countdown_or_capture",
            roundId = "round_2",
        )
        val speechFresh = SpeechPromptController.toSpeechCommand(readyDecision, nowNs = 1_900_000_000L, activeRoundId = "round_2")
        assertTrue(speechFresh.flushQueue)
        assertEquals("停住，保持不动", speechFresh.textToSpeak)

        // Expired speech command must be suppressed
        val speechExpired = SpeechPromptController.toSpeechCommand(readyDecision, nowNs = 2_000_000_000L, activeRoundId = "round_2")
        assertNull(speechExpired.textToSpeak)

        // Mismatched round speech command must be suppressed
        val speechWrongRound = SpeechPromptController.toSpeechCommand(readyDecision, nowNs = 1_900_000_000L, activeRoundId = "round_3")
        assertNull(speechWrongRound.textToSpeak)

        val ok = SpeechPromptController.checkCountdownValidity(readyDecision, 2L, 1_900_000_000L, true, activeRoundId = "round_2")
        assertEquals(CountdownAction.CONTINUE_OR_START, ok.action)

        val expired = SpeechPromptController.checkCountdownValidity(readyDecision, 2L, 2_000_000_001L, true, activeRoundId = "round_2")
        assertEquals(CountdownAction.ABORT_COUNTDOWN, expired.action)

        val staleRev = SpeechPromptController.checkCountdownValidity(readyDecision, 3L, 1_900_000_000L, true, activeRoundId = "round_2")
        assertEquals(CountdownAction.ABORT_COUNTDOWN, staleRev.action)

        val wrongRound = SpeechPromptController.checkCountdownValidity(readyDecision, 2L, 1_900_000_000L, true, activeRoundId = "round_3")
        assertEquals(CountdownAction.ABORT_COUNTDOWN, wrongRound.action)
    }

    @Test
    fun cloudPreviewPayloadMatchesVersionsAndEscapesControlCharsInJson() {
        val recommender = TargetBoxRecommender()
        val zone = StandingZoneNorm(0.25, 0.75, true)
        val spec = recommender.recommend("sess_9", zone, FramingPreset.CENTER_HALF_BODY, "pose\na", "v1\t2")
        val payload = CloudPreviewTargetPayload.fromTargetSpec(
            spec,
            requestId = "req_99",
            subjectPhotoVersion = "sub_v2",
            sceneFrameVersion = "scn_v3",
        )
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { payload.copy(requestId = "") }
        val json = payload.toJson()
        assertTrue(json.contains("\"request_id\":\"req_99\""))
        assertTrue(json.contains("\"pose_template_id\":\"pose\\na\""))
        assertTrue(json.contains("\"pose_template_version\":\"v1\\t2\""))
        assertFalse(json.contains("\n"))

        assertTrue(payload.matchesResponse("sess_9", 1L, "pose\na", "v1\t2", "req_99", "sub_v2", "scn_v3"))
        assertFalse(payload.matchesResponse("sess_9", 1L, "pose\na", "v1\t2", "req_old", "sub_v2", "scn_v3"))
        assertFalse(payload.matchesResponse("sess_9", 1L, "pose\na", "v1\t2", "req_99", "sub_v1", "scn_v3"))
        assertFalse(payload.matchesResponse("sess_9", 1L, "pose\na", "v1\t2"))
        assertFalse(payload.matchesResponse("sess_9", 0L, "pose\na", "v1\t2"))
    }

    @Test
    fun trialRecorderSeparatesRequestedVsActuallySpokenAndEnforcesMaxEntries() {
        val recorder = GuidanceTrialRecorder(maxEntries = 3)
        for (i in 0 until 5) {
            val dec = GuidanceDecision(
                targetRevision = 1L,
                frameId = "f$i",
                cue = GuidanceCue.HOLD_STILL,
                readiness = ReadinessState.HOLD,
                ready = false,
                validUntilNs = 1_000_000_000L,
                shouldSpeak = (i % 2 == 0),
                utteranceId = if (i == 2) "utt_1" else null,
                flushSpeechQueue = false,
                abortCountdown = false,
                reason = "stabilizing",
            )
            recorder.record(i * 100_000_000L, i * 100_000_000L + 10_000_000L, dec)
        }
        recorder.recordUtteranceStarted("round_1", "f2", "utt_1", 215_000_000L)
        recorder.recordUtteranceStarted("other", "f2", "utt_1", 216_000_000L)
        recorder.recordUtteranceStarted("round_1", "f2", "utt_1", 217_000_000L)
        val summary = recorder.summarize()
        assertEquals(3, summary.totalFrames)
        assertEquals(2, summary.droppedEntryCount)
        assertEquals(1, summary.actuallySpokenCount)
        assertTrue(recorder.utteranceStartsCsv().contains("round_1,f2,utt_1,215000000"))
    }

    @Test
    fun sharedContractSamplesMatchPythonReferenceExactly() {
        val target = FramingTargetSpec(
            sessionId = "sess_demo_01",
            targetRevision = 1L,
            targetBox = NormalizedBox(0.30, 0.14, 0.70, 0.86),
            poseTemplateId = "half_body_front_a",
            poseTemplateVersion = "v1",
            standingZoneConfirmed = true,
        )
        // Case 1: valid_rear_non_mirrored_subject_on_image_left_moves_subject_left
        val c1 = Framing2DGuidanceEngine().update(
            target,
            BodyObservation2D(
                sessionId = "sess_demo_01",
                cameraSessionEpochId = "cam_1",
                frameId = "frame_001",
                timestampNs = 1_000_000_000L,
                clockId = "mono_0",
                coordinateSpace = CoordinateSpace.P_CANONICAL_NORM,
                orientationVerified = true,
                imageHorizontallyMirrored = false,
                subjectStatus = SubjectCountStatus.SINGLE_CONFIRMED,
                leftShoulder = Keypoint2D(0.45, 0.35, 0.95, 0.95, true),
                rightShoulder = Keypoint2D(0.25, 0.35, 0.94, 0.95, true),
            ),
            nowNs = 1_020_000_000L,
            nowClockId = "mono_0",
        )
        assertEquals(GuidanceCue.MOVE_LEFT_A_BIT, c1.cue)
        assertEquals(ReadinessState.HOLD, c1.readiness)
        assertFalse(c1.ready)
        assertTrue(c1.shouldSpeak)
        assertFalse(c1.abortCountdown)

        // Case 2: failure_multiple_subjects_revokes_direction_and_aborts_countdown
        val c2 = Framing2DGuidanceEngine().update(
            target,
            BodyObservation2D(
                sessionId = "sess_demo_01",
                cameraSessionEpochId = "cam_1",
                frameId = "frame_002",
                timestampNs = 2_000_000_000L,
                clockId = "mono_0",
                coordinateSpace = CoordinateSpace.P_CANONICAL_NORM,
                orientationVerified = true,
                imageHorizontallyMirrored = false,
                subjectStatus = SubjectCountStatus.MULTIPLE,
                leftShoulder = Keypoint2D(0.60, 0.35, 0.90, 0.95, true),
                rightShoulder = Keypoint2D(0.40, 0.35, 0.90, 0.95, true),
            ),
            nowNs = 2_020_000_000L,
            nowClockId = "mono_0",
        )
        assertEquals(GuidanceCue.OBSERVATION_MISSING, c2.cue)
        assertEquals(ReadinessState.UNKNOWN, c2.readiness)
        assertFalse(c2.ready)
        assertTrue(c2.abortCountdown)

        // Case 3: failure_clock_domain_mismatch_returns_unknown
        val c3 = Framing2DGuidanceEngine().update(
            target,
            BodyObservation2D(
                sessionId = "sess_demo_01",
                cameraSessionEpochId = "cam_1",
                frameId = "frame_003",
                timestampNs = 3_000_000_000L,
                clockId = "mono_0",
                coordinateSpace = CoordinateSpace.P_CANONICAL_NORM,
                orientationVerified = true,
                imageHorizontallyMirrored = false,
                subjectStatus = SubjectCountStatus.SINGLE_CONFIRMED,
                leftShoulder = Keypoint2D(0.60, 0.35, 0.95, 0.95, true),
                rightShoulder = Keypoint2D(0.40, 0.35, 0.95, 0.95, true),
            ),
            nowNs = 3_020_000_000L,
            nowClockId = "mono_other",
        )
        assertEquals(GuidanceCue.OBSERVATION_MISSING, c3.cue)
        assertEquals(ReadinessState.UNKNOWN, c3.readiness)
        assertFalse(c3.ready)
        assertTrue(c3.abortCountdown)
    }
}
