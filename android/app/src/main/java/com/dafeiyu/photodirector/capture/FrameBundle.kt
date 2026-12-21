package com.dafeiyu.photodirector.capture

/**
 * A04：01 → B/C 的本地帧合同。
 *
 * `FrameBundle` 只保存当前帧的不可变数值快照；`ImageLease` 单独传递，不进入
 * 任何 JSON/网络序列化。字段口径见：
 * - contracts/local_frame_bundle.sample.json
 * - docs/specifications/r12/02_Markdown技术规范/11_统一接口与数据协议.md
 *
 * 这里不复制 `AnalysisFrame.yuvFrame` 的字节；B/C 共享同一帧时用 lease 引用计数，
 * 需要独立副本时由消费端显式复制。帧对象和 Image 都不得跨线程延迟读取。
 */
object FrameCaptureModes {
    const val CAMERA2_ONLY = "CAMERA2_ONLY"
    const val SHARED_AR = "SHARED_AR"
    const val AR_EXCLUSIVE_HANDOFF = "AR_EXCLUSIVE_HANDOFF"
}

object ObservationPurposes {
    const val ANALYSIS = "ANALYSIS"
    const val GUIDANCE = "GUIDANCE"
    const val CAPTURE = "CAPTURE"
    const val RECONCILE = "RECONCILE"
}

data class FrameTiming(
    val sensorExposureStartNs: Long? = null,
    val imageTimeNs: Long? = null,
    val clockId: String,
    /** ARCore Frame.getTimestamp；只有 arClockId 明确时才可与其它时间点比较。 */
    val arFrameTimeNs: Long? = null,
    /** ARCore Frame.getAndroidCameraTimestamp；不能直接与 DEVICE_MONOTONIC 相减。 */
    val arAndroidCameraTimeNs: Long? = null,
    val arClockId: String? = null,
    val exposureDurationNs: Long? = null,
    val rollingShutterSkewNs: Long? = null,
    val readoutTimeNs: Long? = null,
    val poseReferenceTimeNs: Long? = null,
    val poseReferenceKind: String = "UNKNOWN",
    val outputTimestampBase: String = "SENSOR",
    val iso: Int? = null,
    val aeState: String? = null,
    val afState: String? = null,
    val awbState: String? = null,
) {
    init {
        require(clockId.isNotBlank()) { "clockId must not be blank" }
        require(sensorExposureStartNs == null || sensorExposureStartNs >= 0L)
        require(imageTimeNs == null || imageTimeNs >= 0L)
        require(arFrameTimeNs == null || arFrameTimeNs >= 0L)
        require(arAndroidCameraTimeNs == null || arAndroidCameraTimeNs >= 0L)
        require(arClockId == null || arClockId.isNotBlank())
        require(exposureDurationNs == null || exposureDurationNs >= 0L)
        require(rollingShutterSkewNs == null || rollingShutterSkewNs >= 0L)
        require(readoutTimeNs == null || readoutTimeNs >= 0L)
        require(poseReferenceTimeNs == null || poseReferenceTimeNs >= 0L)
        require(iso == null || iso >= 0)
    }

    companion object {
        fun from(frame: AnalysisFrame): FrameTiming = FrameTiming(
            // Camera2 analysis Image.timestamp is an image time, not SENSOR_EXPOSURE_TIME.
            sensorExposureStartNs = null,
            imageTimeNs = frame.timestampNs,
            clockId = frame.clockId,
            exposureDurationNs = null,
            rollingShutterSkewNs = null,
            poseReferenceTimeNs = null,
            poseReferenceKind = "UNKNOWN",
            outputTimestampBase = "SENSOR",
        )
    }
}

data class FrameAssociation(
    val method: String,
    val sourceTimeNs: Long? = null,
    /** 同一时钟域内的有符号差值；跨域或未知时必须为 null。 */
    val deltaNs: Long? = null,
    val uncertaintyNs: Long? = null,
    val freshness: String = "UNKNOWN",
    val valid: Boolean = false,
    val reasonCode: String? = null,
) {
    init {
        require(method.isNotBlank()) { "association method must not be blank" }
        require(sourceTimeNs == null || sourceTimeNs >= 0L)
        require(uncertaintyNs == null || uncertaintyNs >= 0L)
    }

    companion object {
        fun sameCapture(sourceTimeNs: Long? = null): FrameAssociation = FrameAssociation(
            method = "SAME_CAPTURE",
            sourceTimeNs = sourceTimeNs,
            deltaNs = 0L,
            uncertaintyNs = 0L,
            freshness = "FRESH",
            valid = true,
        )

        fun unavailable(reasonCode: String): FrameAssociation = FrameAssociation(
            method = "UNAVAILABLE",
            freshness = "UNKNOWN",
            valid = false,
            reasonCode = reasonCode,
        )
    }
}

data class FrameAssociations(
    val image: FrameAssociation,
    val pose: FrameAssociation = FrameAssociation.unavailable("NO_AR_SESSION"),
    val imu: FrameAssociation = FrameAssociation.unavailable("W1_NOT_WIRED"),
    val depth: FrameAssociation = FrameAssociation.unavailable("DEPTH_DISABLED_P0"),
) {
    companion object {
        fun imageOnly(imageTimeNs: Long? = null): FrameAssociations = FrameAssociations(
            image = FrameAssociation.sameCapture(imageTimeNs),
            pose = FrameAssociation.unavailable("NO_AR_SESSION"),
            imu = FrameAssociation.unavailable("W1_NOT_WIRED"),
            depth = FrameAssociation.unavailable("DEPTH_DISABLED_P0"),
        )
    }
}

data class FrameQuality(
    val lowLight: Double? = null,
    val motionBlur: Double? = null,
    val trackingState: String? = null,
) {
    init {
        require(lowLight == null || lowLight in 0.0..1.0)
        require(motionBlur == null || motionBlur >= 0.0)
    }
}

data class FrameBundle(
    val frame: AnalysisFrame,
    val deviceSessionId: String,
    val calibrationEpochId: String,
    val arSessionEpochId: String? = null,
    val captureMode: String = FrameCaptureModes.CAMERA2_ONLY,
    val observationPurpose: String = ObservationPurposes.ANALYSIS,
    val observationRequestId: String? = null,
    val timing: FrameTiming,
    val associations: FrameAssociations,
    val quality: FrameQuality? = null,
    val trackingState: String? = null,
) {
    init {
        require(deviceSessionId.isNotBlank()) { "deviceSessionId must not be blank" }
        require(calibrationEpochId.isNotBlank()) { "calibrationEpochId must not be blank" }
        require(captureMode.isNotBlank()) { "captureMode must not be blank" }
        require(observationPurpose.isNotBlank()) { "observationPurpose must not be blank" }
        require(observationRequestId == null || observationRequestId.isNotBlank())
    }

    val frameId: String get() = frame.frameId
    val cameraSessionEpochId: String get() = frame.cameraSessionEpochId
    val geometry: FrameGeometry get() = frame.geometry

    /** 只包含可序列化数值，不包含 ImageLease / ByteArray / Image 引用。 */
    fun logSummary(): String = buildString {
        append("frame_id=").append(frameId)
        append(" device_session=").append(deviceSessionId)
        append(" camera_epoch=").append(cameraSessionEpochId)
        append(" calibration_epoch=").append(calibrationEpochId)
        append(" ar_epoch=").append(arSessionEpochId ?: "null")
        append(" mode=").append(captureMode)
        append(" purpose=").append(observationPurpose)
        append(" request=").append(observationRequestId ?: "null")
        append(" image_time_ns=").append(timing.imageTimeNs ?: "null")
        append(" clock=").append(timing.clockId)
        append(" geometry=").append(geometry.width).append('x').append(geometry.height)
        append(" orientation=").append(geometry.orientationDegrees)
        append(" mirrored=").append(geometry.mirrored)
        append(" mapping=").append(geometry.mappingToCanonical.kind)
        append(':').append(geometry.mappingToCanonical.valid)
        append(" mapping_evidence=").append(geometry.mappingEvidence ?: "UNKNOWN")
        append(" intrinsics=").append(if (geometry.intrinsics != null) "true" else "false")
    }

    companion object {
        fun from(
            frame: AnalysisFrame,
            deviceSessionId: String,
            calibrationEpochId: String,
            arSessionEpochId: String? = null,
            captureMode: String = FrameCaptureModes.CAMERA2_ONLY,
            observationPurpose: String = ObservationPurposes.ANALYSIS,
            observationRequestId: String? = null,
            associations: FrameAssociations = FrameAssociations.imageOnly(frame.timestampNs),
            timing: FrameTiming = FrameTiming.from(frame),
            quality: FrameQuality? = null,
            trackingState: String? = null,
        ): FrameBundle = FrameBundle(
            frame = frame,
            deviceSessionId = deviceSessionId,
            calibrationEpochId = calibrationEpochId,
            arSessionEpochId = arSessionEpochId,
            captureMode = captureMode,
            observationPurpose = observationPurpose,
            observationRequestId = observationRequestId,
            timing = timing,
            associations = associations,
            quality = quality,
            trackingState = trackingState,
        )
    }
}

/** 消费端只能拿到 bundle + lease；lease 不进入 FrameBundle 自身。 */
fun interface FrameBundleListener {
    /**
     * 每帧最多回调一次。消费者必须在 finally 中调用 [lease.close]；
     * 若要异步持有，可先 [ImageLease.retain] 再关闭本次引用。
     */
    fun onAnalysisFrame(bundle: FrameBundle, lease: ImageLease)
}
