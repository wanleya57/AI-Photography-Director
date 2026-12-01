package com.dafeiyu.photodirector.capture

/**
 * still 与 AR pose 的时间关联门禁（对应复审 F09）。
 *
 * 复审结论：40 ms 只是时间窗口，不是有效 pose 的证据。只有在
 * 同一 AR 会话、tracking 可信、同一时钟域、pose 新鲜且时间差已知时才算有效；
 * 任何一项不满足都必须显式给出 reason，禁止把 PAUSED/旧 epoch 的位姿当可用。
 */
object AssociationPolicy {

    const val MAX_DELTA_NS: Long = 40_000_000L

    data class Context(
        val sameSessionEpoch: Boolean,
        val trackingTrusted: Boolean,
        val sameClockDomain: Boolean,
        val poseFresh: Boolean,
        val deltaNs: Long?
    )

    data class Decision(val valid: Boolean, val reason: String)

    fun decide(context: Context, maxDeltaNs: Long = MAX_DELTA_NS): Decision {
        if (!context.sameSessionEpoch) return Decision(false, "DIFFERENT_SESSION_EPOCH")
        if (!context.trackingTrusted) return Decision(false, "TRACKING_NOT_TRUSTED")
        if (!context.sameClockDomain) return Decision(false, "CLOCK_DOMAIN_UNKNOWN")
        if (!context.poseFresh) return Decision(false, "STALE_POSE")
        val delta = context.deltaNs ?: return Decision(false, "NO_DELTA")
        if (delta > maxDeltaNs || delta < -maxDeltaNs) return Decision(false, "DELTA_TOO_LARGE")
        return Decision(true, "OK")
    }
}
