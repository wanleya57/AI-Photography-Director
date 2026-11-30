package com.dafeiyu.photodirector.capture

import java.io.File

/**
 * 一次 still 请求在设备内的临时状态。
 * 不进入网络、不持有 Image；只保存已经复制的字节与 CaptureResult 元数据。
 */
data class PendingCapture(
    val captureId: String,
    val cameraId: String,
    val width: Int,
    val height: Int,
    val jpegOrientation: Int,
    val captureMode: String = "",
    val requestedAtNs: Long = System.nanoTime(),
    var sensorTimestampNs: Long = 0L,
    var exposureTimeNs: Long = 0L,
    var iso: Int = 0,
    var resultDone: Boolean = false,
    var bytes: ByteArray? = null,
    // A02：与 ARCore frame 的时间关联（仅 AR 拍照路径使用）
    var arAndroidCameraTsNs: Long = 0L,
    var arFrameTsNs: Long = 0L,
    var requestElapsedNs: Long = 0L,
    var stillMinusArCamNs: Long = 0L,
    var arFrameAgeNs: Long = 0L,
    var arAssociationValid: Boolean = false
)

/** 落盘完成后的成片记录，字段对齐 11 号 CaptureArtifact 的本地子集。 */
data class StillRecord(
    val captureId: String,
    val file: File,
    val sha256: String,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val jpegOrientation: Int,
    val sensorTimestampNs: Long,
    val exposureTimeNs: Long,
    val iso: Int,
    val cameraId: String,
    val capturedAtUtc: String,
    val captureMode: String = "",
    val arAndroidCameraTsNs: Long = 0L,
    val arFrameTsNs: Long = 0L,
    val stillMinusArCamNs: Long = 0L,
    val arFrameAgeNs: Long = 0L,
    val arAssociationValid: Boolean = false
)
