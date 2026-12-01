package com.dafeiyu.photodirector.spatial

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * B03 / F01: Immutable column-vector SE(3), SO(3), quaternion (Hamilton xyzw),
 * and C_CV <-> C_AR geometry.
 *
 * Fixes F01 defects:
 * - Mat3 hides its backing array (deep copy on construction & export) so shared
 *   constants (IDENTITY, C_CV_FROM_AR) cannot be mutated externally.
 * - Mat3.toRotationVector() uses Shepperd's quaternion extraction so exact pi
 *   rotations (e.g. R = [[0,-1,0],[-1,0,0],[0,0,-1]]) preserve exact axis signs
 *   and satisfy Exp(Log(R)) == R.
 * - Geometry.wrapAngleRad() runs in O(1) time and rejects non-finite inputs.
 */
data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Double) = Vec3(x * s, y * s, z * s)
    operator fun unaryMinus() = Vec3(-x, -y, -z)

    fun dot(o: Vec3): Double = x * o.x + y * o.y + z * o.z

    fun cross(o: Vec3): Vec3 = Vec3(
        y * o.z - z * o.y,
        z * o.x - x * o.z,
        x * o.y - y * o.x,
    )

    fun norm(): Double = sqrt(x * x + y * y + z * z)

    fun isFinite(): Boolean = x.isFinite() && y.isFinite() && z.isFinite()

    fun normalized(eps: Double = 1e-12): Vec3 {
        val n = norm()
        require(n.isFinite() && n > eps) { "Cannot normalize near-zero vector" }
        return Vec3(x / n, y / n, z / n)
    }

    fun toDoubleArray(): DoubleArray = doubleArrayOf(x, y, z)
}

/** Immutable 3x3 row-major matrix. */
class Mat3(values: DoubleArray) {
    private val data: DoubleArray = values.copyOf()

    init {
        require(data.size == 9 && data.all { it.isFinite() }) { "Expected finite 3x3 matrix" }
    }

    operator fun get(r: Int, c: Int): Double = data[r * 3 + c]

    fun toArrayCopy(): DoubleArray = data.copyOf()

    fun transpose(): Mat3 = Mat3(
        doubleArrayOf(
            data[0], data[3], data[6],
            data[1], data[4], data[7],
            data[2], data[5], data[8],
        )
    )

    fun det(): Double =
        data[0] * (data[4] * data[8] - data[5] * data[7]) -
            data[1] * (data[3] * data[8] - data[5] * data[6]) +
            data[2] * (data[3] * data[7] - data[4] * data[6])

    fun isRotation(atol: Double = 1e-6): Boolean {
        val rtr = transpose().mul(this)
        for (r in 0..2) {
            for (c in 0..2) {
                val expected = if (r == c) 1.0 else 0.0
                if (abs(rtr[r, c] - expected) > atol) return false
            }
        }
        return abs(det() - 1.0) <= atol
    }

    fun mul(o: Mat3): Mat3 {
        val out = DoubleArray(9)
        for (r in 0..2) {
            for (c in 0..2) {
                out[r * 3 + c] =
                    this[r, 0] * o[0, c] + this[r, 1] * o[1, c] + this[r, 2] * o[2, c]
            }
        }
        return Mat3(out)
    }

    fun mul(v: Vec3): Vec3 = Vec3(
        data[0] * v.x + data[1] * v.y + data[2] * v.z,
        data[3] * v.x + data[4] * v.y + data[5] * v.z,
        data[6] * v.x + data[7] * v.y + data[8] * v.z,
    )

    fun column(c: Int): Vec3 = Vec3(this[0, c], this[1, c], this[2, c])

    /** Shepperd's method: numerically stable SO(3) -> unit Hamilton quaternion (x, y, z, w) with w >= 0. */
    fun toQuaternionXyzw(): DoubleArray {
        val m00 = data[0]; val m01 = data[1]; val m02 = data[2]
        val m10 = data[3]; val m11 = data[4]; val m12 = data[5]
        val m20 = data[6]; val m21 = data[7]; val m22 = data[8]
        val trace = m00 + m11 + m22

        var qx: Double; var qy: Double; var qz: Double; var qw: Double
        if (trace > 0.0) {
            val s = 2.0 * sqrt((trace + 1.0).coerceAtLeast(0.0))
            qw = 0.25 * s
            qx = (m21 - m12) / s
            qy = (m02 - m20) / s
            qz = (m10 - m01) / s
        } else if (m00 >= m11 && m00 >= m22) {
            val s = 2.0 * sqrt((1.0 + m00 - m11 - m22).coerceAtLeast(0.0))
            qw = (m21 - m12) / s
            qx = 0.25 * s
            qy = (m01 + m10) / s
            qz = (m02 + m20) / s
        } else if (m11 >= m22) {
            val s = 2.0 * sqrt((1.0 + m11 - m00 - m22).coerceAtLeast(0.0))
            qw = (m02 - m20) / s
            qx = (m01 + m10) / s
            qy = 0.25 * s
            qz = (m12 + m21) / s
        } else {
            val s = 2.0 * sqrt((1.0 + m22 - m00 - m11).coerceAtLeast(0.0))
            qw = (m10 - m01) / s
            qx = (m02 + m20) / s
            qy = (m12 + m21) / s
            qz = 0.25 * s
        }

        val norm = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
        qx /= norm; qy /= norm; qz /= norm; qw /= norm
        if (qw < 0.0) {
            qx = -qx; qy = -qy; qz = -qz; qw = -qw
        }
        return doubleArrayOf(qx, qy, qz, qw)
    }

    /** Convert SO(3) matrix to rotation vector (axis * angle in [0, pi]), exact at pi. */
    fun toRotationVector(): Vec3 {
        val q = toQuaternionXyzw()
        val v = Vec3(q[0], q[1], q[2])
        val sinHalf = v.norm()
        val cosHalf = q[3].coerceIn(0.0, 1.0)
        if (sinHalf < 1e-12) {
            return v * 2.0
        }
        val theta = 2.0 * atan2(sinHalf, cosHalf)
        return v * (theta / sinHalf)
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is Mat3 && data.contentEquals(other.data))

    override fun hashCode(): Int = data.contentHashCode()

    companion object {
        val IDENTITY = Mat3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))
        val C_CV_FROM_AR = Mat3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, -1.0, 0.0, 0.0, 0.0, -1.0))

        fun fromQuaternion(qx: Double, qy: Double, qz: Double, qw: Double, atol: Double = 1e-4): Mat3 {
            val norm = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
            require(norm.isFinite() && abs(norm - 1.0) <= atol) { "Quaternion must have unit norm" }
            val x = qx / norm
            val y = qy / norm
            val z = qz / norm
            val w = qw / norm
            return Mat3(
                doubleArrayOf(
                    1.0 - 2.0 * (y * y + z * z), 2.0 * (x * y - z * w), 2.0 * (x * z + y * w),
                    2.0 * (x * y + z * w), 1.0 - 2.0 * (x * x + z * z), 2.0 * (y * z - x * w),
                    2.0 * (x * z - y * w), 2.0 * (y * z + x * w), 1.0 - 2.0 * (x * x + y * y),
                )
            )
        }

        fun fromRotationVector(rotvec: Vec3): Mat3 {
            require(rotvec.isFinite()) { "Rotation vector must be finite" }
            val theta = rotvec.norm()
            if (theta < 1e-12) return IDENTITY
            val ax = rotvec * (1.0 / theta)
            val c = cos(theta)
            val s = sin(theta)
            val t = 1.0 - c
            return Mat3(
                doubleArrayOf(
                    t * ax.x * ax.x + c, t * ax.x * ax.y - s * ax.z, t * ax.x * ax.z + s * ax.y,
                    t * ax.x * ax.y + s * ax.z, t * ax.y * ax.y + c, t * ax.y * ax.z - s * ax.x,
                    t * ax.x * ax.z - s * ax.y, t * ax.y * ax.z + s * ax.x, t * ax.z * ax.z + c,
                )
            )
        }
    }
}

/** Column-vector SE(3) rigid transform T_target_from_source. */
data class Se3Transform(val rotation: Mat3, val translation: Vec3) {
    init {
        require(rotation.isRotation()) { "Rotation matrix must belong to SO(3)" }
        require(translation.isFinite()) { "Translation must be finite" }
    }

    fun transformPoint(p: Vec3): Vec3 = rotation.mul(p) + translation

    fun transformDirection(d: Vec3): Vec3 = rotation.mul(d)

    fun inverse(): Se3Transform {
        val rt = rotation.transpose()
        return Se3Transform(rt, -(rt.mul(translation)))
    }

    fun compose(right: Se3Transform): Se3Transform =
        Se3Transform(rotation.mul(right.rotation), rotation.mul(right.translation) + translation)

    companion object {
        val IDENTITY = Se3Transform(Mat3.IDENTITY, Vec3(0.0, 0.0, 0.0))

        fun fromQuaternionTranslation(
            qx: Double,
            qy: Double,
            qz: Double,
            qw: Double,
            t: Vec3,
        ): Se3Transform = Se3Transform(Mat3.fromQuaternion(qx, qy, qz, qw), t)

        /** T_reference_from_source = inv(T_world_from_reference) * T_world_from_source */
        fun relative(
            tWorldFromReference: Se3Transform,
            tWorldFromSource: Se3Transform,
        ): Se3Transform = tWorldFromReference.inverse().compose(tWorldFromSource)
    }
}

object Geometry {
    fun arToCv(point: Vec3): Vec3 = Vec3(point.x, -point.y, -point.z)
    fun cvToAr(point: Vec3): Vec3 = arToCv(point)

    /** O(1) bounded wrap of finite angle in radians to (-pi, pi]. */
    fun wrapAngleRad(angleRad: Double): Double {
        require(angleRad.isFinite()) { "Angle must be finite" }
        val twoPi = 2.0 * PI
        var wrapped = (angleRad + PI) % twoPi
        if (wrapped < 0.0) wrapped += twoPi
        wrapped -= PI
        return if (wrapped <= -PI) PI else wrapped
    }

    /** Compute local rotation error Log(R_cur^T * R_target) in current C_AR axes. */
    fun localRotationError(rMapFromCurrentAr: Mat3, rMapFromTargetAr: Mat3): Vec3 =
        rMapFromCurrentAr.transpose().mul(rMapFromTargetAr).toRotationVector()

    /** Gravity-projected translation decomposition matching algorithms/guidance/geometry.py. */
    fun decomposeTranslation(
        rMapFromCurrentAr: Mat3,
        displacementMapM: Vec3,
        upMap: Vec3,
        epsilon: Double = 1e-8,
    ): TranslationDecomposition {
        val distance = displacementMapM.norm()
        if (!upMap.isFinite() || upMap.norm() <= epsilon) {
            return TranslationDecomposition(displacementMapM, distance, null, null, null)
        }
        val up = upMap.normalized(epsilon)
        val height = up.dot(displacementMapM)
        val horizontal = displacementMapM - up * height
        val horizontalM = horizontal.norm()
        var forward = rMapFromCurrentAr.mul(Mat3.C_CV_FROM_AR).column(2)
        forward = forward - up * forward.dot(up)
        val fwdNorm = forward.norm()
        val bearing = if (horizontalM > epsilon && fwdNorm > epsilon) {
            val f = forward * (1.0 / fwdNorm)
            val right = f.cross(up)
            atan2(right.dot(horizontal), f.dot(horizontal))
        } else {
            null
        }
        return TranslationDecomposition(displacementMapM, distance, horizontalM, height, bearing)
    }
}

data class TranslationDecomposition(
    val displacementMapM: Vec3,
    val distanceM: Double,
    val horizontalM: Double?,
    val heightM: Double?,
    val bearingRad: Double?,
)
