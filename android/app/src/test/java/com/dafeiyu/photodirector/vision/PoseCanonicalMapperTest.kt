package com.dafeiyu.photodirector.vision

import com.dafeiyu.photodirector.capture.AnalysisFrame
import com.dafeiyu.photodirector.capture.CameraClockIds
import com.dafeiyu.photodirector.capture.CanonicalMapping
import com.dafeiyu.photodirector.capture.CanonicalMappingKind
import com.dafeiyu.photodirector.capture.CropRectPx
import com.dafeiyu.photodirector.capture.FrameGeometry
import com.dafeiyu.photodirector.guidance.CoordinateSpace
import com.dafeiyu.photodirector.guidance.Keypoint2D
import com.dafeiyu.photodirector.guidance.PoseAssessmentStatus
import com.dafeiyu.photodirector.guidance.SubjectCountStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PoseCanonicalMapperTest {

    /** Mirrors contracts/local_frame_bundle.sample.json exactly. */
    private fun sampleGeometry(
        imageId: String = "img-7f3a-000042",
        orientationDeg: Int = 90,
        mirrored: Boolean = false,
        mapping: CanonicalMapping = CanonicalMapping.identityHomography(mappingRevision = 1L),
        crop: CropRectPx? = CropRectPx(240, 0, 1680, 1080),
        validPolygon: List<Pair<Double, Double>>? = listOf(0.0 to 0.0, 1.0 to 0.0, 1.0 to 1.0, 0.0 to 1.0),
    ) = FrameGeometry(
        imageId = imageId,
        width = 1920,
        height = 1080,
        orientationDegrees = orientationDeg,
        displayRotationConstant = 0,
        sensorOrientation = 90,
        mirrored = mirrored,
        cropRect = crop,
        mappingToCanonical = mapping,
        canonicalWidth = 2880,
        canonicalHeight = 3840,
        canonicalSource = "STILL_JPEG_4_3",
        validPolygon = validPolygon,
    )

    @Test
    fun camera2SampleMatchesPythonRemapPoseExactly() {
        // Matches algorithms/vision/tests/test_geometry_contract.py::test_camera2_sample_maps_both_shoulders_once
        val geom = sampleGeometry()
        val pose = SourcePose2D(
            imageId = geom.imageId,
            subjectStatus = SubjectCountStatus.SINGLE_CONFIRMED,
            landmarks = listOf(
                SourceLandmark(11, 0.60, 0.40, 0.95, 1.0, valid = true),
                SourceLandmark(12, 0.40, 0.40, 0.95, 1.0, valid = true),
            ),
        )
        val mapped = PoseCanonicalMapper.remapPose(pose, geom)
        val p11 = mapped.points[11]!!
        val p12 = mapped.points[12]!!
        assertTrue(p11.valid && p12.valid)
        assertEquals(0.6, p11.x, 1e-6)
        assertEquals(0.6333333333, p11.y, 1e-6)
        assertEquals(0.6, p12.x, 1e-6)
        assertEquals(0.3666666667, p12.y, 1e-6)
    }

    @Test
    fun mirroredFlagSwapsLeftRightAndReflectsPrePolygonCoordinates() {
        val geom = FrameGeometry(
            imageId = "img-1",
            width = 1000,
            height = 1000,
            orientationDegrees = 0,
            displayRotationConstant = 0,
            sensorOrientation = 0,
            mirrored = true,
            mappingToCanonical = CanonicalMapping.identityHomography(1L),
            validPolygon = listOf(0.1 to 0.0, 0.4 to 0.0, 0.4 to 1.0, 0.1 to 1.0),
        )
        // Inside pre-reflection polygon [0.1, 0.4] -> reflects to 0.8 and swaps 11 -> 12
        val pt = PoseCanonicalMapper.mapPoint(0.2, 0.5, geom)
        assertNotNull(pt)
        assertEquals(0.8, pt!!.first, 1e-9)
        assertEquals(0.5, pt.second, 1e-9)
        // Outside pre-reflection polygon -> returns null (never clamped)
        assertNull(PoseCanonicalMapper.mapPoint(0.8, 0.5, geom))

        val remapped = PoseCanonicalMapper.remapPose(
            SourcePose2D(
                imageId = "img-1",
                subjectStatus = SubjectCountStatus.SINGLE_CONFIRMED,
                landmarks = listOf(SourceLandmark(11, 0.3, 0.4, 0.99, 0.99, true)),
            ),
            geom,
        )
        assertNull(remapped.points[11])
        val swapped = remapped.points[12]!!
        assertTrue(swapped.valid)
        assertEquals(0.7, swapped.x, 1e-9)
        assertEquals(0.4, swapped.y, 1e-9)
    }

    @Test
    fun rejectsUnsupportedMappingsImageMismatchAndNeverClampsOutOfCrop() {
        val runtimeGeom = sampleGeometry(
            mapping = CanonicalMapping(CanonicalMappingKind.ARCORE_RUNTIME, 1L, valid = true),
        )
        assertThrows(GeometryUnavailableException::class.java) {
            PoseCanonicalMapper.mapPoint(0.5, 0.5, runtimeGeom)
        }

        val unavailGeom = sampleGeometry(mapping = CanonicalMapping.unavailable(1L))
        val frame = AnalysisFrame(
            frameId = "f1",
            cameraId = "0",
            cameraSessionEpochId = "cam-0-epoch-1",
            timestampNs = 100L,
            clockId = CameraClockIds.ANDROID_ELAPSED_REALTIME,
            geometry = unavailGeom,
        )
        val obs = PoseCanonicalMapper.toBodyObservation(
            frame, "sess", "r1",
            SourcePose2D(unavailGeom.imageId, SubjectCountStatus.SINGLE_CONFIRMED),
            HalfBodyPoseAssessor.FRONT_RELAXED.id,
        )
        assertEquals(CoordinateSpace.UNKNOWN, obs.coordinateSpace)
        assertFalse(obs.orientationVerified)
        assertEquals(SubjectCountStatus.UNKNOWN, obs.subjectStatus)

        // Mismatched imageId throws
        val validGeom = sampleGeometry()
        assertThrows(GeometryUnavailableException::class.java) {
            PoseCanonicalMapper.remapPose(SourcePose2D("other-img", SubjectCountStatus.SINGLE_CONFIRMED), validGeom)
        }

        // Source u=0.05 lies left of crop_rect left=240/1920=0.125 -> marked invalid, not clamped
        val outside = PoseCanonicalMapper.remapPose(
            SourcePose2D(
                validGeom.imageId,
                SubjectCountStatus.SINGLE_CONFIRMED,
                listOf(SourceLandmark(11, 0.05, 0.5, 0.9, 0.9, true)),
            ),
            validGeom,
        )
        assertFalse(outside.points[11]!!.valid)
    }

    @Test
    fun halfBodyPoseAssessorEvaluatesBothTemplatesAndMissingShoulders() {
        val levelL = Keypoint2D(0.60, 0.35, 0.95, 0.98, true)
        val levelR = Keypoint2D(0.40, 0.35, 0.95, 0.98, true)
        assertEquals(
            PoseAssessmentStatus.SATISFIED,
            HalfBodyPoseAssessor.assess(HalfBodyPoseAssessor.FRONT_RELAXED.id, levelL, levelR).status,
        )

        val raisedRight = Keypoint2D(0.40, 0.28, 0.95, 0.98, true)
        val tilted = HalfBodyPoseAssessor.assess(HalfBodyPoseAssessor.FRONT_RELAXED.id, levelL, raisedRight)
        assertEquals(PoseAssessmentStatus.NEEDS_ADJUSTMENT, tilted.status)
        assertEquals("把右肩放松一点", tilted.hint)

        val wideL = Keypoint2D(0.70, 0.35, 0.95, 0.98, true)
        val wideR = Keypoint2D(0.30, 0.35, 0.95, 0.98, true)
        val turn = HalfBodyPoseAssessor.assess(HalfBodyPoseAssessor.SLIGHT_TURN.id, wideL, wideR)
        assertEquals(PoseAssessmentStatus.NEEDS_ADJUSTMENT, turn.status)
        assertEquals("身体稍微侧一点", turn.hint)

        assertEquals(
            PoseAssessmentStatus.NOT_EVALUATED,
            HalfBodyPoseAssessor.assess(HalfBodyPoseAssessor.FRONT_RELAXED.id, null, levelR).status,
        )
    }

    @Test
    fun registeredModelBackendFailsClosedAndObserverAlwaysReleasesSlot() {
        val frame = AnalysisFrame(
            frameId = "f1",
            cameraId = "0",
            cameraSessionEpochId = "cam-0-epoch-1",
            timestampNs = 100L,
            clockId = CameraClockIds.ANDROID_ELAPSED_REALTIME,
            geometry = sampleGeometry(),
        )
        val missing = RegisteredModelPoseBackend(File("nonexistent_pose_model_12345.task"))
        assertEquals("pose_model_missing", missing.detect(frame).missingReason)

        val tmp = File.createTempFile("fake_model_", ".task")
        try {
            tmp.writeText("not-real-weights")
            val mismatch = RegisteredModelPoseBackend(tmp, expectedSha256 = "0".repeat(64))
            assertEquals("pose_model_hash_mismatch", mismatch.detect(frame).missingReason)

            val realHash = RegisteredModelPoseBackend.sha256Hex(tmp)
            val noRuntime = RegisteredModelPoseBackend(tmp, expectedSha256 = realHash, runtimeDetector = null)
            assertEquals("pose_runtime_not_bundled", noRuntime.detect(frame).missingReason)
        } finally {
            tmp.delete()
        }

        val throwingBackend = object : PoseLandmarkerBackend {
            override fun statusDescription() = "throwing"
            override fun detect(frame: AnalysisFrame): SourcePose2D = error("boom")
        }
        val observer = OnDevicePoseObserver(throwingBackend)
        val released = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val dummyLive = com.dafeiyu.photodirector.guidance.LiveGuidance(
            com.dafeiyu.photodirector.guidance.Framing2DConfig(),
            CameraClockIds.ANDROID_ELAPSED_REALTIME,
            object : com.dafeiyu.photodirector.guidance.GuidanceTimer {
                override fun nowNs() = 0L
                override fun postAt(deadlineNs: Long, task: Runnable) {}
                override fun remove(task: Runnable) {}
            },
        ) { _, _ -> }
        val round = dummyLive.start(
            com.dafeiyu.photodirector.guidance.FramingTargetSpec(
                "s", 1L, com.dafeiyu.photodirector.guidance.NormalizedBox(0.3, 0.15, 0.7, 0.85),
                HalfBodyPoseAssessor.FRONT_RELAXED.id, "v1", true,
            ),
            "cam-0-epoch-1",
        )
        try {
            observer.submit(frame, round, { released.set(true) }) { _, obs ->
                assertEquals(SubjectCountStatus.UNKNOWN, obs.subjectStatus)
                latch.countDown()
            }
            assertTrue(latch.await(2, TimeUnit.SECONDS))
            assertTrue(released.get())
        } finally {
            observer.close()
        }
    }
}
