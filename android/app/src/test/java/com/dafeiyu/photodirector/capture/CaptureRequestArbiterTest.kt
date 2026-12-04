package com.dafeiyu.photodirector.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureRequestArbiterTest {

    private fun req(
        id: String = "req-1",
        roundId: String = "r1",
        epoch: String = "cam-0-epoch-1",
        validUntilNs: Long = 1000L,
        clockId: String = CameraClockIds.ANDROID_ELAPSED_REALTIME,
    ) = AuthorizedCaptureRequest(
        captureRequestId = id,
        roundId = roundId,
        expectedCameraEpochId = epoch,
        validUntilNs = validUntilNs,
        clockId = clockId,
    )

    @Test
    fun rejectsEpochClockExpiryAndBackpressure() {
        val arbiter = CaptureRequestArbiter()
        val wrongEpoch = arbiter.tryAccept(req(epoch = "old"), "cam-0-epoch-1", 500L, CameraClockIds.ANDROID_ELAPSED_REALTIME, false)
        assertEquals("EPOCH_MISMATCH", (wrongEpoch as CaptureRequestArbiter.AcceptDecision.Rejected).code)

        val wrongClock = arbiter.tryAccept(req(clockId = "other"), "cam-0-epoch-1", 500L, CameraClockIds.ANDROID_ELAPSED_REALTIME, false)
        assertEquals("CLOCK_DOMAIN_MISMATCH", (wrongClock as CaptureRequestArbiter.AcceptDecision.Rejected).code)

        val expired = arbiter.tryAccept(req(validUntilNs = 500L), "cam-0-epoch-1", 500L, CameraClockIds.ANDROID_ELAPSED_REALTIME, false)
        assertEquals("AUTHORIZATION_EXPIRED", (expired as CaptureRequestArbiter.AcceptDecision.Rejected).code)

        val accepted = arbiter.tryAccept(req(id = "r1"), "cam-0-epoch-1", 500L, CameraClockIds.ANDROID_ELAPSED_REALTIME, false)
        assertTrue(accepted is CaptureRequestArbiter.AcceptDecision.Accepted)

        val busy = arbiter.tryAccept(req(id = "r2"), "cam-0-epoch-1", 500L, CameraClockIds.ANDROID_ELAPSED_REALTIME, false)
        assertEquals("BACKPRESSURE", (busy as CaptureRequestArbiter.AcceptDecision.Rejected).code)
    }

    @Test
    fun duplicateRequestsReturnKnownStateWithoutDoubleTrigger() {
        val arbiter = CaptureRequestArbiter()
        assertTrue(arbiter.tryAccept(req(id = "r1"), "cam-0-epoch-1", 100L, CameraClockIds.ANDROID_ELAPSED_REALTIME, false) is CaptureRequestArbiter.AcceptDecision.Accepted)

        val dupInFlight = arbiter.tryAccept(req(id = "r1"), "cam-0-epoch-1", 200L, CameraClockIds.ANDROID_ELAPSED_REALTIME, false)
        assertEquals("DUPLICATE_IN_FLIGHT", (dupInFlight as CaptureRequestArbiter.AcceptDecision.Duplicate).code)

        arbiter.recordSaved("r1", "r1.jpg", matchValid = true)
        assertNull(arbiter.activeId())

        val dupSaved = arbiter.tryAccept(req(id = "r1"), "cam-0-epoch-1", 300L, CameraClockIds.ANDROID_ELAPSED_REALTIME, false)
        assertEquals("DUPLICATE_SAVED", (dupSaved as CaptureRequestArbiter.AcceptDecision.Duplicate).code)
    }

    @Test
    fun preSubmitCancelBlocksHardwareWhilePostSubmitWaitsForReceipt() {
        val arbiter = CaptureRequestArbiter()
        // Preemptive cancel before racing submit arrives
        assertEquals(CaptureRequestArbiter.CancelResult.CANCELLED_PRE_SUBMIT, arbiter.cancelBeforeSubmit("racing"))
        val lateSubmit = arbiter.tryAccept(req(id = "racing"), "cam-0-epoch-1", 100L, CameraClockIds.ANDROID_ELAPSED_REALTIME, false)
        assertEquals("DUPLICATE_CANCELLED", (lateSubmit as CaptureRequestArbiter.AcceptDecision.Duplicate).code)

        // Accepted, waiting in 3A precapture -> cancelled cleanly before submitStill
        arbiter.tryAccept(req(id = "pre"), "cam-0-epoch-1", 100L, CameraClockIds.ANDROID_ELAPSED_REALTIME, false)
        assertEquals(CaptureRequestArbiter.CancelResult.CANCELLED_PRE_SUBMIT, arbiter.cancelBeforeSubmit("pre"))
        assertFalse(arbiter.markSubmittedToHardware("pre"))
        assertNull(arbiter.activeId())

        // Submitted to hardware -> cancel must wait for late hardware receipt
        arbiter.tryAccept(req(id = "post"), "cam-0-epoch-1", 100L, CameraClockIds.ANDROID_ELAPSED_REALTIME, false)
        assertTrue(arbiter.markSubmittedToHardware("post"))
        assertEquals(CaptureRequestArbiter.CancelResult.ALREADY_SUBMITTED_WAIT_RECEIPT, arbiter.cancelBeforeSubmit("post"))
        assertEquals("post", arbiter.activeId())

        arbiter.recordSaved("post", "post.jpg", matchValid = true)
        assertEquals("SAVED", arbiter.knownOutcome("post")?.code)
    }

    @Test
    fun releaseOnCameraCloseClearsActiveAndRecordsTerminal() {
        val arbiter = CaptureRequestArbiter()
        arbiter.tryAccept(req(id = "c1"), "cam-0-epoch-1", 100L, CameraClockIds.ANDROID_ELAPSED_REALTIME, false)
        assertEquals("c1", arbiter.releaseOnCameraClose())
        assertNull(arbiter.activeId())
        assertEquals("CAMERA_CLOSED", arbiter.knownOutcome("c1")?.code)
    }
}
