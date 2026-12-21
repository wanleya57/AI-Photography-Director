package com.dafeiyu.photodirector.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageGeometryMapperTest {

    private fun request(
        imageId: String = "ana-cam-0-epoch-1-7",
        width: Int = 640,
        height: Int = 480,
        stillWidth: Int = 3840,
        stillHeight: Int = 2880,
        sensorOrientation: Int = 90,
        displayRotation: Int = 0,
        canonicalWidth: Int = 2880,
        canonicalHeight: Int = 3840,
        mirrored: Boolean = false,
        calibration: CalibrationProfile? = CalibrationProfiles.T05_GT7,
    ) = ImageGeometryMapper.Request(
        imageId = imageId,
        width = width,
        height = height,
        stillWidth = stillWidth,
        stillHeight = stillHeight,
        sensorOrientation = sensorOrientation,
        displayRotationConstant = displayRotation,
        frontFacing = false,
        mirrored = mirrored,
        mirrorSource = if (mirrored) "TEST" else "NONE",
        mappingRevision = 3L,
        canonicalWidth = canonicalWidth,
        canonicalHeight = canonicalHeight,
        canonicalSource = "STILL_JPEG_4_3",
        calibration = calibration,
    )

    @Test
    fun portraitOrientationKeepsFull4x3CropAndMarksGeometryOnly() {
        val geom = ImageGeometryMapper.map(request())

        assertEquals(90, geom.orientationDegrees)
        assertEquals(0, geom.cropRect!!.left)
        assertEquals(0, geom.cropRect!!.top)
        assertEquals(640, geom.cropRect!!.right)
        assertEquals(480, geom.cropRect!!.bottom)
        assertEquals(2880, geom.canonicalWidth)
        assertEquals(3840, geom.canonicalHeight)
        assertEquals("YUV_420_888", geom.pixelFormat)
        assertEquals(CalibrationProfiles.T05_GT7.epochId, geom.calibrationEpochId)
        assertEquals("GEOMETRY_ONLY", geom.mappingEvidence)
        assertNull(geom.intrinsics)
        assertNull(geom.distortionModel)
        assertTrue(geom.mappingToCanonical.valid)
        assertEquals(CanonicalMappingKind.HOMOGRAPHY, geom.mappingToCanonical.kind)
    }

    @Test
    fun verifiedAnalysisCalibrationScalesStillKToAnalysisAndCrop() {
        val verified = CalibrationProfiles.T05_GT7.copy(analysisVerified = true)
        val geom = ImageGeometryMapper.map(request(calibration = verified))
        val k = geom.intrinsics
        assertNotNull(k)
        assertEquals(436.71875, k!!.fx, 1e-9)
        assertEquals(436.71875, k.fy, 1e-9)
        assertEquals(320.0, k.cx, 1e-9)
        assertEquals(240.0, k.cy, 1e-9)
        assertEquals(640, k.refWidth)
        assertEquals(480, k.refHeight)
        assertEquals("CALIBRATED", geom.mappingEvidence)
        assertEquals("OPENCV_RADIAL_TANGENTIAL", geom.distortionModel)
        assertEquals(5, geom.distortionCoeffs.size)

        // 竖屏 90° 仍是整幅 crop，不移动主点。
        assertEquals(320.0, k.cx, 1e-9)
        assertEquals(240.0, k.cy, 1e-9)
    }

    @Test
    fun landscapeRawToPortraitCanonicalCropsWidthAndMovesPrincipalPoint() {
        val verified = CalibrationProfiles.T05_GT7.copy(analysisVerified = true)
        val geom = ImageGeometryMapper.map(
            request(
                sensorOrientation = 0,
                displayRotation = 0,
                calibration = verified,
            )
        )

        assertEquals(0, geom.orientationDegrees)
        assertEquals(140, geom.cropRect!!.left)
        assertEquals(0, geom.cropRect!!.top)
        assertEquals(500, geom.cropRect!!.right)
        assertEquals(480, geom.cropRect!!.bottom)
        val k = geom.intrinsics!!
        assertEquals(320.0 - 140.0, k.cx, 1e-9)
        assertEquals(240.0, k.cy, 1e-9)
    }

    @Test
    fun reverseOrientationsKeepFullCropForMatchingCanonicalAspect() {
        val reversePortrait = ImageGeometryMapper.map(
            request(sensorOrientation = 90, displayRotation = 2)
        )
        assertEquals(270, reversePortrait.orientationDegrees)
        assertEquals(0, reversePortrait.cropRect!!.left)
        assertEquals(0, reversePortrait.cropRect!!.top)
        assertEquals(640, reversePortrait.cropRect!!.right)
        assertEquals(480, reversePortrait.cropRect!!.bottom)

        val reverseLandscape = ImageGeometryMapper.map(
            request(
                sensorOrientation = 90,
                displayRotation = 3,
                canonicalWidth = 3840,
                canonicalHeight = 2880,
            )
        )
        assertEquals(180, reverseLandscape.orientationDegrees)
        assertEquals(0, reverseLandscape.cropRect!!.left)
        assertEquals(0, reverseLandscape.cropRect!!.top)
        assertEquals(640, reverseLandscape.cropRect!!.right)
        assertEquals(480, reverseLandscape.cropRect!!.bottom)
    }

    @Test
    fun mirroredGeometryReversesValidPolygon() {
        val geom = ImageGeometryMapper.map(request(mirrored = true))
        assertTrue(geom.mirrored)
        assertEquals("TEST", geom.mirrorSource)
        assertEquals(0.0 to 1.0, geom.validPolygon!!.first())
        assertEquals(0.0 to 0.0, geom.validPolygon!!.last())
        assertEquals(geom.validPolygon, geom.mappingToCanonical.validPolygon)
    }

    @Test
    fun rotatedSquareCropMapsBackToRawBoxFor90And270() {
        val square90 = ImageGeometryMapper.map(
            request(
                sensorOrientation = 90,
                displayRotation = 0,
                canonicalWidth = 2880,
                canonicalHeight = 2880,
            )
        )
        assertEquals(90, square90.orientationDegrees)
        assertEquals(80, square90.cropRect!!.left)
        assertEquals(0, square90.cropRect!!.top)
        assertEquals(560, square90.cropRect!!.right)
        assertEquals(480, square90.cropRect!!.bottom)

        val square270 = ImageGeometryMapper.map(
            request(
                sensorOrientation = 90,
                displayRotation = 2,
                canonicalWidth = 2880,
                canonicalHeight = 2880,
            )
        )
        assertEquals(270, square270.orientationDegrees)
        assertEquals(80, square270.cropRect!!.left)
        assertEquals(0, square270.cropRect!!.top)
        assertEquals(560, square270.cropRect!!.right)
        assertEquals(480, square270.cropRect!!.bottom)
    }

    @Test
    fun calibrationWithDifferentAspectDoesNotBlindlyScaleK() {
        val verified = CalibrationProfiles.T05_GT7.copy(analysisVerified = true)
        val geom = ImageGeometryMapper.map(
            request(
                width = 640,
                height = 360,
                calibration = verified,
                canonicalWidth = 3840,
                canonicalHeight = 2160,
            )
        )
        assertNull(geom.intrinsics)
        assertEquals("GEOMETRY_ONLY", geom.mappingEvidence)
    }

    @Test
    fun profileLookupOnlyMatchesKnownDeviceLensAndOrientation() {
        assertEquals(
            CalibrationProfiles.T05_GT7,
            CalibrationProfiles.forDevice("realme RMX6688", "0", 90),
        )
        assertNull(CalibrationProfiles.forDevice("RMX3823", "0", 90))
        assertNull(CalibrationProfiles.forDevice("realme RMX6688", "1", 90))
        assertNull(CalibrationProfiles.forDevice("realme RMX6688", "0", 0))
    }

    @Test
    fun analysisIntrinsicsRemainNullUntilAnalysisIsVerified() {
        val profile = CalibrationProfiles.T05_GT7
        assertTrue(profile.stillVerified)
        assertFalse(profile.analysisVerified)
        assertNull(profile.analysisIntrinsics(640, 480))
        assertNull(profile.analysisDistortion())
        assertNotNull(profile.intrinsics.scaledTo(640, 480))
    }
}
