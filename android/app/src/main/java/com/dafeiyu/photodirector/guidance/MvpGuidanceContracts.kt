package com.dafeiyu.photodirector.guidance

/**
 * 2027-01-15 MVP Kotlin contracts for B (2D standing guidance & stability).
 *
 * Strictly decoupled from ARCore, 5D budget ledgers, probabilistic policies,
 * multi-device scheduling, and legacy GuidanceController/spatial types per
 * docs/development/mvp-2027-01-15/B-guidance.md.
 *
 * Coordinate convention:
 * - P_CANONICAL_NORM: origin at top-left (0, 0), +x right in image, +y down in image.
 * - Voice left/right directions are ALWAYS in the subject's own left/right frame
 *   when facing the camera (confirmed by imageHorizontallyMirrored).
 */

enum class CoordinateSpace {
    P_CANONICAL_NORM,
    UNKNOWN,
}

enum class SubjectCountStatus {
    SINGLE_CONFIRMED,
    NONE,
    MULTIPLE,
    UNKNOWN,
}

enum class PoseAssessmentStatus {
    SATISFIED,
    NEEDS_ADJUSTMENT,
    NOT_EVALUATED,
}

enum class GuidanceCue {
    MOVE_LEFT_A_BIT,     // Subject moves toward subject's own left
    MOVE_RIGHT_A_BIT,    // Subject moves toward subject's own right
    HOLD_STILL,          // Subject is in target framing; hold still
    ADJUST_POSE,         // Framing ok (or narrow/turned torso/vertical out of box), adjust pose
    OBSERVATION_MISSING, // No valid/fresh single-subject observation
}

enum class ReadinessState {
    READY,
    HOLD,
    UNKNOWN,
}

enum class GuidanceResetReason {
    BACKGROUNDED,
    CAMERA_REOPENED,
    TARGET_CHANGED,
    USER_CANCELLED,
    MANUAL_RESET,
}

/** Standalone MVP hysteresis configuration (zero dependency on legacy r12 GuidanceController). */
data class MvpHysteresisConfig(
    val enter: Double,
    val exit: Double,
) {
    init {
        require(enter.isFinite() && exit.isFinite() && 0.0 < exit && exit < enter) {
            "Require 0 < exit < enter"
        }
    }
}

/** Standalone MVP hysteresis gate for horizontal guidance stability. */
class MvpHysteresisGate(private val config: MvpHysteresisConfig) {
    private var active: Boolean = false

    fun reset() {
        active = false
    }

    fun update(value: Double): Boolean {
        if (!value.isFinite()) {
            active = false
            return false
        }
        if (!active && value >= config.enter) {
            active = true
        } else if (active && value <= config.exit) {
            active = false
        }
        return active
    }
}

data class Keypoint2D(
    val x: Double,
    val y: Double,
    val visibility: Double,
    val presence: Double,
    val valid: Boolean,
) {
    fun isFiniteAndInUnitBox(margin: Double = 0.0, minPresence: Double = 0.0): Boolean =
        valid &&
            x.isFinite() && y.isFinite() && visibility.isFinite() && presence.isFinite() &&
            x in -margin..(1.0 + margin) && y in -margin..(1.0 + margin) &&
            visibility in 0.0..1.0 &&
            presence in 0.0..1.0 &&
            presence >= minPresence
}

/** Normalized target framing box in P_CANONICAL_NORM [0, 1] x [0, 1]. */
data class NormalizedBox(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
) {
    init {
        require(
            left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
                left in 0.0..1.0 && right in 0.0..1.0 && top in 0.0..1.0 && bottom in 0.0..1.0 &&
                right > left && bottom > top
        ) { "Invalid NormalizedBox in P_CANONICAL_NORM" }
    }

    val centerX: Double get() = 0.5 * (left + right)
    val centerY: Double get() = 0.5 * (top + bottom)
    val width: Double get() = right - left
    val height: Double get() = bottom - top
}

/** Selection -> B (shared with C & cloud preview). standingZoneConfirmed is explicitly required. */
data class FramingTargetSpec(
    val sessionId: String,
    val targetRevision: Long,
    val targetBox: NormalizedBox,
    val poseTemplateId: String,
    val poseTemplateVersion: String,
    val standingZoneConfirmed: Boolean,
    val roundId: String = "round_1",
    val requirePoseAssessment: Boolean = true,
) {
    fun isValid(): Boolean =
        sessionId.isNotBlank() &&
            roundId.isNotBlank() &&
            targetRevision >= 0L &&
            poseTemplateId.isNotBlank() &&
            poseTemplateVersion.isNotBlank()
}

/** C -> B per-frame 2D upper-body observation. */
data class BodyObservation2D(
    val sessionId: String,
    val cameraSessionEpochId: String,
    val frameId: String,
    val timestampNs: Long,
    val clockId: String,
    val coordinateSpace: CoordinateSpace,
    val orientationVerified: Boolean,
    val imageHorizontallyMirrored: Boolean,
    val subjectStatus: SubjectCountStatus,
    val leftShoulder: Keypoint2D? = null,
    val rightShoulder: Keypoint2D? = null,
    val leftHip: Keypoint2D? = null,
    val rightHip: Keypoint2D? = null,
    val personBox: NormalizedBox? = null,
    val poseAdjustmentNeeded: Boolean = false,
    val poseAdjustmentHint: String? = null,
    val missingReason: String? = null,
    val roundId: String = "round_1",
    val poseStatus: PoseAssessmentStatus = PoseAssessmentStatus.NOT_EVALUATED,
    val geometryRevision: Long = 0L, // Increment for crop, rotation or calibration changes within this epoch.
)

/** B -> D structured guidance decision for TTS/audio & countdown/shutter orchestration. */
data class GuidanceDecision(
    val targetRevision: Long,
    val frameId: String,
    val cue: GuidanceCue,
    val readiness: ReadinessState,
    val ready: Boolean,
    val validUntilNs: Long?,
    val shouldSpeak: Boolean,
    val flushSpeechQueue: Boolean,
    val abortCountdown: Boolean,
    val reason: String,
    val shoulderCenterX: Double? = null,
    val rawHorizontalErrorNorm: Double? = null,
    val continuousStableNs: Long = 0L,
    val poseHintDetail: String? = null,
    val roundId: String = "round_1",
    val utteranceId: String? = null,
)

data class Framing2DConfig(
    val enterHorizontalErrorNorm: Double = 0.08,
    val exitHorizontalErrorNorm: Double = 0.04,
    val minShoulderVisibility: Double = 0.50,
    val minHipVisibility: Double = 0.50,
    val minKeypointPresence: Double = 0.50,
    val minShoulderSpanNorm: Double = 0.08,
    val maxShoulderSpanNorm: Double = 0.70,
    val minTorsoHeightNorm: Double = 0.06,
    val maxTorsoLateralDriftNorm: Double = 0.18,
    val edgeMarginNorm: Double = 0.03,
    val emaAlpha: Double = 0.45,
    val stableWindowNs: Long = 450_000_000L,      // 450 ms short stability window
    val minStableFrames: Int = 3,                 // At least 3 observed frames in stability window
    val maxStableFrameGapNs: Long = 400_000_000L, // Allows 3 FPS (333ms) while rejecting 600ms unobserved gaps
    val maxStableJitterNorm: Double = 0.035,      // Peak-to-peak displacement cap inside stability window
    val cueCooldownNs: Long = 1_200_000_000L,     // 1.2 s TTS anti-spam cooldown
    val maxFrameAgeNs: Long = 350_000_000L,       // 350 ms freshness limit (exclusive upper bound)
    val maxFrameGapNs: Long = 1_000_000_000L,     // 1.0 s long-gap reset threshold
    val readinessTtlNs: Long = 600_000_000L,      // 600 ms READY validity window
    val maxStableSpanChangeFraction: Double = 0.10,
) {
    init {
        require(
            enterHorizontalErrorNorm.isFinite() && exitHorizontalErrorNorm.isFinite() &&
                0.0 < exitHorizontalErrorNorm && exitHorizontalErrorNorm < enterHorizontalErrorNorm
        ) { "Require 0 < exitHorizontalErrorNorm < enterHorizontalErrorNorm" }
        require(
            minShoulderVisibility in 0.0..1.0 &&
                minHipVisibility in 0.0..1.0 &&
                minKeypointPresence in 0.0..1.0
        ) { "Invalid visibility/presence threshold" }
        require(minShoulderSpanNorm > 0.0 && maxShoulderSpanNorm > minShoulderSpanNorm) { "Invalid shoulder span bounds" }
        require(emaAlpha > 0.0 && emaAlpha <= 1.0) { "emaAlpha must be in (0, 1]" }
        require(minStableFrames >= 2) { "minStableFrames must be >= 2" }
        require(maxStableSpanChangeFraction > 0.0 && maxStableSpanChangeFraction < 1.0)
        require(maxStableJitterNorm.isFinite() && maxStableJitterNorm > 0.0) { "Invalid maxStableJitterNorm" }
        require(
            stableWindowNs > 0L && maxStableFrameGapNs > 0L && cueCooldownNs >= 0L &&
                maxFrameAgeNs > 0L && maxFrameGapNs > 0L && readinessTtlNs > 0L
        ) { "Timing parameters must be positive" }
    }
}
