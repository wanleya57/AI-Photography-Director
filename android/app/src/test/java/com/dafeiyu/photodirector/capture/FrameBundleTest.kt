package com.dafeiyu.photodirector.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameBundleTest {

    private fun frame(
        frameId: String = "f-cam-0-epoch-1-42",
        timestampNs: Long = 183456789012345L,
    ): AnalysisFrame = AnalysisFrame(
        frameId = frameId,
        cameraId = "0",
        cameraSessionEpochId = "cam-0-epoch-1",
        timestampNs = timestampNs,
        clockId = CameraClockIds.ANDROID_ELAPSED_REALTIME,
        geometry = FrameGeometry(
            imageId = "ana-cam-0-epoch-1-42",
            width = 640,
            height = 480,
            orientationDegrees = 90,
            displayRotationConstant = 0,
            sensorOrientation = 90,
            mirrored = false,
            mirrorSource = "NONE",
            cropRect = CropRectPx(80, 0, 560, 480),
            mappingToCanonical = CanonicalMapping.identityHomography(mappingRevision = 7L),
            canonicalWidth = 2880,
            canonicalHeight = 3840,
            canonicalSource = "STILL_JPEG_4_3",
            validPolygon = listOf(0.0 to 0.0, 1.0 to 0.0, 1.0 to 1.0, 0.0 to 1.0),
        ),
    )

    @Test
    fun fromCarriesIdentityTimingGeometryAndAssociations() {
        val bundle = FrameBundle.from(
            frame = frame(),
            deviceSessionId = "ds-test",
            calibrationEpochId = "cal-session-1",
            arSessionEpochId = null,
        )

        assertEquals("f-cam-0-epoch-1-42", bundle.frameId)
        assertEquals("cam-0-epoch-1", bundle.cameraSessionEpochId)
        assertEquals("ds-test", bundle.deviceSessionId)
        assertEquals("cal-session-1", bundle.calibrationEpochId)
        assertNull(bundle.arSessionEpochId)
        assertEquals(FrameCaptureModes.CAMERA2_ONLY, bundle.captureMode)
        assertEquals(ObservationPurposes.ANALYSIS, bundle.observationPurpose)
        assertEquals(183456789012345L, bundle.timing.imageTimeNs)
        assertEquals(CameraClockIds.ANDROID_ELAPSED_REALTIME, bundle.timing.clockId)
        assertEquals(640, bundle.geometry.width)
        assertEquals(480, bundle.geometry.height)
        assertTrue(bundle.associations.image.valid)
        assertEquals("SAME_CAPTURE", bundle.associations.image.method)
        assertFalse(bundle.associations.pose.valid)
        assertEquals("NO_AR_SESSION", bundle.associations.pose.reasonCode)
    }

    @Test
    fun logSummaryContainsNoLeaseOrImageBytes() {
        val summary = FrameBundle.from(
            frame = frame(),
            deviceSessionId = "ds-test",
            calibrationEpochId = "cal-session-1",
        ).logSummary()

        assertTrue(summary.contains("frame_id=f-cam-0-epoch-1-42"))
        assertTrue(summary.contains("calibration_epoch=cal-session-1"))
        assertTrue(summary.contains("geometry=640x480"))
        assertFalse(summary.contains("lease", ignoreCase = true))
        assertFalse(summary.contains("byte", ignoreCase = true))
    }

    @Test
    fun leaseIsNotAFieldOfTheSerializableFrameBundle() {
        val fields = FrameBundle::class.java.declaredFields.map { it.name.lowercase() }
        assertTrue(fields.none { it.contains("lease") })
        assertTrue(fields.none { it.contains("image") && it.contains("lease") })
        assertNotNull(FrameBundle::class.java.getDeclaredField("timing"))
    }

    @Test
    fun rejectsBlankIdentityAndRequestIds() {
        assertThrows(IllegalArgumentException::class.java) {
            FrameBundle.from(frame(), deviceSessionId = "", calibrationEpochId = "cal-1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            FrameBundle.from(frame(), deviceSessionId = "ds-1", calibrationEpochId = " ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            FrameBundle.from(
                frame(),
                deviceSessionId = "ds-1",
                calibrationEpochId = "cal-1",
                observationRequestId = "",
            )
        }
    }

    @Test
    fun negativeTimingValuesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            FrameTiming(imageTimeNs = -1L, clockId = CameraClockIds.ANDROID_ELAPSED_REALTIME)
        }
    }
}
