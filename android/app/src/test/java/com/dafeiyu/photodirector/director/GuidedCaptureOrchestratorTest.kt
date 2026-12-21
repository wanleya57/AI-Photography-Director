package com.dafeiyu.photodirector.director

import com.dafeiyu.photodirector.capture.AnalysisFrame
import com.dafeiyu.photodirector.capture.AuthorizedCaptureRequest
import com.dafeiyu.photodirector.capture.CameraClockIds
import com.dafeiyu.photodirector.capture.CanonicalMapping
import com.dafeiyu.photodirector.capture.CaptureRequestArbiter
import com.dafeiyu.photodirector.capture.CropRectPx
import com.dafeiyu.photodirector.capture.FrameGeometry
import com.dafeiyu.photodirector.capture.StillCaptureMatcher
import com.dafeiyu.photodirector.capture.StillRecord
import com.dafeiyu.photodirector.guidance.Framing2DConfig
import com.dafeiyu.photodirector.guidance.GuidanceRound
import com.dafeiyu.photodirector.guidance.NormalizedBox
import com.dafeiyu.photodirector.guidance.SubjectCountStatus
import com.dafeiyu.photodirector.vision.HalfBodyPoseAssessor
import com.dafeiyu.photodirector.vision.LumaQuality
import com.dafeiyu.photodirector.vision.PoseCanonicalMapper
import com.dafeiyu.photodirector.vision.SourceLandmark
import com.dafeiyu.photodirector.vision.SourcePose2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * End-to-end deterministic JVM integration tests exercising the complete 12/08 gate loop:
 *   A AnalysisFrame (Camera2 sample crop + 90 deg rotation)
 *   -> C PoseCanonicalMapper + HalfBodyPoseAssessor
 *   -> B LiveGuidance + Framing2DGuidanceEngine
 *   -> D GuidedCaptureOrchestrator (Chinese TTS queue + 3-2-1 countdown + low-FPS fallback)
 *   -> A CaptureRequestArbiter + StillCaptureMatcher receipt reconciliation.
 */
class GuidedCaptureOrchestratorTest {
    private val ms = 1_000_000L

    private class FakeScheduler : OrchestratorScheduler {
        private data class Entry(val atNs: Long, val seq: Long, val task: Runnable)
        var now: Long = 0L
        private var seq = 0L
        private val queue = ArrayList<Entry>()

        override fun nowNs(): Long = now

        override fun postAt(deadlineNs: Long, task: Runnable) {
            queue.add(Entry(deadlineNs.coerceAtLeast(now), ++seq, task))
        }

        override fun postDelayed(delayMs: Long, task: Runnable) {
            queue.add(Entry(now + delayMs.coerceAtLeast(0L) * 1_000_000L, ++seq, task))
        }

        override fun remove(task: Runnable) {
            queue.removeAll { it.task === task }
        }

        fun advanceTo(targetNs: Long) {
            while (true) {
                val next = queue.filter { it.atNs <= targetNs }
                    .minWithOrNull(compareBy<Entry>({ it.atNs }, { it.seq }))
                    ?: break
                queue.remove(next)
                now = next.atNs
                next.task.run()
            }
            if (targetNs > now) now = targetNs
        }
    }

    private class RecordingSpeechSink(private val scheduler: FakeScheduler) : SpeechSink {
        val spoken = mutableListOf<Pair<String, String>>()
        var flushCount = 0

        override fun flush() {
            flushCount += 1
        }

        override fun speak(text: String, utteranceId: String, onStarted: (startedAtNs: Long) -> Unit) {
            spoken.add(text to utteranceId)
            onStarted(scheduler.nowNs() + 5_000_000L)
        }
    }

    private class FakeCameraGateway(
        private val scheduler: FakeScheduler,
        var activeEpoch: String = "cam-0-epoch-1",
        var autoSubmitToHardware: Boolean = true,
    ) : CaptureGateway {
        val arbiter = CaptureRequestArbiter()
        val matcher = StillCaptureMatcher(sessionEpoch = 1L)
        val acceptedRequests = mutableListOf<AuthorizedCaptureRequest>()
        val rejectedCodes = mutableListOf<Pair<String, String>>()
        val cancelledIds = mutableListOf<String>()

        override fun submitAuthorized(request: AuthorizedCaptureRequest) {
            when (val dec = arbiter.tryAccept(
                request, activeEpoch, scheduler.nowNs(), CameraClockIds.ANDROID_ELAPSED_REALTIME, false
            )) {
                CaptureRequestArbiter.AcceptDecision.Accepted -> {
                    acceptedRequests.add(request)
                    if (autoSubmitToHardware) {
                        arbiter.markSubmittedToHardware(request.captureRequestId)
                        matcher.begin(request.captureRequestId, scheduler.nowNs())
                    }
                }
                is CaptureRequestArbiter.AcceptDecision.Duplicate ->
                    rejectedCodes.add(request.captureRequestId to dec.code)
                is CaptureRequestArbiter.AcceptDecision.Rejected ->
                    rejectedCodes.add(request.captureRequestId to dec.code)
            }
        }

        override fun cancelAuthorized(captureRequestId: String, reason: String) {
            val res = arbiter.cancelBeforeSubmit(captureRequestId, reason)
            if (res == CaptureRequestArbiter.CancelResult.CANCELLED_PRE_SUBMIT) {
                cancelledIds.add(captureRequestId)
            }
        }

        fun completeWithVerifiedJpeg(captureId: String, sensorTsNs: Long, bytes: ByteArray = byteArrayOf(1, 2, 3)): StillRecord {
            // Deliver one mismatched stale image first to verify StillCaptureMatcher refuses cross-photo pairing.
            assertFalse(matcher.onImage(sensorTsNs - 999L, byteArrayOf(9, 9)))
            assertFalse(matcher.onResult(captureId, sensorTsNs))
            assertTrue(matcher.onImage(sensorTsNs, bytes))
            val outcome = matcher.pollComplete()!!
            assertTrue(outcome.valid)
            assertEquals(captureId, outcome.captureId)
            arbiter.recordSaved(captureId, "$captureId.jpg", matchValid = true)
            return StillRecord(
                captureId = captureId,
                file = File("$captureId.jpg"),
                sha256 = "abc123",
                sizeBytes = bytes.size.toLong(),
                width = 2880,
                height = 3840,
                actualWidth = 2880,
                actualHeight = 3840,
                jpegOrientation = 90,
                sensorTimestampNs = outcome.resultTimestampNs,
                imageTimestampNs = outcome.imageTimestampNs,
                matchMethod = outcome.method,
                matchDeltaNs = outcome.deltaNs,
                matchValid = true,
                matchReason = null,
                exposureTimeNs = 8_000_000L,
                iso = 200,
                aeState = 2,
                afState = 2,
                cameraId = "0",
                capturedAtUtc = "2026-12-04T00:00:00Z",
                captureMode = "CAMERA2_ONLY",
                sessionEpoch = 1L,
            )
        }
    }

    /** Construct a Camera2 1920x1080 crop=[240,0,1680,1080) 90-deg CW frame so source vertical = canonical X. */
    private fun feedCanonicalShoulders(
        scheduler: FakeScheduler,
        orchestrator: GuidedCaptureOrchestrator,
        round: GuidanceRound,
        captureMs: Long,
        latencyMs: Long = 100L,
        centerX: Double = 0.50,
        centerY: Double = 0.40,
        span: Double = 0.20,
        visibility: Double = 0.95,
        status: SubjectCountStatus = SubjectCountStatus.SINGLE_CONFIRMED,
        epoch: String = "cam-0-epoch-1",
        geoRev: Long = 1L,
    ) {
        val imageId = "ana-$captureMs"
        val geom = FrameGeometry(
            imageId = imageId,
            width = 1920,
            height = 1080,
            orientationDegrees = 90,
            displayRotationConstant = 0,
            sensorOrientation = 90,
            mirrored = false,
            cropRect = CropRectPx(240, 0, 1680, 1080),
            mappingToCanonical = CanonicalMapping.identityHomography(geoRev),
            canonicalWidth = 2880,
            canonicalHeight = 3840,
            canonicalSource = "STILL_JPEG_4_3",
        )
        val frame = AnalysisFrame(
            frameId = "f-$captureMs",
            cameraId = "0",
            cameraSessionEpochId = epoch,
            timestampNs = captureMs * ms,
            clockId = CameraClockIds.ANDROID_ELAPSED_REALTIME,
            geometry = geom,
        )
        // Under 90 deg CW rotation: canonical u = 1 - v_crop, canonical v = u_crop.
        // Invert back to raw 1920x1080 normalized source coordinates:
        val uSrc = (240.0 + centerY * 1440.0) / 1920.0
        val lsV = 1.0 - (centerX + span / 2.0)
        val rsV = 1.0 - (centerX - span / 2.0)
        val source = if (status == SubjectCountStatus.SINGLE_CONFIRMED) {
            SourcePose2D(
                imageId = imageId,
                subjectStatus = status,
                landmarks = listOf(
                    SourceLandmark(11, uSrc, lsV, visibility, 1.0, valid = true),
                    SourceLandmark(12, uSrc, rsV, visibility, 1.0, valid = true),
                ),
            )
        } else {
            SourcePose2D(imageId = imageId, subjectStatus = status, missingReason = "subject_missing")
        }
        val obs = PoseCanonicalMapper.toBodyObservation(
            frame, round.target.sessionId, round.target.roundId, source, round.target.poseTemplateId,
        )
        scheduler.advanceTo((captureMs + latencyMs) * ms)
        orchestrator.onObservation(round, obs, observationLatencyNs = latencyMs * ms, lightingState = "NORMAL")
    }

    @Test
    fun fullEndToEndLoopWalkInCountdownAuthorizedShutterAndReceipt() {
        val scheduler = FakeScheduler()
        val speech = RecordingSpeechSink(scheduler)
        val gateway = FakeCameraGateway(scheduler)
        val orchestrator = GuidedCaptureOrchestrator(
            sessionId = "sess-e2e",
            speechSink = speech,
            captureGateway = gateway,
            scheduler = scheduler,
            config = Framing2DConfig(),
        )
        orchestrator.onCameraEpochReady("cam-0-epoch-1")
        val round = orchestrator.startGuidedRound()!!

        // Subject starts on image-left (x=0.32) -> subject's own left ("往你左边挪一点")
        feedCanonicalShoulders(scheduler, orchestrator, round, captureMs = 100L, centerX = 0.32)
        assertTrue(speech.spoken.any { it.first == "往你左边挪一点" })

        // Walks to center (x=0.50) at 6 FPS (every 167ms) with 120ms latency through a full 3s countdown
        var t = 267L
        while (gateway.acceptedRequests.isEmpty() && t <= 5000L) {
            feedCanonicalShoulders(scheduler, orchestrator, round, captureMs = t, latencyMs = 120L, centerX = 0.50)
            t += 167L
        }

        assertEquals(1, gateway.acceptedRequests.size)
        val spokenTexts = speech.spoken.map { it.first }
        assertTrue(spokenTexts.contains("停住，保持不动"))
        assertTrue(spokenTexts.contains("三"))
        assertTrue(spokenTexts.contains("二"))
        assertTrue(spokenTexts.contains("一"))

        val req = gateway.acceptedRequests.single()
        // Duplicate submit with same requestId must never double-trigger hardware
        gateway.submitAuthorized(req)
        assertEquals(1, gateway.acceptedRequests.size)
        assertEquals("DUPLICATE_IN_FLIGHT", gateway.rejectedCodes.last().second)

        val record = gateway.completeWithVerifiedJpeg(req.captureRequestId, sensorTsNs = 9_999_000L)
        orchestrator.onCaptureSaved(record)
        assertEquals("拍好了", speech.spoken.last().first)
        assertEquals(DirectorMode.IDLE, orchestrator.state.mode)

        val metrics = orchestrator.recorder.summarize()
        assertTrue(metrics.spokenCueCount >= 2)
        assertEquals(metrics.spokenCueCount, metrics.actuallySpokenCount)
        assertEquals(0, metrics.directionReversalCount)
        val (traceCsv, startsCsv) = orchestrator.exportTrialCsvs()
        assertTrue(traceCsv.contains("utterance_id"))
        assertTrue(startsCsv.contains(round.target.roundId))
    }

    @Test
    fun consecutiveNoneFramesDoNotTruncateTtsPrompts() {
        val scheduler = FakeScheduler()
        val speech = RecordingSpeechSink(scheduler)
        val gateway = FakeCameraGateway(scheduler)
        val orchestrator = GuidedCaptureOrchestrator("sess-none", speech, gateway, scheduler)
        orchestrator.onCameraEpochReady("cam-0-epoch-1")
        val round = orchestrator.startGuidedRound()!!

        // Initial NONE speaks "请站回画面中"
        feedCanonicalShoulders(scheduler, orchestrator, round, captureMs = 100L, latencyMs = 10L, status = SubjectCountStatus.NONE)
        assertEquals("请站回画面中", speech.spoken.single().first)
        val flushesAfterFirst = speech.flushCount

        // 10 consecutive NONE frames + expiry watchdog must produce ZERO additional flushes
        for (i in 1..10) {
            feedCanonicalShoulders(
                scheduler, orchestrator, round,
                captureMs = 100L + i * 100L, latencyMs = 10L, status = SubjectCountStatus.NONE,
            )
        }
        scheduler.advanceTo(2000L * ms)
        assertEquals(flushesAfterFirst, speech.flushCount)
    }

    @Test
    fun cancelTargetSwitchAndExpiryAbortCountdownImmediately() {
        val scheduler = FakeScheduler()
        val speech = RecordingSpeechSink(scheduler)
        val gateway = FakeCameraGateway(scheduler, autoSubmitToHardware = false)
        val orchestrator = GuidedCaptureOrchestrator("sess-abort", speech, gateway, scheduler)
        orchestrator.onCameraEpochReady("cam-0-epoch-1")

        // 1) USER_CANCELLED mid-countdown
        val r1 = orchestrator.startGuidedRound()!!
        for (i in 0L..4L) {
            feedCanonicalShoulders(scheduler, orchestrator, r1, captureMs = 100L + i * 167L, latencyMs = 100L)
        }
        assertNotNull(orchestrator.state.countdownRemainingSec)
        val flushesBeforeCancel = speech.flushCount
        orchestrator.cancelByUser()
        assertNull(orchestrator.state.countdownRemainingSec)
        assertTrue(speech.flushCount > flushesBeforeCancel)
        scheduler.advanceTo(5000L * ms)
        assertTrue(gateway.acceptedRequests.isEmpty())

        // 2) Target/pose switch mid-countdown aborts old countdown & bumps revision
        val r2 = orchestrator.startGuidedRound()!!
        val oldRev = r2.target.targetRevision
        for (i in 0L..4L) {
            feedCanonicalShoulders(scheduler, orchestrator, r2, captureMs = 5100L + i * 167L, latencyMs = 100L)
        }
        assertNotNull(orchestrator.state.countdownRemainingSec)
        val switched = orchestrator.cycleTargetPresetAndPose()!!
        assertEquals(oldRev + 1L, switched.targetRevision)
        assertNull(orchestrator.state.countdownRemainingSec)
        scheduler.advanceTo(9000L * ms)
        assertTrue(gateway.acceptedRequests.isEmpty())

        // 3) Evidence expiry mid-countdown aborts countdown without firing shutter
        val r3 = orchestrator.activeGuidanceRound()!!
        for (i in 0L..4L) {
            feedCanonicalShoulders(scheduler, orchestrator, r3, captureMs = 9100L + i * 167L, latencyMs = 100L)
        }
        assertNotNull(orchestrator.state.countdownRemainingSec)
        scheduler.advanceTo(13000L * ms)
        assertNull(orchestrator.state.countdownRemainingSec)
        assertTrue(gateway.acceptedRequests.isEmpty())
    }

    @Test
    fun threeFpsSlowInferenceSuggestsAndCompletesUserConfirmedTimedFallback() {
        val scheduler = FakeScheduler()
        val speech = RecordingSpeechSink(scheduler)
        val gateway = FakeCameraGateway(scheduler)
        val orchestrator = GuidedCaptureOrchestrator("sess-3fps", speech, gateway, scheduler)
        orchestrator.onCameraEpochReady("cam-0-epoch-1")
        val round = orchestrator.startGuidedRound()!!

        for (i in 0L..6L) {
            feedCanonicalShoulders(scheduler, orchestrator, round, captureMs = i * 333L, latencyMs = 120L, centerX = 0.50)
        }
        assertTrue(orchestrator.state.timedFallbackSuggested)
        assertTrue(gateway.acceptedRequests.isEmpty())

        // User explicitly confirms timed single-shot fallback -> completes cleanly via single Camera2 owner
        assertTrue(orchestrator.startTimedFallbackCapture(seconds = 3))
        scheduler.advanceTo(scheduler.nowNs() + 3100L * ms)
        assertEquals(1, gateway.acceptedRequests.size)
        assertEquals("TIMED_FALLBACK", gateway.acceptedRequests.single().evidenceMode)
    }

    @Test
    fun unverifiedUnknownOutcomeReceiptNeverSpeaksDone() {
        val scheduler = FakeScheduler()
        val speech = RecordingSpeechSink(scheduler)
        val gateway = FakeCameraGateway(scheduler)
        val orchestrator = GuidedCaptureOrchestrator("sess-unk", speech, gateway, scheduler)
        orchestrator.onCameraEpochReady("cam-0-epoch-1")
        orchestrator.startTimedFallbackCapture(seconds = 1)
        scheduler.advanceTo(1100L * ms)
        val req = gateway.acceptedRequests.single()
        val unverified = StillRecord(
            captureId = req.captureRequestId,
            file = File("unk.jpg"),
            sha256 = "000",
            sizeBytes = 10L,
            width = 100,
            height = 100,
            actualWidth = 100,
            actualHeight = 100,
            jpegOrientation = 90,
            sensorTimestampNs = 100L,
            imageTimestampNs = 200L,
            matchMethod = "NONE",
            matchDeltaNs = 100L,
            matchValid = false,
            matchReason = "CAPTURE_TIMEOUT",
            exposureTimeNs = null,
            iso = null,
            aeState = null,
            afState = null,
            cameraId = "0",
            capturedAtUtc = "2026-12-04T00:00:00Z",
            persistenceState = "UNKNOWN_OUTCOME",
        )
        orchestrator.onCaptureSaved(unverified)
        assertFalse(speech.spoken.any { it.first == "拍好了" })
        assertTrue(orchestrator.state.statusText.contains("未知"))
    }

    @Test
    fun postSubmitCancelReconcilesLateReceiptSilentlyWithoutSpeakingDone() {
        val scheduler = FakeScheduler()
        val speech = RecordingSpeechSink(scheduler)
        val gateway = FakeCameraGateway(scheduler, autoSubmitToHardware = true)
        val orchestrator = GuidedCaptureOrchestrator("sess-late", speech, gateway, scheduler)
        orchestrator.onCameraEpochReady("cam-0-epoch-1")
        orchestrator.startTimedFallbackCapture(seconds = 1)
        scheduler.advanceTo(1100L * ms)
        val req = gateway.acceptedRequests.single()

        // User cancels after request already crossed into hardware capture
        orchestrator.cancelByUser()
        assertTrue(gateway.cancelledIds.isEmpty())
        val record = gateway.completeWithVerifiedJpeg(req.captureRequestId, sensorTsNs = 7_777_000L)
        orchestrator.onCaptureSaved(record)

        assertFalse(speech.spoken.any { it.first == "拍好了" })
        assertTrue(orchestrator.state.statusText.contains(record.file.name))
        assertTrue(orchestrator.state.statusText.contains("迟到回执"))
    }

    @Test
    fun authorizedAndTimedCaptureIdsAreStandardUuidsAndObservationsExportJsonl() {
        val scheduler = FakeScheduler()
        val speech = RecordingSpeechSink(scheduler)
        val gateway = FakeCameraGateway(scheduler)
        val orchestrator = GuidedCaptureOrchestrator("sess-uuid", speech, gateway, scheduler)
        orchestrator.onCameraEpochReady("cam-0-epoch-1")

        val round = orchestrator.startGuidedRound()!!
        var t = 100L
        while (gateway.acceptedRequests.isEmpty() && t <= 5000L) {
            feedCanonicalShoulders(scheduler, orchestrator, round, captureMs = t, latencyMs = 45L, centerX = 0.50)
            t += 167L
        }
        val guidedReq = gateway.acceptedRequests.single()
        assertEquals(guidedReq.captureRequestId, UUID.fromString(guidedReq.captureRequestId).toString())

        val guidedRec = gateway.completeWithVerifiedJpeg(guidedReq.captureRequestId, sensorTsNs = 11_000_000L)
        orchestrator.onCaptureSaved(guidedRec)
        orchestrator.recordShotForSelection(guidedRec, LumaQuality(250.0, 0.01, 0.01, 130.0))

        // Timed fallback request must also use a standard UUID
        assertTrue(orchestrator.startTimedFallbackCapture(seconds = 1))
        scheduler.advanceTo(scheduler.nowNs() + 1100L * ms)
        val timedReq = gateway.acceptedRequests.last()
        assertEquals(timedReq.captureRequestId, UUID.fromString(timedReq.captureRequestId).toString())
        val timedRec = gateway.completeWithVerifiedJpeg(timedReq.captureRequestId, sensorTsNs = 22_000_000L)
        orchestrator.onCaptureSaved(timedRec)
        // Even with higher sharpness, unguided timed shot must rank below guided composition-ok shot
        orchestrator.recordShotForSelection(timedRec, LumaQuality(900.0, 0.0, 0.0, 128.0))

        val ranked = orchestrator.rankedSessionShots()
        assertEquals(2, ranked.size)
        assertEquals(guidedReq.captureRequestId, ranked[0].frameId)
        assertTrue(ranked[0].reasons.contains("COMPOSITION_OK"))
        assertTrue(ranked[0].reasons.contains("EYE_EVIDENCE_UNKNOWN:LOW_CONFIDENCE"))
        assertEquals(timedReq.captureRequestId, ranked[1].frameId)

        // Observation JSONL must be populated with hip-absent reason & latency
        val jsonlLines = orchestrator.exportObservationJsonl().trim().lines()
        assertTrue(jsonlLines.isNotEmpty())
        assertTrue(jsonlLines.first().contains("\"cameraSessionId\":\"cam-0-epoch-1\""))
        assertTrue(jsonlLines.first().contains("\"missingReason\":\"hips_not_observed\""))
        assertTrue(jsonlLines.first().contains("\"observationLatencyNs\":45000000"))
    }

    @Test
    fun customTargetBoxSwitchAbortsCountdownAndBumpsRevision() {
        val scheduler = FakeScheduler()
        val speech = RecordingSpeechSink(scheduler)
        val gateway = FakeCameraGateway(scheduler)
        val orchestrator = GuidedCaptureOrchestrator("sess-custom", speech, gateway, scheduler)
        orchestrator.onCameraEpochReady("cam-0-epoch-1")

        val r1 = orchestrator.startGuidedRound()!!
        val oldRev = r1.target.targetRevision
        for (i in 0L..4L) {
            feedCanonicalShoulders(scheduler, orchestrator, r1, captureMs = 100L + i * 167L, latencyMs = 80L)
        }
        assertNotNull(orchestrator.state.countdownRemainingSec)

        val customBox = NormalizedBox(0.18, 0.14, 0.58, 0.86)
        val spec = orchestrator.selectCustomTargetBox(customBox)!!
        assertEquals(oldRev + 1L, spec.targetRevision)
        assertEquals(customBox, orchestrator.state.activeTargetBox)
        assertTrue(orchestrator.state.isCustomTargetBox)
        assertNull(orchestrator.state.countdownRemainingSec)

        scheduler.advanceTo(6000L * ms)
        assertTrue(gateway.acceptedRequests.isEmpty())
    }
}
