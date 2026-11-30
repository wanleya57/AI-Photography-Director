package com.dafeiyu.photodirector.ar

import com.google.ar.core.Anchor
import com.google.ar.core.Frame
import com.google.ar.core.HitResult
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/** GL-thread-only, debug evidence. Never authorizes metric localization or movement. */
internal class Poc02SpatialDiagnostics {
    // ARCore Trackable equality identifies a native trackable across Java wrappers.
    private val planeIds = mutableMapOf<Plane, String>()
    private var epoch: String? = null
    private var anchor: Anchor? = null
    private var anchorId: String? = null
    private var anchorPlaneId: String? = null
    private var mapEpoch: String? = null
    private var previousWorld: Pose? = null
    private var previousRelative: Pose? = null
    private var previousAnchorWorld: Pose? = null
    private var firstRelative: Pose? = null
    private var previousNs = 0L
    private var previousSelected: String? = null
    private var lastSelected: String? = null
    private var previousTracking: String? = null
    private var previousAnchorTracking: String? = null
    private var anchorTrackingInterrupted = false
    private var referenceContinuityConfirmed = true
    private val counts = linkedMapOf<String, Int>()
    private var events = JSONArray()

    fun planeId(plane: Plane): String = planeIds.getOrPut(plane) { "plane-${planeIds.size + 1}" }

    fun close() {
        try { anchor?.detach() } finally {
            anchor = null
            anchorId = null
            anchorPlaneId = null
            mapEpoch = null
            epoch = null
            planeIds.clear()
            previousWorld = null
            previousRelative = null
            previousAnchorWorld = null
            firstRelative = null
            previousNs = 0L
            previousSelected = null
            lastSelected = null
            previousTracking = null
            previousAnchorTracking = null
            anchorTrackingInterrupted = false
            referenceContinuityConfirmed = true
            counts.clear()
            events = JSONArray()
        }
    }

    private fun event(kind: String, ns: Long, detail: JSONObject = JSONObject()) {
        counts[kind] = (counts[kind] ?: 0) + 1
        if (events.length() < 64) events.put(detail.put("kind", kind).put("ar_frame_ns", ns.toString()))
    }

    fun discontinuity(ns: Long, kind: String = "FRAME_ORDER_DISCONTINUITY") {
        if (previousNs != 0L || kind != "FRAME_ORDER_DISCONTINUITY") event(kind, ns)
        if (anchor != null) referenceContinuityConfirmed = false
        previousNs = 0L
        previousWorld = null
        previousRelative = null
        previousAnchorWorld = null
    }

    fun observe(frame: Frame, sessionEpoch: String) {
        if (epoch != sessionEpoch) {
            close()
            epoch = sessionEpoch
        }
        val camera = frame.camera
        val ns = frame.timestamp
        val tracking = camera.trackingState.name
        if (previousTracking != null && previousTracking != tracking) {
            event("CAMERA_TRACKING_CHANGED", ns, JSONObject().put("from", previousTracking).put("to", tracking))
        }
        previousTracking = tracking
        val anchorTracking = anchor?.trackingState?.name
        if (previousAnchorTracking != null && previousAnchorTracking != anchorTracking) {
            event("ANCHOR_TRACKING_CHANGED", ns, JSONObject().put("from", previousAnchorTracking).put("to", anchorTracking))
        }
        previousAnchorTracking = anchorTracking
        if (anchor != null && (tracking != TrackingState.TRACKING.name ||
                anchorTracking != TrackingState.TRACKING.name)) {
            anchorTrackingInterrupted = true
            referenceContinuityConfirmed = false
        }
        if (camera.trackingState != TrackingState.TRACKING) {
            previousWorld = null
            previousRelative = null
            previousAnchorWorld = null
            previousNs = 0L
            return
        }
        val world = camera.pose
        val anchorWorld = anchor?.takeIf { it.trackingState == TrackingState.TRACKING }?.pose
        val relative = anchorWorld?.inverse()?.compose(world)
        if (previousNs > 0L) {
            val dt = ns - previousNs
            if (dt !in 1..MAX_ADJACENT_NS) {
                event("FRAME_GAP", ns, JSONObject().put("delta_ns", dt.toString()))
                if (anchor != null) referenceContinuityConfirmed = false
            } else {
                val worldJump = checkJump("WORLD_POSE_JUMP", ns, dt, previousWorld, world)
                val relativeJump = checkJump("ANCHOR_RELATIVE_POSE_JUMP", ns, dt, previousRelative, relative)
                val anchorJump = checkJump("ANCHOR_WORLD_POSE_JUMP", ns, dt, previousAnchorWorld, anchorWorld)
                if (worldJump != null && relativeJump != null && anchorJump != null &&
                    (worldJump || relativeJump || anchorJump)) {
                    // Predict the current camera pose if its previous Anchor-relative pose were unchanged.
                    val predicted = anchorWorld!!.compose(previousRelative!!)
                    event("JOINT_POSE_JUMP", ns, JSONObject().put("world_jump", worldJump)
                        .put("relative_jump", relativeJump).put("anchor_world_jump", anchorJump)
                        .put("camera_world_delta", poseDelta(previousWorld!!, world))
                        .put("anchor_world_delta", poseDelta(previousAnchorWorld!!, anchorWorld))
                        .put("anchor_predicted_camera_delta", poseDelta(previousWorld!!, predicted))
                        .put("camera_prediction_residual", poseDelta(predicted, world))
                        .put("delta_ns", dt.toString()))
                }
            }
        }
        previousWorld = world
        previousRelative = relative
        previousAnchorWorld = anchorWorld
        previousNs = ns
    }

    private fun checkJump(kind: String, ns: Long, dt: Long, before: Pose?, after: Pose?): Boolean? {
        if (before == null || after == null) return null
        val delta = poseDelta(before, after)
        if (delta.getDouble("translation_m") > JUMP_TRANSLATION_M ||
            delta.getDouble("rotation_deg") > JUMP_ROTATION_DEG) {
            event(kind, ns, delta.put("delta_ns", dt.toString()))
            return true
        }
        return false
    }

    fun select(plane: Plane?, hit: HitResult?, frame: Frame) {
        lastSelected = plane?.let(::planeId)
        if (previousSelected != lastSelected) {
            event("SELECTED_PLANE_CHANGED", frame.timestamp, JSONObject()
                .put("from", previousSelected ?: JSONObject.NULL).put("to", lastSelected ?: JSONObject.NULL))
        }
        previousSelected = lastSelected
        // Hold exactly one reference until session close, including on loss. No silent replacement.
        if (anchor == null && plane != null && hit != null) {
            try {
                anchor = hit.createAnchor()
                anchorId = UUID.randomUUID().toString()
                mapEpoch = UUID.randomUUID().toString()
                anchorPlaneId = lastSelected
                previousAnchorTracking = anchor?.trackingState?.name
                referenceContinuityConfirmed = true
                event("ANCHOR_CREATED", frame.timestamp)
            } catch (e: Exception) {
                event("ANCHOR_CREATE_FAILED", frame.timestamp, JSONObject().put("error_kind", e.javaClass.simpleName))
            }
        }
    }

    fun snapshot(session: Session, frame: Frame, selectionObserved: Boolean, hits: JSONArray?): JSONObject {
        val camera = frame.camera
        val world = if (camera.trackingState == TrackingState.TRACKING) camera.pose else null
        val a = anchor
        val anchorWorld = a?.takeIf { it.trackingState == TrackingState.TRACKING }?.pose
        val relative = if (anchorWorld != null && world != null) anchorWorld.inverse().compose(world) else null
        if (firstRelative == null && relative != null) firstRelative = relative
        val planes = JSONArray()
        val planeStates = linkedMapOf<String, Poc02PlaneContinuity.PlaneState>()
        for (plane in session.getAllTrackables(Plane::class.java)) {
            val tracking = plane.trackingState
            val id = planeId(plane)
            val parent = plane.subsumedBy?.let(::planeId)
            planeStates[id] = Poc02PlaneContinuity.PlaneState(parent, tracking == TrackingState.TRACKING,
                plane.type == Plane.Type.HORIZONTAL_UPWARD_FACING)
            val item = JSONObject().put("id", id).put("tracking", tracking.name)
                .put("type", plane.type.name).put("subsumed_by", parent ?: JSONObject.NULL)
            if (tracking == TrackingState.TRACKING) {
                val pose = plane.centerPose
                val normal = pose.rotateVector(floatArrayOf(0f, 1f, 0f))
                item.put("center_world", poseJson(pose)).put("normal_world", vector(normal))
                    .put("extent_x_m", plane.extentX.toDouble()).put("extent_z_m", plane.extentZ.toDouble())
                val polygon = plane.polygon.duplicate().apply { rewind() }
                val vertices = JSONArray()
                while (polygon.remaining() >= 2) vertices.put(vector(floatArrayOf(polygon.get(), polygon.get())))
                item.put("polygon_plane_xz_m", vertices)
                if (world != null) {
                    val local = world.inverse().compose(pose)
                    val n = local.rotateVector(floatArrayOf(0f, 1f, 0f))
                    val t = local.translation
                    item.put("center_camera", poseJson(local)).put("normal_camera", vector(n))
                        .put("distance_camera_m", abs(n.indices.sumOf { (n[it] * t[it]).toDouble() }) / norm(n))
                }
                if (anchorWorld != null) {
                    val local = anchorWorld.inverse().compose(pose)
                    item.put("center_anchor", poseJson(local))
                    val rawNormal = local.rotateVector(floatArrayOf(0f, 1f, 0f))
                    val length = norm(rawNormal)
                    val n = DoubleArray(3) { rawNormal[it] / length }
                    val t = local.translation
                    val offset = -n.indices.sumOf { n[it] * t[it] }
                    val signedDistance = relative?.translation?.let { c -> n.indices.sumOf { n[it] * c[it] } + offset }
                    item.put("equation_anchor", JSONObject().put("normal_xyz", JSONArray(n.toList()))
                        .put("offset_m", offset).put("camera_signed_distance_m", signedDistance ?: JSONObject.NULL))
                }
            }
            planes.put(item)
        }
        val result = JSONObject().put("version", 1).put("ar_frame_ns", frame.timestamp.toString())
            .put("selection_observed", selectionObserved)
            .put("selected_plane_id", if (selectionObserved) lastSelected ?: JSONObject.NULL else JSONObject.NULL)
            .put("planes", planes).put("anchor_id", anchorId ?: JSONObject.NULL)
            .put("map_epoch_id", mapEpoch ?: JSONObject.NULL).put("anchor_source_plane_id", anchorPlaneId ?: JSONObject.NULL)
            .put("anchor_tracking", a?.trackingState?.name ?: "UNAVAILABLE")
            .put("anchor_tracking_interrupted", anchorTrackingInterrupted)
            .put("anchor_reference_continuity_confirmed", referenceContinuityConfirmed && relative != null)
            .put("anchor_world", poseJson(anchorWorld)).put("camera_anchor", poseJson(relative))
            .put("anchor_reference_delta", if (referenceContinuityConfirmed && relative != null && firstRelative != null) {
                val first = firstRelative!!
                poseDelta(first, relative).put("translation_anchor_xyz_m", vector(FloatArray(3) { relative.translation[it] - first.translation[it] }))
            } else JSONObject.NULL)
            .put("camera_tracking", camera.trackingState.name).put("tracking_failure_reason", camera.trackingFailureReason.name)
            .put("event_counts_since_previous_snapshot", JSONObject(counts.toMap())).put("events", events)
            .put("jump_translation_m", JUMP_TRANSLATION_M).put("jump_rotation_deg", JUMP_ROTATION_DEG)
            .put("max_adjacent_ns", MAX_ADJACENT_NS.toString()).put("metric_calibrated", false)
        if (selectionObserved && hits != null) {
            val eligible = (0 until hits.length()).map { hits.getJSONObject(it) }
                .filter { it.getString("reason") == "ELIGIBLE" }
                .map { Poc02PlaneContinuity.Hit(it.getInt("index"), it.getString("x_plane_id")) }
            val decision = Poc02PlaneContinuity.decide(anchorPlaneId, planeStates, eligible,
                referenceContinuityConfirmed && relative != null)
            result.put("reference_plane_policy", JSONObject()
                .put("status", decision.status)
                .put("reference_root_id", decision.referenceRoot ?: JSONObject.NULL)
                .put("eligible_root_ids", JSONArray(decision.eligibleRoots))
                .put("reference_hit_index", decision.referenceHitIndex ?: JSONObject.NULL))
        }
        return result
    }

    fun snapshotWritten() {
        counts.clear()
        events = JSONArray()
    }

    private fun norm(v: FloatArray) = sqrt(v.sumOf { it.toDouble() * it })
    private fun vector(v: FloatArray) = JSONArray(v.map { it.toDouble() })
    private fun poseJson(pose: Pose?): Any = pose?.let {
        JSONObject().put("translation_m", vector(it.translation)).put("quaternion_xyzw", vector(it.rotationQuaternion))
    } ?: JSONObject.NULL

    private fun poseDelta(before: Pose, after: Pose): JSONObject {
        val delta = before.inverse().compose(after)
        val q = delta.rotationQuaternion
        return JSONObject().put("translation_m", norm(delta.translation))
            .put("translation_previous_local_xyz_m", vector(delta.translation))
            .put("rotation_deg", Math.toDegrees(2.0 * acos((abs(q[3]) / norm(q)).coerceIn(0.0, 1.0))))
    }

    companion object {
        // Diagnostic starting values, pending real-motion calibration.
        private const val JUMP_TRANSLATION_M = 0.02
        private const val JUMP_ROTATION_DEG = 2.0
        private const val MAX_ADJACENT_NS = 250_000_000L
    }
}
