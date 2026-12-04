package com.dafeiyu.photodirector.ar

/**
 * Pure surface partitioning policy for ARCore SharedCamera + Camera2 sessions.
 *
 * On-demand high-resolution JPEG still surfaces MUST be included in
 * `CameraDevice.createCaptureSession(sessionOutputs, ...)` so single-shot
 * `capture(TEMPLATE_STILL_CAPTURE)` is legal, but MUST NOT be added to repeating
 * preview targets or `SharedCamera.setAppSurfaces(...)` — otherwise ARCore and
 * Camera2 ask the HAL to encode full-res JPEG (and vendor MFSR pipelines) on every
 * 30 FPS frame, starving/deadlocking `Camera3-Stream` on Qualcomm CamX and wasting
 * tens of thousands of unwanted JPEGs on faster HALs.
 */
data class SharedCameraSurfacePlan<T>(
    val sessionOutputs: List<T>,
    val repeatingTargets: List<T>,
    val appStreamingSurfaces: List<T>,
) {
    companion object {
        fun <T> build(
            arCoreSurfaces: List<T>,
            stillJpegSurface: T?,
            continuousAppSurfaces: List<T> = emptyList(),
        ): SharedCameraSurfacePlan<T> {
            val repeating = ArrayList<T>(arCoreSurfaces.size + continuousAppSurfaces.size).apply {
                addAll(arCoreSurfaces)
                addAll(continuousAppSurfaces)
            }
            val outputs = ArrayList<T>(repeating.size + if (stillJpegSurface != null) 1 else 0).apply {
                addAll(repeating)
                if (stillJpegSurface != null) add(stillJpegSurface)
            }
            return SharedCameraSurfacePlan(
                sessionOutputs = outputs,
                repeatingTargets = repeating,
                appStreamingSurfaces = continuousAppSurfaces.toList(),
            )
        }
    }
}

/**
 * Thread-safe per-generation gate preventing concurrent or duplicate `Session.resume()`
 * calls across Camera2 callback and GL render threads, and discarding stale generation callbacks.
 */
class SharedCameraResumeGate {
    private enum class ResumeState { IDLE, RESUMING, RESUMED, FAILED }

    private val lock = Any()
    private var activeGeneration = 0
    private var configured = false
    private var active = false
    private var stopped = false
    private var state = ResumeState.IDLE

    fun onNewSession(generation: Int) = synchronized(lock) {
        activeGeneration = generation
        configured = false
        active = false
        stopped = false
        state = ResumeState.IDLE
    }

    fun onConfigured(generation: Int): Boolean = synchronized(lock) {
        if (stopped || generation != activeGeneration) return@synchronized false
        configured = true
        true
    }

    fun onActive(generation: Int): Boolean = synchronized(lock) {
        if (stopped || generation != activeGeneration) return@synchronized false
        active = true
        true
    }

    fun isReadyToResume(generation: Int): Boolean = synchronized(lock) {
        !stopped && generation == activeGeneration && configured && active && state == ResumeState.IDLE
    }

    fun tryAcquireResume(generation: Int): Boolean = synchronized(lock) {
        if (stopped || generation != activeGeneration || !configured || !active || state != ResumeState.IDLE) {
            return@synchronized false
        }
        state = ResumeState.RESUMING
        true
    }

    fun markResumed(generation: Int): Boolean = synchronized(lock) {
        if (stopped || generation != activeGeneration || state != ResumeState.RESUMING) {
            return@synchronized false
        }
        state = ResumeState.RESUMED
        true
    }

    fun markResumeFailed(generation: Int) = synchronized(lock) {
        if (generation == activeGeneration && state == ResumeState.RESUMING) {
            state = ResumeState.FAILED
        }
    }

    fun isResumed(generation: Int): Boolean = synchronized(lock) {
        !stopped && generation == activeGeneration && state == ResumeState.RESUMED
    }

    fun isConfiguredAndActive(generation: Int): Boolean = synchronized(lock) {
        !stopped && generation == activeGeneration && configured && active
    }

    fun onStop(generation: Int) = synchronized(lock) {
        if (generation == activeGeneration) {
            stopped = true
            configured = false
            active = false
            state = ResumeState.IDLE
        }
    }
}

/**
 * Tracks strictly increasing ARCore camera timestamps (in nanoseconds) against a monotonic
 * millisecond clock so frozen preview streams are surfaced honestly instead of masked by
 * a 60 FPS GL redraw loop.
 */
class CameraStreamStallTracker(
    private val stallThresholdMs: Long = DEFAULT_STALL_THRESHOLD_MS,
) {
    data class Status(
        val uniqueTimestamps: Long,
        val lastCameraTimestampNs: Long,
        val stalled: Boolean,
        val silentMs: Long,
        val newlyStalled: Boolean,
    )

    private var started = false
    private var uniqueTimestamps = 0L
    private var lastCameraTimestampNs = 0L
    private var lastAdvanceAtMs = 0L
    private var stalled = false

    fun reset(nowMs: Long) {
        started = true
        uniqueTimestamps = 0L
        lastCameraTimestampNs = 0L
        lastAdvanceAtMs = nowMs
        stalled = false
    }

    fun onCameraTimestamp(cameraTimestampNs: Long, nowMs: Long): Boolean {
        if (!started) reset(nowMs)
        if (cameraTimestampNs > 0L && cameraTimestampNs > lastCameraTimestampNs) {
            uniqueTimestamps += 1L
            lastCameraTimestampNs = cameraTimestampNs
            lastAdvanceAtMs = nowMs
            stalled = false
            return true
        }
        return false
    }

    fun check(nowMs: Long): Status {
        if (!started) {
            return Status(
                uniqueTimestamps = 0L,
                lastCameraTimestampNs = 0L,
                stalled = false,
                silentMs = 0L,
                newlyStalled = false,
            )
        }
        val silentMs = (nowMs - lastAdvanceAtMs).coerceAtLeast(0L)
        val nowStalled = silentMs >= stallThresholdMs
        val newlyStalled = nowStalled && !stalled
        stalled = nowStalled
        return Status(
            uniqueTimestamps = uniqueTimestamps,
            lastCameraTimestampNs = lastCameraTimestampNs,
            stalled = nowStalled,
            silentMs = silentMs,
            newlyStalled = newlyStalled,
        )
    }

    companion object {
        const val DEFAULT_STALL_THRESHOLD_MS = 4000L
    }
}
