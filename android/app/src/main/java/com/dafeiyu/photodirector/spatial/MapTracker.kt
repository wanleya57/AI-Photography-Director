package com.dafeiyu.photodirector.spatial

/**
 * B04 / F01: Local reference frame tracker (MapTracker) and SpatialSceneSnapshot.
 *
 * Fixes F01 defects:
 * - Rejects blank device/session/frame/clock/arSessionEpoch identities (never emits
 *   metricPoseValid=true with blank identity).
 * - Separately validates anchor tracking status from camera tracking status.
 * - Rebuilds reference timestamp & epoch cleanly whenever mapEpochId, arSessionEpochId,
 *   or anchorId changes.
 */
data class MapIdentity(
    val deviceId: String,
    val deviceSessionId: String,
    val arSessionEpochId: String,
    val mapEpochId: String,
    val anchorId: String,
) {
    fun isValid(): Boolean =
        deviceId.isNotBlank() &&
            deviceSessionId.isNotBlank() &&
            arSessionEpochId.isNotBlank() &&
            mapEpochId.isNotBlank() &&
            anchorId.isNotBlank()
}

data class SpatialSceneSnapshot(
    val frameId: String,
    val timestampNs: Long,
    val clockId: String,
    val pipelineMode: CapturePipelineMode,
    val trackingStatus: TrackingStatus,
    val mapIdentity: MapIdentity?,
    val tMapFromCameraAr: Se3Transform?,
    val metricPoseValid: Boolean,
    val referenceTimestampNs: Long?,
    val invalidationReason: String? = null,
)

class MapTracker(
    private val deviceId: String,
    private val deviceSessionId: String,
) {
    private var lastAnchorId: String? = null
    private var lastArEpochId: String? = null
    private var lastMapEpochId: String? = null
    private var mapEpochCounter: Int = 0
    private var referenceTimestampNs: Long? = null
    private var lastClockId: String? = null
    private var lastTimestampNs: Long? = null

    fun reset() {
        lastAnchorId = null
        lastArEpochId = null
        lastMapEpochId = null
        referenceTimestampNs = null
        lastClockId = null
        lastTimestampNs = null
    }

    fun update(
        sample: ArPoseSample,
        pipelineMode: CapturePipelineMode,
        anchorTrackingStatus: TrackingStatus = TrackingStatus.UNKNOWN,
    ): SpatialSceneSnapshot {
        fun invalid(reason: String, tracking: TrackingStatus = sample.trackingStatus) =
            SpatialSceneSnapshot(
                sample.frameId, sample.timestampNs, sample.clockId, pipelineMode,
                tracking, null, null, false, referenceTimestampNs, reason,
            )

        if (deviceId.isBlank() || deviceSessionId.isBlank() ||
            sample.frameId.isBlank() || sample.clockId.isBlank() || sample.timestampNs < 0L
        ) return invalid("IDENTITY_INVALID", TrackingStatus.UNKNOWN)

        if (pipelineMode == CapturePipelineMode.CAMERA2_ONLY) {
            return invalid("CAMERA2_ONLY_NO_METRIC_POSE", TrackingStatus.UNKNOWN)
        }
        if (sample.trackingStatus != TrackingStatus.TRACKING) return invalid("CAMERA_TRACKING_NOT_ACTIVE")
        if (anchorTrackingStatus != TrackingStatus.TRACKING) return invalid("ANCHOR_TRACKING_NOT_ACTIVE")

        val camWorld = sample.cameraPoseWorld
        val anchorWorld = sample.anchorPoseWorld
        val anchorId = sample.anchorId
        if (camWorld == null || anchorWorld == null || anchorId.isNullOrBlank() ||
            sample.arSessionEpochId.isBlank()
        ) return invalid("ANCHOR_OR_CAMERA_POSE_MISSING")

        val previousTimestamp = lastTimestampNs
        if (sample.arSessionEpochId == lastArEpochId &&
            (sample.clockId != lastClockId || (previousTimestamp != null && sample.timestampNs <= previousTimestamp))
        ) return invalid("CLOCK_CHANGED_OR_FRAME_STALE")

        val tMapFromCam = try {
            Se3Transform.relative(anchorWorld.toSe3(), camWorld.toSe3())
        } catch (_: IllegalArgumentException) {
            return invalid("INVALID_POSE")
        }

        val incomingMapEpoch = sample.mapEpochId.trim()
        if (anchorId != lastAnchorId ||
            sample.arSessionEpochId != lastArEpochId ||
            (incomingMapEpoch.isNotEmpty() && incomingMapEpoch != lastMapEpochId)
        ) {
            mapEpochCounter += 1
            lastAnchorId = anchorId
            lastArEpochId = sample.arSessionEpochId
            lastMapEpochId = incomingMapEpoch.ifEmpty { "map_epoch_$mapEpochCounter" }
            referenceTimestampNs = sample.timestampNs
        }

        val effectiveMapEpoch = lastMapEpochId ?: "map_epoch_$mapEpochCounter"
        val mapIdentity = MapIdentity(
            deviceId = deviceId,
            deviceSessionId = deviceSessionId,
            arSessionEpochId = sample.arSessionEpochId,
            mapEpochId = effectiveMapEpoch,
            anchorId = anchorId,
        )
        if (!mapIdentity.isValid()) return invalid("MAP_IDENTITY_INVALID")

        lastClockId = sample.clockId
        lastTimestampNs = sample.timestampNs
        return SpatialSceneSnapshot(
            frameId = sample.frameId,
            timestampNs = sample.timestampNs,
            clockId = sample.clockId,
            pipelineMode = pipelineMode,
            trackingStatus = TrackingStatus.TRACKING,
            mapIdentity = mapIdentity,
            tMapFromCameraAr = tMapFromCam,
            metricPoseValid = true,
            referenceTimestampNs = referenceTimestampNs,
            invalidationReason = null,
        )
    }
}
