package com.dafeiyu.photodirector.vision

import java.io.File
import kotlin.math.abs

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

    fun fromLandmarksAndBlendshapes(
        landmarks: List<Pair<Double, Double>>,
        blendshapes: Map<String, Double>,
        occluded: Boolean = false,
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
        val faceWidth = abs(rightCheekX - leftCheekX)
        if (faceWidth <= 1e-6) {
            return FaceEvidence(EyeState.UNKNOWN, reason = "FACE_TOO_SMALL", faceWidthRatio = 0.0)
        }
        val midX = 0.5 * (leftCheekX + rightCheekX)
        val profileOffset = (noseX - midX) / faceWidth
        return evaluate(
            faceWidthRatio = faceWidth,
            profileOffsetRatio = profileOffset,
            occluded = occluded,
            eyeBlinkLeft = blendshapes["eyeBlinkLeft"],
            eyeBlinkRight = blendshapes["eyeBlinkRight"],
        )
    }
}

interface FaceEyeEvidenceBackend {
    fun statusDescription(): String
    fun detect(jpegFile: File): FaceEvidence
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
    private val runtimeDetector: ((File, File) -> FaceEvidence)? = null,
    private val onClose: (() -> Unit)? = null,
) : FaceEyeEvidenceBackend {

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

    override fun detect(jpegFile: File): FaceEvidence = when (assetState) {
        AssetState.READY -> runCatching { runtimeDetector!!.invoke(modelFile, jpegFile) }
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
