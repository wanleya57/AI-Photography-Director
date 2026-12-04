package com.dafeiyu.photodirector.capture

import org.junit.Assert.*
import org.junit.Test

class PrecaptureGateTest {
    @Test fun delayedThreeACallbackAndWatchdogCannotSubmitTheNextShot() {
        val removed = mutableListOf<Runnable>()
        val gate = PrecaptureGate { removed.add(it) }
        var submissions = 0
        val oldDeadline = Runnable { if (gate.complete("first")) submissions++ }
        val nextDeadline = Runnable { if (gate.complete("second")) submissions++ }

        gate.begin("first", oldDeadline)
        assertTrue(gate.complete("first"))
        gate.begin("second", nextDeadline)
        oldDeadline.run()
        assertFalse(gate.complete("first"))
        assertTrue(gate.busy)
        assertEquals(listOf(oldDeadline), removed)
        nextDeadline.run()
        nextDeadline.run()
        assertEquals(1, submissions)
        assertEquals(listOf(oldDeadline, nextDeadline), removed)
    }

    @Test fun closingReturnsTheOriginalIdAndRevokesQueuedTimer() {
        val gate = PrecaptureGate { }
        val deadline = Runnable { assertFalse(gate.complete("closed")) }
        gate.begin("closed", deadline)
        assertEquals("closed", gate.cancel())
        assertNull(gate.cancel())
        deadline.run()
    }
}
