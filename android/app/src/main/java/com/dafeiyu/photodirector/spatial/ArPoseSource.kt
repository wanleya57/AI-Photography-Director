package com.dafeiyu.photodirector.spatial

/**
 * B01: Read-only ARCore pose observation source contract.
 *
 * Responsibility boundary: supplies pose, anchor, and tracking evidence only.
 * Implementations MUST NEVER open a production camera session or trigger shutter.
 */
enum class TrackingStatus {
    TRACKING,
    PAUSED,
    STOPPED,
    UNKNOWN,
}

enum class CapturePipelineMode {
    ARCORE_SHARED,
    CAMERA2_ONLY,
}

data class Pose6D(
    val tx: Double,
    val ty: Double,
    val tz: Double,
    val qx: Double,
    val qy: Double,
    val qz: Double,
    val qw: Double,
) {
    fun toSe3(): Se3Transform =
        Se3Transform.fromQuaternionTranslation(qx, qy, qz, qw, Vec3(tx, ty, tz))
}

data class ArPoseSample(
    val frameId: String,
    val timestampNs: Long,
    val clockId: String,
    val trackingStatus: TrackingStatus,
    val cameraPoseWorld: Pose6D?,
    val anchorId: String?,
    val anchorPoseWorld: Pose6D?,
    val arSessionEpochId: String,
    val mapEpochId: String,
    val depthDisabled: Boolean = true,
)

interface ArPoseSource {
    val deviceId: String
    val deviceSessionId: String
    val pipelineMode: CapturePipelineMode

    /** Returns the latest associated pose sample, or null if unavailable. */
    fun latestSample(): ArPoseSample?

    /** Registers a read-only listener for pose updates. */
    fun setListener(listener: ((ArPoseSample) -> Unit)?)
}
