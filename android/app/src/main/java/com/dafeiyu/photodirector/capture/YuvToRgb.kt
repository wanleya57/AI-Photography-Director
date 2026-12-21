package com.dafeiyu.photodirector.capture

/**
 * Pure-Kotlin BT.601 YUV_420_888 -> ARGB_8888 pixel converter compatible across all Android SoCs
 * (handles arbitrary yRowStride, uvRowStride, uvPixelStride, and trimmed last-row plane buffers
 * without deprecated RenderScript or device-specific JNI extensions).
 */
object YuvToRgb {

    data class RotatedArgb(
        val width: Int,
        val height: Int,
        val pixels: IntArray,
    )

    fun toArgbPixels(frame: YuvToJpeg.YuvFrame, reuse: IntArray? = null): IntArray =
        toRotatedArgbPixels(frame, rotationDegreesCw = 0, reuse = reuse).pixels

    /**
     * Converts `YUV_420_888` directly into an upright clockwise-rotated `ARGB_8888` buffer in a
     * single pass with zero extra allocations when [reuse] has size `width * height`.
     *
     * Matches Android `Matrix.postRotate(rotationDegreesCw)` and `PoseCanonicalMapper` orientation
     * semantics so MediaPipe `PoseLandmarker` always receives upright pixels with `rotation = 0`.
     */
    fun toRotatedArgbPixels(
        frame: YuvToJpeg.YuvFrame,
        rotationDegreesCw: Int,
        reuse: IntArray? = null,
    ): RotatedArgb {
        val w = frame.width
        val h = frame.height
        require(w > 0 && h > 0) { "Invalid YUV frame dimensions: ${w}x${h}" }
        val rot = normalizeQuarterTurn(rotationDegreesCw)
        val outW = if (rot == 90 || rot == 270) h else w
        val outH = if (rot == 90 || rot == 270) w else h
        val total = w * h
        val out = if (reuse != null && reuse.size == total) reuse else IntArray(total)
        val yBuf = frame.y
        val uBuf = frame.u
        val vBuf = frame.v
        val yStride = frame.yRowStride
        val uvStride = frame.uvRowStride
        val uvPixelStride = frame.uvPixelStride

        val yFast = (h - 1) * yStride + w <= yBuf.size
        val uvMin = minOf(uBuf.size, vBuf.size)
        val uvFast = ((h - 1) shr 1) * uvStride + ((w - 1) shr 1) * uvPixelStride < uvMin

        if (yFast && uvFast) {
            when (rot) {
                0 -> {
                    var dst = 0
                    for (row in 0 until h) {
                        val yRowBase = row * yStride
                        val uvRowBase = (row shr 1) * uvStride
                        for (col in 0 until w) {
                            val yVal = yBuf[yRowBase + col].toInt() and 0xFF
                            val uvIdx = uvRowBase + (col shr 1) * uvPixelStride
                            out[dst++] = yuvPixelToArgb(
                                yVal,
                                (uBuf[uvIdx].toInt() and 0xFF) - 128,
                                (vBuf[uvIdx].toInt() and 0xFF) - 128,
                            )
                        }
                    }
                }
                90 -> {
                    for (row in 0 until h) {
                        val yRowBase = row * yStride
                        val uvRowBase = (row shr 1) * uvStride
                        var dst = h - 1 - row
                        for (col in 0 until w) {
                            val yVal = yBuf[yRowBase + col].toInt() and 0xFF
                            val uvIdx = uvRowBase + (col shr 1) * uvPixelStride
                            out[dst] = yuvPixelToArgb(
                                yVal,
                                (uBuf[uvIdx].toInt() and 0xFF) - 128,
                                (vBuf[uvIdx].toInt() and 0xFF) - 128,
                            )
                            dst += h
                        }
                    }
                }
                180 -> {
                    var dst = total - 1
                    for (row in 0 until h) {
                        val yRowBase = row * yStride
                        val uvRowBase = (row shr 1) * uvStride
                        for (col in 0 until w) {
                            val yVal = yBuf[yRowBase + col].toInt() and 0xFF
                            val uvIdx = uvRowBase + (col shr 1) * uvPixelStride
                            out[dst--] = yuvPixelToArgb(
                                yVal,
                                (uBuf[uvIdx].toInt() and 0xFF) - 128,
                                (vBuf[uvIdx].toInt() and 0xFF) - 128,
                            )
                        }
                    }
                }
                270 -> {
                    val lastColBase = (w - 1) * h
                    for (row in 0 until h) {
                        val yRowBase = row * yStride
                        val uvRowBase = (row shr 1) * uvStride
                        var dst = lastColBase + row
                        for (col in 0 until w) {
                            val yVal = yBuf[yRowBase + col].toInt() and 0xFF
                            val uvIdx = uvRowBase + (col shr 1) * uvPixelStride
                            out[dst] = yuvPixelToArgb(
                                yVal,
                                (uBuf[uvIdx].toInt() and 0xFF) - 128,
                                (vBuf[uvIdx].toInt() and 0xFF) - 128,
                            )
                            dst -= h
                        }
                    }
                }
            }
        } else {
            for (row in 0 until h) {
                val yRowBase = row * yStride
                val uvRowBase = (row shr 1) * uvStride
                for (col in 0 until w) {
                    val yIdx = yRowBase + col
                    val yVal = if (yIdx < yBuf.size) (yBuf[yIdx].toInt() and 0xFF) else 0
                    val uvIdx = uvRowBase + (col shr 1) * uvPixelStride
                    val uVal = (if (uvIdx < uBuf.size) (uBuf[uvIdx].toInt() and 0xFF) else 128) - 128
                    val vVal = (if (uvIdx < vBuf.size) (vBuf[uvIdx].toInt() and 0xFF) else 128) - 128
                    val argb = yuvPixelToArgb(yVal, uVal, vVal)
                    val dst = when (rot) {
                        0 -> row * w + col
                        90 -> col * h + (h - 1 - row)
                        180 -> (h - 1 - row) * w + (w - 1 - col)
                        270 -> (w - 1 - col) * h + row
                        else -> row * w + col
                    }
                    out[dst] = argb
                }
            }
        }
        return RotatedArgb(width = outW, height = outH, pixels = out)
    }

    private fun yuvPixelToArgb(yVal: Int, uVal: Int, vVal: Int): Int {
        // Full-range BT.601 integer approximation (branch-clamp avoids Kotlin IntRange allocation).
        var r = yVal + ((1436 * vVal) shr 10)
        if (r < 0) r = 0 else if (r > 255) r = 255
        var g = yVal - ((352 * uVal + 731 * vVal) shr 10)
        if (g < 0) g = 0 else if (g > 255) g = 255
        var b = yVal + ((1815 * uVal) shr 10)
        if (b < 0) b = 0 else if (b > 255) b = 255
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /**
     * Exact algebraic inverse of clockwise quarter-turn rotation on normalized `[0, 1] x [0, 1]`
     * coordinates, converting a landmark detected on an upright bitmap back to raw sensor
     * `SOURCE_IMAGE_NORM` so `PoseCanonicalMapper` remains the single geometry authority.
     */
    fun unrotateNormalizedPoint(
        uUpright: Double,
        vUpright: Double,
        rotationDegreesCw: Int,
    ): Pair<Double, Double> = when (normalizeQuarterTurn(rotationDegreesCw)) {
        0 -> uUpright to vUpright
        90 -> vUpright to (1.0 - uUpright)
        180 -> (1.0 - uUpright) to (1.0 - vUpright)
        270 -> (1.0 - vUpright) to uUpright
        else -> uUpright to vUpright
    }

    private fun normalizeQuarterTurn(degrees: Int): Int {
        val norm = ((degrees % 360) + 360) % 360
        require(norm == 0 || norm == 90 || norm == 180 || norm == 270) {
            "Rotation must be a multiple of 90 degrees, got $degrees"
        }
        return norm
    }

    /**
     * Subsampled mean Y-plane luma in `[0.0, 255.0]` for cheap lighting classification
     * (`LOW` / `NORMAL` / `BRIGHT`) aligned with `scripts/check_observation_export.py`.
     */
    fun estimateMeanLuma(frame: YuvToJpeg.YuvFrame, step: Int = 4): Double =
        estimateMeanLuma(frame.y, frame.width, frame.height, frame.yRowStride, step)

    fun estimateMeanLuma(
        yPlane: ByteArray,
        width: Int,
        height: Int,
        yRowStride: Int = width,
        step: Int = 4,
    ): Double {
        if (width <= 0 || height <= 0 || yPlane.isEmpty() || yRowStride <= 0) return 0.0
        val stride = step.coerceAtLeast(1)
        var sum = 0L
        var count = 0L
        var row = 0
        while (row < height) {
            val base = row * yRowStride
            if (base >= yPlane.size) break
            var col = 0
            while (col < width) {
                val idx = base + col
                if (idx >= yPlane.size) break
                sum += (yPlane[idx].toInt() and 0xFF).toLong()
                count += 1L
                col += stride
            }
            row += stride
        }
        return if (count > 0L) sum.toDouble() / count.toDouble() else 0.0
    }

    fun classifyLightingState(meanLuma: Double): String = when {
        !meanLuma.isFinite() -> "UNKNOWN"
        meanLuma < 55.0 -> "LOW"
        meanLuma > 220.0 -> "BRIGHT"
        else -> "NORMAL"
    }
}
