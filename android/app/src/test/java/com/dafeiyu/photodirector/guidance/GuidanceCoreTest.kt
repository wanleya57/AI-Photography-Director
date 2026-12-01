package com.dafeiyu.photodirector.guidance

import com.dafeiyu.photodirector.spatial.TrackingStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuidanceCoreTest {
    @Test
    fun rendererSuppressesAutoMoveWhenUnknown() {
        val renderer = GuidanceRenderer()
        val overlay = renderer.buildOverlay(
            evidenceTag = EvidenceTag.UNKNOWN,
            framingCenterNormX = 0.35,
            framingCenterNormY = 0.45,
            horizontalErrorM = 0.8,
            bearingRad = 0.0,
        )
        assertTrue(overlay.autoMoveSuppressed)
        assertEquals(ArrowDirection.RIGHT, overlay.arrowDirection)
    }

    @Test
    fun budgetAdapterPreservesStartedCancelPendingAcrossEpochAndSeparatesCaptureAttempt() {
        val ledger = BudgetAdapter(longArrayOf(10, 1000, 1000, 1, 1), "intent_1", 1)
        ledger.reserve("A", "sA", "OBSERVE", longArrayOf(5, 400, 200, 0, 0))
        ledger.reserve("B", "sB", "OBSERVE", longArrayOf(5, 400, 200, 0, 0))
        ledger.markInFlight("B")
        val rem = ledger.settle("A", longArrayOf(8, 400, 200, 0, 0), succeeded = true)
        assertTrue(rem.all { it >= 0L })
        assertTrue(ledger.reconciliationRequired)

        // Started CANCEL_PENDING cannot be deleted without confirmedZeroSpend=true
        var blockedCancel = false
        try {
            ledger.cancel("B")
        } catch (_: IllegalStateException) {
            blockedCancel = true
        }
        assertTrue(blockedCancel)

        // Epoch transition MUST preserve B across epochs
        ledger.invalidateEpoch("intent_2", 2)
        assertEquals(1, ledger.activeReservations().size)
        assertEquals(ReservationState.CANCEL_PENDING, ledger.activeReservations()[0].state)

        // B remains settleable after epoch change
        ledger.settle("B", longArrayOf(4, 300, 100, 0, 0), succeeded = true)
        assertEquals(2L, ledger.overspendDeficit()[0])

        // Failed capture marks captureAttempted=true, finalCaptureCommitted=false
        val capLedger = BudgetAdapter(longArrayOf(3, 1000, 5000, 1, 1), "c1", 1)
        capLedger.reserve("cap1", "s1", "CAPTURE", longArrayOf(0, 0, 600, 0, 0))
        capLedger.settle("cap1", longArrayOf(0, 0, 600, 0, 0), succeeded = false)
        assertTrue(capLedger.captureAttempted)
        assertFalse(capLedger.finalCaptureCommitted)
    }

    @Test
    fun controllerRejectsInvalidModeAndGuardPersistsInvalidationAcrossReconnect() {
        val cfg = GuidanceControllerConfig(
            positionHysteresis = HysteresisConfig(0.15, 0.05),
            rotationHysteresis = HysteresisConfig(0.15, 0.05),
            positionFilter = FilterConfig(1.5, 0.05, 1.0),
            rotationFilter = FilterConfig(1.5, 0.05, 1.0),
            holdNs = 200_000_000L,
            maxGapNs = 500_000_000L,
            maxAgeNs = 500_000_000L,
            readinessTtlNs = 500_000_000L,
            metricGuidanceEnabled = false,
        )
        val ctrl = GuidanceController(cfg)
        val plan = PlanRef("s1", "p1", 1, "st1", "dev_b", 1, 1)
        val badModeTarget = GuidanceTargetSpec(plan, 10_000_000_000L, "clk0", actionType = "2D_GUIDE", mode = "INVALID_MODE")
        val sample = GuidanceInputSample(
            plan = plan, frameId = "f1", timestampNs = 1_000_000_000L, nowNs = 1_010_000_000L,
            clockId = "clk0", trackingStatus = TrackingStatus.TRACKING, stable = true,
        )
        val fbBad = ctrl.update(badModeTarget, sample)
        assertEquals("FAILED", fbBad.state)
        assertEquals("invalid_mode", fbBad.reason)

        val guard = MultiDeviceGuard(ctrl, "dev_b")
        val target = GuidanceTargetSpec(plan, 10_000_000_000L, "clk0", actionType = "2D_GUIDE", mode = "2D")
        val fallback = ctrl.update(target, sample.copy(trackingStatus = TrackingStatus.UNKNOWN))
        assertEquals("GUIDING", fallback.state)
        val expired = MultiDeviceGuard(ctrl, "dev_b", strictProductionAuth = true).update(
            MultiDeviceEnvelope(
                "dev_b", "dev_b", CameraRole.FULL_BODY, CameraRole.FULL_BODY, "dev_b",
                authorityEpoch = 1, membershipEpoch = 1, expiresAtNs = 1_005_000_000L, nowNs = 1_000_000_000L,
            ),
            target, sample,
        )
        assertEquals("authorization_expired", expired.reason)
        val fbDisc = guard.update(
            MultiDeviceEnvelope("dev_b", "dev_b", CameraRole.FULL_BODY, CameraRole.FULL_BODY, "dev_b", false, false),
            target, sample,
        )
        assertEquals("FAILED", fbDisc.state)
        val fbResume = guard.update(
            MultiDeviceEnvelope("dev_b", "dev_b", CameraRole.FULL_BODY, CameraRole.FULL_BODY, "dev_b", false, true),
            target, sample.copy(frameId = "f2", timestampNs = 1_050_000_000L, nowNs = 1_060_000_000L),
        )
        assertEquals("STALE", fbResume.state)
        assertEquals("plan_previously_invalidated", fbResume.reason)
    }

    @Test
    fun telemetryReportsNoDataWhenEmpty() {
        val tel = GuidanceTelemetry()
        val s = tel.summary()
        assertEquals("NO_DATA", s.status)
        assertNull(s.p50Ms)
        assertNull(s.p95Ms)
        assertNull(s.p99Ms)
    }
}
