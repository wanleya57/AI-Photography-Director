package com.dafeiyu.photodirector.vision

import com.dafeiyu.photodirector.capture.CameraClockIds
import com.dafeiyu.photodirector.capture.YuvToJpeg
import com.dafeiyu.photodirector.capture.YuvToRgb
import com.dafeiyu.photodirector.guidance.BodyObservation2D
import com.dafeiyu.photodirector.guidance.CoordinateSpace
import com.dafeiyu.photodirector.guidance.Keypoint2D
import com.dafeiyu.photodirector.guidance.PoseAssessmentStatus
import com.dafeiyu.photodirector.guidance.SubjectCountStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ObservationExportRecorderTest {

    private fun sampleObs(
        frameId: String,
        tsNs: Long,
        withHips: Boolean = true,
        status: SubjectCountStatus = SubjectCountStatus.SINGLE_CONFIRMED,
        missingReason: String? = null,
    ): BodyObservation2D = BodyObservation2D(
        sessionId = "sess-1",
        cameraSessionEpochId = "cam-0-epoch-1",
        frameId = frameId,
        timestampNs = tsNs,
        clockId = CameraClockIds.ANDROID_ELAPSED_REALTIME,
        coordinateSpace = CoordinateSpace.P_CANONICAL_NORM,
        orientationVerified = true,
        imageHorizontallyMirrored = false,
        subjectStatus = status,
        leftShoulder = if (status == SubjectCountStatus.SINGLE_CONFIRMED) Keypoint2D(0.62, 0.35, 0.96, 0.98, true) else null,
        rightShoulder = if (status == SubjectCountStatus.SINGLE_CONFIRMED) Keypoint2D(0.38, 0.35, 0.95, 0.97, true) else null,
        leftHip = if (status == SubjectCountStatus.SINGLE_CONFIRMED && withHips) Keypoint2D(0.58, 0.68, 0.90, 0.92, true) else null,
        rightHip = if (status == SubjectCountStatus.SINGLE_CONFIRMED && withHips) Keypoint2D(0.42, 0.68, 0.89, 0.91, true) else null,
        missingReason = missingReason,
        roundId = "round_1",
        poseStatus = PoseAssessmentStatus.SATISFIED,
        geometryRevision = 1L,
    )

    @Test
    fun exportsSchemaCompliantJsonlWithHipAbsentReasonAndLatency() {
        val recorder = ObservationExportRecorder(maxEntries = 10)
        recorder.record(sampleObs("f-1", 1_000_000_000L, withHips = true), observationLatencyNs = 42_000_000L, lightingState = "NORMAL")
        recorder.record(sampleObs("f-2", 1_100_000_000L, withHips = false), observationLatencyNs = 55_000_000L, lightingState = "LOW")

        val lines = recorder.toJsonl().trim().lines()
        assertEquals(2, lines.size)

        // Required keys for scripts/check_observation_export.py
        assertTrue(lines[0].contains("\"frameId\":\"f-1\""))
        assertTrue(lines[0].contains("\"cameraSessionId\":\"cam-0-epoch-1\""))
        assertTrue(lines[0].contains("\"timestampNs\":1000000000"))
        assertTrue(lines[0].contains("\"clockId\":\"${CameraClockIds.ANDROID_ELAPSED_REALTIME}\""))
        assertTrue(lines[0].contains("\"coordinateSpace\":\"P_CANONICAL_NORM\""))
        assertTrue(lines[0].contains("\"orientationVerified\":true"))
        assertTrue(lines[0].contains("\"subjectStatus\":\"SINGLE_CONFIRMED\""))
        assertTrue(lines[0].contains("\"observationLatencyNs\":42000000"))
        assertTrue(lines[0].contains("\"lightingState\":\"NORMAL\""))

        // Hip absent frame must carry a non-empty missingReason for C acceptance check
        assertTrue(lines[1].contains("\"frameId\":\"f-2\""))
        assertTrue(lines[1].contains("\"missingReason\":\"hips_not_observed\""))
        assertTrue(lines[1].contains("\"lightingState\":\"LOW\""))
    }

    @Test
    fun ringBufferDropsOldestWhenCapacityExceeded() {
        val recorder = ObservationExportRecorder(maxEntries = 2)
        recorder.record(sampleObs("f-1", 100L), 10L, "NORMAL")
        recorder.record(sampleObs("f-2", 200L), 10L, "NORMAL")
        recorder.record(sampleObs("f-3", 300L), 10L, "NORMAL")

        assertEquals(2, recorder.size())
        val lines = recorder.toJsonl().trim().lines()
        assertTrue(lines[0].contains("\"frameId\":\"f-2\""))
        assertTrue(lines[1].contains("\"frameId\":\"f-3\""))
    }

    @Test
    fun yuvLumaEstimatorDistinguishesLowNormalAndBrightLighting() {
        fun solidYuv(lumaVal: Int): YuvToJpeg.YuvFrame {
            val y = ByteArray(16 * 16) { lumaVal.toByte() }
            val u = ByteArray(8 * 8) { 128.toByte() }
            val v = ByteArray(8 * 8) { 128.toByte() }
            return YuvToJpeg.YuvFrame(16, 16, y, u, v, 16, 8, 1)
        }
        assertEquals("LOW", YuvToRgb.classifyLightingState(YuvToRgb.estimateMeanLuma(solidYuv(30))))
        assertEquals("NORMAL", YuvToRgb.classifyLightingState(YuvToRgb.estimateMeanLuma(solidYuv(128))))
        assertEquals("BRIGHT", YuvToRgb.classifyLightingState(YuvToRgb.estimateMeanLuma(solidYuv(240))))
    }
}
