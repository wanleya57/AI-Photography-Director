package com.dafeiyu.photodirector.guidance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomTargetBoxMapperTest {

    private val zone = StandingZoneNorm(minX = 0.15, maxX = 0.85, confirmed = true)

    @Test
    fun centerTapProducesCenteredBoxInsideStandingZone() {
        val box = CustomTargetBoxMapper.fromTap(normX = 0.50, normY = 0.50, standingZone = zone)
        assertEquals(0.50, box.centerX, 1e-6)
        assertEquals(0.50, box.centerY, 1e-6)
        assertEquals(0.40, box.width, 1e-6)
        assertTrue(box.left >= 0.05 && box.right <= 0.95)
        assertTrue(box.top >= 0.05 && box.bottom <= 0.95)

        // Must always be accepted by TargetBoxRecommender.selectCustomBox
        val spec = TargetBoxRecommender().selectCustomBox(
            sessionId = "s1",
            standingZone = zone,
            customBox = box,
            poseTemplateId = "half_body_front_relaxed",
            poseTemplateVersion = "v1",
        )
        assertEquals(box, spec.targetBox)
    }

    @Test
    fun extremeEdgeTapsAreClampedInsideSafeMarginAndStandingZone() {
        val leftBox = CustomTargetBoxMapper.fromTap(normX = 0.01, normY = 0.01, standingZone = zone)
        assertTrue("left=${leftBox.left}", leftBox.left >= 0.05 - 1e-9)
        assertTrue("top=${leftBox.top}", leftBox.top >= 0.05 - 1e-9)
        assertTrue(leftBox.centerX in zone.minX..zone.maxX)

        val rightBox = CustomTargetBoxMapper.fromTap(normX = 0.99, normY = 0.99, standingZone = zone)
        assertTrue("right=${rightBox.right}", rightBox.right <= 0.95 + 1e-9)
        assertTrue("bottom=${rightBox.bottom}", rightBox.bottom <= 0.95 + 1e-9)
        assertTrue(rightBox.centerX in zone.minX..zone.maxX)
    }

    @Test
    fun narrowStandingZoneClampsCenterWithinConfirmedBounds() {
        val tight = StandingZoneNorm(minX = 0.40, maxX = 0.60, confirmed = true)
        val box = CustomTargetBoxMapper.fromTap(normX = 0.10, normY = 0.50, standingZone = tight)
        assertEquals(0.40, box.centerX, 1e-6)
    }
}
