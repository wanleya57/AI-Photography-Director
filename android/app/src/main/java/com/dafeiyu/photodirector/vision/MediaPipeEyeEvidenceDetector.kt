package com.dafeiyu.photodirector.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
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
 * Uses a 3-stage high-resolution strategy to overcome BlazeFace Short-Range (`192x192`) misses
 * on 2-3 m half-body portraits while preserving honest full-frame `faceWidthRatio` gating:
 *   1. Full upright frame (fast path for close-ups / selfies);
 *   2. Pose-guided high-res head ROI via `BitmapRegionDecoder` (zero full-res OOM);
 *   3. Overlapping high-res portrait scan tiles via `BitmapRegionDecoder` (for manual/timed stills).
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

    fun detectFromJpeg(
        modelFile: File,
        jpegFile: File,
        hintHeadRoi: UprightCropRect? = null,
        maxEdgePx: Int = 1024,
    ): FaceEvidence {
        if (!jpegFile.isFile || !jpegFile.canRead()) {
            return FaceEvidence(EyeState.UNKNOWN, reason = "LOW_CONFIDENCE")
        }
        val t0 = SystemClock.elapsedRealtimeNanos()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(jpegFile.absolutePath, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) {
            return FaceEvidence(EyeState.UNKNOWN, reason = "LOW_CONFIDENCE")
        }
        val exifOrientation = runCatching {
            ExifInterface(jpegFile.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val rotDeg = exifToQuarterTurnDegrees(exifOrientation)

        // Stage 1: Full upright frame (fast path for close-ups / selfies)
        val fullBmp = decodeUprightFullBitmap(jpegFile, rawW, rawH, exifOrientation, maxEdgePx)
            ?: return FaceEvidence(EyeState.UNKNOWN, reason = "LOW_CONFIDENCE")
        var bestFallback: FaceEvidence? = null
        try {
            val fullRes = runOnBitmap(modelFile, fullBmp, cropWidthNorm = 1.0)
            if (fullRes != null && fullRes.evidence.reason != "NO_FACE") {
                if (fullRes.evidence.eyeState != EyeState.UNKNOWN || fullRes.evidence.reason != "FACE_TOO_SMALL") {
                    logHit(jpegFile.name, "full", rawW, rawH, rotDeg, fullRes, t0)
                    return fullRes.evidence
                }
                bestFallback = fullRes.evidence
            }
        } finally {
            if (!fullBmp.isRecycled) fullBmp.recycle()
        }

        // Stage 2 & 3: High-resolution region crops directly from the original JPEG via BitmapRegionDecoder
        if (rotDeg != null) {
            val decoder = runCatching {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(jpegFile.absolutePath, false)
            }.getOrNull()
            if (decoder != null) {
                try {
                    val candidates = ArrayList<Pair<String, UprightCropRect>>(8)
                    if (hintHeadRoi != null) {
                        candidates.add("pose_roi" to hintHeadRoi)
                    }
                    FaceEyeEvidenceEvaluator.DEFAULT_PORTRAIT_SCAN_TILES.forEachIndexed { idx, tile ->
                        candidates.add("tile_$idx" to tile)
                    }
                    for ((stageName, roi) in candidates) {
                        val cropBmp = decodeUprightRegion(decoder, roi, rawW, rawH, exifOrientation, rotDeg)
                            ?: continue
                        val res = try {
                            runOnBitmap(modelFile, cropBmp, cropWidthNorm = roi.width)
                        } finally {
                            if (!cropBmp.isRecycled) cropBmp.recycle()
                        } ?: continue

                        val ev = res.evidence
                        if (ev.reason != "NO_FACE") {
                            if (ev.eyeState != EyeState.UNKNOWN) {
                                logHit(jpegFile.name, stageName, rawW, rawH, rotDeg, res, t0)
                                return ev
                            }
                            if (bestFallback == null || (ev.faceWidthRatio ?: 0.0) > (bestFallback.faceWidthRatio ?: 0.0)) {
                                bestFallback = ev
                            }
                        }
                    }
                } finally {
                    runCatching { decoder.recycle() }
                }
            }
        }

        val elapsedMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
        val finalEvidence = bestFallback ?: FaceEvidence(EyeState.UNKNOWN, reason = "NO_FACE")
        Log.i(
            TAG,
            "Still ${jpegFile.name}: stage=fallback raw=${rawW}x${rawH} rot=$rotDeg " +
                "eye=${finalEvidence.eyeState} reason=${finalEvidence.reason} " +
                "faceW=${finalEvidence.faceWidthRatio?.let { "%.3f".format(it) }} " +
                "inferMs=${"%.1f".format(elapsedMs)}"
        )
        return finalEvidence
    }

    private data class DetectionSummary(
        val evidence: FaceEvidence,
        val facesCount: Int,
        val blinkL: Double?,
        val blinkR: Double?,
    )

    private fun runOnBitmap(
        modelFile: File,
        bmp: Bitmap,
        cropWidthNorm: Double,
    ): DetectionSummary? {
        val mpImage = BitmapImageBuilder(bmp).build()
        val outcome = runner.run(
            createEngine = { createLandmarker(modelFile) },
            closeEngine = { it.close() },
            infer = { engine, _ -> engine.detect(mpImage) },
        )
        val result = when (outcome) {
            is PoseDelegateRunner.Outcome.Failed -> {
                Log.w(TAG, "FaceLandmarker failed: ${outcome.reason}")
                return null
            }
            is PoseDelegateRunner.Outcome.Success -> outcome.value
        }
        val faces = result.faceLandmarks()
        if (faces.isEmpty()) {
            return DetectionSummary(
                evidence = FaceEvidence(EyeState.UNKNOWN, reason = "NO_FACE"),
                facesCount = 0,
                blinkL = null,
                blinkR = null,
            )
        }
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
            cropWidthNorm = cropWidthNorm,
        )
        return DetectionSummary(
            evidence = evidence,
            facesCount = faces.size,
            blinkL = blendMap["eyeBlinkLeft"],
            blinkR = blendMap["eyeBlinkRight"],
        )
    }

    private fun logHit(
        fileName: String,
        stage: String,
        rawW: Int,
        rawH: Int,
        rotDeg: Int?,
        summary: DetectionSummary,
        startNs: Long,
    ) {
        val elapsedMs = (SystemClock.elapsedRealtimeNanos() - startNs) / 1e6
        val ev = summary.evidence
        Log.i(
            TAG,
            "Still $fileName: stage=$stage raw=${rawW}x${rawH} rot=$rotDeg faces=${summary.facesCount} " +
                "eye=${ev.eyeState} reason=${ev.reason} " +
                "faceW=${ev.faceWidthRatio?.let { "%.3f".format(it) }} " +
                "profile=${ev.profileOffsetRatio?.let { "%.3f".format(it) }} " +
                "blinkL=${summary.blinkL?.let { "%.2f".format(it) }} " +
                "blinkR=${summary.blinkR?.let { "%.2f".format(it) }} " +
                "inferMs=${"%.1f".format(elapsedMs)}"
        )
    }

    private fun decodeUprightFullBitmap(
        jpegFile: File,
        rawW: Int,
        rawH: Int,
        exifOrientation: Int,
        maxEdgePx: Int,
    ): Bitmap? {
        var sample = 1
        val longest = maxOf(rawW, rawH)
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
        return rotateByExif(decoded, exifOrientation)
    }

    private fun decodeUprightRegion(
        decoder: BitmapRegionDecoder,
        roi: UprightCropRect,
        rawW: Int,
        rawH: Int,
        exifOrientation: Int,
        rotDeg: Int,
        targetMaxEdgePx: Int = 640,
    ): Bitmap? {
        val rawRect = FaceEyeEvidenceEvaluator.uprightNormRectToRawPixels(roi, rawW, rawH, rotDeg)
        val regionW = rawRect.right - rawRect.left
        val regionH = rawRect.bottom - rawRect.top
        if (regionW < 32 || regionH < 32) return null
        var sample = 1
        val longest = maxOf(regionW, regionH)
        while (longest / (sample * 2) >= targetMaxEdgePx) {
            sample *= 2
        }
        val decoded = runCatching {
            decoder.decodeRegion(
                Rect(rawRect.left, rawRect.top, rawRect.right, rawRect.bottom),
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            )
        }.getOrNull() ?: return null
        return rotateByExif(decoded, exifOrientation)
    }

    private fun exifToQuarterTurnDegrees(orientation: Int): Int? = when (orientation) {
        ExifInterface.ORIENTATION_NORMAL, ExifInterface.ORIENTATION_UNDEFINED -> 0
        ExifInterface.ORIENTATION_ROTATE_90 -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> null
    }

    private fun rotateByExif(decoded: Bitmap, orientation: Int): Bitmap {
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
            .setMinFaceDetectionConfidence(0.35f)
            .setMinFacePresenceConfidence(0.35f)
            .setMinTrackingConfidence(0.35f)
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
