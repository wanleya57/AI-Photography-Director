package com.dafeiyu.photodirector.capture

/**
 * Pure-Kotlin request arbiter executed strictly on the Camera2 actor thread.
 *
 * Enforces A-camera.md #3 & D-integration.md #2:
 * - Single in-flight still capture request at any time (explicit BACKPRESSURE).
 * - Duplicate request IDs return the known state without double-triggering hardware shutter.
 * - Camera epoch, clock domain, and authorization expiry checked at submit time.
 * - Pre-submit cancellations suppress hardware submission; post-submit cancellations wait for
 *   late hardware receipt reconciliation under the original captureRequestId.
 */
class CaptureRequestArbiter(
    private val maxHistory: Int = 256,
) {
    init {
        require(maxHistory >= 1) { "maxHistory must be >= 1" }
    }

    data class TerminalOutcome(
        val code: String,
        val message: String,
    )

    sealed class AcceptDecision {
        object Accepted : AcceptDecision()
        data class Duplicate(val code: String, val message: String) : AcceptDecision()
        data class Rejected(val code: String, val message: String) : AcceptDecision()
    }

    enum class CancelResult {
        CANCELLED_PRE_SUBMIT,
        ALREADY_SUBMITTED_WAIT_RECEIPT,
        ALREADY_TERMINAL,
    }

    private var activeRequestId: String? = null
    private var activeSubmittedToHardware: Boolean = false
    private val terminalHistory = LinkedHashMap<String, TerminalOutcome>()

    fun activeId(): String? = activeRequestId

    fun isActiveSubmitted(): Boolean = activeRequestId != null && activeSubmittedToHardware

    fun knownOutcome(captureRequestId: String): TerminalOutcome? = terminalHistory[captureRequestId]

    fun tryAccept(
        request: AuthorizedCaptureRequest,
        activeCameraEpochId: String?,
        nowNs: Long,
        activeClockId: String,
        cameraClosed: Boolean,
    ): AcceptDecision {
        val id = request.captureRequestId
        if (id.isBlank() || request.roundId.isBlank()) {
            return AcceptDecision.Rejected("INVALID_REQUEST", "captureRequestId 或 roundId 为空")
        }
        if (id == activeRequestId) {
            return AcceptDecision.Duplicate("DUPLICATE_IN_FLIGHT", "请求 $id 已在途中，不重复触发快门")
        }
        terminalHistory[id]?.let { known ->
            return AcceptDecision.Duplicate(
                code = "DUPLICATE_${known.code}",
                message = "重复请求 $id，已知状态=${known.code}: ${known.message}",
            )
        }
        if (cameraClosed || activeCameraEpochId.isNullOrBlank()) {
            return AcceptDecision.Rejected("CAMERA_CLOSED", "相机已关闭或会话未就绪")
        }
        if (request.expectedCameraEpochId != activeCameraEpochId) {
            return AcceptDecision.Rejected(
                "EPOCH_MISMATCH",
                "期望 epoch=${request.expectedCameraEpochId}，当前 epoch=$activeCameraEpochId",
            )
        }
        if (request.clockId != activeClockId) {
            return AcceptDecision.Rejected(
                "CLOCK_DOMAIN_MISMATCH",
                "请求时钟域=${request.clockId}，相机时钟域=$activeClockId",
            )
        }
        if (nowNs >= request.validUntilNs) {
            return AcceptDecision.Rejected("AUTHORIZATION_EXPIRED", "拍摄授权已过期")
        }
        if (activeRequestId != null) {
            return AcceptDecision.Rejected("BACKPRESSURE", "已有在途拍摄 $activeRequestId")
        }
        activeRequestId = id
        activeSubmittedToHardware = false
        return AcceptDecision.Accepted
    }

    /** Transition an accepted request from precapture into hardware still submission. */
    fun markSubmittedToHardware(captureRequestId: String): Boolean {
        if (activeRequestId != captureRequestId) return false
        activeSubmittedToHardware = true
        return true
    }

    /** Cancel a request if it has not yet crossed hardware submission. */
    fun cancelBeforeSubmit(captureRequestId: String, reason: String = "用户取消"): CancelResult {
        if (captureRequestId.isBlank()) return CancelResult.ALREADY_TERMINAL
        if (terminalHistory.containsKey(captureRequestId)) {
            return CancelResult.ALREADY_TERMINAL
        }
        if (activeRequestId == captureRequestId) {
            if (activeSubmittedToHardware) {
                return CancelResult.ALREADY_SUBMITTED_WAIT_RECEIPT
            }
            activeRequestId = null
            activeSubmittedToHardware = false
            recordTerminal(captureRequestId, "CANCELLED", reason)
            return CancelResult.CANCELLED_PRE_SUBMIT
        }
        // Record preemptive cancellation so a delayed submit racing on the handler is rejected.
        recordTerminal(captureRequestId, "CANCELLED", reason)
        return CancelResult.CANCELLED_PRE_SUBMIT
    }

    fun recordSaved(captureRequestId: String, artifactName: String, matchValid: Boolean) {
        if (activeRequestId == captureRequestId) {
            activeRequestId = null
            activeSubmittedToHardware = false
        }
        val code = if (matchValid) "SAVED" else "UNKNOWN_OUTCOME"
        recordTerminal(captureRequestId, code, artifactName)
    }

    fun recordFailed(captureRequestId: String, code: String, message: String) {
        if (activeRequestId == captureRequestId) {
            activeRequestId = null
            activeSubmittedToHardware = false
        }
        if (captureRequestId.isNotBlank() && captureRequestId != "-") {
            recordTerminal(captureRequestId, code, message)
        }
    }

    fun releaseOnCameraClose(reason: String = "CAMERA_CLOSED"): String? {
        val current = activeRequestId ?: return null
        activeRequestId = null
        activeSubmittedToHardware = false
        recordTerminal(current, reason, "相机关闭")
        return current
    }

    private fun recordTerminal(id: String, code: String, message: String) {
        terminalHistory[id] = TerminalOutcome(code, message)
        while (terminalHistory.size > maxHistory) {
            val oldest = terminalHistory.entries.iterator().next().key
            terminalHistory.remove(oldest)
        }
    }
}
