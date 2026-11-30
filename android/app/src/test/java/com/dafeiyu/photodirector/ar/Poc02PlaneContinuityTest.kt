package com.dafeiyu.photodirector.ar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Poc02PlaneContinuityTest {
    private val root = Poc02PlaneContinuity.PlaneState(null, true, true)
    private val planes = mapOf(
        "old" to Poc02PlaneContinuity.PlaneState("middle", false, true),
        "middle" to Poc02PlaneContinuity.PlaneState("floor", false, true),
        "floor" to root,
        "other" to root,
    )
    private val floor = Poc02PlaneContinuity.Hit(1, "floor")
    private val other = Poc02PlaneContinuity.Hit(0, "other")

    @Test fun followsMergedReferenceAndDoesNotFallBack() {
        val matched = Poc02PlaneContinuity.decide("old", planes, listOf(floor), true)
        assertEquals("REFERENCE_MATCH", matched.status)
        assertEquals("floor", matched.referenceRoot)
        assertEquals(1, matched.referenceHitIndex)
        val ambiguous = Poc02PlaneContinuity.decide("old", planes, listOf(other, floor), true)
        assertEquals("AMBIGUOUS_REFERENCE_HIT", ambiguous.status)
        assertEquals(1, ambiguous.referenceHitIndex)
        val missing = Poc02PlaneContinuity.decide("old", planes, listOf(other), true)
        assertEquals("REFERENCE_NOT_IN_HIT", missing.status)
        assertNull(missing.referenceHitIndex)
    }

    @Test fun rejectsLostContinuityAndMalformedLineage() {
        assertEquals("REFERENCE_CONTINUITY_LOST",
            Poc02PlaneContinuity.decide("old", planes, listOf(floor), false).status)
        assertEquals("NO_REFERENCE",
            Poc02PlaneContinuity.decide(null, planes, listOf(floor), true).status)
        assertEquals("UNRESOLVED_CANDIDATE",
            Poc02PlaneContinuity.decide("old", planes, listOf(floor,
                Poc02PlaneContinuity.Hit(2, "absent")), true).status)
        assertEquals("UNRESOLVED_CANDIDATE",
            Poc02PlaneContinuity.decide("old", planes + ("other" to root.copy(tracking = false)),
                listOf(floor, other), true).status)
        assertEquals("UNRESOLVED_CANDIDATE",
            Poc02PlaneContinuity.decide("old", planes + ("other" to root.copy(upward = false)),
                listOf(floor, other), true).status)
        val cycle = mapOf("a" to root.copy(parent = "b"), "b" to root.copy(parent = "a"))
        assertNull(Poc02PlaneContinuity.root("a", cycle))
        assertEquals("REFERENCE_UNAVAILABLE",
            Poc02PlaneContinuity.decide("a", cycle, emptyList(), true).status)
    }
}
