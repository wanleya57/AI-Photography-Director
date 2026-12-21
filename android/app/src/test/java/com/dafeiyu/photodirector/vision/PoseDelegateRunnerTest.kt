package com.dafeiyu.photodirector.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PoseDelegateRunnerTest {

    @Test
    fun prefersGpuAndReusesEngineAcrossFrames() {
        val created = mutableListOf<PoseDelegateKind>()
        val runner = PoseDelegateRunner<String>()

        val first = runner.run(
            createEngine = { kind -> created += kind; "eng-$kind" },
            closeEngine = {},
            infer = { eng, kind -> "$eng:$kind:1" },
        )
        val second = runner.run(
            createEngine = { kind -> created += kind; "eng-$kind" },
            closeEngine = {},
            infer = { eng, kind -> "$eng:$kind:2" },
        )

        assertTrue(first is PoseDelegateRunner.Outcome.Success)
        assertTrue(second is PoseDelegateRunner.Outcome.Success)
        assertEquals(PoseDelegateKind.GPU, (first as PoseDelegateRunner.Outcome.Success).delegate)
        assertEquals("eng-GPU:GPU:1", first.value)
        assertFalse(first.didFallbackToCpu)
        assertEquals(listOf(PoseDelegateKind.GPU), created)
    }

    @Test
    fun fallsBackToCpuWhenGpuInitFailsAndDoesNotRetryGpu() {
        val created = mutableListOf<PoseDelegateKind>()
        val fallbacks = mutableListOf<String>()
        val runner = PoseDelegateRunner<String>(onFallback = { fallbacks += it })

        val r1 = runner.run(
            createEngine = { kind ->
                created += kind
                if (kind == PoseDelegateKind.GPU) throw IllegalStateException("OpenCL unavailable")
                "cpu-engine"
            },
            closeEngine = {},
            infer = { eng, _ -> "$eng-ok" },
        )
        val r2 = runner.run(
            createEngine = { kind -> created += kind; "unexpected" },
            closeEngine = {},
            infer = { eng, _ -> "$eng-ok2" },
        )

        assertTrue(r1 is PoseDelegateRunner.Outcome.Success)
        val s1 = r1 as PoseDelegateRunner.Outcome.Success
        assertEquals(PoseDelegateKind.CPU, s1.delegate)
        assertTrue(s1.didFallbackToCpu)
        assertEquals(listOf(PoseDelegateKind.GPU, PoseDelegateKind.CPU), created)
        assertEquals(1, fallbacks.size)
        assertTrue(fallbacks[0].contains("gpu_init_failed"))
        assertEquals("cpu-engine-ok2", (r2 as PoseDelegateRunner.Outcome.Success).value)
    }

    @Test
    fun fallsBackToCpuOnSameFrameWhenGpuInferenceThrowsAndClosesBrokenGpuEngine() {
        val closed = mutableListOf<String>()
        val fallbacks = mutableListOf<String>()
        val runner = PoseDelegateRunner<String>(onFallback = { fallbacks += it })

        val out = runner.run(
            createEngine = { kind -> "eng-$kind" },
            closeEngine = { closed += it },
            infer = { eng, kind ->
                if (kind == PoseDelegateKind.GPU) throw RuntimeException("Mali GL shader fault")
                "$eng-recovered"
            },
        )

        assertTrue(out is PoseDelegateRunner.Outcome.Success)
        val ok = out as PoseDelegateRunner.Outcome.Success
        assertEquals(PoseDelegateKind.CPU, ok.delegate)
        assertTrue(ok.didFallbackToCpu)
        assertEquals("eng-CPU-recovered", ok.value)
        assertEquals(listOf("eng-GPU"), closed)
        assertEquals(1, fallbacks.size)
        assertTrue(fallbacks[0].contains("gpu_infer_failed"))
    }

    @Test
    fun failsClosedWithoutReinitThrashWhenBothGpuAndCpuInitFail() {
        var attempts = 0
        val runner = PoseDelegateRunner<String>()

        val first = runner.run(
            createEngine = {
                attempts += 1
                throw UnsatisfiedLinkError("unsupported abi")
            },
            closeEngine = {},
            infer = { _, _ -> "never" },
        )
        val second = runner.run(
            createEngine = {
                attempts += 1
                "never"
            },
            closeEngine = {},
            infer = { _, _ -> "never" },
        )

        assertTrue(first is PoseDelegateRunner.Outcome.Failed)
        assertTrue(second is PoseDelegateRunner.Outcome.Failed)
        assertEquals(2, attempts) // 1 GPU + 1 CPU, zero retry on second call
        assertTrue((first as PoseDelegateRunner.Outcome.Failed).reason.startsWith("pose_runtime_init_failed:"))
    }

    @Test
    fun cpuInferenceErrorFailsSingleFrameWithoutDisablingEngine() {
        var calls = 0
        val runner = PoseDelegateRunner<String>(preferGpu = false)

        val bad = runner.run(
            createEngine = { "cpu" },
            closeEngine = {},
            infer = { _, _ ->
                calls += 1
                if (calls == 1) throw IllegalArgumentException("transient bad bitmap")
                "recovered"
            },
        )
        val good = runner.run(
            createEngine = { throw AssertionError("should reuse existing CPU engine") },
            closeEngine = {},
            infer = { _, _ -> "recovered" },
        )

        assertTrue(bad is PoseDelegateRunner.Outcome.Failed)
        assertEquals("pose_inference_error:IllegalArgumentException", (bad as PoseDelegateRunner.Outcome.Failed).reason)
        assertEquals("recovered", (good as PoseDelegateRunner.Outcome.Success).value)
    }

    @Test
    fun closeReleasesActiveEngineAndRejectsSubsequentRuns() {
        val closed = mutableListOf<String>()
        val runner = PoseDelegateRunner<String>()

        runner.run(
            createEngine = { "gpu-1" },
            closeEngine = { closed += it },
            infer = { _, _ -> 42 },
        )
        runner.close { closed += it }
        val after = runner.run(
            createEngine = { "should-not-create" },
            closeEngine = {},
            infer = { _, _ -> 99 },
        )

        assertEquals(listOf("gpu-1"), closed)
        assertTrue(after is PoseDelegateRunner.Outcome.Failed)
        assertEquals("pose_detector_closed", (after as PoseDelegateRunner.Outcome.Failed).reason)
    }
}
