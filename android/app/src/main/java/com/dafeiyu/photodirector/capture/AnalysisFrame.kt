package com.dafeiyu.photodirector.capture

/**
 * Shared A -> C continuous analysis frame contract and D -> A authorized still request contract.
 *
 * Strictly aligned with contracts/local_frame_bundle.sample.json and docs/A_geometry_contract_qa.md:
 * - orientationDegrees is clockwise degrees (0/90/180/270) required to rotate raw pixels upright.
 * - displayRotationConstant is Surface.ROTATION_* (0..3), provenance only.
 * - cropRect uses half-open pixel bounds [left, right) x [top, bottom).
 * - mirrored is true only when raw pixel buffer contents are horizontally mirrored.
 */
object CameraClockIds {
    const val ANDROID_ELAPSED_REALTIME = "android_elapsed_realtime"
    const val CAMERA_UNKNOWN = "camera_unknown_clock"
}

data class CropRectPx(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    init {
        require(left >= 0 && top >= 0 && right > left && bottom > top) {
            "cropRect must be non-empty half-open bounds [left, right) x [top, bottom)"
        }
    }

    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

enum class CanonicalMappingKind {
    HOMOGRAPHY,
    ARCORE_RUNTIME,
    CALIBRATED_NONLINEAR,
    UNAVAILABLE,
}

data class CanonicalMapping(
    val kind: CanonicalMappingKind = CanonicalMappingKind.UNAVAILABLE,
    val mappingRevision: Long = 0L,
    val valid: Boolean = false,
    /** Row-major 3x3 homography acting after crop_rect and clockwise orientation rotation. */
    val homography: DoubleArray? = null,
    val validPolygon: List<Pair<Double, Double>>? = null,
) {
    companion object {
        fun identityHomography(
            mappingRevision: Long,
            validPolygon: List<Pair<Double, Double>>? = listOf(
                0.0 to 0.0,
                1.0 to 0.0,
                1.0 to 1.0,
                0.0 to 1.0,
            ),
        ): CanonicalMapping = CanonicalMapping(
            kind = CanonicalMappingKind.HOMOGRAPHY,
            mappingRevision = mappingRevision,
            valid = true,
            homography = doubleArrayOf(
                1.0, 0.0, 0.0,
                0.0, 1.0, 0.0,
                0.0, 0.0, 1.0,
            ),
            validPolygon = validPolygon,
        )

        fun unavailable(mappingRevision: Long = 0L): CanonicalMapping = CanonicalMapping(
            kind = CanonicalMappingKind.UNAVAILABLE,
            mappingRevision = mappingRevision,
            valid = false,
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CanonicalMapping) return false
        return kind == other.kind &&
            mappingRevision == other.mappingRevision &&
            valid == other.valid &&
            (homography contentEquals other.homography) &&
            validPolygon == other.validPolygon
    }

    override fun hashCode(): Int {
        var result = kind.hashCode()
        result = 31 * result + mappingRevision.hashCode()
        result = 31 * result + valid.hashCode()
        result = 31 * result + (homography?.contentHashCode() ?: 0)
        result = 31 * result + (validPolygon?.hashCode() ?: 0)
        return result
    }
}

data class FrameGeometry(
    val imageId: String,
    val width: Int,
    val height: Int,
    val orientationDegrees: Int,
    val displayRotationConstant: Int,
    val sensorOrientation: Int,
    val mirrored: Boolean = false,
    val mirrorSource: String = "NONE",
    val cropRect: CropRectPx? = null,
    val mappingToCanonical: CanonicalMapping,
    val canonicalWidth: Int? = null,
    val canonicalHeight: Int? = null,
    val canonicalSource: String? = null,
    val validPolygon: List<Pair<Double, Double>>? = null,
    /** A05：该 image_id 的像素格式；analysis 当前为 YUV_420_888。 */
    val pixelFormat: String? = null,
    /** A05：该几何对应的标定 epoch；不等于“已验证 analysis 映射”。 */
    val calibrationEpochId: String? = null,
    /** A05：只有 analysisVerified 的标定才填；否则 null。 */
    val intrinsics: ImageIntrinsics? = null,
    val distortionModel: String? = null,
    val distortionCoeffs: List<Double> = emptyList(),
    /** GEOMETRY_ONLY / CALIBRATED / UNAVAILABLE；用于区分纯几何缩放与实测标定。 */
    val mappingEvidence: String? = null,
)

data class AnalysisFrame(
    val frameId: String,
    val cameraId: String,
    val cameraSessionEpochId: String,
    val timestampNs: Long,
    val clockId: String,
    val geometry: FrameGeometry,
    /** Copied packed luma plane (width * height) when available; raw android.media.Image is always closed first. */
    val lumaBytes: ByteArray? = null,
    /** Copied full YUV_420_888 planes (arbitrary vendor strides) for on-device RGB pose inference. */
    val yuvFrame: YuvToJpeg.YuvFrame? = null,
    val droppedBeforeCount: Long = 0L,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AnalysisFrame) return false
        return frameId == other.frameId &&
            cameraId == other.cameraId &&
            cameraSessionEpochId == other.cameraSessionEpochId &&
            timestampNs == other.timestampNs &&
            clockId == other.clockId &&
            geometry == other.geometry &&
            (lumaBytes contentEquals other.lumaBytes) &&
            yuvFrame == other.yuvFrame &&
            droppedBeforeCount == other.droppedBeforeCount
    }

    override fun hashCode(): Int {
        var result = frameId.hashCode()
        result = 31 * result + cameraId.hashCode()
        result = 31 * result + cameraSessionEpochId.hashCode()
        result = 31 * result + timestampNs.hashCode()
        result = 31 * result + clockId.hashCode()
        result = 31 * result + geometry.hashCode()
        result = 31 * result + (lumaBytes?.contentHashCode() ?: 0)
        result = 31 * result + (yuvFrame?.hashCode() ?: 0)
        result = 31 * result + droppedBeforeCount.hashCode()
        return result
    }
}

/** D -> A authorized capture transaction payload arbitrated by the single Camera2 owner. */
data class AuthorizedCaptureRequest(
    val captureRequestId: String,
    val roundId: String,
    val expectedCameraEpochId: String,
    val validUntilNs: Long,
    val clockId: String = CameraClockIds.ANDROID_ELAPSED_REALTIME,
    val evidenceMode: String = "ON_DEVICE",
)
