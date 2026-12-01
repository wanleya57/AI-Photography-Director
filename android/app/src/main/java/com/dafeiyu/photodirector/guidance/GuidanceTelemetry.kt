package com.dafeiyu.photodirector.guidance

import kotlin.math.ceil

/**
 * B12 / F10: On-device latency (image -> plan -> guidance) and fault-response telemetry.
 *
 * Explicitly reports status="NO_DATA" and null percentiles when no valid samples exist
 * (never reports misleading 0.0 ms latency on empty data).
 */
data class LatencySummaryMs(
    val status: String, // "OK" or "NO_DATA"
    val count: Int,
    val p50Ms: Double?,
    val p95Ms: Double?,
    val p99Ms: Double?,
    val trackingLossCount: Int,
    val userRejectionCount: Int,
)

class GuidanceTelemetry {
    private val endToEndMs = ArrayList<Double>()
    private var trackingLosses = 0
    private var userRejections = 0

    fun recordSample(totalLatencyMs: Double, feedback: ExecutionFeedback) {
        if (totalLatencyMs.isFinite() && totalLatencyMs >= 0.0) {
            endToEndMs.add(totalLatencyMs)
        }
        if (feedback.reason == "tracking_lost") trackingLosses += 1
        if (feedback.state == "REJECTED" && feedback.reason == "cancelled") userRejections += 1
    }

    fun reset() {
        endToEndMs.clear()
        trackingLosses = 0
        userRejections = 0
    }

    private fun percentile(sorted: List<Double>, p: Double): Double {
        val idx = (ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    fun summary(): LatencySummaryMs {
        if (endToEndMs.isEmpty()) {
            return LatencySummaryMs(
                status = "NO_DATA",
                count = 0,
                p50Ms = null,
                p95Ms = null,
                p99Ms = null,
                trackingLossCount = trackingLosses,
                userRejectionCount = userRejections,
            )
        }
        val sorted = endToEndMs.sorted()
        return LatencySummaryMs(
            status = "OK",
            count = sorted.size,
            p50Ms = percentile(sorted, 0.50),
            p95Ms = percentile(sorted, 0.95),
            p99Ms = percentile(sorted, 0.99),
            trackingLossCount = trackingLosses,
            userRejectionCount = userRejections,
        )
    }
}
