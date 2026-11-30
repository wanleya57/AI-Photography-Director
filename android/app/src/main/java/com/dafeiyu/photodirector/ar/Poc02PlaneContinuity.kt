package com.dafeiyu.photodirector.ar

/** Diagnostic reference-plane policy. A match does not establish ground semantics. */
internal object Poc02PlaneContinuity {
    data class PlaneState(val parent: String?, val tracking: Boolean, val upward: Boolean)
    data class Hit(val index: Int, val planeId: String)
    data class Decision(
        val status: String,
        val referenceRoot: String?,
        val eligibleRoots: List<String>,
        val referenceHitIndex: Int?,
    )

    fun root(id: String?, planes: Map<String, PlaneState>): String? {
        var current = id ?: return null
        val visited = mutableSetOf<String>()
        while (visited.add(current)) {
            val plane = planes[current] ?: return null
            current = plane.parent ?: return current
        }
        return null
    }

    fun decide(
        reference: String?,
        planes: Map<String, PlaneState>,
        eligible: List<Hit>,
        referenceContinuous: Boolean,
    ): Decision {
        val resolved = eligible.map { it to root(it.planeId, planes) }
        val roots = resolved.mapNotNull { it.second }.distinct().sorted()
        val referenceRoot = root(reference, planes)
        val state = referenceRoot?.let(planes::get)
        val referenceHit = resolved.firstOrNull { it.second != null && it.second == referenceRoot }
        val status = when {
            reference == null -> "NO_REFERENCE"
            !referenceContinuous -> "REFERENCE_CONTINUITY_LOST"
            state == null || !state.tracking || !state.upward -> "REFERENCE_UNAVAILABLE"
            resolved.any { (_, id) ->
                val candidate = id?.let(planes::get)
                candidate == null || !candidate.tracking || !candidate.upward
            } -> "UNRESOLVED_CANDIDATE"
            referenceHit == null -> "REFERENCE_NOT_IN_HIT"
            roots.size > 1 -> "AMBIGUOUS_REFERENCE_HIT"
            else -> "REFERENCE_MATCH"
        }
        return Decision(status, referenceRoot, roots, referenceHit?.first?.index)
    }
}
