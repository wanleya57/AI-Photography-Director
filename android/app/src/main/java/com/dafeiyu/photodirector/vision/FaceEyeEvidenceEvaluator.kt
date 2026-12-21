package com.dafeiyu.photodirector.vision

import com.dafeiyu.photodirector.capture.YuvToRgb
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

data class UprightCropRect(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
) {
    init {
        require(
            left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
                left in 0.0..1.0 && right in 0.0..1.0 && top in 0.0..1.0 && bottom in 0.0..1.0 &&
                right > left && bottom > top
        ) { "Invalid UprightCropRect: [$left, $top, $right, $bottom]" }
    }

    val width: Double get() = right - left
    val height: Double get() = bottom - top
}

data class RawPixelRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/**
 * Pure-Kotlin 1:1 port of C's `algorithms/vision/selection.py` (`face_evidence`) gating rules:
 *  - Missing face -> `UNKNOWN(NO_FACE)`
 *  - Occluded -> `UNKNOWN(OCCLUDED)`
 *  - `faceWidthRatio < 0.06` -> `UNKNOWN(FACE_TOO_SMALL)`
 *  - `abs(profileOffsetRatio) > 0.25` -> `UNKNOWN(PROFILE_FACE)`
 *  - Missing / ambiguous blink blendshapes (`0.35 < score < 0.55..0.60`) -> `UNKNOWN(LOW_CONFIDENCE)`
 *  - Never guesses `OPEN` when evidence is weak; `CLOSED` only demotes rank and never auto-retakes.
 */
object FaceEyeEvidenceEvaluator {

    const val MIN_FACE_WIDTH_RATIO = 0.06
    const val PROFILE_OFFSET_RATIO = 0.25

    /** Blendshape thresholds: clear open <= 0.35, clear closed >= 0.55(both)/0.60(mean), else UNKNOWN. */
    const val MAX_OPEN_BLINK_SCORE = 0.35
    const val MIN_CLOSED_BOTH_BLINK_SCORE = 0.55
    const val MIN_CLOSED_MEAN_BLINK_SCORE = 0.60

    /** MediaPipe 468/478 Face Mesh canonical indices for frontal/profile symmetry and face width. */
    const val IDX_NOSE_TIP = 1
    const val IDX_LEFT_CHEEK_OUTER = 234
    const val IDX_RIGHT_CHEEK_OUTER = 454

    /**
     * Overlapping high-resolution scan tiles in upright `[0, 1] x [0, 1]` coordinates for half-body
     * and full-body photos where BlazeFace Short-Range (`192x192`) misses faces on the full frame.
     */
    val DEFAULT_PORTRAIT_SCAN_TILES: List<UprightCropRect> = listOf(
        UprightCropRect(0.24, 0.05, 0.76, 0.45), // upper-center (most common standing portrait)
        UprightCropRect(0.00, 0.05, 0.52, 0.45), // upper-left (rule-of-thirds left)
        UprightCropRect(0.48, 0.05, 1.00, 0.45), // upper-right (rule-of-thirds right)
        UprightCropRect(0.24, 0.28, 0.76, 0.68), // mid-center (seated / lower framing)
        UprightCropRect(0.00, 0.28, 0.52, 0.68), // mid-left
        UprightCropRect(0.48, 0.28, 1.00, 0.68), // mid-right
        UprightCropRect(0.32, 0.10, 0.68, 0.38), // tighter center-upper tile for distant subjects
    )

    fun evaluate(
        faceWidthRatio: Double?,
        profileOffsetRatio: Double?,
        occluded: Boolean,
        eyeBlinkLeft: Double?,
        eyeBlinkRight: Double?,
    ): FaceEvidence {
        if (faceWidthRatio == null || !faceWidthRatio.isFinite()) {
            return FaceEvidence(EyeState.UNKNOWN, reason = "NO_FACE")
        }
        if (occluded) {
            return FaceEvidence(
                eyeState = EyeState.UNKNOWN,
                reason = "OCCLUDED",
                faceWidthRatio = faceWidthRatio,
                profileOffsetRatio = profileOffsetRatio,
            )
        }
        if (faceWidthRatio < MIN_FACE_WIDTH_RATIO) {
            return FaceEvidence(
                eyeState = EyeState.UNKNOWN,
                reason = "FACE_TOO_SMALL",
                faceWidthRatio = faceWidthRatio,
                profileOffsetRatio = profileOffsetRatio,
            )
        }
        if (profileOffsetRatio != null && profileOffsetRatio.isFinite() &&
            abs(profileOffsetRatio) > PROFILE_OFFSET_RATIO
        ) {
            return FaceEvidence(
                eyeState = EyeState.UNKNOWN,
                reason = "PROFILE_FACE",
                faceWidthRatio = faceWidthRatio,
                profileOffsetRatio = profileOffsetRatio,
            )
        }
        if (eyeBlinkLeft == null || eyeBlinkRight == null ||
            !eyeBlinkLeft.isFinite() || !eyeBlinkRight.isFinite() ||
            eyeBlinkLeft !in 0.0..1.0 || eyeBlinkRight !in 0.0..1.0
        ) {
            return FaceEvidence(
                eyeState = EyeState.UNKNOWN,
                reason = "LOW_CONFIDENCE",
                faceWidthRatio = faceWidthRatio,
                profileOffsetRatio = profileOffsetRatio,
            )
        }

        val maxBlink = maxOf(eyeBlinkLeft, eyeBlinkRight)
        val minBlink = minOf(eyeBlinkLeft, eyeBlinkRight)
        val meanBlink = 0.5 * (eyeBlinkLeft + eyeBlinkRight)

        return when {
            maxBlink <= MAX_OPEN_BLINK_SCORE -> FaceEvidence(
                eyeState = EyeState.OPEN,
                reason = null,
                faceWidthRatio = faceWidthRatio,
                profileOffsetRatio = profileOffsetRatio,
                confidence = (1.0 - maxBlink).coerceIn(0.0, 1.0),
            )
            minBlink >= MIN_CLOSED_BOTH_BLINK_SCORE || meanBlink >= MIN_CLOSED_MEAN_BLINK_SCORE -> FaceEvidence(
                eyeState = EyeState.CLOSED,
                reason = null,
                faceWidthRatio = faceWidthRatio,
                profileOffsetRatio = profileOffsetRatio,
                confidence = meanBlink.coerceIn(0.0, 1.0),
            )
            else -> FaceEvidence(
                eyeState = EyeState.UNKNOWN,
                reason = "LOW_CONFIDENCE",
                faceWidthRatio = faceWidthRatio,
                profileOffsetRatio = profileOffsetRatio,
                confidence = abs(0.5 - meanBlink) * 2.0,
            )
        }
    }

    /**
     * Converts face landmarks & blendshapes from either a full frame (`cropWidthNorm = 1.0`) or
     * a high-resolution crop (`cropWidthNorm = roi.width`) back into honest full-frame [FaceEvidence].
     */
    fun fromLandmarksAndBlendshapes(
        landmarks: List<Pair<Double, Double>>,
        blendshapes: Map<String, Double>,
        occluded: Boolean = false,
        cropWidthNorm: Double = 1.0,
    ): FaceEvidence {
        if (landmarks.size <= IDX_RIGHT_CHEEK_OUTER) {
            return FaceEvidence(EyeState.UNKNOWN, reason = "NO_FACE")
        }
        val noseX = landmarks[IDX_NOSE_TIP].first
        val leftCheekX = landmarks[IDX_LEFT_CHEEK_OUTER].first
        val rightCheekX = landmarks[IDX_RIGHT_CHEEK_OUTER].first
        if (!noseX.isFinite() || !leftCheekX.isFinite() || !rightCheekX.isFinite()) {
            return FaceEvidence(EyeState.UNKNOWN, reason = "NO_FACE")
        }
        val cropFaceWidth = abs(rightCheekX - leftCheekX)
        if (cropFaceWidth <= 1e-6) {
            return FaceEvidence(EyeState.UNKNOWN, reason = "FACE_TOO_SMALL", faceWidthRatio = 0.0)
        }
        val midX = 0.5 * (leftCheekX + rightCheekX)
        val profileOffset = (noseX - midX) / cropFaceWidth
        val fullFaceWidthRatio = cropFaceWidth * cropWidthNorm.coerceIn(1e-6, 1.0)
        return evaluate(
            faceWidthRatio = fullFaceWidthRatio,
            profileOffsetRatio = profileOffset,
            occluded = occluded,
            eyeBlinkLeft = blendshapes["eyeBlinkLeft"],
            eyeBlinkRight = blendshapes["eyeBlinkRight"],
        )
    }

    /**
     * Builds a generous, clamped upright head ROI centered directly above observed shoulders so
     * BlazeFace Short-Range inspects the head at full still JPEG resolution.
     */
    fun buildHeadRoiFromShoulders(
        leftShoulderX: Double,
        leftShoulderY: Double,
        rightShoulderX: Double,
        rightShoulderY: Double,
        uprightAspectWOverH: Double = 0.75,
    ): UprightCropRect {
        val shMidX = 0.5 * (leftShoulderX + rightShoulderX)
        val shMidY = 0.5 * (leftShoulderY + rightShoulderY)
        val shSpan = abs(leftShoulderX - rightShoulderX).coerceAtLeast(0.14)
        val cropW = (shSpan * 1.90).coerceIn(0.34, 0.72)
        val cropH = (cropW * uprightAspectWOverH.coerceIn(0.4, 2.0)).coerceIn(0.28, 0.64)

        val rawLeft = (shMidX - cropW * 0.5).coerceIn(0.0, 1.0 - cropW)
        val rawTop = (shMidY - cropH * 0.80).coerceIn(0.0, 1.0 - cropH)
        return UprightCropRect(
            left = rawLeft,
            top = rawTop,
            right = (rawLeft + cropW).coerceAtMost(1.0),
            bottom = (rawTop + cropH).coerceAtMost(1.0),
        )
    }

    /**
     * Maps an upright normalized ROI back into raw encoded JPEG pixel coordinates for
     * `BitmapRegionDecoder.decodeRegion` across 0/90/180/270 clockwise EXIF rotations.
     */
    fun uprightNormRectToRawPixels(
        roi: UprightCropRect,
        rawWidth: Int,
        rawHeight: Int,
        rotationDegreesCw: Int,
    ): RawPixelRect {
        require(rawWidth > 0 && rawHeight > 0) { "Invalid raw dimensions: ${rawWidth}x${rawHeight}" }
        val corners = listOf(
            YuvToRgb.unrotateNormalizedPoint(roi.left, roi.top, rotationDegreesCw),
            YuvToRgb.unrotateNormalizedPoint(roi.right, roi.top, rotationDegreesCw),
            YuvToRgb.unrotateNormalizedPoint(roi.right, roi.bottom, rotationDegreesCw),
            YuvToRgb.unrotateNormalizedPoint(roi.left, roi.bottom, rotationDegreesCw),
        )
        val minU = corners.minOf { it.first }.coerceIn(0.0, 1.0)
        val maxU = corners.maxOf { it.first }.coerceIn(0.0, 1.0)
        val minV = corners.minOf { it.second }.coerceIn(0.0, 1.0)
        val maxV = corners.maxOf { it.second }.coerceIn(0.0, 1.0)

        val left = floor(minU * rawWidth).toInt().coerceIn(0, rawWidth - 1)
        val top = floor(minV * rawHeight).toInt().coerceIn(0, rawHeight - 1)
        val right = ceil(maxU * rawWidth).toInt().coerceIn(left + 1, rawWidth)
        val bottom = ceil(maxV * rawHeight).toInt().coerceIn(top + 1, rawHeight)
        return RawPixelRect(left = left, top = top, right = right, bottom = bottom)
    }
}

interface FaceEyeEvidenceBackend {
    fun statusDescription(): String
    fun detect(jpegFile: File, hintHeadRoi: UprightCropRect? = null): FaceEvidence
    fun close() {}
}

/**
 * Honest fail-closed SHA-256 verified wrapper for external `files/models/face_landmarker.task`
 * (matching `RegisteredModelPoseBackend` policy: weights stay outside APK/Git and must match
 * `models/manifest.csv` before any eye evidence is emitted).
 */
class RegisteredModelFaceEyeBackend(
    private val modelFile: File,
    private val expectedSha256: String = REGISTERED_FACE_LANDMARKER_SHA256,
    private val runtimeDetector: ((File, File, UprightCropRect?) -> FaceEvidence)? = null,
    private val onClose: (() -> Unit)? = null,
) : FaceEyeEvidenceBackend {

    constructor(
        modelFile: File,
        expectedSha256: String = REGISTERED_FACE_LANDMARKER_SHA256,
        runtimeDetector: (File, File) -> FaceEvidence,
        onClose: (() -> Unit)? = null,
    ) : this(
        modelFile = modelFile,
        expectedSha256 = expectedSha256,
        runtimeDetector = { mf, jf, _ -> runtimeDetector(mf, jf) },
        onClose = onClose,
    )

    enum class AssetState {
        MISSING,
        HASH_MISMATCH,
        RUNTIME_NOT_BUNDLED,
        READY,
    }

    val assetState: AssetState by lazy { inspectAsset() }

    private fun inspectAsset(): AssetState {
        if (!modelFile.isFile || !modelFile.canRead()) return AssetState.MISSING
        if (expectedSha256.length != 64) return AssetState.HASH_MISMATCH
        val actual = runCatching { RegisteredModelPoseBackend.sha256Hex(modelFile) }.getOrNull()
            ?: return AssetState.HASH_MISMATCH
        if (!actual.equals(expectedSha256, ignoreCase = true)) return AssetState.HASH_MISMATCH
        return if (runtimeDetector != null) AssetState.READY else AssetState.RUNTIME_NOT_BUNDLED
    }

    override fun statusDescription(): String = when (assetState) {
        AssetState.MISSING -> "眼部模型未部署(${modelFile.name}，选片眼部保持 UNKNOWN)"
        AssetState.HASH_MISMATCH -> "眼部模型 SHA-256 不匹配(已降级 UNKNOWN)"
        AssetState.RUNTIME_NOT_BUNDLED -> "眼部运行时未绑定(已降级 UNKNOWN)"
        AssetState.READY -> "READY: 端侧眼部证据就绪(face_landmarker)"
    }

    override fun detect(jpegFile: File, hintHeadRoi: UprightCropRect?): FaceEvidence = when (assetState) {
        AssetState.READY -> runCatching { runtimeDetector!!.invoke(modelFile, jpegFile, hintHeadRoi) }
            .getOrElse { FaceEvidence(EyeState.UNKNOWN, reason = "LOW_CONFIDENCE") }
        AssetState.MISSING,
        AssetState.HASH_MISMATCH,
        AssetState.RUNTIME_NOT_BUNDLED -> FaceEvidence(EyeState.UNKNOWN, reason = "LOW_CONFIDENCE")
    }

    override fun close() {
        runCatching { onClose?.invoke() }
    }

    companion object {
        /** Verified SHA-256 of official MediaPipe face_landmarker.task (float16, models/manifest.csv). */
        const val REGISTERED_FACE_LANDMARKER_SHA256 =
            "64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff"
    }
}
