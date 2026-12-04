package com.dafeiyu.photodirector.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeometryMathTest {

    @Test
    fun displayRotationDegrees_mapsConstants() {
        assertEquals(0, GeometryMath.displayRotationDegrees(0))
        assertEquals(90, GeometryMath.displayRotationDegrees(1))
        assertEquals(180, GeometryMath.displayRotationDegrees(2))
        assertEquals(270, GeometryMath.displayRotationDegrees(3))
        // 非法常量不猜测，返回 0，由调用方记录
        assertEquals(0, GeometryMath.displayRotationDegrees(9))
    }

    @Test
    fun jpegOrientation_backCamera_usesSensorMinusDisplay() {
        // sensor 90，竖屏 ROTATION_0 -> 90
        assertEquals(90, GeometryMath.jpegOrientationDegrees(90, 0, frontFacing = false))
        // sensor 90，横屏 ROTATION_90 -> 0
        assertEquals(0, GeometryMath.jpegOrientationDegrees(90, 1, frontFacing = false))
        // sensor 90，反向横屏 ROTATION_270 -> 180
        assertEquals(180, GeometryMath.jpegOrientationDegrees(90, 3, frontFacing = false))
    }

    @Test
    fun jpegOrientation_frontCamera_addsDisplay() {
        assertEquals(270, GeometryMath.jpegOrientationDegrees(270, 0, frontFacing = true))
        assertEquals(0, GeometryMath.jpegOrientationDegrees(270, 1, frontFacing = true))
        assertEquals(180, GeometryMath.jpegOrientationDegrees(270, 3, frontFacing = true))
    }

    @Test
    fun isFiniteUv_rejectsNaNAndInfinity() {
        assertFalse(GeometryMath.isFiniteUv(null))
        assertFalse(GeometryMath.isFiniteUv(floatArrayOf()))
        assertFalse(GeometryMath.isFiniteUv(floatArrayOf(0f, Float.NaN, 1f, 1f)))
        assertFalse(GeometryMath.isFiniteUv(floatArrayOf(0f, Float.POSITIVE_INFINITY, 1f, 1f)))
        assertTrue(GeometryMath.isFiniteUv(floatArrayOf(0f, 0f, 1f, 1f)))
    }

    @Test
    fun chooseJpegSize_prefersLargestUnderBudget() {
        val sizes = listOf(
            intArrayOf(1920, 1080),
            intArrayOf(4000, 3000),
            intArrayOf(8000, 6000)
        )
        val picked = GeometryMath.chooseJpegSize(sizes, 12_000_000L)
        assertEquals(4000, picked!![0])
        assertEquals(3000, picked[1])
    }

    @Test
    fun chooseJpegSize_allOverBudget_picksSmallestNotLargest() {
        val sizes = listOf(
            intArrayOf(8000, 6000),
            intArrayOf(12000, 9000)
        )
        val picked = GeometryMath.chooseJpegSize(sizes, 12_000_000L)
        assertEquals(8000, picked!![0])
    }

    @Test
    fun chooseJpegSize_empty_returnsNull() {
        assertNull(GeometryMath.chooseJpegSize(emptyList(), 12_000_000L))
        assertNull(GeometryMath.chooseJpegSize(listOf(intArrayOf(0, 0)), 12_000_000L))
    }

    @Test
    fun choosePreviewSize_matchesViewAspect() {
        val sizes = listOf(
            intArrayOf(1440, 1080),
            intArrayOf(1920, 1080),
            intArrayOf(640, 480)
        )
        val picked = GeometryMath.choosePreviewSize(sizes, 1920, 1080, 4_000_000L)
        assertEquals(1920, picked!![0])
        assertEquals(1080, picked[1])
    }

    @Test
    fun choosePreviewSize_portraitView_acceptsRotatedAspect() {
        val sizes = listOf(
            intArrayOf(1440, 1080),
            intArrayOf(1920, 1080)
        )
        val picked = GeometryMath.choosePreviewSize(sizes, 1080, 1920, 4_000_000L)
        assertEquals(1920, picked!![0])
        assertEquals(1080, picked[1])
    }

    @Test
    fun choosePreviewSize_sensor4x3_avoidsAnamorphicStretch() {
        // GT7 的 2624x1200 预览会把 4:3 sensor 画面纵向压扁；调用方传 4:3 目标比例时应避开它。
        val sizes = listOf(
            intArrayOf(2624, 1200),
            intArrayOf(1920, 1440),
            intArrayOf(1440, 1080)
        )
        val picked = GeometryMath.choosePreviewSize(sizes, 4, 3, 4_000_000L)
        assertEquals(1920, picked!![0])
        assertEquals(1440, picked[1])
    }

    @Test
    fun previewDisplaySize_swapsOnlyFor90or270() {
        // 竖屏：sensor 90 -> JPEG 90 -> 1200x2624
        val portrait = GeometryMath.previewDisplaySize(2624, 1200, 90)
        assertEquals(1200, portrait[0])
        assertEquals(2624, portrait[1])
        // 横屏：JPEG 0 -> 2624x1200
        val landscape = GeometryMath.previewDisplaySize(2624, 1200, 0)
        assertEquals(2624, landscape[0])
        assertEquals(1200, landscape[1])
    }

    @Test
    fun centerCropRect_keepsStreamAspect() {
        // 1920x1080 流显示在 1080x1920 竖屏里：左右被裁
        val rect = GeometryMath.centerCropRect(1920, 1080, 1080, 1920)
        val width = rect[2] - rect[0]
        val height = rect[3] - rect[1]
        assertEquals(1080, height)
        assertTrue(width < 1920)
        assertEquals(1080.0 / 1920.0, width.toDouble() / height.toDouble(), 0.01)
    }

    @Test
    fun chooseAnalysisSize_prefers4x3WithinBudgetAndFallsBackToSmallest() {
        val sizes = listOf(
            intArrayOf(1920, 1080),
            intArrayOf(1280, 960),
            intArrayOf(640, 360),
            intArrayOf(640, 480),
            intArrayOf(320, 240),
        )
        val picked = GeometryMath.chooseAnalysisSize(sizes, 4, 3, GeometryMath.DEFAULT_MAX_ANALYSIS_PIXELS)
        assertEquals(640, picked!![0])
        assertEquals(480, picked[1])

        val overBudget = listOf(
            intArrayOf(1920, 1440),
            intArrayOf(1280, 960),
        )
        val smallest = GeometryMath.chooseAnalysisSize(overBudget, 4, 3, GeometryMath.DEFAULT_MAX_ANALYSIS_PIXELS)
        assertEquals(1280, smallest!![0])
        assertEquals(960, smallest[1])

        assertNull(GeometryMath.chooseAnalysisSize(emptyList()))
    }

    @Test
    fun chooseNativeAspect_adaptsToNon4x3SensorsAndFallsBackCleanly() {
        // 4:3 active sensor array (e.g., realme GT7 / motorola edge S30 main)
        val a43 = GeometryMath.chooseNativeAspect(4000, 3000, 1920, 1080)
        assertEquals(4000, a43[0])
        assertEquals(3000, a43[1])

        // 16:9 sensor / tablet camera should NOT be forced into 4:3
        val a169 = GeometryMath.chooseNativeAspect(3840, 2160, 3840, 2160)
        assertEquals(3840, a169[0])
        assertEquals(2160, a169[1])

        // Missing active array falls back to chosen JPEG aspect, then 4:3 default
        val fromJpeg = GeometryMath.chooseNativeAspect(0, 0, 3000, 2000)
        assertEquals(3000, fromJpeg[0])
        assertEquals(2000, fromJpeg[1])
        val fallback = GeometryMath.chooseNativeAspect(0, 0, 0, 0)
        assertEquals(4, fallback[0])
        assertEquals(3, fallback[1])
    }

    @Test
    fun chooseRepeatingAfMode_respectsDeviceSupportedModes() {
        // Constants match CaptureRequest.CONTROL_AF_MODE_*: OFF=0, AUTO=1, CONTINUOUS_PICTURE=4
        assertEquals(4, GeometryMath.chooseRepeatingAfMode(intArrayOf(0, 1, 4)))
        assertEquals(1, GeometryMath.chooseRepeatingAfMode(intArrayOf(0, 1)))
        assertNull(GeometryMath.chooseRepeatingAfMode(intArrayOf(0)))
        assertNull(GeometryMath.chooseRepeatingAfMode(null))

        assertTrue(GeometryMath.supportsAutoAfTrigger(intArrayOf(0, 1, 4)))
        assertFalse(GeometryMath.supportsAutoAfTrigger(intArrayOf(0, 4)))
        assertFalse(GeometryMath.supportsAutoAfTrigger(intArrayOf(0)))
    }

    @Test
    fun yuv420ToArgb_handlesRowStrideAndSemiPlanarUvPadding() {
        // 2x2 uniform neutral mid-gray Y=128, U=128, V=128 with padded rowStride=4 and uvPixelStride=2
        val y = byteArrayOf(
            128.toByte(), 128.toByte(), 0, 0,
            128.toByte(), 128.toByte(), 0, 0,
        )
        val u = byteArrayOf(128.toByte(), 0)
        val v = byteArrayOf(128.toByte(), 0)
        val argb = YuvToRgb.toArgbPixels(
            YuvToJpeg.YuvFrame(width = 2, height = 2, y = y, u = u, v = v, yRowStride = 4, uvRowStride = 2, uvPixelStride = 2)
        )
        assertEquals(4, argb.size)
        for (px in argb) {
            val a = (px ushr 24) and 0xFF
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            assertEquals(255, a)
            assertTrue(kotlin.math.abs(r - 128) <= 2)
            assertTrue(kotlin.math.abs(g - 128) <= 2)
            assertTrue(kotlin.math.abs(b - 128) <= 2)
        }
    }
}
