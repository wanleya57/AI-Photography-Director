package com.dafeiyu.photodirector.capture

import kotlin.math.roundToInt

/**
 * A05：从“图像缓冲区尺寸 + still 成片尺寸 + 方向 + 标定 epoch”生成 ImageGeometry。
 *
 * 这里刻意区分两件事：
 * 1. 纯几何的 crop/orientation/归一化 H：只要尺寸和方向已知，就能计算；
 * 2. 相机内参/畸变：只有 [CalibrationProfile.analysisVerified] 为 true 时才填。
 *
 * 因此 GT7 的 T05 profile 可以让 geometry.calibrationEpochId 指向真实 epoch，
 * 但 analysis 帧的 intrinsics 仍为 null、mappingEvidence=GEOMETRY_ONLY；在手机
 * 上补 CPU image 映射前，不能把 still K 当成 analysis 已验收内参。
 */
object ImageGeometryMapper {

    data class Request(
        val imageId: String,
        val width: Int,
        val height: Int,
        val stillWidth: Int,
        val stillHeight: Int,
        val sensorOrientation: Int,
        val displayRotationConstant: Int,
        val frontFacing: Boolean,
        val mirrored: Boolean = false,
        val mirrorSource: String = "NONE",
        val mappingRevision: Long = 0L,
        val canonicalWidth: Int,
        val canonicalHeight: Int,
        val canonicalSource: String? = null,
        val calibration: CalibrationProfile? = null,
    ) {
        init {
            require(imageId.isNotBlank()) { "imageId must not be blank" }
            require(width > 0 && height > 0) { "image dimensions must be positive" }
            require(stillWidth > 0 && stillHeight > 0) { "still dimensions must be positive" }
            require(sensorOrientation in setOf(0, 90, 180, 270)) {
                "sensorOrientation must be 0/90/180/270"
            }
            require(displayRotationConstant in 0..3) {
                "displayRotationConstant must be 0..3"
            }
            require(canonicalWidth > 0 && canonicalHeight > 0) {
                "canonical dimensions must be positive"
            }
        }
    }

    fun map(request: Request): FrameGeometry {
        val orientation = GeometryMath.jpegOrientationDegrees(
            sensorOrientation = request.sensorOrientation,
            displayRotationConstant = request.displayRotationConstant,
            frontFacing = request.frontFacing,
        )
        val crop = cropRectForCanonical(
            width = request.width,
            height = request.height,
            orientationDegrees = orientation,
            canonicalWidth = request.canonicalWidth,
            canonicalHeight = request.canonicalHeight,
        )
        val calibrationIntrinsics = request.calibration
            ?.analysisIntrinsics(request.width, request.height)
            ?.let { k ->
                k.copy(
                    cx = k.cx - crop.left,
                    cy = k.cy - crop.top,
                    source = "${k.source}/crop",
                )
            }
        val distortion = if (calibrationIntrinsics != null) {
            request.calibration?.analysisDistortion()
        } else {
            null
        }
        val polygon = if (request.mirrored) {
            FULL_POLYGON.reversed()
        } else {
            FULL_POLYGON
        }
        val evidence = if (calibrationIntrinsics != null) "CALIBRATED" else "GEOMETRY_ONLY"
        return FrameGeometry(
            imageId = request.imageId,
            width = request.width,
            height = request.height,
            orientationDegrees = orientation,
            displayRotationConstant = request.displayRotationConstant,
            sensorOrientation = request.sensorOrientation,
            mirrored = request.mirrored,
            mirrorSource = request.mirrorSource,
            cropRect = crop,
            mappingToCanonical = CanonicalMapping.identityHomography(
                mappingRevision = request.mappingRevision,
                validPolygon = polygon,
            ),
            canonicalWidth = request.canonicalWidth,
            canonicalHeight = request.canonicalHeight,
            canonicalSource = request.canonicalSource,
            validPolygon = polygon,
            pixelFormat = "YUV_420_888",
            calibrationEpochId = request.calibration?.epochId ?: "cal-none",
            intrinsics = calibrationIntrinsics,
            distortionModel = if (distortion != null) "OPENCV_RADIAL_TANGENTIAL" else null,
            distortionCoeffs = distortion?.asList() ?: emptyList(),
            mappingEvidence = evidence,
        )
    }

    /**
     * 在 raw buffer 坐标里返回中心 crop，使顺时针旋转后的区域与 canonical 宽高比一致。
     * 半开区间 [left,right)×[top,bottom)；不拉伸、不越界。
     */
    internal fun cropRectForCanonical(
        width: Int,
        height: Int,
        orientationDegrees: Int,
        canonicalWidth: Int,
        canonicalHeight: Int,
    ): CropRectPx {
        require(width > 0 && height > 0)
        require(canonicalWidth > 0 && canonicalHeight > 0)
        require(orientationDegrees in setOf(0, 90, 180, 270))
        val swap = orientationDegrees == 90 || orientationDegrees == 270
        val orientedWidth = if (swap) height else width
        val orientedHeight = if (swap) width else height
        val targetAspect = canonicalWidth.toDouble() / canonicalHeight.toDouble()
        val orientedAspect = orientedWidth.toDouble() / orientedHeight.toDouble()

        var left = 0
        var top = 0
        var right = orientedWidth
        var bottom = orientedHeight
        when {
            orientedAspect > targetAspect -> {
                val cropWidth = (orientedHeight * targetAspect)
                    .roundToInt()
                    .coerceIn(1, orientedWidth)
                left = (orientedWidth - cropWidth) / 2
                right = left + cropWidth
            }
            orientedAspect < targetAspect -> {
                val cropHeight = (orientedWidth / targetAspect)
                    .roundToInt()
                    .coerceIn(1, orientedHeight)
                top = (orientedHeight - cropHeight) / 2
                bottom = top + cropHeight
            }
        }

        // 把 oriented crop 逆变换回 raw buffer。公式均为半开区间。
        val raw = when (orientationDegrees) {
            0 -> intArrayOf(left, top, right, bottom)
            90 -> intArrayOf(top, height - right, bottom, height - left)
            180 -> intArrayOf(width - right, height - bottom, width - left, height - top)
            270 -> intArrayOf(width - bottom, left, width - top, right)
            else -> error("unreachable")
        }
        return CropRectPx(
            left = raw[0].coerceIn(0, width - 1),
            top = raw[1].coerceIn(0, height - 1),
            right = raw[2].coerceIn(1, width),
            bottom = raw[3].coerceIn(1, height),
        )
    }

    private val FULL_POLYGON = listOf(
        0.0 to 0.0,
        1.0 to 0.0,
        1.0 to 1.0,
        0.0 to 1.0,
    )
}
