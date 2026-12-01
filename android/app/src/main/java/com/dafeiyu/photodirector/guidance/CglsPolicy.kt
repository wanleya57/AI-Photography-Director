package com.dafeiyu.photodirector.guidance

/**
 * B07: On-device Kotlin CGLS / DirectCapture fallback subset matching r11 Python contract.
 *
 * Guarantees:
 * - Integer 5D resource vectors [observations, mm, ms, subject_actions, cloud_calls].
 * - Approved edges only.
 * - Unknown visual attributes remain Double.NaN (never zero-filled).
 * - Tie-breaking matches Python: SAVED wins ties, then lower candidate index.
 */
enum class ActionKind {
    NO_ARTIFACT,
    SAVED,
    CAPTURE,
    OBSERVE,
}

data class PlannerAction(
    val kind: ActionKind,
    val candidateIndex: Int = -1,
)

data class CglsModel(
    val moveCost: Array<Array<LongArray>>, // [n][n][5]
    val obsCost: Array<LongArray>,         // [n][5]
    val capCost: Array<LongArray>,         // [n][5]
    val allowed: Array<BooleanArray>,      // [n][n]
    val local: Array<BooleanArray>,        // [n][n]
    val costWeights: DoubleArray,          // [5]
    val featureWeights: DoubleArray,       // [5]
    val savedQuality: Double? = null,
) {
    val size: Int get() = obsCost.size
}

data class CglsState(
    val pos: Int,
    val budget: LongArray,                 // [5]
    val features: Array<DoubleArray>,      // [n][5], NaN for unknown
    val lastObserved: DoubleArray,         // [n], NaN if unobserved
    val stale: Int = 0,
)

object CglsPolicy {
    private fun add5(a: LongArray, b: LongArray): LongArray =
        LongArray(5) { i -> a[i] + b[i] }

    private fun sub5(a: LongArray, b: LongArray): LongArray =
        LongArray(5) { i -> a[i] - b[i] }

    private fun affordable(cost: LongArray, budget: LongArray): Boolean =
        (0..4).all { i -> cost[i] <= budget[i] }

    private fun weightedCost(w: DoubleArray, cost: LongArray): Double {
        var sum = 0.0
        for (i in 0..4) sum += w[i] * cost[i].toDouble()
        return sum
    }

    private fun ruleScore(row: DoubleArray, weights: DoubleArray): Double {
        var sum = 0.0
        for (i in 0..4) {
            if (!row[i].isFinite()) return Double.NaN
            sum += row[i] * weights[i]
        }
        return sum
    }

    fun bestTerminal(m: CglsModel, s: CglsState, estimates: DoubleArray): Pair<PlannerAction, Double> {
        var bestAction = PlannerAction(ActionKind.NO_ARTIFACT, -1)
        var bestScore = Double.NEGATIVE_INFINITY

        if (m.savedQuality != null && m.savedQuality.isFinite()) {
            bestAction = PlannerAction(ActionKind.SAVED, -1)
            bestScore = m.savedQuality
        }
        for (j in 0 until m.size) {
            val cost = add5(m.moveCost[s.pos][j], m.capCost[j])
            val est = estimates[j]
            if (m.allowed[s.pos][j] && affordable(cost, s.budget) && est.isFinite()) {
                val net = est - weightedCost(m.costWeights, cost)
                if (net > bestScore) {
                    bestScore = net
                    bestAction = PlannerAction(ActionKind.CAPTURE, j)
                }
            }
        }
        return Pair(bestAction, bestScore)
    }

    fun directCapture(m: CglsModel, s: CglsState, mu: DoubleArray): PlannerAction =
        bestTerminal(m, s, mu).first

    fun selectCgls(
        m: CglsModel,
        s: CglsState,
        patience: Int = 2,
        qualityTarget: Double? = null,
    ): PlannerAction {
        require(patience >= 1) { "patience must be >= 1" }
        if (qualityTarget != null && m.savedQuality != null && m.savedQuality >= qualityTarget) {
            return PlannerAction(ActionKind.SAVED, -1)
        }
        val rules = DoubleArray(m.size) { i -> ruleScore(s.features[i], m.featureWeights) }
        val estimates = DoubleArray(m.size) { i ->
            if (s.lastObserved[i].isFinite()) s.lastObserved[i] else rules[i]
        }
        val (base, _) = bestTerminal(m, s, estimates)
        if (base.kind == ActionKind.NO_ARTIFACT || s.stale >= patience) {
            return base
        }

        var bestJ = -1
        var bestVal = Double.NEGATIVE_INFINITY
        for (j in 0 until m.size) {
            if (j == s.pos || !m.local[s.pos][j] || !m.allowed[s.pos][j] || !rules[j].isFinite()) {
                continue
            }
            val cost = add5(m.moveCost[s.pos][j], m.obsCost[j])
            if (!affordable(cost, s.budget)) continue
            val nextState = s.copy(pos = j, budget = sub5(s.budget, cost))
            if (bestTerminal(m, nextState, estimates).first.kind == ActionKind.NO_ARTIFACT) continue

            val score = rules[j] - weightedCost(m.costWeights, cost)
            if (score > bestVal || (score == bestVal && (bestJ == -1 || j < bestJ))) {
                bestVal = score
                bestJ = j
            }
        }
        return if (bestJ >= 0) PlannerAction(ActionKind.OBSERVE, bestJ) else base
    }
}
