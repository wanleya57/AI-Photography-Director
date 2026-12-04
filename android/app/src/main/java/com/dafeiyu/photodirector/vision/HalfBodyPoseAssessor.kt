package com.dafeiyu.photodirector.vision

import com.dafeiyu.photodirector.guidance.Keypoint2D
import com.dafeiyu.photodirector.guidance.PoseAssessmentStatus
import kotlin.math.abs

data class PoseTemplateSpec(
    val id: String,
    val version: String,
    val displayName: String,
)

data class PoseAssessmentResult(
    val status: PoseAssessmentStatus,
    val hint: String? = null,
)

/**
 * Two minimal half-body MVP pose templates per docs/development/mvp-2027-01-15/C-vision.md #2.
 * Returns at most one concrete, actionable Chinese cue when shoulders are valid; otherwise NOT_EVALUATED.
 */
object HalfBodyPoseAssessor {
    val FRONT_RELAXED = PoseTemplateSpec("half_body_front_relaxed", "v1", "正面自然半身")
    val SLIGHT_TURN = PoseTemplateSpec("half_body_slight_turn", "v1", "微侧放松半身")
    val DEFAULT_TEMPLATES: List<PoseTemplateSpec> = listOf(FRONT_RELAXED, SLIGHT_TURN)

    private const val MIN_VISIBILITY = 0.50
    private const val MIN_PRESENCE = 0.50

    fun assess(
        templateId: String,
        leftShoulder: Keypoint2D?,
        rightShoulder: Keypoint2D?,
    ): PoseAssessmentResult {
        if (leftShoulder == null || rightShoulder == null ||
            !leftShoulder.isFiniteAndInUnitBox(minPresence = MIN_PRESENCE) ||
            !rightShoulder.isFiniteAndInUnitBox(minPresence = MIN_PRESENCE) ||
            leftShoulder.visibility < MIN_VISIBILITY ||
            rightShoulder.visibility < MIN_VISIBILITY
        ) {
            return PoseAssessmentResult(PoseAssessmentStatus.NOT_EVALUATED)
        }
        val tiltY = leftShoulder.y - rightShoulder.y // +y is down: negative means left shoulder higher
        val spanX = abs(leftShoulder.x - rightShoulder.x)
        return when (templateId) {
            SLIGHT_TURN.id -> {
                when {
                    abs(tiltY) > 0.06 -> PoseAssessmentResult(
                        PoseAssessmentStatus.NEEDS_ADJUSTMENT,
                        if (tiltY < 0.0) "把左肩放松一点" else "把右肩放松一点",
                    )
                    spanX > 0.34 -> PoseAssessmentResult(
                        PoseAssessmentStatus.NEEDS_ADJUSTMENT,
                        "身体稍微侧一点",
                    )
                    else -> PoseAssessmentResult(PoseAssessmentStatus.SATISFIED)
                }
            }
            else -> {
                if (abs(tiltY) > 0.045) {
                    PoseAssessmentResult(
                        PoseAssessmentStatus.NEEDS_ADJUSTMENT,
                        if (tiltY < 0.0) "把左肩放松一点" else "把右肩放松一点",
                    )
                } else {
                    PoseAssessmentResult(PoseAssessmentStatus.SATISFIED)
                }
            }
        }
    }
}
