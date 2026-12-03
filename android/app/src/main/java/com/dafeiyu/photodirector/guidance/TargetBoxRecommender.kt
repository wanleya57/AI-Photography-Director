package com.dafeiyu.photodirector.guidance

/**
 * B-guidance #1: Half-body target framing box recommender & revision manager.
 *
 * Recommends a valid P_CANONICAL_NORM target box inside the site-confirmed
 * standing zone (never outside frame safe margins or unconfirmed zones), and
 * monotonically increments targetRevision from a caller-provided initialRevision
 * so process/controller recreations never collide with stale cloud preview revisions.
 */
enum class FramingPreset {
    CENTER_HALF_BODY,
    RULE_OF_THIRDS_LEFT,
    RULE_OF_THIRDS_RIGHT,
}

data class StandingZoneNorm(
    val minX: Double,
    val maxX: Double,
    val confirmed: Boolean,
) {
    init {
        require(
            minX.isFinite() && maxX.isFinite() &&
                minX in 0.0..1.0 && maxX in 0.0..1.0 && maxX > minX
        ) { "Invalid StandingZoneNorm bounds" }
    }
}

class TargetBoxRecommender(
    private val safeMarginNorm: Double = 0.05,
    private val defaultBoxWidthNorm: Double = 0.40,
    private val defaultBoxTopNorm: Double = 0.14,
    private val defaultBoxBottomNorm: Double = 0.86,
    initialRevision: Long = 0L,
) {
    private var revisionCounter: Long = initialRevision

    init {
        require(initialRevision >= 0L) { "initialRevision must be >= 0" }
        require(safeMarginNorm in 0.0..0.25) { "Invalid safeMarginNorm" }
        require(defaultBoxWidthNorm in 0.15..0.80) { "Invalid defaultBoxWidthNorm" }
        require(defaultBoxTopNorm in 0.0..0.5 && defaultBoxBottomNorm in 0.5..1.0 && defaultBoxBottomNorm > defaultBoxTopNorm) {
            "Invalid vertical box bounds"
        }
    }

    /** Recommend a framing target inside the confirmed standing zone. */
    fun recommend(
        sessionId: String,
        standingZone: StandingZoneNorm,
        preset: FramingPreset = FramingPreset.CENTER_HALF_BODY,
        poseTemplateId: String,
        poseTemplateVersion: String,
        roundId: String = "round_1",
    ): FramingTargetSpec {
        require(sessionId.isNotBlank() && roundId.isNotBlank() && poseTemplateId.isNotBlank() && poseTemplateVersion.isNotBlank()) {
            "Session, round, and pose template identifiers must be non-blank"
        }
        val halfW = defaultBoxWidthNorm * 0.5
        val desiredCenterX = when (preset) {
            FramingPreset.CENTER_HALF_BODY -> 0.50
            FramingPreset.RULE_OF_THIRDS_LEFT -> 0.38
            FramingPreset.RULE_OF_THIRDS_RIGHT -> 0.62
        }
        val minCenter = maxOf(standingZone.minX, safeMarginNorm + halfW)
        val maxCenter = minOf(standingZone.maxX, 1.0 - safeMarginNorm - halfW)
        require(maxCenter >= minCenter) {
            "Standing zone is too narrow for safe half-body target box"
        }
        val clampedCenter = desiredCenterX.coerceIn(minCenter, maxCenter)
        val box = NormalizedBox(
            left = clampedCenter - halfW,
            top = defaultBoxTopNorm,
            right = clampedCenter + halfW,
            bottom = defaultBoxBottomNorm,
        )
        revisionCounter += 1L
        return FramingTargetSpec(
            sessionId = sessionId,
            targetRevision = revisionCounter,
            targetBox = box,
            poseTemplateId = poseTemplateId,
            poseTemplateVersion = poseTemplateVersion,
            standingZoneConfirmed = standingZone.confirmed,
            roundId = roundId,
        )
    }

    /** Accept a user-selected custom box, rejecting boxes whose center lies outside standingZone. */
    fun selectCustomBox(
        sessionId: String,
        standingZone: StandingZoneNorm,
        customBox: NormalizedBox,
        poseTemplateId: String,
        poseTemplateVersion: String,
        roundId: String = "round_1",
    ): FramingTargetSpec {
        require(sessionId.isNotBlank() && roundId.isNotBlank() && poseTemplateId.isNotBlank() && poseTemplateVersion.isNotBlank()) {
            "Session, round, and pose template identifiers must be non-blank"
        }
        require(customBox.centerX in standingZone.minX..standingZone.maxX) {
            "Custom target box center lies outside confirmed standing zone"
        }
        revisionCounter += 1L
        return FramingTargetSpec(
            sessionId = sessionId,
            targetRevision = revisionCounter,
            targetBox = customBox,
            poseTemplateId = poseTemplateId,
            poseTemplateVersion = poseTemplateVersion,
            standingZoneConfirmed = standingZone.confirmed,
            roundId = roundId,
        )
    }
}
