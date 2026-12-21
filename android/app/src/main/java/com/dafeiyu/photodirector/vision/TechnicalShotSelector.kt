package com.dafeiyu.photodirector.vision

import java.util.Locale

enum class EyeState {
    OPEN,
    CLOSED,
    UNKNOWN,
}

/**
 * 1:1 Kotlin port of C's `algorithms/vision/selection.py` (`FaceEvidence`).
 * Never guesses `OPEN` when an eye detector is absent or low-confidence; defaults to `UNKNOWN`.
 */
data class FaceEvidence(
    val eyeState: EyeState = EyeState.UNKNOWN,
    val reason: String? = "NO_FACE",
    val faceWidthRatio: Double? = null,
    val profileOffsetRatio: Double? = null,
    val confidence: Double? = null,
) {
    init {
        if (eyeState == EyeState.UNKNOWN) {
            require(!reason.isNullOrBlank() && reason in VALID_UNKNOWN_REASONS) {
                "UNKNOWN eye state requires a valid reason in $VALID_UNKNOWN_REASONS, got '$reason'"
            }
        }
    }

    companion object {
        val VALID_UNKNOWN_REASONS = setOf(
            "FACE_TOO_SMALL",
            "PROFILE_FACE",
            "OCCLUDED",
            "NO_FACE",
            "LOW_CONFIDENCE",
        )
    }
}

data class ShotEvidence(
    val frameId: String,
    val compositionOk: Boolean,
    val face: FaceEvidence,
    val blurLaplacianVar: Double? = null,
    val clipHigh: Double? = null,
    val clipLow: Double? = null,
    val filePath: String? = null,
    val displayName: String? = null,
)

data class ShotRanking(
    val frameId: String,
    val rank: Int,
    val reasons: List<String>,
    val filePath: String? = null,
    val displayName: String? = null,
)

data class LumaQuality(
    val blurLaplacianVar: Double,
    val clipHigh: Double,
    val clipLow: Double,
    val meanLuma: Double,
)

/**
 * 1:1 Kotlin port of C's `algorithms/vision/selection.py` technical shot selector:
 *   Priority: `compositionOk` > `eyeState` (`OPEN` > `UNKNOWN` > `CLOSED`) > sharpness (Laplacian var) > exposure clipping.
 *   Never deletes closed-eye frames; never invents eye-open evidence.
 */
object TechnicalShotSelector {

    private fun eyePenalty(face: FaceEvidence): Int = when (face.eyeState) {
        EyeState.OPEN -> 0
        EyeState.UNKNOWN -> 1
        EyeState.CLOSED -> 2
    }

    fun rankFrames(frames: List<ShotEvidence>): List<ShotRanking> {
        val ordered = frames.sortedWith(
            compareBy<ShotEvidence>(
                { if (it.compositionOk) 0 else 1 },
                { eyePenalty(it.face) },
                { -(it.blurLaplacianVar?.takeIf(Double::isFinite) ?: -1.0) },
                {
                    val hi = it.clipHigh?.takeIf(Double::isFinite) ?: 0.0
                    val lo = it.clipLow?.takeIf(Double::isFinite) ?: 0.0
                    hi + lo
                },
                { it.frameId },
            )
        )
        return ordered.mapIndexed { idx, frame ->
            val reasons = mutableListOf<String>()
            reasons.add(if (frame.compositionOk) "COMPOSITION_OK" else "COMPOSITION_NOT_OK")
            when (frame.face.eyeState) {
                EyeState.OPEN -> reasons.add("EYES_OPEN")
                EyeState.CLOSED -> reasons.add("EYES_CLOSED")
                EyeState.UNKNOWN -> reasons.add("EYE_EVIDENCE_UNKNOWN:${frame.face.reason}")
            }
            frame.blurLaplacianVar?.takeIf(Double::isFinite)?.let {
                reasons.add(String.format(Locale.US, "SHARPNESS=%.2f", it))
            }
            val hi = frame.clipHigh?.takeIf(Double::isFinite)
            val lo = frame.clipLow?.takeIf(Double::isFinite)
            if (hi != null || lo != null) {
                reasons.add(
                    String.format(
                        Locale.US,
                        "CLIP=hi:%.1f%%/lo:%.1f%%",
                        (hi ?: 0.0) * 100.0,
                        (lo ?: 0.0) * 100.0,
                    )
                )
            }
            ShotRanking(
                frameId = frame.frameId,
                rank = idx + 1,
                reasons = reasons,
                filePath = frame.filePath,
                displayName = frame.displayName,
            )
        }
    }

    fun recommend(frames: List<ShotEvidence>): ShotRanking? = rankFrames(frames).firstOrNull()

    fun allEyesClosed(frames: List<ShotEvidence>): Boolean =
        frames.isNotEmpty() && frames.all { it.face.eyeState == EyeState.CLOSED }

    /**
     * Computes 4-neighbor discrete Laplacian variance (sharpness) and highlight/shadow clipping
     * fractions directly on a Y-plane byte buffer with zero native dependencies.
     */
    fun computeLumaQuality(
        yPlane: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int = width,
    ): LumaQuality {
        if (width < 3 || height < 3 || rowStride < width || yPlane.isEmpty()) {
            return LumaQuality(0.0, 0.0, 0.0, 0.0)
        }
        val step = if (width * height > 65_536) 2 else 1
        var lapSum = 0.0
        var lapSqSum = 0.0
        var lapCount = 0L

        var lumaSum = 0L
        var hiCount = 0L
        var loCount = 0L
        var pxCount = 0L

        var row = 0
        while (row < height) {
            val base = row * rowStride
            if (base + width > yPlane.size) break
            var col = 0
            while (col < width) {
                val v = yPlane[base + col].toInt() and 0xFF
                lumaSum += v.toLong()
                if (v >= 250) hiCount += 1L
                if (v <= 5) loCount += 1L
                pxCount += 1L

                if (row > 0 && row < height - 1 && col > 0 && col < width - 1) {
                    val up = yPlane[(row - 1) * rowStride + col].toInt() and 0xFF
                    val dn = yPlane[(row + 1) * rowStride + col].toInt() and 0xFF
                    val lt = yPlane[base + col - 1].toInt() and 0xFF
                    val rt = yPlane[base + col + 1].toInt() and 0xFF
                    val lap = (up + dn + lt + rt - 4 * v).toDouble()
                    lapSum += lap
                    lapSqSum += lap * lap
                    lapCount += 1L
                }
                col += step
            }
            row += step
        }

        val variance = if (lapCount > 0L) {
            val mean = lapSum / lapCount.toDouble()
            (lapSqSum / lapCount.toDouble() - mean * mean).coerceAtLeast(0.0)
        } else {
            0.0
        }
        val denom = pxCount.coerceAtLeast(1L).toDouble()
        return LumaQuality(
            blurLaplacianVar = variance,
            clipHigh = hiCount.toDouble() / denom,
            clipLow = loCount.toDouble() / denom,
            meanLuma = lumaSum.toDouble() / denom,
        )
    }

    /** Convenience helper for downsampled ARGB bitmaps (e.g., decoded still JPEG). */
    fun computeArgbQuality(argb: IntArray, width: Int, height: Int): LumaQuality {
        if (width < 3 || height < 3 || argb.size < width * height) {
            return LumaQuality(0.0, 0.0, 0.0, 0.0)
        }
        val y = ByteArray(width * height)
        for (i in 0 until width * height) {
            val px = argb[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            val luma = ((77 * r + 150 * g + 29 * b) ushr 8).coerceIn(0, 255)
            y[i] = luma.toByte()
        }
        return computeLumaQuality(y, width, height, width)
    }
}
