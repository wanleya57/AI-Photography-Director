package com.dafeiyu.photodirector.vision

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.dafeiyu.photodirector.capture.AnalysisFrame
import com.dafeiyu.photodirector.capture.YuvToRgb
import com.dafeiyu.photodirector.guidance.SubjectCountStatus
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import kotlin.math.abs
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer

/**
 * Universal on-device MediaPipe Tasks Vision PoseLandmarker adapter (Apache-2.0 runtime, 0.10.21).
 *
 * - Loads external SHA-256-verified `.task` file via direct ByteBuffer (`setModelAssetBuffer`),
 *   so INTERNAL_ONLY weights stay outside APK assets and Git.
 * - Uses `numPoses = 2` so multi-subject scenes honestly emit `SubjectCountStatus.MULTIPLE`.
 * - Physically rotates the YUV->ARGB bitmap upright in a single pass and invokes MediaPipe with
 *   zero graph rotation (matching Google's Android `PoseLandmarkerHelper` and avoiding
 *   `ImageProcessingOptions.setRotationDegrees` portrait detection/projection mismatches), then
 *   inverse-rotates landmarks back into raw `SOURCE_IMAGE_NORM` so `PoseCanonicalMapper` remains
 *   the single authoritative geometry mapping stage.
 * - Fails closed (`SubjectCountStatus.UNKNOWN`) on unsupported ABI / init error without crashing.
 */
class MediaPipePoseDetector(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val lock = Any()
    private var landmarker: PoseLandmarker? = null
    private var initFailedReason: String? = null
    private var argbScratch: IntArray? = null
    private var bitmapScratch: Bitmap? = null
    private var inferredFrames: Long = 0L
    private var detectedFrames: Long = 0L
    private var lastPoseLogAtMs: Long = 0L
    @Volatile var lastInferenceMs: Double? = null
        private set

    fun detect(modelFile: File, frame: AnalysisFrame): SourcePose2D {
        val yuv = frame.yuvFrame ?: return SourcePose2D(
            imageId = frame.geometry.imageId,
            subjectStatus = SubjectCountStatus.UNKNOWN,
            missingReason = "yuv_plane_missing",
        )
        val engine = synchronized(lock) {
            if (initFailedReason != null) return@synchronized null
            landmarker ?: createLandmarker(modelFile).also { landmarker = it }
        }
        if (engine == null) {
            return SourcePose2D(
                imageId = frame.geometry.imageId,
                subjectStatus = SubjectCountStatus.UNKNOWN,
                missingReason = initFailedReason ?: "pose_runtime_init_failed",
            )
        }

        val startNs = SystemClock.elapsedRealtimeNanos()
        val rot = frame.geometry.orientationDegrees
        val rotated = YuvToRgb.toRotatedArgbPixels(yuv, rot, argbScratch)
        argbScratch = rotated.pixels
        val outW = rotated.width
        val outH = rotated.height
        val bmp = bitmapScratch?.takeIf { !it.isRecycled && it.width == outW && it.height == outH }
            ?: Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888).also {
                bitmapScratch?.recycle()
                bitmapScratch = it
            }
        bmp.setPixels(rotated.pixels, 0, outW, 0, 0, outW, outH)

        val mpImage = BitmapImageBuilder(bmp).build()
        val result = engine.detect(mpImage)
        val elapsedMs = (SystemClock.elapsedRealtimeNanos() - startNs) / 1e6
        lastInferenceMs = elapsedMs
        inferredFrames += 1L

        val poses = result.landmarks()
        val nowMs = SystemClock.elapsedRealtime()
        val shouldLogPose = if (poses.isNotEmpty()) {
            detectedFrames += 1L
            detectedFrames == 1L || (nowMs - lastPoseLogAtMs) >= 800L
        } else {
            inferredFrames == 1L || inferredFrames % 15L == 0L
        }
        if (shouldLogPose) {
            if (poses.isNotEmpty()) lastPoseLogAtMs = nowMs
            val samplePts = if (poses.size == 1 && poses[0].size > 24) {
                val n = poses[0][0]
                val ls = poses[0][11]
                val rs = poses[0][12]
                val lh = poses[0][23]
                val rh = poses[0][24]
                val span = abs(ls.x() - rs.x())
                " upNose=(${"%.2f".format(n.x())},${"%.2f".format(n.y())})" +
                    " upLs=(${"%.2f".format(ls.x())},${"%.2f".format(ls.y())},v=${"%.2f".format(ls.visibility().orElse(0f))})" +
                    " upRs=(${"%.2f".format(rs.x())},${"%.2f".format(rs.y())},v=${"%.2f".format(rs.visibility().orElse(0f))})" +
                    " upHipY=${"%.2f".format(0.5f * (lh.y() + rh.y()))}" +
                    " span=${"%.2f".format(span)}"
            } else {
                ""
            }
            Log.i(
                TAG,
                "frame=${frame.frameId} src=${yuv.width}x${yuv.height} up=${outW}x${outH} rot=$rot " +
                    "poses=${poses.size} inferMs=${"%.1f".format(elapsedMs)} dropped=${frame.droppedBeforeCount}$samplePts"
            )
        }
        if (poses.isEmpty()) {
            return SourcePose2D(
                imageId = frame.geometry.imageId,
                subjectStatus = SubjectCountStatus.NONE,
                missingReason = "no_pose_detected",
            )
        }
        if (poses.size > 1) {
            return SourcePose2D(
                imageId = frame.geometry.imageId,
                subjectStatus = SubjectCountStatus.MULTIPLE,
                missingReason = "multiple_poses_detected",
            )
        }
        val single = poses[0]
        val landmarks = ArrayList<SourceLandmark>(single.size)
        for (idx in single.indices) {
            val lm = single[idx]
            val (uSrc, vSrc) = YuvToRgb.unrotateNormalizedPoint(
                uUpright = lm.x().toDouble(),
                vUpright = lm.y().toDouble(),
                rotationDegreesCw = rot,
            )
            val vis = lm.visibility().orElse(0f).toDouble()
            val pres = lm.presence().orElse(0f).toDouble()
            landmarks.add(
                SourceLandmark(
                    index = idx,
                    u = uSrc,
                    v = vSrc,
                    visibility = vis,
                    presence = pres,
                    valid = true,
                )
            )
        }
        return SourcePose2D(
            imageId = frame.geometry.imageId,
            subjectStatus = SubjectCountStatus.SINGLE_CONFIRMED,
            landmarks = landmarks,
        )
    }

    private fun createLandmarker(modelFile: File): PoseLandmarker? = try {
        val size = modelFile.length()
        require(size in 1L..Int.MAX_VALUE.toLong()) { "Invalid model file size: $size" }
        val bytes = FileInputStream(modelFile).use { it.readBytes() }
        val direct = ByteBuffer.allocateDirect(bytes.size)
        direct.put(bytes)
        direct.rewind()
        val base = BaseOptions.builder()
            .setModelAssetBuffer(direct)
            .build()
        val options = PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.IMAGE)
            .setNumPoses(2)
            .setMinPoseDetectionConfidence(0.5f)
            .setMinPosePresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .build()
        PoseLandmarker.createFromOptions(appContext, options).also {
            Log.i(TAG, "PoseLandmarker initialized from ${modelFile.absolutePath} (${bytes.size} bytes)")
        }
    } catch (t: Throwable) {
        initFailedReason = "pose_runtime_init_failed:${t.javaClass.simpleName}"
        Log.e(TAG, "Failed to initialize MediaPipe PoseLandmarker", t)
        null
    }

    fun close() {
        synchronized(lock) {
            runCatching { landmarker?.close() }
            landmarker = null
            runCatching { bitmapScratch?.recycle() }
            bitmapScratch = null
            argbScratch = null
        }
    }

    companion object {
        private const val TAG = "MediaPipePose"
    }
}
