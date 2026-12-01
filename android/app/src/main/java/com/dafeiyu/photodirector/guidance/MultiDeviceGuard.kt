package com.dafeiyu.photodirector.guidance

/**
 * B14 / F07-R01/R02/R04/R05: Multi-device guidance authorization lifecycle guard.
 *
 * Parity port of algorithms/guidance/multi_device_guard.py:
 * - strictProductionAuth fails closed when independent epoch/expiry/now fields are missing.
 * - Validates identity/actor/role/owner BEFORE advancing epoch high-water marks.
 * - Scopes invalidated plans and epoch watermarks per sessionId.
 */
enum class CameraRole {
    FULL_BODY,
    CLOSE_UP,
}

data class MultiDeviceEnvelope(
    val localDeviceId: String,
    val actorDeviceId: String,
    val assignedRole: CameraRole,
    val expectedRole: CameraRole,
    val subjectActionOwnerId: String?,
    val requiresSubjectAction: Boolean = false,
    val connected: Boolean = true,
    val authorityEpoch: Int? = null,
    val membershipEpoch: Int? = null,
    val expiresAtNs: Long? = null,
    val nowNs: Long? = null,
    val revoked: Boolean = false,
)

class MultiDeviceGuard(
    private val controller: GuidanceController,
    private val localDeviceId: String,
    private val strictProductionAuth: Boolean = false,
) {
    private val lastRoleBySession = HashMap<String, CameraRole>()
    private val invalidatedBySession = HashMap<String, HashSet<PlanRef>>()
    private val maxAuthBySession = HashMap<String, Int>()
    private val maxMembBySession = HashMap<String, Int>()

    init {
        require(localDeviceId.isNotBlank()) { "localDeviceId must be non-blank" }
    }

    private fun invalidate(plan: PlanRef, state: String, reason: String): ExecutionFeedback {
        invalidatedBySession.getOrPut(plan.sessionId) { HashSet() }.add(plan)
        controller.reset()
        return ExecutionFeedback(state, reason)
    }

    fun resetSession(sessionId: String) {
        lastRoleBySession.remove(sessionId)
        invalidatedBySession.remove(sessionId)
        maxAuthBySession.remove(sessionId)
        maxMembBySession.remove(sessionId)
        controller.reset()
    }

    fun update(
        envelope: MultiDeviceEnvelope,
        target: GuidanceTargetSpec,
        sample: GuidanceInputSample,
    ): ExecutionFeedback {
        val plan = target.plan
        if (!plan.isValid() || sample.plan != plan) return ExecutionFeedback("STALE", "plan_mismatch")
        val sid = plan.sessionId
        if (invalidatedBySession[sid]?.contains(plan) == true) {
            controller.reset()
            return ExecutionFeedback("STALE", "plan_previously_invalidated")
        }

        if (envelope.localDeviceId != localDeviceId) {
            return invalidate(plan, "STALE", "local_device_mismatch")
        }
        if (envelope.revoked) {
            return invalidate(plan, "REJECTED", "authorization_revoked")
        }
        if (!envelope.connected) {
            return invalidate(plan, "FAILED", "disconnected")
        }
        if (envelope.actorDeviceId != localDeviceId || plan.deviceId != localDeviceId) {
            return invalidate(plan, "REJECTED", "unauthorized_actor_device")
        }
        if (envelope.assignedRole != envelope.expectedRole) {
            return invalidate(plan, "STALE", "role_mismatch")
        }
        if (envelope.requiresSubjectAction && envelope.subjectActionOwnerId != localDeviceId) {
            return invalidate(plan, "REJECTED", "subject_action_owner_unauthorized")
        }

        if (strictProductionAuth) {
            if (envelope.authorityEpoch == null || envelope.membershipEpoch == null ||
                envelope.expiresAtNs == null || envelope.nowNs == null
            ) {
                return invalidate(plan, "STALE", "missing_independent_authority_fields")
            }
        }
        if (envelope.expiresAtNs != null && envelope.nowNs != null) {
            if (envelope.expiresAtNs < 0L || envelope.nowNs < 0L || sample.nowNs < 0L ||
                sample.clockId.isBlank() || sample.clockId != target.clockId
            ) return invalidate(plan, "STALE", "invalid_authority_time")
            if (maxOf(envelope.nowNs, sample.nowNs) >= envelope.expiresAtNs) {
                return invalidate(plan, "STALE", "authorization_expired")
            }
        }

        val authEpoch = envelope.authorityEpoch ?: plan.authorityEpoch
        val membEpoch = envelope.membershipEpoch ?: plan.membershipEpoch
        if (authEpoch != plan.authorityEpoch || membEpoch != plan.membershipEpoch) {
            return invalidate(plan, "STALE", "authorization_epoch_mismatch")
        }
        val maxAuth = maxAuthBySession[sid] ?: -1
        val maxMemb = maxMembBySession[sid] ?: -1
        if (authEpoch < maxAuth || membEpoch < maxMemb) {
            return invalidate(plan, "STALE", "stale_epoch_regression")
        }

        val prevRole = lastRoleBySession.put(sid, envelope.assignedRole)
        if (authEpoch > maxAuth) maxAuthBySession[sid] = authEpoch
        if (membEpoch > maxMemb) maxMembBySession[sid] = membEpoch
        if (prevRole != null && prevRole != envelope.assignedRole) {
            return invalidate(plan, "STALE", "role_changed")
        }

        return controller.update(target, sample)
    }
}
