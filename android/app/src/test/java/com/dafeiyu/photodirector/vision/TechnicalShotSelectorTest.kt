package com.dafeiyu.photodirector.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TechnicalShotSelectorTest {

    @Test
    fun ranksCompositionThenEyeStateThenSharpnessThenExposureClipping() {
        val shots = listOf(
            ShotEvidence(
                frameId = "s-bad-comp",
                compositionOk = false,
                face = FaceEvidence(EyeState.OPEN, reason = null),
                blurLaplacianVar = 900.0,
                clipHigh = 0.0,
                clipLow = 0.0,
            ),
            ShotEvidence(
                frameId = "s-closed",
                compositionOk = true,
                face = FaceEvidence(EyeState.CLOSED, reason = null),
                blurLaplacianVar = 900.0,
                clipHigh = 0.0,
                clipLow = 0.0,
            ),
            ShotEvidence(
                frameId = "s-unk-sharp",
                compositionOk = true,
                face = FaceEvidence(EyeState.UNKNOWN, reason = "LOW_CONFIDENCE"),
                blurLaplacianVar = 500.0,
                clipHigh = 0.02,
                clipLow = 0.01,
            ),
            ShotEvidence(
                frameId = "s-unk-blur",
                compositionOk = true,
                face = FaceEvidence(EyeState.UNKNOWN, reason = "LOW_CONFIDENCE"),
                blurLaplacianVar = 120.0,
                clipHigh = 0.01,
                clipLow = 0.01,
            ),
            ShotEvidence(
                frameId = "s-open-sharp",
                compositionOk = true,
                face = FaceEvidence(EyeState.OPEN, reason = null),
                blurLaplacianVar = 300.0,
                clipHigh = 0.05,
                clipLow = 0.01,
            ),
        )

        val ranked = TechnicalShotSelector.rankFrames(shots)
        assertEquals(
            listOf("s-open-sharp", "s-unk-sharp", "s-unk-blur", "s-closed", "s-bad-comp"),
            ranked.map { it.frameId },
        )
        assertEquals("s-open-sharp", TechnicalShotSelector.recommend(shots)?.frameId)
    }

    @Test
    fun allEyesClosedIsTrueOnlyWhenEveryFrameIsExplicitlyClosed() {
        val unk = ShotEvidence("f1", true, FaceEvidence(EyeState.UNKNOWN, "NO_FACE"))
        val closed = ShotEvidence("f2", true, FaceEvidence(EyeState.CLOSED, null))

        assertFalse(TechnicalShotSelector.allEyesClosed(emptyList()))
        assertFalse(TechnicalShotSelector.allEyesClosed(listOf(closed, unk)))
        assertTrue(TechnicalShotSelector.allEyesClosed(listOf(closed)))
    }

    @Test
    fun sharpnessAndExposureMetricsSeparateSharpCheckerboardFromFlatBlurredImage() {
        val w = 32
        val h = 32
        val flat = ByteArray(w * h) { 128.toByte() }
        val checker = ByteArray(w * h) { idx ->
            val r = idx / w
            val c = idx % w
            if ((r + c) % 2 == 0) 220.toByte() else 40.toByte()
        }
        val blown = ByteArray(w * h) { 255.toByte() }

        val flatStats = TechnicalShotSelector.computeLumaQuality(flat, w, h, w)
        val sharpStats = TechnicalShotSelector.computeLumaQuality(checker, w, h, w)
        val blownStats = TechnicalShotSelector.computeLumaQuality(blown, w, h, w)

        assertTrue("sharp=${sharpStats.blurLaplacianVar} flat=${flatStats.blurLaplacianVar}", sharpStats.blurLaplacianVar > flatStats.blurLaplacianVar + 100.0)
        assertEquals(0.0, flatStats.clipHigh, 1e-6)
        assertEquals(1.0, blownStats.clipHigh, 1e-6)
    }
}
