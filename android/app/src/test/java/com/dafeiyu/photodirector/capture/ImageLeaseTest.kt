package com.dafeiyu.photodirector.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageLeaseTest {

    @Test
    fun singleLeaseReleaseIsIdempotentAndCounted() {
        val tracker = ImageLeaseTracker()
        var lastReleaseCalls = 0
        val lease = ImageLease.acquire("f-1", tracker) { lastReleaseCalls += 1 }

        assertFalse(lease.isReleased)
        assertEquals(1, tracker.snapshot().active)
        assertEquals(1, tracker.snapshot().highWater)

        lease.close()
        lease.close()

        assertTrue(lease.isReleased)
        assertEquals(1, lastReleaseCalls)
        assertEquals(1L, tracker.snapshot().acquired)
        assertEquals(1L, tracker.snapshot().released)
        assertEquals(0, tracker.snapshot().active)
    }

    @Test
    fun retainKeepsLastReleaseUntilAllConsumersClose() {
        val gate = ImageLeaseGate()
        var lastReleaseCalls = 0
        val first = gate.tryAcquire("f-1") { lastReleaseCalls += 1 }
        assertNotNull(first)

        // 慢消费者/多消费者场景：第二帧必须被 latest-only 门闩拒绝。
        assertNull(gate.tryAcquire("f-2"))
        assertTrue(gate.isBusy())

        val second = first!!.retain()
        assertNotNull(second)
        first.close()
        assertTrue(gate.isBusy())
        assertEquals(0, lastReleaseCalls)

        second!!.close()
        assertFalse(gate.isBusy())
        assertEquals(1, lastReleaseCalls)
        assertEquals(2L, gate.snapshot().acquired)
        assertEquals(2L, gate.snapshot().released)
        assertEquals(0, gate.snapshot().active)
        assertEquals(2, gate.snapshot().highWater)
    }

    @Test
    fun retainAfterReleaseFailsAndCannotReviveFrame() {
        val lease = ImageLease.acquire("f-1")
        lease.close()
        assertNull(lease.retain())
    }

    @Test
    fun consumerExceptionOnFinallyStillReleasesGate() {
        val gate = ImageLeaseGate()
        val lease = gate.tryAcquire("f-1")
        assertNotNull(lease)

        try {
            error("simulated consumer failure")
        } catch (_: IllegalStateException) {
            // Expected: consumer code must release in finally.
        } finally {
            lease!!.close()
        }

        assertFalse(gate.isBusy())
        val next = gate.tryAcquire("f-2")
        assertNotNull(next)
        next!!.close()
        assertEquals(2L, gate.snapshot().acquired)
        assertEquals(2L, gate.snapshot().released)
        assertEquals(0, gate.snapshot().active)
        assertEquals(1, gate.snapshot().highWater)
    }

    @Test
    fun repeatedFrameCyclesDoNotLeakOrRaiseHighWater() {
        val gate = ImageLeaseGate()
        repeat(200) { index ->
            val lease = gate.tryAcquire("f-$index")
            assertNotNull(lease)
            lease!!.close()
            assertFalse(gate.isBusy())
        }

        assertEquals(200L, gate.snapshot().acquired)
        assertEquals(200L, gate.snapshot().released)
        assertEquals(0, gate.snapshot().active)
        assertEquals(1, gate.snapshot().highWater)
    }

    @Test
    fun stoppingGateForceReleasesCurrentAndRejectsNewLeases() {
        val gate = ImageLeaseGate()
        val lease = gate.tryAcquire("f-1")
        assertNotNull(lease)
        gate.stopAccepting()

        assertFalse(gate.isBusy())
        assertEquals(1L, gate.snapshot().released)
        assertEquals(0, gate.snapshot().active)
        assertNull(gate.tryAcquire("f-2"))

        // Consumer may still call close after camera shutdown; it must be idempotent.
        lease!!.close()
        assertEquals(1L, gate.snapshot().released)
    }
}
