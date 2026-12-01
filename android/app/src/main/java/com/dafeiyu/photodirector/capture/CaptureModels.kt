package com.dafeiyu.photodirector.capture

import java.io.File

/**
 * 一次 still 请求在设备内的临时状态（对应复审 F07/F09/F11）。
 *
 * 约定：
 * - 时间戳一律可空，用 null 表示“未知”；不再用 0 兼任缺失值；
 * - 只有 matchValid=true 才是“已证实的正式原图”；
 * - 不持有 android.media.Image，只保存已复制的字节与 CaptureResult 元数据。
 */
data class PendingCapture(
    val captureId: String,
    val cameraId: String,
    /** ImageReader / 请求尺寸，不是解码后的 JPEG 尺寸。 */
    val width: Int,
    val height: Int,
    val jpegOrientation: Int,
    val captureMode: String = "",
    val sessionEpoch: Long = 0L,
    val requestedAtNs: Long = System.nanoTime(),
    var sensorTimestampNs: Long? = null,
    var imageTimestampNs: Long? = null,
    var matchMethod: String = "NONE",
    var matchDeltaNs: Long? = null,
    var matchValid: Boolean = false,
    var matchReason: String? = "PENDING",
    var exposureTimeNs: Long? = null,
    var iso: Int? = null,
    var aeState: Int? = null,
    var afState: Int? = null,
    var awbState: Int? = null,
    var resultDone: Boolean = false,
    var bytes: ByteArray? = null,
    // AR 路径：与 ARCore frame 的时间关联（仅 SharedAR 使用）
    var arAndroidCameraTsNs: Long? = null,
    var arFrameTsNs: Long? = null,
    var stillMinusArCamNs: Long? = null,
    var arFrameAgeNs: Long? = null,
    var arAssociationValid: Boolean = false,
    var arAssociationReason: String? = null,
    var arTrackingState: String? = null
)

/** 落盘完成后的成片记录，字段对齐 11 号 CaptureArtifact 的本地子集。 */
data class StillRecord(
    val captureId: String,
    val file: File,
    val sha256: String,
    val sizeBytes: Long,
    /** ImageReader / 请求尺寸 */
    val width: Int,
    val height: Int,
    /** 解码后的真实 JPEG 像素尺寸（HAL 可能旋转/裁剪） */
    val actualWidth: Int,
    val actualHeight: Int,
    val jpegOrientation: Int,
    val sensorTimestampNs: Long?,
    val imageTimestampNs: Long?,
    val matchMethod: String,
    val matchDeltaNs: Long?,
    val matchValid: Boolean,
    val matchReason: String?,
    val exposureTimeNs: Long?,
    val iso: Int?,
    val aeState: Int?,
    val afState: Int?,
    val cameraId: String,
    val capturedAtUtc: String,
    val captureMode: String = "",
    val sessionEpoch: Long = 0L,
    /** PERSISTED / FILE_ONLY_INDEX_FAILED / UNKNOWN_OUTCOME */
    val persistenceState: String = "PERSISTED",
    /** APPENDED / FAILED / SKIPPED */
    val indexState: String = "APPENDED",
    val arAndroidCameraTsNs: Long? = null,
    val arFrameTsNs: Long? = null,
    val stillMinusArCamNs: Long? = null,
    val arFrameAgeNs: Long? = null,
    val arAssociationValid: Boolean = false,
    val arAssociationReason: String? = null,
    val arTrackingState: String? = null
)
