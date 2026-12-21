package com.dafeiyu.photodirector.director

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.dafeiyu.photodirector.capture.YuvToJpeg
import com.dafeiyu.photodirector.capture.YuvToRgb
import com.dafeiyu.photodirector.vision.LumaQuality
import com.dafeiyu.photodirector.vision.TechnicalShotSelector
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * Device-side asset manager for full-body subject photos (`ACTION_OPEN_DOCUMENT`, zero storage
 * permissions needed across Android 8–15) and upright `P_CANONICAL_NORM` empty-scene snapshots.
 *
 * Stored under `files/preview_assets/` so preview artifacts stay isolated from `files/captures/`.
 */
class PreviewAssetStore(private val assetsDir: File) {

    constructor(context: Context) : this(File(context.filesDir, "preview_assets"))

    fun dir(): File = assetsDir.apply { mkdirs() }

    /**
     * Imports a user-selected subject photo via SAF `Uri`, applies EXIF orientation upright,
     * downscales to at most [maxEdgePx], and writes a clean JPEG under `files/preview_assets/`.
     */
    fun importSubjectPhoto(
        context: Context,
        uri: Uri,
        maxEdgePx: Int = 1600,
    ): SubjectPhotoAsset {
        dir()
        val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException("无法读取所选照片")
        if (rawBytes.isEmpty()) throw IllegalStateException("所选照片内容为空")

        val exifOrientation = runCatching {
            ExifInterface(rawBytes.inputStream()).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IllegalStateException("无法解析所选图片尺寸")
        }
        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / (sample * 2) >= maxEdgePx) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeByteArray(
            rawBytes,
            0,
            rawBytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: throw IllegalStateException("无法解码所选图片")

        val oriented = applyExifTransform(decoded, exifOrientation)
        if (oriented !== decoded) decoded.recycle()

        val scaled = scaleDownIfNeeded(oriented, maxEdgePx)
        if (scaled !== oriented) oriented.recycle()

        val jpegOut = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 92, jpegOut)
        val outW = scaled.width
        val outH = scaled.height
        scaled.recycle()

        val jpegBytes = jpegOut.toByteArray()
        val sha = sha256Hex(jpegBytes)
        val assetId = "subj-${sha.take(10)}"
        val file = File(dir(), "subject_${sha.take(10)}.jpg")
        file.writeBytes(jpegBytes)
        return SubjectPhotoAsset(
            assetId = assetId,
            filePath = file.absolutePath,
            sha256 = sha,
            width = outW,
            height = outH,
            importedAtMs = System.currentTimeMillis(),
        )
    }

    /**
     * Saves an upright `P_CANONICAL_NORM` empty-scene reference snapshot directly from the active
     * Camera2 YUV analysis frame without touching `files/captures/index.jsonl`.
     */
    fun saveSceneSnapshot(
        yuvFrame: YuvToJpeg.YuvFrame,
        rotationDegreesCw: Int,
        cameraEpochId: String,
        geometryRevision: Long,
    ): SceneSnapshotAsset {
        dir()
        val upright = YuvToRgb.toRotatedArgbPixels(yuvFrame, rotationDegreesCw)
        val bmp = Bitmap.createBitmap(upright.pixels, upright.width, upright.height, Bitmap.Config.ARGB_8888)
        val jpegOut = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 92, jpegOut)
        bmp.recycle()

        val jpegBytes = jpegOut.toByteArray()
        val sha = sha256Hex(jpegBytes)
        val assetId = "scene-${sha.take(10)}"
        val file = File(dir(), "scene_${sha.take(10)}.jpg")
        file.writeBytes(jpegBytes)
        return SceneSnapshotAsset(
            assetId = assetId,
            filePath = file.absolutePath,
            sha256 = sha,
            width = upright.width,
            height = upright.height,
            cameraEpochId = cameraEpochId,
            geometryRevision = geometryRevision,
            capturedAtMs = System.currentTimeMillis(),
        )
    }

    /**
     * Computes real Laplacian sharpness & exposure clipping on a saved still JPEG at a fast
     * downsampled resolution (~320px long edge) for on-device [TechnicalShotSelector].
     */
    fun evaluateSavedStillQuality(jpegFile: File, maxEdgePx: Int = 320): LumaQuality? {
        if (!jpegFile.isFile || !jpegFile.canRead()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(jpegFile.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / (sample * 2) >= maxEdgePx) {
            sample *= 2
        }
        val bmp = BitmapFactory.decodeFile(
            jpegFile.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        ) ?: return null
        return try {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            TechnicalShotSelector.computeArgbQuality(pixels, w, h)
        } finally {
            bmp.recycle()
        }
    }

    private fun applyExifTransform(bitmap: Bitmap, orientation: Int): Bitmap {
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
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap, maxEdgePx: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxEdgePx) return bitmap
        val scale = maxEdgePx.toFloat() / longest.toFloat()
        val dstW = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val dstH = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, dstW, dstH, true)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
