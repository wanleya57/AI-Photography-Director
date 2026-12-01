package com.dafeiyu.photodirector.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssociationPolicyTest {

    private fun context(
        sameSession: Boolean = true,
        tracking: Boolean = true,
        sameClock: Boolean = true,
        fresh: Boolean = true,
        delta: Long? = 10_000_000L
    ) = AssociationPolicy.Context(sameSession, tracking, sameClock, fresh, delta)

    @Test
    fun validWhenAllConditionsHold() {
        val d = AssociationPolicy.decide(context())
        assertTrue(d.valid)
        assertTrue(d.reason == "OK")
    }

    @Test
    fun differentEpoch_isRejected() {
        val d = AssociationPolicy.decide(context(sameSession = false))
        assertFalse(d.valid)
        assertTrue(d.reason == "DIFFERENT_SESSION_EPOCH")
    }

    @Test
    fun pausedTracking_isRejected() {
        val d = AssociationPolicy.decide(context(tracking = false))
        assertFalse(d.valid)
        assertTrue(d.reason == "TRACKING_NOT_TRUSTED")
    }

    @Test
    fun unknownClockDomain_isRejected() {
        val d = AssociationPolicy.decide(context(sameClock = false))
        assertFalse(d.valid)
        assertTrue(d.reason == "CLOCK_DOMAIN_UNKNOWN")
    }

    @Test
    fun stalePose_isRejected() {
        val d = AssociationPolicy.decide(context(fresh = false))
        assertFalse(d.valid)
        assertTrue(d.reason == "STALE_POSE")
    }

    @Test
    fun missingDelta_isRejected() {
        val d = AssociationPolicy.decide(context(delta = null))
        assertFalse(d.valid)
        assertTrue(d.reason == "NO_DELTA")
    }

    @Test
    fun deltaBeyondWindow_isRejected() {
        val d = AssociationPolicy.decide(context(delta = 41_000_000L))
        assertFalse(d.valid)
        assertTrue(d.reason == "DELTA_TOO_LARGE")

        val negative = AssociationPolicy.decide(context(delta = -41_000_000L))
        assertFalse(negative.valid)
        assertTrue(negative.reason == "DELTA_TOO_LARGE")
    }

    @Test
    fun exactlyFortyMs_isAccepted() {
        val d = AssociationPolicy.decide(context(delta = 40_000_000L))
        assertTrue(d.valid)
    }
}
