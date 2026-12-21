package com.dafeiyu.photodirector.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameTimingMapperTest {

    private val clock = CameraClockIds.ANDROID_ELAPSED_REALTIME

    @Test
    fun exactCaptureResultMapsExposureFieldsWithoutChangingImageTime() {
        val timing = FrameTimingMapper.map(
            FrameTimingMapper.TimingInput(
                imageTimeNs = 1_000_000_000L,
                clockId = clock,
                captureResult = FrameTimingMapper.CaptureResultSnapshot(
                    sensorTimestampNs = 1_000_000_000L,
                    exposureDurationNs = 8_333_333L,
                    rollingShutterSkewNs = 1_100_000L,
                    iso = 320,
                    aeState = "CONVERGED",
                    afState = "PASSIVE_FOCUSED",
                    awbState = "CONVERGED",
                ),
            )
        )

        assertEquals(1_000_000_000L, timing.sensorExposureStartNs)
        assertEquals(1_000_000_000L, timing.imageTimeNs)
        assertEquals(clock, timing.clockId)
        assertEquals(8_333_333L, timing.exposureDurationNs)
        assertEquals(1_100_000L, timing.rollingShutterSkewNs)
        assertEquals(320, timing.iso)
        assertEquals("CONVERGED", timing.aeState)
        assertEquals("PASSIVE_FOCUSED", timing.afState)
    }

    @Test
    fun mismatchedCaptureResultIsNotUsedForExposureFields() {
        val timing = FrameTimingMapper.map(
            FrameTimingMapper.TimingInput(
                imageTimeNs = 1_000_000_000L,
                clockId = clock,
                captureResult = FrameTimingMapper.CaptureResultSnapshot(
                    sensorTimestampNs = 999_999_000L,
                    exposureDurationNs = 8_333_333L,
                    iso = 320,
                ),
            )
        )

        assertNull(timing.sensorExposureStartNs)
        assertNull(timing.exposureDurationNs)
        assertNull(timing.rollingShutterSkewNs)
        assertNull(timing.iso)
        assertEquals(1_000_000_000L, timing.imageTimeNs)
    }

    @Test
    fun imageOnlyTimingNeverInventsSensorExposureStart() {
        val timing = FrameTimingMapper.map(
            FrameTimingMapper.TimingInput(
                imageTimeNs = 42L,
                clockId = CameraClockIds.CAMERA_UNKNOWN,
            )
        )

        assertNull(timing.sensorExposureStartNs)
        assertEquals(42L, timing.imageTimeNs)
        assertEquals(CameraClockIds.CAMERA_UNKNOWN, timing.clockId)
    }

    @Test
    fun compareReturnsSignedDeltaOnlyWithinSameClock() {
        val a = FrameTimingMapper.ClockPoint(1_000L, clock)
        val b = FrameTimingMapper.ClockPoint(900L, clock)
        val same = FrameTimingMapper.compare(a, b)
        assertTrue(same.comparable)
        assertEquals(-100L, same.deltaNs)
        assertEquals("OK", same.reason)

        val cross = FrameTimingMapper.compare(
            a,
            FrameTimingMapper.ClockPoint(900L, CameraClockIds.CAMERA_UNKNOWN),
        )
        assertFalse(cross.comparable)
        assertNull(cross.deltaNs)
        assertEquals("CLOCK_DOMAIN_MISMATCH", cross.reason)
    }

    @Test
    fun compareMissingTimeIsExplicitlyNotComparable() {
        val missing = FrameTimingMapper.compare(null, null)
        assertFalse(missing.comparable)
        assertNull(missing.deltaNs)
        assertEquals("MISSING_TIME", missing.reason)
    }

    @Test
    fun captureTimingBufferMatchesExactTimestampAndEvictsOldEntries() {
        val buffer = CaptureTimingBuffer(capacity = 2)
        buffer.record(FrameTimingMapper.CaptureResultSnapshot(sensorTimestampNs = 1L, iso = 100))
        buffer.record(FrameTimingMapper.CaptureResultSnapshot(sensorTimestampNs = 2L, iso = 200))
        buffer.record(FrameTimingMapper.CaptureResultSnapshot(sensorTimestampNs = 3L, iso = 300))

        assertEquals(2, buffer.size())
        assertNull(buffer.findExact(1L))
        assertEquals(200, buffer.findExact(2L)?.iso)
        assertEquals(300, buffer.findExact(3L)?.iso)
        assertNull(buffer.findExact(4L))
    }

    @Test
    fun captureTimingBufferReplacesDuplicateTimestamp() {
        val buffer = CaptureTimingBuffer(capacity = 4)
        buffer.record(FrameTimingMapper.CaptureResultSnapshot(sensorTimestampNs = 1L, iso = 100))
        buffer.record(FrameTimingMapper.CaptureResultSnapshot(sensorTimestampNs = 1L, iso = 400))

        assertEquals(1, buffer.size())
        assertEquals(400, buffer.findExact(1L)?.iso)
    }

    @Test
    fun associationDeltaIsSignedButUncertaintyStaysNonNegative() {
        val association = FrameAssociation(
            method = "NEAREST",
            deltaNs = -40_000_000L,
            uncertaintyNs = 5_000_000L,
            valid = false,
            reasonCode = "TEST",
        )
        assertEquals(-40_000_000L, association.deltaNs)
        assertThrows(IllegalArgumentException::class.java) {
            FrameAssociation(
                method = "NEAREST",
                uncertaintyNs = -1L,
                valid = false,
            )
        }
    }
}
