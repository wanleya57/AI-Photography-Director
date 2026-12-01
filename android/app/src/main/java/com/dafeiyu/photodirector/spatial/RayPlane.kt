package com.dafeiyu.photodirector.spatial

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * B05 / F01: Foot-point ray-ground-plane intersection, strict covariance validation,
 * and analytical Jacobian.
 *
 * Fixes F01 defects:
 * - Validates cov10x10 shape, finiteness (rejects all-NaN / Inf!), symmetry, and PSD.
 * - Scales plane normal and offsetM together by ||normal||.
 * - Binds optional plane mapIdentity, clockId, and plane timestamp age to snapshot.
 */
data class PinholeIntrinsics(
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    val width: Int,
    val height: Int,
) {
    init {
        require(
            fx.isFinite() && fy.isFinite() && cx.isFinite() && cy.isFinite() &&
                fx > 0.0 && fy > 0.0 && width > 0 && height > 0
        ) { "Invalid pinhole intrinsics" }
    }
}

data class GroundPlaneModel(
    val normalMap: Vec3,
    val offsetM: Double,
    val groundConfirmed: Boolean,
    val trackingStatus: TrackingStatus,
    val mapIdentity: MapIdentity? = null,
    val timestampNs: Long? = null,
    val clockId: String? = null,
    val supportVerticesMapM: List<Vec3>? = null,
)

data class RayPlaneConfig(
    val minIncidenceSine: Double = 0.08,
    val maxPoseAgeNs: Long = 100_000_000L,
    val maxPlaneAgeNs: Long = 500_000_000L,
    val maxPositionSigmaM: Double = 0.35,
    val calibrated: Boolean = false,
    val productionMode: Boolean = false,
    val uncertaintySigmaMultiplier: Double = 2.0,
) {
    init {
        require(minIncidenceSine > 0.0 && minIncidenceSine <= 1.0)
        require(maxPoseAgeNs > 0 && maxPlaneAgeNs > 0)
        require(maxPositionSigmaM.isFinite() && maxPositionSigmaM > 0.0)
        require(uncertaintySigmaMultiplier.isFinite() && uncertaintySigmaMultiplier > 0.0)
    }
}

data class RayPlaneResult(
    val valid: Boolean,
    val reason: String,
    val bearingCv: Vec3? = null,
    val contactPointMapM: Vec3? = null,
    val slantDistanceM: Double? = null,
    val jacobian3x10: Array<DoubleArray>? = null,
    val maxSigmaM: Double? = null,
)

object RayPlane {
    fun canonicalNormToRayCv(uNorm: Double, vNorm: Double, k: PinholeIntrinsics): Vec3 {
        require(uNorm.isFinite() && vNorm.isFinite() && uNorm in 0.0..1.0 && vNorm in 0.0..1.0) {
            "Normalized pixel outside [0, 1]"
        }
        return pixelToRayCv(uNorm * k.width, vNorm * k.height, k)
    }

    fun pixelToRayCv(u: Double, v: Double, k: PinholeIntrinsics): Vec3 {
        require(u.isFinite() && v.isFinite() && u in 0.0..k.width.toDouble() && v in 0.0..k.height.toDouble()) {
            "Pixel outside image bounds"
        }
        return Vec3((u - k.cx) / k.fx, (v - k.cy) / k.fy, 1.0).normalized()
    }

    /** Exact ray-plane intersection and 3x10 Jacobian dX/d[C(3), r(3), n(3), d(1)]. */
    fun intersectWithJacobian(
        origin: Vec3,
        rayUnit: Vec3,
        normalUnit: Vec3,
        offsetM: Double,
        minDenominator: Double = 1e-12,
    ): Triple<Vec3, Double, Array<DoubleArray>> {
        require(origin.isFinite() && rayUnit.isFinite() && normalUnit.isFinite() && offsetM.isFinite()) {
            "NONFINITE_INPUT"
        }
        val g = normalUnit.dot(origin) + offsetM
        val h = normalUnit.dot(rayUnit)
        require(abs(h) > minDenominator) { "RAY_NEAR_PARALLEL" }
        val lambda = -g / h
        require(lambda.isFinite() && lambda > 0.0) { "INTERSECTION_BEHIND_CAMERA" }
        val x = origin + rayUnit * lambda

        val invH = 1.0 / h
        val gInvH2 = g / (h * h)
        val dLambda = doubleArrayOf(
            -normalUnit.x * invH, -normalUnit.y * invH, -normalUnit.z * invH,
            gInvH2 * normalUnit.x, gInvH2 * normalUnit.y, gInvH2 * normalUnit.z,
            -origin.x * invH + gInvH2 * rayUnit.x,
            -origin.y * invH + gInvH2 * rayUnit.y,
            -origin.z * invH + gInvH2 * rayUnit.z,
            -invH,
        )

        val rArr = rayUnit.toDoubleArray()
        val j = Array(3) { row ->
            DoubleArray(10) { col ->
                var v = rArr[row] * dLambda[col]
                if (col == row) v += 1.0
                if (col == row + 3) v += lambda
                v
            }
        }
        return Triple(x, lambda, j)
    }

    /** Validate 10x10 covariance: shape, finiteness, symmetry, and PSD via Cholesky-like check. */
    fun validateCovariance10x10(cov: Array<DoubleArray>, symTol: Double = 1e-9, psdTol: Double = 1e-12): Boolean {
        if (cov.size != 10) return false
        for (i in 0..9) {
            if (cov[i].size != 10) return false
            for (j in 0..9) {
                val v = cov[i][j]
                if (!v.isFinite()) return false
            }
        }
        for (i in 0..9) {
            if (cov[i][i] < -psdTol) return false
            for (j in i + 1..9) {
                if (abs(cov[i][j] - cov[j][i]) > symTol) return false
            }
        }
        // A zero pivot requires its remaining row and column to have zero residuals.
        val l = Array(10) { DoubleArray(10) }
        val d = DoubleArray(10)
        for (i in 0..9) {
            var sum = cov[i][i]
            for (k in 0 until i) sum -= l[i][k] * l[i][k] * d[k]
            if (!sum.isFinite() || sum < -psdTol) return false
            d[i] = if (sum > 0.0) sum else 0.0
            l[i][i] = 1.0
            for (j in i + 1..9) {
                var residual = cov[j][i]
                for (k in 0 until i) residual -= l[j][k] * l[i][k] * d[k]
                if (!residual.isFinite()) return false
                if (d[i] > 0.0) {
                    l[j][i] = residual / d[i]
                } else if (abs(residual) > psdTol) {
                    return false
                }
            }
        }
        return true
    }

    /** Propagate 10x10 PSD covariance through 3x10 Jacobian; throws if invalid or non-finite. */
    fun propagateMaxSigma(jacobian3x10: Array<DoubleArray>, cov10x10: Array<DoubleArray>): Double {
        require(validateCovariance10x10(cov10x10)) { "UNCERTAINTY_INVALID" }
        val cov3 = Array(3) { DoubleArray(3) }
        for (i in 0..2) {
            for (j in 0..2) {
                var sum = 0.0
                for (a in 0..9) {
                    var inner = 0.0
                    for (b in 0..9) inner += cov10x10[a][b] * jacobian3x10[j][b]
                    sum += jacobian3x10[i][a] * inner
                }
                require(sum.isFinite()) { "UNCERTAINTY_INVALID" }
                cov3[i][j] = sum
            }
        }
        var maxEigUpper = 0.0
        for (i in 0..2) {
            if (cov3[i][i] < -1e-12) throw IllegalArgumentException("UNCERTAINTY_INVALID")
            var rowSum = cov3[i][i].coerceAtLeast(0.0)
            for (j in 0..2) if (i != j) rowSum += abs(cov3[i][j])
            if (rowSum > maxEigUpper) maxEigUpper = rowSum
        }
        val sigma = sqrt(maxEigUpper.coerceAtLeast(0.0))
        require(sigma.isFinite()) { "UNCERTAINTY_INVALID" }
        return sigma
    }

    fun estimateGroundContact(
        uNorm: Double,
        vNorm: Double,
        intrinsics: PinholeIntrinsics,
        groundContactConfirmed: Boolean,
        snapshot: SpatialSceneSnapshot,
        plane: GroundPlaneModel?,
        nowNs: Long,
        config: RayPlaneConfig,
        cov10x10: Array<DoubleArray>? = null,
    ): RayPlaneResult {
        val rayCv = try {
            canonicalNormToRayCv(uNorm, vNorm, intrinsics)
        } catch (_: IllegalArgumentException) {
            return RayPlaneResult(false, "CONTACT_PIXEL_INVALID")
        }

        if (!groundContactConfirmed) {
            return RayPlaneResult(false, "GROUND_CONTACT_UNCONFIRMED", bearingCv = rayCv)
        }
        if (!config.calibrated) {
            return RayPlaneResult(false, "METRIC_UNCALIBRATED", bearingCv = rayCv)
        }
        if (!snapshot.metricPoseValid || snapshot.tMapFromCameraAr == null ||
            snapshot.mapIdentity == null || !snapshot.mapIdentity.isValid() ||
            snapshot.trackingStatus != TrackingStatus.TRACKING
        ) {
            return RayPlaneResult(false, "POSE_UNAVAILABLE", bearingCv = rayCv)
        }
        val ageNs = nowNs - snapshot.timestampNs
        if (nowNs < 0L || snapshot.timestampNs < 0L || ageNs < 0L || ageNs > config.maxPoseAgeNs) {
            return RayPlaneResult(false, "POSE_STALE", bearingCv = rayCv)
        }
        if (plane == null || !plane.groundConfirmed || plane.trackingStatus != TrackingStatus.TRACKING) {
            return RayPlaneResult(false, "GROUND_PLANE_UNAVAILABLE", bearingCv = rayCv)
        }
        if (config.productionMode && (plane.mapIdentity == null || plane.clockId.isNullOrBlank() ||
                plane.timestampNs == null || plane.supportVerticesMapM == null)
        ) {
            return RayPlaneResult(false, "PLANE_EVIDENCE_INCOMPLETE", bearingCv = rayCv)
        }
        if (plane.mapIdentity != null && plane.mapIdentity != snapshot.mapIdentity) {
            return RayPlaneResult(false, "PLANE_MAP_MISMATCH", bearingCv = rayCv)
        }
        if (plane.clockId != null && plane.clockId != snapshot.clockId) {
            return RayPlaneResult(false, "PLANE_CLOCK_MISMATCH", bearingCv = rayCv)
        }
        if (plane.timestampNs != null) {
            val planeAge = nowNs - plane.timestampNs
            if (plane.timestampNs < 0L || planeAge < 0L || planeAge > config.maxPlaneAgeNs) {
                return RayPlaneResult(false, "PLANE_TIME_INVALID", bearingCv = rayCv)
            }
        }
        if (!plane.normalMap.isFinite() || !plane.offsetM.isFinite()) {
            return RayPlaneResult(false, "GROUND_PLANE_INVALID", bearingCv = rayCv)
        }
        val normalNorm = plane.normalMap.norm()
        if (!normalNorm.isFinite() || normalNorm <= 1e-12) {
            return RayPlaneResult(false, "GROUND_PLANE_INVALID", bearingCv = rayCv)
        }
        // Normalize normal and offsetM together by the exact same scale factor
        val normalUnit = plane.normalMap * (1.0 / normalNorm)
        val offsetUnit = plane.offsetM / normalNorm

        val tMapCam = snapshot.tMapFromCameraAr
        val origin = tMapCam.translation
        val rayMap = tMapCam.rotation.mul(Mat3.C_CV_FROM_AR).mul(rayCv).normalized()
        val h = normalUnit.dot(rayMap)
        if (abs(h) < config.minIncidenceSine) {
            return RayPlaneResult(false, "RAY_NEAR_PARALLEL", bearingCv = rayCv)
        }

        val (point, dist, jac) = try {
            intersectWithJacobian(origin, rayMap, normalUnit, offsetUnit)
        } catch (e: IllegalArgumentException) {
            return RayPlaneResult(false, e.message ?: "INTERSECTION_INVALID", bearingCv = rayCv)
        }

        if (cov10x10 == null) {
            return RayPlaneResult(false, "UNCERTAINTY_UNKNOWN", bearingCv = rayCv)
        }
        val sigma = try {
            propagateMaxSigma(jac, cov10x10)
        } catch (_: IllegalArgumentException) {
            return RayPlaneResult(false, "UNCERTAINTY_INVALID", bearingCv = rayCv)
        }
        if (!sigma.isFinite() || sigma > config.maxPositionSigmaM) {
            return RayPlaneResult(false, "POSITION_UNCERTAIN", bearingCv = rayCv, maxSigmaM = sigma)
        }
        val scale = config.uncertaintySigmaMultiplier
        val planeDistance = normalUnit.dot(origin) + offsetUnit
        val gradDistance = normalUnit.toDoubleArray() + doubleArrayOf(0.0, 0.0, 0.0) +
            origin.toDoubleArray() + doubleArrayOf(1.0)
        val gradIncidence = doubleArrayOf(0.0, 0.0, 0.0) + normalUnit.toDoubleArray() +
            rayMap.toDoubleArray() + doubleArrayOf(0.0)
        val distanceMargin = scale * linearSigma(gradDistance, cov10x10)
        val incidenceMargin = scale * linearSigma(gradIncidence, cov10x10)
        if (!distanceMargin.isFinite() || !incidenceMargin.isFinite() ||
            abs(planeDistance) <= distanceMargin || abs(h) - incidenceMargin < config.minIncidenceSine
        ) return RayPlaneResult(false, "INTERSECTION_UNCERTAIN", bearingCv = rayCv)

        plane.supportVerticesMapM?.let { vertices ->
            val supported = insidePlanarSupport(vertices, normalUnit, offsetUnit, point, scale * sigma)
            if (supported == null) return RayPlaneResult(false, "INVALID_SUPPORT", bearingCv = rayCv)
            if (!supported) return RayPlaneResult(false, "OUTSIDE_TRUSTED_SUPPORT", bearingCv = rayCv)
        }
        return RayPlaneResult(
            valid = true,
            reason = "VALID",
            bearingCv = rayCv,
            contactPointMapM = point,
            slantDistanceM = dist,
            jacobian3x10 = jac,
            maxSigmaM = sigma,
        )
    }

    private fun linearSigma(gradient: DoubleArray, covariance: Array<DoubleArray>): Double =
        sqrt(gradient.indices.sumOf { i ->
            gradient.indices.sumOf { j -> gradient[i] * covariance[i][j] * gradient[j] }
        }.coerceAtLeast(0.0))

    private fun insidePlanarSupport(
        vertices: List<Vec3>, normal: Vec3, offset: Double, point: Vec3, margin: Double,
    ): Boolean? {
        if (vertices.size < 3 || vertices.any { !it.isFinite() || abs(it.dot(normal) + offset) > 1e-6 }) {
            return null
        }
        var inside = true
        var orientation: Double? = null
        for (index in vertices.indices) {
            val start = vertices[index]
            val next = (index + 1) % vertices.size
            val axis = normal.cross(vertices[next] - start)
            val axisNorm = axis.norm()
            if (!axisNorm.isFinite() || axisNorm <= 1e-9) return null
            val inward = axis * (1.0 / axisNorm)
            val sign = orientation ?: kotlin.math.sign(inward.dot(vertices[(next + 1) % vertices.size] - start))
            orientation = sign
            for (other in vertices.indices) {
                if (other != index && other != next && sign * inward.dot(vertices[other] - start) <= 1e-9) {
                    return null
                }
            }
            inside = inside && sign * inward.dot(point - start) >= margin
        }
        return inside
    }
}
