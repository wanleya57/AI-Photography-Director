package com.dafeiyu.photodirector.capture

import kotlin.math.abs
import kotlin.math.max

/**
 * A05：相机内参/畸变的不可变标定 epoch。
 *
 * 这里只描述“证据支持到什么程度”：
 * - stillVerified：still JPEG 的标定板重投影/位姿已验证；
 * - analysisVerified：低分辨率 analysis YUV 的 FOV/crop/映射已经单独验证。
 *
 * 二者不能互相替代。T05 目前只有 still 证据，因此 [CalibrationProfiles.T05_GT7]
 * 的 analysisVerified=false；在手机上补 CPU image 映射前，不能把 still K 直接
 * 当成 analysis 的已验证内参。
 */
data class ImageIntrinsics(
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    val refWidth: Int,
    val refHeight: Int,
    val source: String,
) {
    init {
        require(fx.isFinite() && fx > 0.0) { "fx must be finite and > 0" }
        require(fy.isFinite() && fy > 0.0) { "fy must be finite and > 0" }
        require(cx.isFinite() && cy.isFinite()) { "principal point must be finite" }
        require(refWidth > 0 && refHeight > 0) { "intrinsics reference size must be positive" }
        require(source.isNotBlank()) { "intrinsics source must not be blank" }
    }

    /**
     * 仅在同一 FOV、只做等比缩放时返回缩放后的 K。
     * 宽高比不一致或非有限值返回 null，禁止把不同视场的内参盲缩放。
     */
    fun scaledTo(width: Int, height: Int): ImageIntrinsics? {
        if (width <= 0 || height <= 0) return null
        val sx = width.toDouble() / refWidth.toDouble()
        val sy = height.toDouble() / refHeight.toDouble()
        if (!sx.isFinite() || !sy.isFinite()) return null
        if (abs(sx - sy) > 1e-3 * max(abs(sx), abs(sy))) return null
        return ImageIntrinsics(
            fx = fx * sx,
            fy = fy * sy,
            cx = cx * sx,
            cy = cy * sy,
            refWidth = width,
            refHeight = height,
            source = "$source/scaled",
        )
    }
}

data class DistortionCoefficients(
    val k1: Double,
    val k2: Double,
    val p1: Double = 0.0,
    val p2: Double = 0.0,
    val k3: Double = 0.0,
) {
    init {
        require(k1.isFinite() && k2.isFinite() && p1.isFinite() && p2.isFinite() && k3.isFinite()) {
            "distortion coefficients must be finite"
        }
    }

    fun asList(): List<Double> = listOf(k1, k2, p1, p2, k3)
}

data class CalibrationProfile(
    val epochId: String,
    val deviceModel: String,
    val cameraId: String,
    val sensorOrientation: Int,
    val intrinsics: ImageIntrinsics,
    val distortion: DistortionCoefficients?,
    val coverage: String,
    val stillVerified: Boolean,
    val analysisVerified: Boolean,
    val source: String,
    val notes: String = "",
) {
    init {
        require(epochId.isNotBlank()) { "calibration epochId must not be blank" }
        require(deviceModel.isNotBlank()) { "deviceModel must not be blank" }
        require(cameraId.isNotBlank()) { "cameraId must not be blank" }
        require(sensorOrientation in setOf(0, 90, 180, 270)) {
            "sensorOrientation must be 0/90/180/270"
        }
        require(coverage.isNotBlank()) { "coverage must not be blank" }
        require(source.isNotBlank()) { "source must not be blank" }
    }

    /**
     * 只有 analysisVerified=true 才返回 K；否则显式 null，避免把 still K
     * 伪装成 CPU image 的已验证内参。
     */
    fun analysisIntrinsics(width: Int, height: Int): ImageIntrinsics? =
        if (analysisVerified) intrinsics.scaledTo(width, height) else null

    fun analysisDistortion(): DistortionCoefficients? =
        if (analysisVerified) distortion else null
}

object CalibrationProfiles {
    /**
     * 2026-12-01 GT7 T05 标定板结果。
     *
     * K 来自 CameraCharacteristics 的物理尺寸/焦距推导，k1/k2 是四张近正面图的
     * 联合估计；只能证明 still 路径的平面重投影，不覆盖 analysis YUV。
     */
    val T05_GT7: CalibrationProfile = CalibrationProfile(
        epochId = "t05-gt7-2026-12-01-partial",
        deviceModel = "realme RMX6688 (GT7)",
        cameraId = "0",
        sensorOrientation = 90,
        intrinsics = ImageIntrinsics(
            fx = 2620.3125,
            fy = 2620.3125,
            cx = 1920.0,
            cy = 1440.0,
            refWidth = 3840,
            refHeight = 2880,
            source = "CameraCharacteristics physical 8.192x6.144mm, active 4096x3072, focal 5.59mm",
        ),
        distortion = DistortionCoefficients(
            k1 = 0.05909544,
            k2 = -0.16172349,
        ),
        coverage = "FOUR_ORIENTATIONS_CENTER_ONLY",
        stillVerified = true,
        analysisVerified = false,
        source = "experiments/a07_2026-12-01_t05_calibration/t05_results.json",
        notes = "四张近正面图对畸变约束弱；不是全画幅标定，也没有 CPU image 映射证据。",
    )

    /** 只对已确认的机型/镜头/传感器方向返回 profile；其它设备不猜 K。 */
    fun forDevice(
        model: String?,
        cameraId: String,
        sensorOrientation: Int,
    ): CalibrationProfile? {
        if (model == null) return null
        if (!model.contains("RMX6688", ignoreCase = true)) return null
        if (cameraId != T05_GT7.cameraId) return null
        if (sensorOrientation != T05_GT7.sensorOrientation) return null
        return T05_GT7
    }
}
