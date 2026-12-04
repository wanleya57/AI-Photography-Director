package com.dafeiyu.photodirector.capture

/**
 * Pure-Kotlin BT.601 YUV_420_888 -> ARGB_8888 pixel converter compatible across all Android SoCs
 * (handles arbitrary yRowStride, uvRowStride, uvPixelStride, and trimmed last-row plane buffers
 * without deprecated RenderScript or device-specific JNI extensions).
 */
object YuvToRgb {

    fun toArgbPixels(frame: YuvToJpeg.YuvFrame, reuse: IntArray? = null): IntArray {
        val w = frame.width
        val h = frame.height
        require(w > 0 && h > 0) { "Invalid YUV frame dimensions: ${w}x${h}" }
        val total = w * h
        val out = if (reuse != null && reuse.size == total) reuse else IntArray(total)
        val yBuf = frame.y
        val uBuf = frame.u
        val vBuf = frame.v
        val yStride = frame.yRowStride
        val uvStride = frame.uvRowStride
        val uvPixelStride = frame.uvPixelStride

        var dst = 0
        for (row in 0 until h) {
            val yRowBase = row * yStride
            val uvRowBase = (row shr 1) * uvStride
            for (col in 0 until w) {
                val yIdx = yRowBase + col
                val yVal = if (yIdx < yBuf.size) (yBuf[yIdx].toInt() and 0xFF) else 0
                val uvIdx = uvRowBase + (col shr 1) * uvPixelStride
                val uVal = (if (uvIdx < uBuf.size) (uBuf[uvIdx].toInt() and 0xFF) else 128) - 128
                val vVal = (if (uvIdx < vBuf.size) (vBuf[uvIdx].toInt() and 0xFF) else 128) - 128

                // Full-range BT.601 integer approximation
                val r = (yVal + ((1436 * vVal) shr 10)).coerceIn(0, 255)
                val g = (yVal - ((352 * uVal + 731 * vVal) shr 10)).coerceIn(0, 255)
                val b = (yVal + ((1815 * uVal) shr 10)).coerceIn(0, 255)
                out[dst++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }
}
