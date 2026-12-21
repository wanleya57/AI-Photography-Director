package com.dafeiyu.photodirector.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Universal on-device MediaPipe Tasks Vision FaceLandmarker adapter (0.10.21, Apache-2.0 runtime)
 * used strictly post-capture on saved still JPEGs for explainable technical shot selection.
 *
 * - Runs on `Delegate.CPU` by default so it never contends with `MediaPipePoseDetector`'s live
 *   OpenCL GPU context and works identically across all Android SoCs.
 * - Decodes JPEGs upright via EXIF before detection and picks the largest detected face.
 * - Fails closed to `FaceEvidence(EyeState.UNKNOWN, reason = "LOW_CONFIDENCE")` on any error.
 */
class MediaPipeEyeEvidenceDetector(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val bufferLock = Any()
    private var cachedModelPath: String? = null
    private var cachedModelBuffer: ByteBuffer? = null

    private val runner = PoseDelegateRunner<FaceLandmarker>(
        preferGpu = false,
        onFallback = { reason -> Log.w(TAG, "FaceLandmarker delegate fallback: $reason") },
    )

    fun detectFromJpeg(modelFile: File, jpegFile: File, maxEdgePx: Int = 1024): FaceEvidence {
        val bmp = decodeUprightBitmap(jpegFile, maxEdgePx)
            ?: return FaceEvidence(EyeState.UNKNOWN, reason = "LOW_CONFIDENCE")
        return try {
            val t0 = SystemClock.elapsedRealtimeNanos()
            val mpImage = BitmapImageBuilder(bmp).build()
            val outcome = runner.run(
                createEngine = { createLandmarker(modelFile) },
                closeEngine = { it.close() },
                infer = { engine, _ -> engine.detect(mpImage) },
            )
            val elapsedMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
            when (outcome) {
                is PoseDelegateRunner.Outcome.Failed -> {
                    Log.w(TAG, "FaceLandmarker failed on ${jpegFile.name}: ${outcome.reason}")
                    FaceEvidence(EyeState.UNKNOWN, reason = "LOW_CONFIDENCE")
                }
                is PoseDelegateRunner.Outcome.Success -> {
                    val result = outcome.value
                    val faces = result.faceLandmarks()
                    if (faces.isEmpty()) {
                        Log.i(TAG, "Still ${jpegFile.name}: NO_FACE inferMs=${"%.1f".format(elapsedMs)}")
                        return FaceEvidence(EyeState.UNKNOWN, reason = "NO_FACE")
                    }
                    // Select primary subject face (largest normalized cheek span)
                    var bestIdx = 0
                    var bestSpan = -1.0
                    for (i in faces.indices) {
                        val lm = faces[i]
                        if (lm.size > FaceEyeEvidenceEvaluator.IDX_RIGHT_CHEEK_OUTER) {
                            val span = abs(
                                lm[FaceEyeEvidenceEvaluator.IDX_RIGHT_CHEEK_OUTER].x().toDouble() -
                                    lm[FaceEyeEvidenceEvaluator.IDX_LEFT_CHEEK_OUTER].x().toDouble()
                            )
                            if (span > bestSpan) {
                                bestSpan = span
                                bestIdx = i
                            }
                        }
                    }
                    val chosenLm = faces[bestIdx].map { it.x().toDouble() to it.y().toDouble() }
                    val blendMap = HashMap<String, Double>()
                    val allBlends = result.faceBlendshapes()
                    if (allBlends.isPresent && bestIdx < allBlends.get().size) {
                        for (cat in allBlends.get()[bestIdx]) {
                            blendMap[cat.categoryName()] = cat.score().toDouble()
                        }
                    }
                    val evidence = FaceEyeEvidenceEvaluator.fromLandmarksAndBlendshapes(
                        landmarks = chosenLm,
                        blendshapes = blendMap,
                    )
                    Log.i(
                        TAG,
                        "Still ${jpegFile.name}: faces=${faces.size} eye=${evidence.eyeState} " +
                            "reason=${evidence.reason} faceW=${evidence.faceWidthRatio?.let { "%.3f".format(it) }} " +
                            "profile=${evidence.profileOffsetRatio?.let { "%.3f".format(it) }} " +
                            "blinkL=${blendMap["eyeBlinkLeft"]?.let { "%.2f".format(it) }} " +
                            "blinkR=${blendMap["eyeBlinkRight"]?.let { "%.2f".format(it) }} " +
                            "inferMs=${"%.1f".format(elapsedMs)}"
                    )
                    evidence
                }
            }
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private fun decodeUprightBitmap(jpegFile: File, maxEdgePx: Int): Bitmap? {
        if (!jpegFile.isFile || !jpegFile.canRead()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(jpegFile.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / (sample * 2) >= maxEdgePx) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeFile(
            jpegFile.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        ) ?: return null

        val orientation = runCatching {
            ExifInterface(jpegFile.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return decoded
        }
        val upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (upright !== decoded) decoded.recycle()
        return upright
    }

    private fun loadModelBuffer(modelFile: File): ByteBuffer = synchronized(bufferLock) {
        val path = modelFile.absolutePath
        val existing = cachedModelBuffer
        if (existing != null && cachedModelPath == path) {
            return@synchronized existing.duplicate().apply { rewind() }
        }
        val bytes = FileInputStream(modelFile).use { it.readBytes() }
        val direct = ByteBuffer.allocateDirect(bytes.size)
        direct.put(bytes)
        direct.rewind()
        cachedModelPath = path
        cachedModelBuffer = direct
        direct.duplicate().apply { rewind() }
    }

    private fun createLandmarker(modelFile: File): FaceLandmarker {
        val t0 = SystemClock.elapsedRealtimeNanos()
        val direct = loadModelBuffer(modelFile)
        val base = BaseOptions.builder()
            .setModelAssetBuffer(direct)
            .setDelegate(Delegate.CPU)
            .build()
        val options = FaceLandmarker.FaceLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.IMAGE)
            .setNumFaces(2)
            .setOutputFaceBlendshapes(true)
            .setMinFaceDetectionConfidence(0.5f)
            .setMinFacePresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .build()
        return FaceLandmarker.createFromOptions(appContext, options).also {
            val initMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
            Log.i(TAG, "FaceLandmarker initialized (CPU) initMs=${"%.1f".format(initMs)} bytes=${direct.capacity()}")
        }
    }

    fun close() {
        runner.close { it.close() }
        synchronized(bufferLock) {
            cachedModelBuffer = null
            cachedModelPath = null
        }
    }

    companion object {
        private const val TAG = "MediaPipeFaceEye"
    }
}
