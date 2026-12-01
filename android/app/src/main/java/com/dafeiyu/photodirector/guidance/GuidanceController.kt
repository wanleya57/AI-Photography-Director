package com.dafeiyu.photodirector.guidance

import com.dafeiyu.photodirector.spatial.Geometry
import com.dafeiyu.photodirector.spatial.MapIdentity
import com.dafeiyu.photodirector.spatial.Se3Transform
import com.dafeiyu.photodirector.spatial.TrackingStatus
import com.dafeiyu.photodirector.spatial.TranslationDecomposition
import com.dafeiyu.photodirector.spatial.Vec3
import kotlin.math.PI
import kotlin.math.abs

/**
 * B08 / F03: Real-time GuidanceController with full Python parity:
 * - Explicit mode ("3D"/"2D") and actionType ("CAPTURE"/"OBSERVE"/"2D_GUIDE"/"STOP") validation.
 * - Full TargetIdentityKey change detection (clears temporal state and returns STALE).
 * - Direction reversal detection (raw vs filtered horizontal/height/rotation dot product).
 * - Hysteresis, OneEuro smoothing, hold timer, CaptureReadiness, and receipt(y=None) mapping.
 */
data class PlanRef(
    val sessionId: String,
    val planId: String,
    val planRevision: Int,
    val stepId: String,
    val deviceId: String,
    val authorityEpoch: Int,
    val membershipEpoch: Int,
) {
    fun isValid(): Boolean =
        sessionId.isNotBlank() && planId.isNotBlank() && stepId.isNotBlank() && deviceId.isNotBlank() &&
            planRevision >= 0 && authorityEpoch >= 0 && membershipEpoch >= 0
}

data class FilterConfig(
    val minCutoffHz: Double,
    val beta: Double,
    val derivativeCutoffHz: Double,
) {
    init {
        require(
            minCutoffHz.isFinite() && beta.isFinite() && derivativeCutoffHz.isFinite() &&
                minCutoffHz > 0.0 && beta >= 0.0 && derivativeCutoffHz > 0.0
        ) { "Invalid OneEuro config" }
    }
}

class OneEuroFilter3D(private val config: FilterConfig) {
    private var raw: Vec3? = null
    private var filtered: Vec3? = null
    private var derivative: Vec3 = Vec3(0.0, 0.0, 0.0)

    fun reset() {
        raw = null
        filtered = null
        derivative = Vec3(0.0, 0.0, 0.0)
    }

    private fun alpha(cutoffHz: Double, dtS: Double): Double =
        1.0 / (1.0 + 1.0 / (2.0 * PI * cutoffHz * dtS))

    fun update(value: Vec3, dtS: Double?): Vec3 {
        val prevRaw = raw
        val prevFiltered = filtered
        if (prevRaw == null || prevFiltered == null) {
            raw = value
            filtered = value
            return value
        }
        require(dtS != null && dtS > 0.0 && dtS.isFinite()) { "Subsequent samples require positive dtS" }
        val d = (value - prevRaw) * (1.0 / dtS)
        val aD = alpha(config.derivativeCutoffHz, dtS)
        derivative = derivative + (d - derivative) * aD
        val cutoff = config.minCutoffHz + config.beta * derivative.norm()
        val a = alpha(cutoff, dtS)
        val next = prevFiltered + (value - prevFiltered) * a
        raw = value
        filtered = next
        return next
    }
}

data class HysteresisConfig(val enter: Double, val exit: Double) {
    init {
        require(enter.isFinite() && exit.isFinite() && exit > 0.0 && enter > exit) {
            "Hysteresis requires enter > exit > 0"
        }
    }
}

class HysteresisGate(private val config: HysteresisConfig) {
    var active: Boolean = false
        private set

    fun reset() {
        active = false
    }

    fun update(error: Double): Boolean {
        if (error >= config.enter) active = true
        else if (error <= config.exit) active = false
        return active
    }
}

data class GuidanceControllerConfig(
    val positionHysteresis: HysteresisConfig,
    val rotationHysteresis: HysteresisConfig,
    val positionFilter: FilterConfig,
    val rotationFilter: FilterConfig,
    val holdNs: Long,
    val maxGapNs: Long,
    val maxAgeNs: Long,
    val readinessTtlNs: Long,
    val metricGuidanceEnabled: Boolean = false,
)

data class GuidanceTargetSpec(
    val plan: PlanRef,
    val deadlineNs: Long,
    val clockId: String,
    val actionType: String = "CAPTURE", // CAPTURE, OBSERVE, 2D_GUIDE, STOP
    val mode: String = "3D",            // 3D or 2D
    val mapRef: MapIdentity? = null,
    val tMapFromTargetAr: Se3Transform? = null,
    val movementSupported: Boolean = false,
    val requiresConfirmation: Boolean = true,
    val requiredConditions: Set<String> = emptySet(),
)

data class GuidanceInputSample(
    val plan: PlanRef,
    val frameId: String,
    val timestampNs: Long,
    val nowNs: Long,
    val clockId: String,
    val cameraSessionEpochId: String = "cam_default",
    val calibrationEpochId: String = "cal_default",
    val mapRef: MapIdentity? = null,
    val tMapFromCurrentAr: Se3Transform? = null,
    val upMap: Vec3? = null,
    val trackingStatus: TrackingStatus = TrackingStatus.UNKNOWN,
    val metricValid: Boolean = false,
    val poseAssociated: Boolean = false,
    val movementConfirmed: Boolean = false,
    val stable: Boolean = false,
    val userAuthorized: Boolean = false,
    val userRejected: Boolean = false,
    val arrivalKnownObservationFailed: Boolean = false,
    val conditions: Map<String, Boolean> = emptyMap(),
)

data class CaptureReadiness(
    val planId: String,
    val planRevision: Int,
    val stepId: String,
    val deviceId: String,
    val authorityEpoch: Int,
    val observedFrameId: String,
    val validUntilNs: Long,
)

data class ExecutionFeedback(
    val state: String, // GUIDING, REACHED, REJECTED, STALE, FAILED
    val reason: String,
    val translation: TranslationDecomposition? = null,
    val rotationVectorRad: Vec3? = null,
    val positionErrorM: Double? = null,
    val angularErrorRad: Double? = null,
    val continuousValidNs: Long = 0L,
    val readiness: CaptureReadiness? = null,
    val mapsToReceiptNone: Boolean = false,
)

private data class TargetIdentityKey(
    val plan: PlanRef,
    val mapRef: MapIdentity?,
    val actionType: String,
    val mode: String,
    val requiredConditions: Set<String>,
    val cameraSessionEpochId: String,
    val calibrationEpochId: String,
    val movementSupported: Boolean,
    val requiresConfirmation: Boolean,
    val deadlineNs: Long,
    val targetPoseFlat: List<Double>?,
)

class GuidanceController(private val config: GuidanceControllerConfig) {
    private val posFilter = OneEuroFilter3D(config.positionFilter)
    private val rotFilter = OneEuroFilter3D(config.rotationFilter)
    private val posGate = HysteresisGate(config.positionHysteresis)
    private val rotGate = HysteresisGate(config.rotationHysteresis)

    private var activeKey: TargetIdentityKey? = null
    private var blockedPlan: PlanRef? = null
    private var lastClockId: String? = null
    private var lastNs: Long? = null
    private var lastNowNs: Long? = null
    private var lastValidNs: Long? = null
    private var lastFrameId: String? = null
    private var holdStartNs: Long? = null

    private fun clearTemporal() {
        posFilter.reset()
        rotFilter.reset()
        posGate.reset()
        rotGate.reset()
        lastValidNs = null
        holdStartNs = null
    }

    fun reset() {
        clearTemporal()
        activeKey = null
        blockedPlan = null
        lastClockId = null
        lastNs = null
        lastNowNs = null
        lastFrameId = null
    }

    private fun stop(reason: String, state: String = "FAILED", receiptNone: Boolean = false): ExecutionFeedback {
        clearTemporal()
        return ExecutionFeedback(state = state, reason = reason, mapsToReceiptNone = receiptNone)
    }

    fun update(target: GuidanceTargetSpec, sample: GuidanceInputSample): ExecutionFeedback {
        if (!target.plan.isValid() || !sample.plan.isValid() || sample.plan != target.plan) {
            return stop("plan_mismatch", "STALE")
        }
        if (sample.userRejected || target.actionType == "STOP") {
            blockedPlan = target.plan
            return stop("cancelled", "REJECTED")
        }
        if (blockedPlan == target.plan) {
            return stop("replan_required", "STALE")
        }
        if (target.actionType !in setOf("CAPTURE", "OBSERVE", "2D_GUIDE")) {
            return stop("invalid_action", "FAILED")
        }
        if (target.mode !in setOf("3D", "2D")) {
            return stop("invalid_mode", "FAILED")
        }
        if (sample.arrivalKnownObservationFailed) {
            return stop("observation_failed_known_arrival", "FAILED", receiptNone = true)
        }

        val is3d = target.mode == "3D"
        if (is3d) {
            if (target.mapRef == null || !target.mapRef.isValid() ||
                target.mapRef.deviceId != target.plan.deviceId || target.mapRef != sample.mapRef
            ) {
                blockedPlan = target.plan
                return stop("map_epoch_or_anchor_mismatch", "STALE")
            }
            if (sample.trackingStatus != TrackingStatus.TRACKING) {
                blockedPlan = target.plan
                return stop("tracking_lost", "FAILED")
            }
        }
        if (sample.clockId != target.clockId || sample.clockId.isBlank() ||
            sample.timestampNs < 0L || sample.nowNs < 0L || target.deadlineNs < 0L
        ) {
            return stop("invalid_clock", "STALE")
        }
        if (lastClockId != null && lastClockId != sample.clockId) {
            lastClockId = sample.clockId
            lastNs = sample.timestampNs
            lastNowNs = sample.nowNs
            lastFrameId = sample.frameId
            blockedPlan = target.plan
            return stop("clock_changed", "STALE")
        }
        lastClockId = sample.clockId
        if (lastNowNs != null && sample.nowNs < lastNowNs!!) {
            blockedPlan = target.plan
            return stop("monotonic_time_regression", "STALE")
        }
        lastNowNs = sample.nowNs

        val ageNs = sample.nowNs - sample.timestampNs
        val remainingNs = target.deadlineNs - sample.nowNs
        if (ageNs < 0L || ageNs >= config.maxAgeNs || remainingNs <= 0L) {
            return stop("expired_or_future", "STALE")
        }
        if (sample.frameId.isBlank()) {
            return stop("invalid_frame", "STALE")
        }
        if (sample.cameraSessionEpochId.isBlank() || sample.calibrationEpochId.isBlank()) {
            return stop("invalid_camera_epoch", "STALE")
        }
        if (lastNs != null && (sample.timestampNs <= lastNs!! || sample.frameId == lastFrameId)) {
            return stop("duplicate_or_out_of_order", "STALE")
        }
        lastNs = sample.timestampNs
        lastFrameId = sample.frameId

        if (is3d) {
            if (target.tMapFromTargetAr == null) return stop("missing_3d_target")
            if (!config.metricGuidanceEnabled || !sample.metricValid || !sample.poseAssociated) {
                return stop("metric_unavailable")
            }
            if (!target.movementSupported || (target.requiresConfirmation && !sample.movementConfirmed)) {
                return stop("movement_not_confirmed_or_supported", "REJECTED")
            }
            if (target.actionType == "2D_GUIDE") {
                return stop("unexpected_3d_target")
            }
        } else if (target.mapRef != null || target.tMapFromTargetAr != null) {
            return stop("unexpected_3d_target")
        }

        // Parity with Python _key: any target/camera/calibration/deadline change resets temporal state
        val poseFlat = if (is3d) {
            val tp = target.tMapFromTargetAr!!
            tp.rotation.toArrayCopy().toList() + tp.translation.toDoubleArray().toList()
        } else null
        val key = TargetIdentityKey(
            plan = target.plan,
            mapRef = target.mapRef,
            actionType = target.actionType,
            mode = target.mode,
            requiredConditions = target.requiredConditions,
            cameraSessionEpochId = sample.cameraSessionEpochId,
            calibrationEpochId = sample.calibrationEpochId,
            movementSupported = target.movementSupported,
            requiresConfirmation = target.requiresConfirmation,
            deadlineNs = target.deadlineNs,
            targetPoseFlat = poseFlat,
        )
        if (activeKey != null && key != activeKey) {
            activeKey = key
            return stop("target_changed", "STALE")
        }
        activeKey = key

        val prevValid = lastValidNs
        if (prevValid != null && sample.timestampNs - prevValid > config.maxGapNs) {
            return stop("sample_gap", "STALE")
        }
        val dtS = prevValid?.let { (sample.timestampNs - it) / 1e9 }
        lastValidNs = sample.timestampNs

        var translation: TranslationDecomposition? = null
        var rotation: Vec3? = null
        var posErr: Double? = null
        var angErr: Double? = null
        var arrived = true

        if (is3d) {
            val curPose = sample.tMapFromCurrentAr ?: return stop("invalid_pose")
            val tgtPose = target.tMapFromTargetAr ?: return stop("missing_3d_target")
            val up = sample.upMap ?: return stop("invalid_gravity")
            val rawDisp = tgtPose.translation - curPose.translation
            val rawDecomp = Geometry.decomposeTranslation(curPose.rotation, rawDisp, up)
            val rawHeight = rawDecomp.heightM ?: return stop("invalid_gravity")
            val rawRot = Geometry.localRotationError(curPose.rotation, tgtPose.rotation)

            posErr = rawDecomp.distanceM
            angErr = rawRot.norm()
            val filtDisp = posFilter.update(rawDisp, dtS)
            val filtRot = rotFilter.update(rawRot, dtS)
            val filtDecomp = Geometry.decomposeTranslation(curPose.rotation, filtDisp, up)
            val filtHeight = filtDecomp.heightM ?: return stop("invalid_gravity")

            // Direction reversal guard matching Python controller.py
            val upUnit = up.normalized()
            val rawHoriz = rawDisp - upUnit * rawHeight
            val filtHoriz = filtDisp - upUnit * filtHeight
            if (rawHoriz.dot(filtHoriz) < -1e-16 ||
                rawHeight * filtHeight < -1e-16 ||
                rawRot.dot(filtRot) < 0.0
            ) {
                return stop("direction_reversal", "FAILED")
            }

            var posActive = posGate.update(filtDecomp.distanceM)
            var rotActive = rotGate.update(filtRot.norm())
            if (posErr <= config.positionHysteresis.exit) {
                posGate.reset()
                posActive = false
            }
            if (angErr <= config.rotationHysteresis.exit) {
                rotGate.reset()
                rotActive = false
            }
            if (posActive) {
                val rawH = rawDecomp.horizontalM ?: 0.0
                val filtH = filtDecomp.horizontalM ?: 0.0
                if ((rawH <= 1e-8 && filtH > 1e-8) || (abs(rawHeight) <= 1e-8 && abs(filtHeight) > 1e-8)) {
                    return stop("stale_translation_component", "FAILED")
                }
                if (rawH > 1e-8 && (rawDecomp.bearingRad == null || filtDecomp.bearingRad == null)) {
                    return stop("horizontal_heading_unavailable", "FAILED")
                }
                translation = filtDecomp
            }
            if (rotActive && angErr < PI - 1e-8 && filtRot.norm() < PI - 1e-8) {
                rotation = filtRot
            }
            arrived = !posActive && !rotActive &&
                posErr <= config.positionHysteresis.exit &&
                angErr <= config.rotationHysteresis.exit &&
                filtDecomp.distanceM <= config.positionHysteresis.exit &&
                filtRot.norm() <= config.rotationHysteresis.exit
        }

        val condsMet = target.requiredConditions.all { sample.conditions[it] == true }
        var valid = arrived && condsMet && sample.stable
        if (target.actionType == "CAPTURE") valid = valid && sample.userAuthorized
        if (!valid) {
            holdStartNs = null
            return ExecutionFeedback(
                state = "GUIDING",
                reason = "conditions_pending",
                translation = translation,
                rotationVectorRad = rotation,
                positionErrorM = posErr,
                angularErrorRad = angErr,
            )
        }
        if (holdStartNs == null) holdStartNs = sample.timestampNs
        val duration = sample.timestampNs - holdStartNs!!
        if (duration < config.holdNs) {
            return ExecutionFeedback(
                state = "GUIDING",
                reason = "holding",
                positionErrorM = posErr,
                angularErrorRad = angErr,
                continuousValidNs = duration,
            )
        }
        val readiness = if (target.actionType == "CAPTURE") {
            val frameTtl = minOf(config.maxAgeNs, config.readinessTtlNs, target.deadlineNs - sample.timestampNs)
            val expires = sample.timestampNs + frameTtl
            if (expires <= sample.nowNs) return stop("readiness_expired", "STALE")
            CaptureReadiness(
                planId = target.plan.planId,
                planRevision = target.plan.planRevision,
                stepId = target.plan.stepId,
                deviceId = target.plan.deviceId,
                authorityEpoch = target.plan.authorityEpoch,
                observedFrameId = sample.frameId,
                validUntilNs = expires,
            )
        } else null

        return ExecutionFeedback(
            state = "REACHED",
            reason = "conditions_satisfied",
            positionErrorM = posErr,
            angularErrorRad = angErr,
            continuousValidNs = duration,
            readiness = readiness,
        )
    }
}
