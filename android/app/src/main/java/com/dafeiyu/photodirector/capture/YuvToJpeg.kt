package com.dafeiyu.photodirector.capture

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import java.io.ByteArrayOutputStream

/**
 * ARCore CPU image（YUV_420_888）转 JPEG（对应 F05 独占路径）。
 *
 * 只做格式转换，不改变像素方向；方向由调用方用 JPEG_ORIENTATION 表达。
 * 先复制 plane 再关闭 Image，避免把 Image 生命周期带出 GL 线程。
 */
object YuvToJpeg {

    data class YuvFrame(
        val width: Int,
        val height: Int,
        val y: ByteArray,
        val u: ByteArray,
        val v: ByteArray,
        val yRowStride: Int,
        val uvRowStride: Int,
        val uvPixelStride: Int
    )

    fun copyFrom(image: android.media.Image): YuvFrame? {
        if (image.format != ImageFormat.YUV_420_888) return null
        val planes = image.planes
        if (planes.size < 3) return null
        fun copy(p: android.media.Image.Plane): ByteArray {
            val buf = p.buffer
            return ByteArray(buf.remaining()).also { buf.get(it) }
        }
        return YuvFrame(
            width = image.width,
            height = image.height,
            y = copy(planes[0]),
            u = copy(planes[1]),
            v = copy(planes[2]),
            yRowStride = planes[0].rowStride,
            uvRowStride = planes[1].rowStride,
            uvPixelStride = planes[1].pixelStride
        )
    }

    /** 生成 NV21（Y + VU 交错），再交给系统编码器；失败返回 null。 */
    fun encode(frame: YuvFrame, quality: Int = 92): ByteArray? {
        val w = frame.width
        val h = frame.height
        if (w <= 0 || h <= 0 || w % 2 != 0 || h % 2 != 0) return null
        val ySize = w * h
        val chromaSize = (w / 2) * (h / 2)
        // 最后一行的 plane 可能被裁剪（只剩 width/2 字节），不能要求整行 stride 都存在。
        if (frame.y.size < (h - 1) * frame.yRowStride + w) return null
        if (frame.uvRowStride <= 0 || frame.uvPixelStride <= 0) return null

        val nv21 = ByteArray(ySize + chromaSize * 2)
        for (row in 0 until h) {
            System.arraycopy(frame.y, row * frame.yRowStride, nv21, row * w, w)
        }
        var pos = ySize
        val uvStride = frame.uvPixelStride
        for (row in 0 until h / 2) {
            val rowBase = row * frame.uvRowStride
            for (col in 0 until w / 2) {
                val idx = rowBase + col * uvStride
                // 越界的最后一行色度用中性值补齐，避免整张 CPU still 直接失败。
                nv21[pos++] = if (idx < frame.v.size) frame.v[idx] else 128.toByte()
                nv21[pos++] = if (idx < frame.u.size) frame.u[idx] else 128.toByte()
            }
        }
        return try {
            val out = ByteArrayOutputStream()
            YuvImage(nv21, ImageFormat.NV21, w, h, null)
                .compressToJpeg(Rect(0, 0, w, h), quality, out)
            out.toByteArray()
        } catch (t: Throwable) {
            null
        }
    }
}
