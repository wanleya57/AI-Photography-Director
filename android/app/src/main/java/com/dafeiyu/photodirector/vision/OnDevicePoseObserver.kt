package com.dafeiyu.photodirector.vision

import com.dafeiyu.photodirector.capture.AnalysisFrame
import com.dafeiyu.photodirector.capture.FrameBundle
import com.dafeiyu.photodirector.capture.ImageLease
import com.dafeiyu.photodirector.capture.YuvToRgb
import com.dafeiyu.photodirector.guidance.BodyObservation2D
import com.dafeiyu.photodirector.guidance.GuidanceRound
import com.dafeiyu.photodirector.guidance.SubjectCountStatus
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

interface PoseLandmarkerBackend {
    fun statusDescription(): String
    fun detect(frame: AnalysisFrame): SourcePose2D
    fun close() {}
}

/**
 * Honest fail-closed backend that verifies the INTERNAL_ONLY pose_landmarker_full.task asset
 * registered in models/manifest.csv before attempting inference. Never fabricates keypoints.
 */
class RegisteredModelPoseBackend(
    private val modelFile: File,
    private val expectedSha256: String = REGISTERED_POSE_FULL_SHA256,
    private val runtimeDetector: ((File, AnalysisFrame) -> SourcePose2D)? = null,
    private val onClose: (() -> Unit)? = null,
) : PoseLandmarkerBackend {

    enum class AssetState {
        MISSING,
        HASH_MISMATCH,
        RUNTIME_NOT_BUNDLED,
        READY,
    }

    val assetState: AssetState by lazy { inspectAsset() }

    private fun inspectAsset(): AssetState {
        if (!modelFile.isFile || !modelFile.canRead()) return AssetState.MISSING
        val actual = runCatching { sha256Hex(modelFile) }.getOrNull() ?: return AssetState.HASH_MISMATCH
        if (!actual.equals(expectedSha256, ignoreCase = true)) return AssetState.HASH_MISMATCH
        return if (runtimeDetector != null) AssetState.READY else AssetState.RUNTIME_NOT_BUNDLED
    }

    override fun statusDescription(): String = when (assetState) {
        AssetState.MISSING -> "BLOCKED: 缺少端侧姿态权重 ${modelFile.name}（未内置 INTERNAL_ONLY 模型）"
        AssetState.HASH_MISMATCH -> "BLOCKED: 姿态权重 SHA-256 校验不匹配"
        AssetState.RUNTIME_NOT_BUNDLED -> "BLOCKED: 已校验权重但未接入 MediaPipe Tasks Vision AAR"
        AssetState.READY -> "READY: 端侧姿态推理就绪"
    }

    override fun detect(frame: AnalysisFrame): SourcePose2D = when (assetState) {
        AssetState.MISSING -> SourcePose2D(
            imageId = frame.geometry.imageId,
            subjectStatus = SubjectCountStatus.UNKNOWN,
            missingReason = "pose_model_missing",
        )
        AssetState.HASH_MISMATCH -> SourcePose2D(
            imageId = frame.geometry.imageId,
            subjectStatus = SubjectCountStatus.UNKNOWN,
            missingReason = "pose_model_hash_mismatch",
        )
        AssetState.RUNTIME_NOT_BUNDLED -> SourcePose2D(
            imageId = frame.geometry.imageId,
            subjectStatus = SubjectCountStatus.UNKNOWN,
            missingReason = "pose_runtime_not_bundled",
        )
        AssetState.READY -> runtimeDetector!!.invoke(modelFile, frame)
    }

    override fun close() {
        runCatching { onClose?.invoke() }
    }

    companion object {
        /** Registered SHA-256 from models/manifest.csv (pose_landmarker_full.task, INTERNAL_ONLY). */
        const val REGISTERED_POSE_FULL_SHA256 =
            "4eaa5eb7a98365221087693fcc286334cf0858e2eb6e15b506aa4a7ecdcec4ad"

        internal fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * Asynchronous single-in-flight C vision observer bridging AnalysisFrame -> BodyObservation2D.
 * Always releases the upstream analysis frame slot in finally so Camera2 never stalls.
 */
class OnDevicePoseObserver(
    private val backend: PoseLandmarkerBackend,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vision-pose-worker").apply { isDaemon = true }
    },
    private val ownsExecutor: Boolean = true,
) {
    private val closed = AtomicBoolean(false)

    fun statusDescription(): String = backend.statusDescription()

    /** A04：消费 FrameBundle + ImageLease，lease 在推理 finally 中释放。 */
    fun submit(
        bundle: FrameBundle,
        round: GuidanceRound,
        lease: ImageLease,
        onObservation: (GuidanceRound, BodyObservation2D) -> Unit,
    ) {
        submitWithMeta(bundle.frame, round, lease::close) { r, obs, _, _ ->
            onObservation(r, obs)
        }
    }

    /** A04 + C 观察导出：消费 FrameBundle + ImageLease，并同步回传端侧观察延迟与光照状态。 */
    fun submitWithMeta(
        bundle: FrameBundle,
        round: GuidanceRound,
        lease: ImageLease,
        onObservation: (GuidanceRound, BodyObservation2D, Long, String) -> Unit,
    ) {
        submitWithMeta(bundle.frame, round, lease::close, onObservation)
    }

    fun submit(
        frame: AnalysisFrame,
        round: GuidanceRound,
        releaseSlot: () -> Unit,
        onObservation: (GuidanceRound, BodyObservation2D) -> Unit,
    ) {
        submitWithMeta(frame, round, releaseSlot) { r, obs, _, _ ->
            onObservation(r, obs)
        }
    }

    fun submitWithMeta(
        frame: AnalysisFrame,
        round: GuidanceRound,
        releaseSlot: () -> Unit,
        onObservation: (GuidanceRound, BodyObservation2D, Long, String) -> Unit,
    ) {
        if (closed.get()) {
            releaseSlot()
            return
        }
        try {
            executor.execute {
                val startNs = System.nanoTime()
                var lightingState = "UNKNOWN"
                val obs = try {
                    lightingState = estimateLighting(frame)
                    val source = backend.detect(frame)
                    PoseCanonicalMapper.toBodyObservation(
                        frame = frame,
                        sessionId = round.target.sessionId,
                        roundId = round.target.roundId,
                        source = source,
                        poseTemplateId = round.target.poseTemplateId,
                    )
                } catch (t: Throwable) {
                    PoseCanonicalMapper.toBodyObservation(
                        frame = frame,
                        sessionId = round.target.sessionId,
                        roundId = round.target.roundId,
                        source = SourcePose2D(
                            imageId = frame.geometry.imageId,
                            subjectStatus = SubjectCountStatus.UNKNOWN,
                            missingReason = "pose_inference_error:${t.javaClass.simpleName}",
                        ),
                        poseTemplateId = round.target.poseTemplateId,
                    )
                } finally {
                    releaseSlot()
                }
                val latencyNs = (System.nanoTime() - startNs).coerceAtLeast(1L)
                if (!closed.get()) {
                    onObservation(round, obs, latencyNs, lightingState)
                }
            }
        } catch (_: Throwable) {
            releaseSlot()
        }
    }

    private fun estimateLighting(frame: AnalysisFrame): String {
        val yuv = frame.yuvFrame
        if (yuv != null) {
            return YuvToRgb.classifyLightingState(YuvToRgb.estimateMeanLuma(yuv))
        }
        val luma = frame.lumaBytes
        if (luma != null && luma.isNotEmpty()) {
            return YuvToRgb.classifyLightingState(
                YuvToRgb.estimateMeanLuma(luma, frame.geometry.width, frame.geometry.height)
            )
        }
        return "UNKNOWN"
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (ownsExecutor) {
            val queued = runCatching {
                executor.execute { runCatching { backend.close() } }
            }.isSuccess
            executor.shutdown()
            if (!queued) {
                runCatching { backend.close() }
            }
        } else {
            runCatching { backend.close() }
        }
    }
}
