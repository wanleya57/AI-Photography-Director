package com.dafeiyu.photodirector.capture

import com.dafeiyu.photodirector.guidance.Framing2DGuidanceEngine
import com.dafeiyu.photodirector.guidance.FramingTargetSpec
import com.dafeiyu.photodirector.guidance.GuidanceCue
import com.dafeiyu.photodirector.guidance.NormalizedBox
import com.dafeiyu.photodirector.guidance.SubjectCountStatus
import com.dafeiyu.photodirector.vision.PoseCanonicalMapper
import com.dafeiyu.photodirector.vision.SourceLandmark
import com.dafeiyu.photodirector.vision.SourcePose2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YuvToRgbTest {

    private fun makeLumaTaggedFrame(w: Int, h: Int, yPad: Int = 0): YuvToJpeg.YuvFrame {
        val yStride = w + yPad
        val y = ByteArray(yStride * h)
        for (r in 0 until h) {
            for (c in 0 until w) {
                y[r * yStride + c] = ((r * 16 + c) and 0xFF).toByte()
            }
        }
        val uvW = w / 2
        val uvH = h / 2
        val u = ByteArray(uvW * uvH) { 128.toByte() }
        val v = ByteArray(uvW * uvH) { 128.toByte() }
        return YuvToJpeg.YuvFrame(w, h, y, u, v, yStride, uvW, 1)
    }

    private fun luma(argb: Int): Int = argb and 0xFF

    @Test
    fun toRotatedArgbPixels_rotatesAllFourAnglesClockwiseWithStridePadding() {
        val frame = makeLumaTaggedFrame(w = 4, h = 2, yPad = 3)
        // Raw row 0: [0, 1, 2, 3], row 1: [16, 17, 18, 19]

        val r0 = YuvToRgb.toRotatedArgbPixels(frame, 0)
        assertEquals(4, r0.width)
        assertEquals(2, r0.height)
        assertEquals(listOf(0, 1, 2, 3, 16, 17, 18, 19), r0.pixels.map(::luma))

        // 90 deg CW: width=2, height=4 -> rows are [16,0], [17,1], [18,2], [19,3]
        val r90 = YuvToRgb.toRotatedArgbPixels(frame, 90, r0.pixels)
        assertEquals(2, r90.width)
        assertEquals(4, r90.height)
        assertEquals(listOf(16, 0, 17, 1, 18, 2, 19, 3), r90.pixels.map(::luma))

        // 180 deg CW: width=4, height=2 -> rows are [19,18,17,16], [3,2,1,0]
        val r180 = YuvToRgb.toRotatedArgbPixels(frame, 180)
        assertEquals(4, r180.width)
        assertEquals(2, r180.height)
        assertEquals(listOf(19, 18, 17, 16, 3, 2, 1, 0), r180.pixels.map(::luma))

        // 270 deg CW: width=2, height=4 -> rows are [3,19], [2,18], [1,17], [0,16]
        val r270 = YuvToRgb.toRotatedArgbPixels(frame, 270)
        assertEquals(2, r270.width)
        assertEquals(4, r270.height)
        assertEquals(listOf(3, 19, 2, 18, 1, 17, 0, 16), r270.pixels.map(::luma))
    }

    @Test
    fun toRotatedArgbPixels_handlesBt601RedAndBlueWithSemiPlanarUvStride() {
        // 2x2 NV12-style semi-planar (pixelStride = 2, trimmed last byte)
        val yRed = ByteArray(4) { 76.toByte() }
        val uRed = byteArrayOf(85.toByte()) // U = 85, V = 255 -> vivid red
        val vRed = byteArrayOf(255.toByte())
        val red = YuvToRgb.toRotatedArgbPixels(
            YuvToJpeg.YuvFrame(2, 2, yRed, uRed, vRed, 2, 2, 2),
            rotationDegreesCw = 90,
        )
        val px = red.pixels[0]
        val r = (px ushr 16) and 0xFF
        val g = (px ushr 8) and 0xFF
        val b = px and 0xFF
        assertTrue("expected red channel >= 240, got r=$r g=$g b=$b", r >= 240 && g <= 15 && b <= 15)
    }

    @Test
    fun unrotateNormalizedPoint_isExactInverseOfPoseCanonicalMapperAcrossAllAngles() {
        val samplePoints = listOf(0.18 to 0.27, 0.35 to 0.40, 0.65 to 0.41, 0.50 to 0.72, 0.82 to 0.14)
        for (deg in listOf(0, 90, 180, 270)) {
            val geom = FrameGeometry(
                imageId = "img-$deg",
                width = 640,
                height = 480,
                orientationDegrees = deg,
                displayRotationConstant = 0,
                sensorOrientation = deg,
                mirrored = false,
                mirrorSource = "NONE",
                cropRect = CropRectPx(0, 0, 640, 480),
                mappingToCanonical = CanonicalMapping.identityHomography(mappingRevision = 1L),
                canonicalWidth = if (deg % 180 == 90) 480 else 640,
                canonicalHeight = if (deg % 180 == 90) 640 else 480,
                canonicalSource = "STILL_JPEG_4_3",
            )
            for ((uUp, vUp) in samplePoints) {
                val (uSrc, vSrc) = YuvToRgb.unrotateNormalizedPoint(uUp, vUp, deg)
                val mapped = PoseCanonicalMapper.mapPoint(uSrc, vSrc, geom)
                assertNotNull("deg=$deg point=($uUp,$vUp) mapped null", mapped)
                assertEquals("deg=$deg u mismatch", uUp, mapped!!.first, 1e-9)
                assertEquals("deg=$deg v mismatch", vUp, mapped.second, 1e-9)
            }
        }
    }

    @Test
    fun uprightPortraitPose_flowsThroughUnrotateCanonicalMapperAndGuidanceWithoutRotationArtifacts() {
        // Simulate rear camera in portrait (orientationDegrees = 90) with upright human facing camera.
        val deg = 90
        val geom = FrameGeometry(
            imageId = "img-portrait",
            width = 640,
            height = 480,
            orientationDegrees = deg,
            displayRotationConstant = 0,
            sensorOrientation = 90,
            mirrored = false,
            mirrorSource = "NONE",
            cropRect = CropRectPx(0, 0, 640, 480),
            mappingToCanonical = CanonicalMapping.identityHomography(mappingRevision = 1L),
            canonicalWidth = 480,
            canonicalHeight = 640,
            canonicalSource = "STILL_JPEG_4_3",
        )
        fun mkLm(idx: Int, uUp: Double, vUp: Double): SourceLandmark {
            val (uSrc, vSrc) = YuvToRgb.unrotateNormalizedPoint(uUp, vUp, deg)
            return SourceLandmark(idx, uSrc, vSrc, visibility = 0.95, presence = 0.95, valid = true)
        }
        // Standing on image-left (cx = 0.25) -> facing rear camera -> should move toward subject's own LEFT.
        val sourceLeft = SourcePose2D(
            imageId = "img-portrait",
            subjectStatus = SubjectCountStatus.SINGLE_CONFIRMED,
            landmarks = listOf(
                mkLm(0, 0.25, 0.22),
                mkLm(11, 0.37, 0.38), // left shoulder (viewer's right)
                mkLm(12, 0.13, 0.38), // right shoulder (viewer's left)
                mkLm(23, 0.34, 0.70), // left hip
                mkLm(24, 0.16, 0.70), // right hip
            ),
        )
        val frame = AnalysisFrame(
            frameId = "f-1",
            cameraId = "0",
            cameraSessionEpochId = "cam-0-epoch-1",
            timestampNs = 1_000_000_000L,
            clockId = CameraClockIds.ANDROID_ELAPSED_REALTIME,
            geometry = geom,
        )
        val obs = PoseCanonicalMapper.toBodyObservation(
            frame = frame,
            sessionId = "sess-1",
            roundId = "round_1",
            source = sourceLeft,
            poseTemplateId = "half_body_front_relaxed",
        )
        val target = FramingTargetSpec(
            sessionId = "sess-1",
            targetRevision = 1L,
            targetBox = NormalizedBox(0.35, 0.25, 0.65, 0.65),
            poseTemplateId = "half_body_front_relaxed",
            poseTemplateVersion = "v1",
            standingZoneConfirmed = true,
            roundId = "round_1",
        )
        val engine = Framing2DGuidanceEngine()
        val dec = engine.update(
            target = target,
            obs = obs,
            nowNs = 1_080_000_000L,
            nowClockId = CameraClockIds.ANDROID_ELAPSED_REALTIME,
        )
        assertEquals(GuidanceCue.MOVE_LEFT_A_BIT, dec.cue)
        assertEquals(0.25, dec.shoulderCenterX!!, 1e-9)
        assertEquals(0.25, dec.rawHorizontalErrorNorm!!, 1e-9)
    }
}
