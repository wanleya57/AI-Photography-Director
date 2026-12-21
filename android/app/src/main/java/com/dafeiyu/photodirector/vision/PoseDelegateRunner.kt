package com.dafeiyu.photodirector.vision

enum class PoseDelegateKind {
    GPU,
    CPU,
}

/**
 * Pure, thread-safe delegate lifecycle and fallback controller for on-device pose runtimes.
 *
 * - Prefers [PoseDelegateKind.GPU] when [preferGpu] is true for lower latency across Adreno/Mali/etc.
 * - Falls back automatically and permanently (within this instance) to [PoseDelegateKind.CPU] if GPU
 *   initialization OR GPU inference throws (closing the broken GPU engine and retrying the same frame).
 * - Fails closed without re-init thrashing if CPU initialization also fails (e.g. unsupported ABI).
 * - Preserves an active CPU engine across transient single-frame inference errors.
 */
class PoseDelegateRunner<E : Any>(
    private val preferGpu: Boolean = true,
    private val onFallback: (reason: String) -> Unit = {},
) {
    sealed class Outcome<out R> {
        data class Success<R>(
            val value: R,
            val delegate: PoseDelegateKind,
            val didFallbackToCpu: Boolean,
        ) : Outcome<R>()

        data class Failed(val reason: String) : Outcome<Nothing>()
    }

    private val lock = Any()
    private var activeEngine: E? = null
    private var activeDelegate: PoseDelegateKind? = null
    private var gpuDisabled: Boolean = !preferGpu
    private var fellBackToCpu: Boolean = false
    private var terminalFailureReason: String? = null
    private var closed: Boolean = false

    val currentDelegate: PoseDelegateKind?
        get() = synchronized(lock) { activeDelegate }

    fun <R> run(
        createEngine: (PoseDelegateKind) -> E,
        closeEngine: (E) -> Unit,
        infer: (E, PoseDelegateKind) -> R,
    ): Outcome<R> = synchronized(lock) {
        if (closed) return@synchronized Outcome.Failed("pose_detector_closed")
        terminalFailureReason?.let { return@synchronized Outcome.Failed(it) }

        val pair = ensureEngineLocked(createEngine)
            ?: return@synchronized Outcome.Failed(terminalFailureReason ?: "pose_runtime_init_failed")
        val (engine, kind) = pair

        try {
            val res = infer(engine, kind)
            return@synchronized Outcome.Success(res, kind, didFallbackToCpu = fellBackToCpu)
        } catch (t: Throwable) {
            if (kind == PoseDelegateKind.GPU) {
                runCatching { closeEngine(engine) }
                activeEngine = null
                activeDelegate = null
                gpuDisabled = true
                fellBackToCpu = true
                val reason = "gpu_infer_failed:${t.javaClass.simpleName}:${t.message ?: ""}".trimEnd(':')
                runCatching { onFallback(reason) }

                val cpuEngine = tryCreateCpuLocked(createEngine)
                    ?: return@synchronized Outcome.Failed(terminalFailureReason ?: "pose_runtime_init_failed")
                return@synchronized try {
                    val retryRes = infer(cpuEngine, PoseDelegateKind.CPU)
                    Outcome.Success(retryRes, PoseDelegateKind.CPU, didFallbackToCpu = true)
                } catch (cpuErr: Throwable) {
                    Outcome.Failed("pose_inference_error:${cpuErr.javaClass.simpleName}")
                }
            }
            return@synchronized Outcome.Failed("pose_inference_error:${t.javaClass.simpleName}")
        }
    }

    fun close(closeEngine: (E) -> Unit) = synchronized(lock) {
        closed = true
        val eng = activeEngine
        activeEngine = null
        activeDelegate = null
        if (eng != null) {
            runCatching { closeEngine(eng) }
        }
    }

    private fun ensureEngineLocked(createEngine: (PoseDelegateKind) -> E): Pair<E, PoseDelegateKind>? {
        val existing = activeEngine
        val existingKind = activeDelegate
        if (existing != null && existingKind != null) return existing to existingKind

        if (!gpuDisabled) {
            try {
                val gpu = createEngine(PoseDelegateKind.GPU)
                activeEngine = gpu
                activeDelegate = PoseDelegateKind.GPU
                return gpu to PoseDelegateKind.GPU
            } catch (t: Throwable) {
                gpuDisabled = true
                fellBackToCpu = true
                val reason = "gpu_init_failed:${t.javaClass.simpleName}:${t.message ?: ""}".trimEnd(':')
                runCatching { onFallback(reason) }
            }
        }
        val cpu = tryCreateCpuLocked(createEngine) ?: return null
        return cpu to PoseDelegateKind.CPU
    }

    private fun tryCreateCpuLocked(createEngine: (PoseDelegateKind) -> E): E? = try {
        val cpu = createEngine(PoseDelegateKind.CPU)
        activeEngine = cpu
        activeDelegate = PoseDelegateKind.CPU
        cpu
    } catch (t: Throwable) {
        terminalFailureReason = "pose_runtime_init_failed:${t.javaClass.simpleName}"
        null
    }
}
