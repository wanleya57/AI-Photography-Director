package com.dafeiyu.photodirector.guidance

/**
 * Pure mapping from a user's tap in `P_CANONICAL_NORM` (`[0, 1] x [0, 1]`) onto a safe
 * half-body [NormalizedBox] guaranteed to pass [TargetBoxRecommender.selectCustomBox].
 */
object CustomTargetBoxMapper {

    fun fromTap(
        normX: Double,
        normY: Double,
        standingZone: StandingZoneNorm,
        boxWidthNorm: Double = 0.40,
        boxHeightNorm: Double = 0.72,
        safeMarginNorm: Double = 0.05,
    ): NormalizedBox {
        require(normX.isFinite() && normY.isFinite()) { "Tap coordinates must be finite" }
        val safeMin = safeMarginNorm.coerceIn(0.0, 0.25)
        val safeMax = 1.0 - safeMin
        val maxSpan = (safeMax - safeMin).coerceAtLeast(0.10)
        val effHalfW = boxWidthNorm.coerceIn(0.15, maxSpan) * 0.5
        val effHalfH = boxHeightNorm.coerceIn(0.20, maxSpan) * 0.5

        val tappedX = normX.coerceIn(0.0, 1.0)
        val tappedY = normY.coerceIn(0.0, 1.0)

        val minCenterX = maxOf(standingZone.minX, safeMin + effHalfW)
        val maxCenterX = minOf(standingZone.maxX, safeMax - effHalfW)
        val finalCenterX: Double
        val finalHalfW: Double
        if (maxCenterX >= minCenterX) {
            finalCenterX = tappedX.coerceIn(minCenterX, maxCenterX)
            finalHalfW = effHalfW
        } else {
            finalCenterX = tappedX.coerceIn(standingZone.minX, standingZone.maxX)
            finalHalfW = minOf(effHalfW, finalCenterX - safeMin, safeMax - finalCenterX)
                .coerceAtLeast(0.05)
        }

        val minCenterY = safeMin + effHalfH
        val maxCenterY = safeMax - effHalfH
        val finalCenterY = if (maxCenterY >= minCenterY) {
            tappedY.coerceIn(minCenterY, maxCenterY)
        } else {
            0.5
        }

        val left = (finalCenterX - finalHalfW).coerceAtLeast(0.0)
        val right = (finalCenterX + finalHalfW).coerceAtMost(1.0)
        val top = (finalCenterY - effHalfH).coerceAtLeast(0.0)
        val bottom = (finalCenterY + effHalfH).coerceAtMost(1.0)
        return NormalizedBox(left = left, top = top, right = right, bottom = bottom)
    }
}
