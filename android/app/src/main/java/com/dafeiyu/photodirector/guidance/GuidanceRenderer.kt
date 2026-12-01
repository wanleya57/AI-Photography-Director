package com.dafeiyu.photodirector.guidance

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * B06 / F03-R01 / F03-R02: Headless 2D guidance overlay renderer model.
 *
 * Fixes F03-R01 & F03-R02:
 * - Rejects any non-finite (NaN/Inf) coordinates or negative horizontalErrorM.
 * - Separates pure vertical height error from horizontal movement: when
 *   horizontalErrorM <= moveDeadbandM and |heightErrorM| > moveDeadbandM,
 *   emits UP/DOWN vertical guidance instead of misleading horizontal guidance.
 */
enum class EvidenceTag {
    SUPPORTED,
    UNKNOWN,
    INVALID,
}

enum class ArrowDirection {
    NONE,
    LEFT,
    RIGHT,
    UP,
    DOWN,
    FORWARD,
    BACKWARD,
}

data class GuidanceOverlayState(
    val visible: Boolean,
    val arrowDirection: ArrowDirection,
    val arrowAngleDeg: Double,
    val framingDxNorm: Double,
    val framingDyNorm: Double,
    val distanceHintM: Double?,
    val promptText: String,
    val autoMoveSuppressed: Boolean,
    val heightHintM: Double? = null,
)

class GuidanceRenderer(
    private val framingDeadbandNorm: Double = 0.04,
    private val moveDeadbandM: Double = 0.08,
) {
    private fun invalidOverlay(): GuidanceOverlayState = GuidanceOverlayState(
        visible = false,
        arrowDirection = ArrowDirection.NONE,
        arrowAngleDeg = 0.0,
        framingDxNorm = 0.0,
        framingDyNorm = 0.0,
        distanceHintM = null,
        promptText = "",
        autoMoveSuppressed = true,
        heightHintM = null,
    )

    fun buildOverlay(
        evidenceTag: EvidenceTag,
        framingCenterNormX: Double,
        framingCenterNormY: Double,
        targetFramingNormX: Double = 0.5,
        targetFramingNormY: Double = 0.45,
        horizontalErrorM: Double? = null,
        bearingRad: Double? = null,
        heightErrorM: Double? = null,
    ): GuidanceOverlayState {
        // F03-R01: Strictly reject non-finite inputs or negative horizontal distance
        if (!framingCenterNormX.isFinite() || !framingCenterNormY.isFinite() ||
            !targetFramingNormX.isFinite() || !targetFramingNormY.isFinite()
        ) {
            return invalidOverlay()
        }
        if (horizontalErrorM != null && (!horizontalErrorM.isFinite() || horizontalErrorM < 0.0)) {
            return invalidOverlay()
        }
        if (bearingRad != null && !bearingRad.isFinite()) {
            return invalidOverlay()
        }
        if (heightErrorM != null && !heightErrorM.isFinite()) {
            return invalidOverlay()
        }

        val dx = targetFramingNormX - framingCenterNormX
        val dy = targetFramingNormY - framingCenterNormY

        if (evidenceTag == EvidenceTag.INVALID) {
            return GuidanceOverlayState(
                visible = false,
                arrowDirection = ArrowDirection.NONE,
                arrowAngleDeg = 0.0,
                framingDxNorm = dx,
                framingDyNorm = dy,
                distanceHintM = null,
                promptText = "",
                autoMoveSuppressed = true,
            )
        }

        // UNKNOWN: never emit 3D automatic movement arrow; show 2D framing cue only.
        if (evidenceTag == EvidenceTag.UNKNOWN || (horizontalErrorM == null && heightErrorM == null)) {
            val mag = hypot(dx, dy)
            if (mag <= framingDeadbandNorm) {
                return GuidanceOverlayState(
                    visible = true,
                    arrowDirection = ArrowDirection.NONE,
                    arrowAngleDeg = 0.0,
                    framingDxNorm = dx,
                    framingDyNorm = dy,
                    distanceHintM = null,
                    promptText = "构图已对齐，保持稳定",
                    autoMoveSuppressed = true,
                )
            }
            val dir = if (abs(dx) >= abs(dy)) {
                if (dx > 0) ArrowDirection.RIGHT else ArrowDirection.LEFT
            } else {
                if (dy > 0) ArrowDirection.DOWN else ArrowDirection.UP
            }
            val deg = Math.toDegrees(atan2(dy, dx))
            return GuidanceOverlayState(
                visible = true,
                arrowDirection = dir,
                arrowAngleDeg = deg,
                framingDxNorm = dx,
                framingDyNorm = dy,
                distanceHintM = null,
                promptText = "请微调构图方向（2D引导）",
                autoMoveSuppressed = true,
            )
        }

        val horizM = horizontalErrorM ?: 0.0
        val horizSatisfied = horizM <= moveDeadbandM
        val heightSatisfied = heightErrorM == null || abs(heightErrorM) <= moveDeadbandM

        if (horizSatisfied && heightSatisfied) {
            return GuidanceOverlayState(
                visible = true,
                arrowDirection = ArrowDirection.NONE,
                arrowAngleDeg = 0.0,
                framingDxNorm = dx,
                framingDyNorm = dy,
                distanceHintM = horizontalErrorM,
                promptText = "已到达目标机位，请保持稳定",
                autoMoveSuppressed = false,
                heightHintM = heightErrorM,
            )
        }

        // F03-R02: Pure height error -> independent vertical UP/DOWN prompt
        if (horizSatisfied && heightErrorM != null && !heightSatisfied) {
            val isUp = heightErrorM > 0.0
            return GuidanceOverlayState(
                visible = true,
                arrowDirection = if (isUp) ArrowDirection.UP else ArrowDirection.DOWN,
                arrowAngleDeg = if (isUp) -90.0 else 90.0,
                framingDxNorm = dx,
                framingDyNorm = dy,
                distanceHintM = 0.0,
                promptText = if (isUp) {
                    "建议向上抬高机位 %.2f 米".format(abs(heightErrorM))
                } else {
                    "建议向下降低机位 %.2f 米".format(abs(heightErrorM))
                },
                autoMoveSuppressed = false,
                heightHintM = heightErrorM,
            )
        }

        if (bearingRad == null) {
            return invalidOverlay()
        }
        val deg = Math.toDegrees(bearingRad)
        val dir = when {
            abs(deg) <= 45.0 -> ArrowDirection.FORWARD
            abs(deg) >= 135.0 -> ArrowDirection.BACKWARD
            deg > 0.0 -> ArrowDirection.RIGHT
            else -> ArrowDirection.LEFT
        }
        return GuidanceOverlayState(
            visible = true,
            arrowDirection = dir,
            arrowAngleDeg = deg,
            framingDxNorm = dx,
            framingDyNorm = dy,
            distanceHintM = horizM,
            promptText = "建议向目标方向移动 %.2f 米".format(horizM),
            autoMoveSuppressed = false,
            heightHintM = heightErrorM,
        )
    }
}
