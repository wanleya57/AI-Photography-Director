package com.dafeiyu.photodirector.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FaceEyeEvidenceEvaluatorTest {

    @Test
    fun classifiesClearOpenAndClearClosedEyesOnFrontalFace() {
        val open = FaceEyeEvidenceEvaluator.evaluate(
            faceWidthRatio = 0.14,
            profileOffsetRatio = 0.04,
            occluded = false,
            eyeBlinkLeft = 0.08,
            eyeBlinkRight = 0.11,
        )
        assertEquals(EyeState.OPEN, open.eyeState)
        assertEquals(null, open.reason)

        val closed = FaceEyeEvidenceEvaluator.evaluate(
            faceWidthRatio = 0.14,
            profileOffsetRatio = -0.05,
            occluded = false,
            eyeBlinkLeft = 0.78,
            eyeBlinkRight = 0.82,
        )
        assertEquals(EyeState.CLOSED, closed.eyeState)
        assertEquals(null, closed.reason)
    }

    @Test
    fun failsClosedToHonestUnknownReasonsForSmallProfileOccludedNoFaceAndAmbiguousBlink() {
        assertEquals(
            FaceEvidence(EyeState.UNKNOWN, reason = "NO_FACE"),
            FaceEyeEvidenceEvaluator.evaluate(null, null, false, 0.1, 0.1),
        )
        assertEquals(
            "FACE_TOO_SMALL",
            FaceEyeEvidenceEvaluator.evaluate(0.04, 0.0, false, 0.05, 0.05).reason,
        )
        assertEquals(
            "PROFILE_FACE",
            FaceEyeEvidenceEvaluator.evaluate(0.15, 0.32, false, 0.05, 0.05).reason,
        )
        assertEquals(
            "OCCLUDED",
            FaceEyeEvidenceEvaluator.evaluate(0.15, 0.0, true, 0.05, 0.05).reason,
        )
        // Ambiguous squint / deadband score must NOT guess OPEN or CLOSED
        val ambiguous = FaceEyeEvidenceEvaluator.evaluate(0.15, 0.02, false, 0.45, 0.48)
        assertEquals(EyeState.UNKNOWN, ambiguous.eyeState)
        assertEquals("LOW_CONFIDENCE", ambiguous.reason)
    }

    @Test
    fun extractsFaceWidthAndProfileOffsetFromMediaPipe468Landmarks() {
        val landmarks = MutableList(468) { 0.50 to 0.30 }
        // Left/right cheek outer boundaries (234, 454) -> faceWidthRatio = 0.16, midpoint = 0.50
        landmarks[234] = 0.42 to 0.30
        landmarks[454] = 0.58 to 0.30
        // Nose tip (1) centered -> frontal
        landmarks[1] = 0.50 to 0.31

        val frontalOpen = FaceEyeEvidenceEvaluator.fromLandmarksAndBlendshapes(
            landmarks = landmarks,
            blendshapes = mapOf("eyeBlinkLeft" to 0.09, "eyeBlinkRight" to 0.12),
        )
        assertEquals(EyeState.OPEN, frontalOpen.eyeState)
        assertEquals(0.16, frontalOpen.faceWidthRatio!!, 1e-6)

        // Nose shifted sharply toward one cheek -> profile face -> UNKNOWN:PROFILE_FACE
        landmarks[1] = 0.56 to 0.31
        val profile = FaceEyeEvidenceEvaluator.fromLandmarksAndBlendshapes(
            landmarks = landmarks,
            blendshapes = mapOf("eyeBlinkLeft" to 0.05, "eyeBlinkRight" to 0.05),
        )
        assertEquals(EyeState.UNKNOWN, profile.eyeState)
        assertEquals("PROFILE_FACE", profile.reason)
    }

    @Test
    fun registeredModelBackendFailsClosedWhenMissingOrHashMismatchAndRunsWhenVerified() {
        val missingFile = File("nonexistent_face_landmarker_12345.task")
        val missingBackend = RegisteredModelFaceEyeBackend(
            modelFile = missingFile,
            expectedSha256 = "0".repeat(64),
        )
        assertEquals(RegisteredModelFaceEyeBackend.AssetState.MISSING, missingBackend.assetState)
        assertEquals(EyeState.UNKNOWN, missingBackend.detect(File("shot.jpg")).eyeState)

        val tmp = File.createTempFile("face_model_test", ".task")
        try {
            tmp.writeBytes(byteArrayOf(1, 2, 3, 4))
            val mismatch = RegisteredModelFaceEyeBackend(
                modelFile = tmp,
                expectedSha256 = "0".repeat(64),
                runtimeDetector = { _, _ -> FaceEvidence(EyeState.OPEN, null) },
            )
            assertEquals(RegisteredModelFaceEyeBackend.AssetState.HASH_MISMATCH, mismatch.assetState)
            assertEquals("LOW_CONFIDENCE", mismatch.detect(File("shot.jpg")).reason)

            val actualHash = RegisteredModelPoseBackend.sha256Hex(tmp)
            val ready = RegisteredModelFaceEyeBackend(
                modelFile = tmp,
                expectedSha256 = actualHash,
                runtimeDetector = { _, _ -> FaceEvidence(EyeState.OPEN, null) },
            )
            assertEquals(RegisteredModelFaceEyeBackend.AssetState.READY, ready.assetState)
            assertTrue(ready.statusDescription().startsWith("READY"))
            assertEquals(EyeState.OPEN, ready.detect(File("shot.jpg")).eyeState)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun scaledCropFaceWidthPreservesFullFrameRatioAndRejectsTrulyTinyFaces() {
        val landmarks = MutableList(468) { 0.50 to 0.50 }
        // Inside a 0.40-wide crop, face spans 0.22 of the crop -> 0.22 * 0.40 = 0.088 of full frame (>= 0.06 -> OPEN)
        landmarks[234] = 0.39 to 0.50
        landmarks[454] = 0.61 to 0.50
        landmarks[1] = 0.50 to 0.51
        val halfBody = FaceEyeEvidenceEvaluator.fromLandmarksAndBlendshapes(
            landmarks = landmarks,
            blendshapes = mapOf("eyeBlinkLeft" to 0.08, "eyeBlinkRight" to 0.10),
            cropWidthNorm = 0.40,
        )
        assertEquals(EyeState.OPEN, halfBody.eyeState)
        assertEquals(0.088, halfBody.faceWidthRatio!!, 1e-6)

        // Inside a 0.20-wide crop, face spans 0.20 of crop -> 0.04 of full frame (< 0.06 -> FACE_TOO_SMALL)
        landmarks[234] = 0.40 to 0.50
        landmarks[454] = 0.60 to 0.50
        val tooFar = FaceEyeEvidenceEvaluator.fromLandmarksAndBlendshapes(
            landmarks = landmarks,
            blendshapes = mapOf("eyeBlinkLeft" to 0.05, "eyeBlinkRight" to 0.05),
            cropWidthNorm = 0.20,
        )
        assertEquals(EyeState.UNKNOWN, tooFar.eyeState)
        assertEquals("FACE_TOO_SMALL", tooFar.reason)
    }

    @Test
    fun uprightNormRoiMapsAccuratelyBackToRawSensorPixelsForRotate90Exif() {
        // Raw sensor JPEG is 4000x3000 landscape; EXIF 6 (90 deg CW) makes upright 3000x4000 portrait.
        // Upright top-left (u=[0.0, 0.5], v=[0.0, 0.25]) corresponds to raw:
        //   rawX = v * 4000 = [0, 1000]
        //   rawY = (1 - u) * 3000 = [1500, 3000]
        val roi = UprightCropRect(left = 0.0, top = 0.0, right = 0.5, bottom = 0.25)
        val raw = FaceEyeEvidenceEvaluator.uprightNormRectToRawPixels(
            roi = roi,
            rawWidth = 4000,
            rawHeight = 3000,
            rotationDegreesCw = 90,
        )
        assertEquals(0, raw.left)
        assertEquals(1500, raw.top)
        assertEquals(1000, raw.right)
        assertEquals(3000, raw.bottom)
    }

    @Test
    fun buildsHeadRoiDirectlyAboveDetectedShoulders() {
        val roi = FaceEyeEvidenceEvaluator.buildHeadRoiFromShoulders(
            leftShoulderX = 0.55,
            leftShoulderY = 0.37,
            rightShoulderX = 0.29,
            rightShoulderY = 0.38,
            uprightAspectWOverH = 0.75,
        )
        // Center X around 0.42, vertically above shoulder line (0.375) covering head (~0.10..0.44)
        assertTrue("left=${roi.left}", roi.left < 0.30)
        assertTrue("right=${roi.right}", roi.right > 0.54)
        assertTrue("top=${roi.top}", roi.top < 0.22)
        assertTrue("bottom=${roi.bottom}", roi.bottom >= 0.375)
        assertTrue(roi.width in 0.30..0.75)
    }
}
