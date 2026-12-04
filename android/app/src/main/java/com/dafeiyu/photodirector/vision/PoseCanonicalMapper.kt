package com.dafeiyu.photodirector.vision

import com.dafeiyu.photodirector.capture.AnalysisFrame
import com.dafeiyu.photodirector.capture.CanonicalMappingKind
import com.dafeiyu.photodirector.capture.FrameGeometry
import com.dafeiyu.photodirector.guidance.BodyObservation2D
import com.dafeiyu.photodirector.guidance.CoordinateSpace
import com.dafeiyu.photodirector.guidance.Keypoint2D
import com.dafeiyu.photodirector.guidance.PoseAssessmentStatus
import com.dafeiyu.photodirector.guidance.SubjectCountStatus
import kotlin.math.abs

class GeometryUnavailableException(message: String) : IllegalArgumentException(message)

data class SourceLandmark(
    val index: Int,
    val u: Double?,
    val v: Double?,
    val visibility: Double,
    val presence: Double,
    val valid: Boolean,
)

data class SourcePose2D(
    val imageId: String,
    val subjectStatus: SubjectCountStatus,
    val landmarks: List<SourceLandmark> = emptyList(),
    val missingReason: String? = null,
)

data class CanonicalPose2D(
    val imageId: String,
    val mirrored: Boolean,
    val geometryRevision: Long,
    val points: Map<Int, Keypoint2D>,
)

/**
 * 1:1 Kotlin port of algorithms/vision/geometry.py (source image -> P_CANONICAL_NORM).
 *
 * Transformation order (contract invariant):
 *   source (u, v) -> half-open crop_rect -> clockwise orientation (0/90/180/270)
 *                 -> 3x3 homography H -> valid_polygon check -> horizontal mirror reflection
 *
 * Out-of-bounds or outside-polygon landmarks are NEVER clamped; they are marked valid = false.
 * Unsupported mapping kinds (UNAVAILABLE / ARCORE_RUNTIME / CALIBRATED_NONLINEAR) reject the frame.
 */
object PoseCanonicalMapper {
    const val TOPOLOGY_SIZE = 33
    const val LEFT_SHOULDER = 11
    const val RIGHT_SHOULDER = 12
    const val LEFT_HIP = 23
    const val RIGHT_HIP = 24

    private val LEFT_RIGHT_PAIRS = arrayOf(
        1 to 4, 2 to 5, 3 to 6,
        7 to 8,
        9 to 10,
        11 to 12,
        13 to 14,
        15 to 16,
        17 to 18, 19 to 20, 21 to 22,
        23 to 24,
        25 to 26,
        27 to 28,
        29 to 30,
        31 to 32,
    )

    private val SWAP_MAP: Map<Int, Int> = buildMap {
        for ((l, r) in LEFT_RIGHT_PAIRS) {
            put(l, r)
            put(r, l)
        }
    }

    fun validateGeometry(geometry: FrameGeometry) {
        if (geometry.width <= 0 || geometry.height <= 0) {
            throw GeometryUnavailableException("invalid buffer dimensions: ${geometry.width}x${geometry.height}")
        }
        if (geometry.orientationDegrees !in setOf(0, 90, 180, 270)) {
            throw GeometryUnavailableException("unsupported clockwise orientation: ${geometry.orientationDegrees}")
        }
        val mapping = geometry.mappingToCanonical
        if (!mapping.valid || mapping.kind == CanonicalMappingKind.UNAVAILABLE) {
            throw GeometryUnavailableException("GEOMETRY_UNAVAILABLE: kind=${mapping.kind}, valid=${mapping.valid}")
        }
        if (mapping.kind != CanonicalMappingKind.HOMOGRAPHY) {
            throw GeometryUnavailableException("unsupported mapping kind: ${mapping.kind} (only HOMOGRAPHY supported)")
        }
        val h = mapping.homography
        if (h == null || h.size != 9 || h.any { !it.isFinite() }) {
            throw GeometryUnavailableException("HOMOGRAPHY requires 9 finite coefficients")
        }
        geometry.cropRect?.let { crop ->
            if (crop.right > geometry.width || crop.bottom > geometry.height) {
                throw GeometryUnavailableException("cropRect exceeds buffer dimensions")
            }
        }
    }

    /** Map one source normalized coordinate into P_CANONICAL_NORM; returns null if outside polygon/unit box. */
    fun mapPoint(u: Double, v: Double, geometry: FrameGeometry): Pair<Double, Double>? {
        validateGeometry(geometry)
        if (!u.isFinite() || !v.isFinite()) {
            throw GeometryUnavailableException("non-finite source coordinate")
        }
        val (u1, v1) = geometry.cropRect?.let { crop ->
            val w = geometry.width.toDouble()
            val h = geometry.height.toDouble()
            val cw = crop.width.toDouble()
            val ch = crop.height.toDouble()
            ((u - crop.left / w) * (w / cw)) to ((v - crop.top / h) * (h / ch))
        } ?: (u to v)

        var (u2, v2) = when (geometry.orientationDegrees) {
            0 -> u1 to v1
            90 -> (1.0 - v1) to u1
            180 -> (1.0 - u1) to (1.0 - v1)
            270 -> v1 to (1.0 - u1)
            else -> throw GeometryUnavailableException("unsupported orientation: ${geometry.orientationDegrees}")
        }

        val h = geometry.mappingToCanonical.homography!!
        val denom = h[6] * u2 + h[7] * v2 + h[8]
        if (!denom.isFinite() || abs(denom) < 1e-12) return null
        val hu = (h[0] * u2 + h[1] * v2 + h[2]) / denom
        val hv = (h[3] * u2 + h[4] * v2 + h[5]) / denom
        u2 = hu
        v2 = hv

        val polygon = geometry.validPolygon ?: geometry.mappingToCanonical.validPolygon
        if (polygon != null && polygon.size >= 3 && !pointInPolygon(u2, v2, polygon)) {
            return null
        }
        // Per A-side Q7: reflect in post-polygon space; polygon membership is invariant under reflection.
        if (geometry.mirrored) {
            u2 = 1.0 - u2
        }
        if (!u2.isFinite() || !v2.isFinite() || u2 < 0.0 || u2 > 1.0 || v2 < 0.0 || v2 > 1.0) {
            return null
        }
        return u2 to v2
    }

    fun remapPose(source: SourcePose2D, geometry: FrameGeometry): CanonicalPose2D {
        validateGeometry(geometry)
        if (source.imageId != geometry.imageId) {
            throw GeometryUnavailableException("image_id mismatch: pose=${source.imageId} geometry=${geometry.imageId}")
        }
        val mapped = LinkedHashMap<Int, Keypoint2D>(source.landmarks.size)
        for (lm in source.landmarks) {
            if (lm.index < 0 || lm.index >= TOPOLOGY_SIZE) {
                throw GeometryUnavailableException("landmark index out of topology: ${lm.index}")
            }
            val targetIdx = if (geometry.mirrored) (SWAP_MAP[lm.index] ?: lm.index) else lm.index
            val su = lm.u
            val sv = lm.v
            if (su == null || sv == null) {
                mapped[targetIdx] = Keypoint2D(Double.NaN, Double.NaN, lm.visibility, lm.presence, valid = false)
                continue
            }
            val pt = mapPoint(su, sv, geometry)
            if (pt == null) {
                mapped[targetIdx] = Keypoint2D(Double.NaN, Double.NaN, lm.visibility, lm.presence, valid = false)
            } else {
                mapped[targetIdx] = Keypoint2D(pt.first, pt.second, lm.visibility, lm.presence, valid = lm.valid)
            }
        }
        return CanonicalPose2D(
            imageId = source.imageId,
            mirrored = geometry.mirrored,
            geometryRevision = geometry.mappingToCanonical.mappingRevision,
            points = mapped,
        )
    }

    /** Convert raw C SourcePose2D + A AnalysisFrame into B BodyObservation2D, failing closed on geometry error. */
    fun toBodyObservation(
        frame: AnalysisFrame,
        sessionId: String,
        roundId: String,
        source: SourcePose2D,
        poseTemplateId: String,
    ): BodyObservation2D {
        val rev = frame.geometry.mappingToCanonical.mappingRevision
        if (source.subjectStatus != SubjectCountStatus.SINGLE_CONFIRMED) {
            return try {
                validateGeometry(frame.geometry)
                BodyObservation2D(
                    sessionId = sessionId,
                    cameraSessionEpochId = frame.cameraSessionEpochId,
                    frameId = frame.frameId,
                    timestampNs = frame.timestampNs,
                    clockId = frame.clockId,
                    coordinateSpace = CoordinateSpace.P_CANONICAL_NORM,
                    orientationVerified = true,
                    imageHorizontallyMirrored = frame.geometry.mirrored,
                    subjectStatus = source.subjectStatus,
                    missingReason = source.missingReason,
                    roundId = roundId,
                    poseStatus = PoseAssessmentStatus.NOT_EVALUATED,
                    geometryRevision = rev,
                )
            } catch (e: GeometryUnavailableException) {
                invalidGeometryObservation(frame, sessionId, roundId, e.message ?: "geometry_unavailable")
            }
        }

        val canonical = try {
            remapPose(source, frame.geometry)
        } catch (e: GeometryUnavailableException) {
            return invalidGeometryObservation(frame, sessionId, roundId, e.message ?: "geometry_unavailable")
        }

        val ls = canonical.points[LEFT_SHOULDER]
        val rs = canonical.points[RIGHT_SHOULDER]
        val lh = canonical.points[LEFT_HIP]
        val rh = canonical.points[RIGHT_HIP]
        val assessment = HalfBodyPoseAssessor.assess(poseTemplateId, ls, rs)

        return BodyObservation2D(
            sessionId = sessionId,
            cameraSessionEpochId = frame.cameraSessionEpochId,
            frameId = frame.frameId,
            timestampNs = frame.timestampNs,
            clockId = frame.clockId,
            coordinateSpace = CoordinateSpace.P_CANONICAL_NORM,
            orientationVerified = true,
            imageHorizontallyMirrored = canonical.mirrored,
            subjectStatus = SubjectCountStatus.SINGLE_CONFIRMED,
            leftShoulder = ls,
            rightShoulder = rs,
            leftHip = lh,
            rightHip = rh,
            poseAdjustmentNeeded = assessment.status == PoseAssessmentStatus.NEEDS_ADJUSTMENT,
            poseAdjustmentHint = assessment.hint,
            missingReason = source.missingReason,
            roundId = roundId,
            poseStatus = assessment.status,
            geometryRevision = canonical.geometryRevision,
        )
    }

    private fun invalidGeometryObservation(
        frame: AnalysisFrame,
        sessionId: String,
        roundId: String,
        reason: String,
    ): BodyObservation2D = BodyObservation2D(
        sessionId = sessionId,
        cameraSessionEpochId = frame.cameraSessionEpochId,
        frameId = frame.frameId,
        timestampNs = frame.timestampNs,
        clockId = frame.clockId,
        coordinateSpace = CoordinateSpace.UNKNOWN,
        orientationVerified = false,
        imageHorizontallyMirrored = frame.geometry.mirrored,
        subjectStatus = SubjectCountStatus.UNKNOWN,
        missingReason = reason,
        roundId = roundId,
        poseStatus = PoseAssessmentStatus.NOT_EVALUATED,
        geometryRevision = frame.geometry.mappingToCanonical.mappingRevision.coerceAtLeast(0L),
    )

    internal fun pointInPolygon(u: Double, v: Double, polygon: List<Pair<Double, Double>>): Boolean {
        if (polygon.size < 3) return true
        // Accept points lying directly on polygon edges as inside to match unit-square boundaries cleanly.
        for (i in polygon.indices) {
            val (x1, y1) = polygon[i]
            val (x2, y2) = polygon[(i + 1) % polygon.size]
            if (isPointOnSegment(u, v, x1, y1, x2, y2)) return true
        }
        var inside = false
        var j = polygon.size - 1
        for (i in polygon.indices) {
            val (xi, yi) = polygon[i]
            val (xj, yj) = polygon[j]
            if ((yi > v) != (yj > v)) {
                val xCross = xi + (v - yi) * (xj - xi) / (yj - yi)
                if (u < xCross) inside = !inside
            }
            j = i
        }
        return inside
    }

    private fun isPointOnSegment(px: Double, py: Double, x1: Double, y1: Double, x2: Double, y2: Double): Boolean {
        val eps = 1e-12
        val cross = (py - y1) * (x2 - x1) - (px - x1) * (y2 - y1)
        if (abs(cross) > eps) return false
        return px >= minOf(x1, x2) - eps && px <= maxOf(x1, x2) + eps &&
            py >= minOf(y1, y2) - eps && py <= maxOf(y1, y2) + eps
    }
}
