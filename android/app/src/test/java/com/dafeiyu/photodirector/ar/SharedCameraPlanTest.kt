package com.dafeiyu.photodirector.ar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class SharedCameraPlanTest {

    @Test
    fun surfacePlan_includesJpegInSessionOutputsButExcludesFromRepeatingAndAppStreaming() {
        val plan = SharedCameraSurfacePlan.build(
            arCoreSurfaces = listOf("ar_gpu_tex", "ar_cpu_yuv"),
            stillJpegSurface = "still_jpeg_4000x3000",
        )

        // Camera2 createCaptureSession must register the JPEG surface so single-shot capture() is legal.
        assertEquals(
            listOf("ar_gpu_tex", "ar_cpu_yuv", "still_jpeg_4000x3000"),
            plan.sessionOutputs,
        )
        // Repeating request and SharedCamera.setAppSurfaces must NOT contain on-demand still JPEG,
        // otherwise HALs (e.g. Qualcomm CamX MFSR/JPEG) starve Camera3-Stream after a few frames.
        assertEquals(listOf("ar_gpu_tex", "ar_cpu_yuv"), plan.repeatingTargets)
        assertTrue(plan.appStreamingSurfaces.isEmpty())
    }

    @Test
    fun surfacePlan_keepsExplicitContinuousAppStreamsSeparateFromStillJpeg() {
        val plan = SharedCameraSurfacePlan.build(
            arCoreSurfaces = listOf("ar_gpu_tex", "ar_cpu_yuv"),
            stillJpegSurface = "still_jpeg",
            continuousAppSurfaces = listOf("app_analysis_yuv"),
        )

        assertEquals(
            listOf("ar_gpu_tex", "ar_cpu_yuv", "app_analysis_yuv", "still_jpeg"),
            plan.sessionOutputs,
        )
        assertEquals(listOf("ar_gpu_tex", "ar_cpu_yuv", "app_analysis_yuv"), plan.repeatingTargets)
        assertEquals(listOf("app_analysis_yuv"), plan.appStreamingSurfaces)
    }

    @Test
    fun resumeGate_requiresConfiguredAndActiveForSameGeneration() {
        val gate = SharedCameraResumeGate()
        gate.onNewSession(1)

        assertFalse(gate.tryAcquireResume(1))
        gate.onConfigured(1)
        assertFalse(gate.tryAcquireResume(1))
        // Stale generation callback cannot activate generation 1.
        gate.onActive(0)
        assertFalse(gate.tryAcquireResume(1))

        gate.onActive(1)
        assertTrue(gate.tryAcquireResume(1))
        // Duplicate attempt while resuming or after resumed must be rejected.
        assertFalse(gate.tryAcquireResume(1))
        gate.markResumed(1)
        assertTrue(gate.isResumed(1))
        assertFalse(gate.tryAcquireResume(1))
    }

    @Test
    fun resumeGate_allowsOnlyOneWinnerUnderConcurrentCameraAndGlThreads() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(50) { round ->
                val gen = round + 1
                val gate = SharedCameraResumeGate()
                gate.onNewSession(gen)
                gate.onConfigured(gen)
                gate.onActive(gen)

                val ready = CountDownLatch(4)
                val go = CountDownLatch(1)
                val winners = AtomicInteger(0)
                val tasks = List(4) {
                    Callable {
                        ready.countDown()
                        go.await()
                        if (gate.tryAcquireResume(gen)) {
                            winners.incrementAndGet()
                        }
                    }
                }
                val futures = tasks.map { pool.submit(it) }
                ready.await()
                go.countDown()
                futures.forEach { it.get() }
                assertEquals("generation $gen resumed more than once", 1, winners.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun resumeGate_stopAndNewSessionInvalidatePreviousGeneration() {
        val gate = SharedCameraResumeGate()
        gate.onNewSession(1)
        gate.onConfigured(1)
        gate.onActive(1)
        assertTrue(gate.tryAcquireResume(1))
        gate.markResumed(1)
        assertTrue(gate.isResumed(1))

        gate.onStop(1)
        assertFalse(gate.isResumed(1))
        assertFalse(gate.tryAcquireResume(1))

        gate.onNewSession(2)
        // Late resume completion from gen 1 must not mark gen 2 resumed.
        gate.markResumed(1)
        assertFalse(gate.isResumed(2))
        gate.onConfigured(2)
        gate.onActive(2)
        assertTrue(gate.tryAcquireResume(2))
    }

    @Test
    fun stallTracker_flagsFrozenTimestampsOnceAndClearsOnRecovery() {
        val tracker = CameraStreamStallTracker(stallThresholdMs = 4000L)
        tracker.reset(nowMs = 1000L)

        // First 3 frames arrive, then stream freezes (matching S30 failure mode).
        tracker.onCameraTimestamp(100L, nowMs = 1033L)
        tracker.onCameraTimestamp(200L, nowMs = 1066L)
        tracker.onCameraTimestamp(300L, nowMs = 1100L)
        // Duplicate/zero timestamps must not advance the counter or reset stall timer.
        tracker.onCameraTimestamp(300L, nowMs = 3000L)
        tracker.onCameraTimestamp(0L, nowMs = 4500L)

        val before = tracker.check(nowMs = 5099L)
        assertEquals(3L, before.uniqueTimestamps)
        assertFalse(before.stalled)
        assertFalse(before.newlyStalled)

        val atThreshold = tracker.check(nowMs = 5100L)
        assertTrue(atThreshold.stalled)
        assertTrue(atThreshold.newlyStalled)
        assertEquals(4000L, atThreshold.silentMs)

        val stillStalled = tracker.check(nowMs = 8000L)
        assertTrue(stillStalled.stalled)
        assertFalse(stillStalled.newlyStalled)

        // New timestamp arrives -> recovers cleanly.
        tracker.onCameraTimestamp(400L, nowMs = 8050L)
        val recovered = tracker.check(nowMs = 8100L)
        assertEquals(4L, recovered.uniqueTimestamps)
        assertFalse(recovered.stalled)
        assertFalse(recovered.newlyStalled)
    }
}
