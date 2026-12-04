package com.dafeiyu.photodirector.guidance

import org.junit.Assert.*
import org.junit.Test

class LiveGuidanceTest {
    private val ms = 1_000_000L
    private class Timer : GuidanceTimer {
        var now = 0L
        var task: Runnable? = null
        override fun nowNs() = now
        override fun postAt(deadlineNs: Long, task: Runnable) { this.task = task }
        override fun remove(task: Runnable) { if (this.task === task) this.task = null }
    }
    private val timer = Timer()
    private val events = mutableListOf<GuidanceDecision>()
    private val live = LiveGuidance(Framing2DConfig(), "boot", timer) { _, event -> events.add(event) }
    private val target = FramingTargetSpec("s", 1, NormalizedBox(.3,.15,.7,.85), "pose","v1",true, "r1")
    private val round = live.start(target, "camera1")

    private fun frame(t: Long, x: Double = .5, latency: Long = 0, handle: GuidanceRound = round,
                      epoch: String = "camera1", span: Double = .18, mirror: Boolean = false, revision: Long = 0,
                      pose: PoseAssessmentStatus = PoseAssessmentStatus.SATISFIED) {
        timer.now = (t + latency) * ms
        val halfSpan = if (mirror) -span / 2 else span / 2
        live.update(handle, BodyObservation2D(
            "s", epoch, "f$t", t * ms, "boot", CoordinateSpace.P_CANONICAL_NORM, true, mirror,
            SubjectCountStatus.SINGLE_CONFIRMED, Keypoint2D(x+halfSpan,.4,.95,1.0,true),
            Keypoint2D(x-halfSpan,.4,.95,1.0,true), roundId = handle.target.roundId, poseStatus = pose, geometryRevision = revision,
        ))
    }

    @Test fun approachingCameraCannotKeepAPermit() {
        for (i in 0..35) {
            frame(i * 100L, span = .10 + .015 * i)
            assertNull(live.countdownPermit(round))
        }
        for (i in 36..42) frame(i * 100L, span = .625)
        assertNotNull(live.countdownPermit(round))
    }

    @Test fun mirrorAndMappingChangesInvalidateCountdown() {
        for (i in 0..6) frame(i * 100L)
        val first = live.countdownPermit(round)!!
        frame(700, mirror = true)
        assertFalse(live.canCapture(first, "camera1"))
        for (i in 8..14) frame(i * 100L, mirror = true)
        val second = live.countdownPermit(round)!!
        frame(1500, mirror = true, revision = 1)
        assertFalse(live.canCapture(second, "camera1"))
        frame(1600, revision = 0)
        assertEquals("stale_geometry_revision", events.last().reason)
    }

    @Test fun continuousSixFpsKeepsOnePermitForThreeSecondsAndRevokesItAtDeadline() {
        for (i in 0L..3L) frame(167*i, latency = 120)
        val permit = live.countdownPermit(round)!!
        for (i in 4L..22L) {
            frame(167*i, latency = 120)
            assertFalse(events.last().abortCountdown)
            assertFalse(events.last().shouldSpeak)
            assertSame(permit, live.countdownPermit(round))
        }
        assertTrue(live.canCapture(permit, "camera1"))
        timer.now = events.last().validUntilNs!!
        timer.task!!.run()
        assertTrue(events.last().abortCountdown)
        assertFalse(live.canCapture(permit, "camera1"))
    }

    @Test fun threeFpsWithSlowInferenceCannotStartAnUnfinishableCountdown() {
        for (i in 0L..12L) {
            frame(i*333, latency = 120)
            assertNull(live.countdownPermit(round))
        }
        assertEquals("insufficient_fresh_coverage", events.last().reason)
    }

    @Test fun delayedWatchdogCannotBridgeExpiredPermitOrClearTheNextRound() {
        for (t in 0L..500L step 100) frame(t)
        val old = live.countdownPermit(round)!!
        val oldTask = timer.task!!
        frame(900, latency = 20)
        assertFalse(live.canCapture(old, "camera1"))
        val next = live.start(target.copy(targetRevision = 2), "camera2")
        frame(1000, handle = next, epoch = "camera2")
        val fresh = live.currentDecision(next)
        oldTask.run()
        frame(1005, x = .25, handle = round)
        assertSame(fresh, live.currentDecision(next))
    }

    @Test fun cancelAndCameraReopenInvalidateQueuedSpeechAndCapture() {
        frame(0, x = .25)
        val move = events.last()
        live.reset(GuidanceResetReason.USER_CANCELLED)
        frame(50, x = .25)
        assertNull(live.takeSpeech(round, move))
        val next = live.start(target, "camera1")
        for (t in 100L..600L step 100) frame(t, handle = next)
        val permit = live.countdownPermit(next)!!
        assertFalse(live.canCapture(permit, "camera2"))
        assertNull(live.currentDecision(next))
    }

    @Test fun pendingSpeechCanBeTakenOnceAndNeverAfterReversalOrExpiry() {
        frame(0, x = .3)
        val first = events.last()
        frame(100, x = .7)
        assertNull(live.takeSpeech(round, first))
        assertFalse(events.last().shouldSpeak)
        for (t in 200L..1200L step 100) frame(t, x = .7)
        val reverse = events.last()
        assertEquals("往你右边挪一点", live.takeSpeech(round, reverse)!!.textToSpeak)
        assertNull(live.takeSpeech(round, reverse))
        frame(1300)
        val stop = events.last()
        timer.now = stop.validUntilNs!!
        assertNull(live.takeSpeech(round, stop))
    }

    @Test fun unknownPoseRequiresExplicitFramingOnlySelection() {
        for (t in 0L..500L step 100) frame(t, pose = PoseAssessmentStatus.NOT_EVALUATED)
        assertEquals("pose_not_evaluated", events.last().reason)
        assertNull(live.countdownPermit(round))
        val next = live.start(target.copy(requirePoseAssessment = false), "camera1")
        for (t in 600L..1100L step 100) frame(t, handle = next, pose = PoseAssessmentStatus.NOT_EVALUATED)
        assertNotNull(live.countdownPermit(next))
    }

    @Test fun alternatingDirectionsCannotIssueAnOppositeInstructionEveryFrame() {
        for (i in 0L..20L) frame(i*100, x = if (i%2 == 0L) .3 else .7)
        assertEquals(1, events.count { it.shouldSpeak })
        assertNull(live.countdownPermit(round))
    }

    @Test fun persistentSmallOffsetGetsACorrection() {
        for (t in 0L..800L step 100) frame(t, x = .44)
        assertTrue(events.any { it.cue == GuidanceCue.MOVE_LEFT_A_BIT && it.shouldSpeak })
        assertNull(live.countdownPermit(round))
    }

    @Test fun countdownAbortFlushesSpeechEvenWhenReadyHadNoActiveGuidanceAudioSource() {
        // Initial NONE speaks OBSERVATION_MISSING, then returning to center flushes it (audioSource becomes null)
        // and settles into READY during cooldown without re-speaking HOLD_STILL.
        timer.now = 0L
        live.update(round, BodyObservation2D(
            "s", "camera1", "n0", 0L, "boot", CoordinateSpace.P_CANONICAL_NORM, true, false,
            SubjectCountStatus.NONE, roundId = "r1",
        ))
        assertTrue(events.last().shouldSpeak)
        for (t in 100L..600L step 100) frame(t, x = .50)
        val permit = live.countdownPermit(round)
        assertNotNull(permit)

        // Sudden departure while countdown is active must both abort countdown and flush countdown audio.
        frame(700L, x = .25)
        assertFalse(live.canCapture(permit!!, "camera1"))
        assertTrue(events.last().abortCountdown)
        assertTrue(events.last().flushSpeechQueue)
    }

    @Test fun consecutiveNoneFramesAndMissingExpiryDoNotTruncateMissingSubjectPrompt() {
        timer.now = 10 * ms
        live.update(round, BodyObservation2D(
            "s", "camera1", "n0", 0L, "boot", CoordinateSpace.P_CANONICAL_NORM, true, false,
            SubjectCountStatus.NONE, roundId = "r1",
        ))
        val firstMissing = events.last()
        assertTrue(firstMissing.shouldSpeak)
        assertEquals("请站回画面中", live.takeSpeech(round, firstMissing)?.textToSpeak)

        // 10 consecutive NONE frames must not flush the active OBSERVATION_MISSING prompt.
        var flushes = 0
        for (i in 1..10) {
            val ts = i * 100L
            timer.now = (ts + 10) * ms
            live.update(round, BodyObservation2D(
                "s", "camera1", "n$i", ts * ms, "boot", CoordinateSpace.P_CANONICAL_NORM, true, false,
                SubjectCountStatus.NONE, roundId = "r1",
            ))
            if (events.last().flushSpeechQueue) flushes += 1
        }
        assertEquals(0, flushes)

        // Watchdog expiry of OBSERVATION_MISSING (no countdown active) must not truncate that prompt either.
        val deadline = events.last().validUntilNs!!
        timer.now = deadline
        timer.task!!.run()
        assertEquals("evidence_expired", events.last().reason)
        assertFalse(events.last().flushSpeechQueue)
    }
}
