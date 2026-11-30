package com.dafeiyu.photodirector.ar

import android.os.SystemClock
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/** Static-marker evidence only. ARCore Frame and Trackable objects never leave the GL thread. */
internal class Poc02Sampler(private val file: File) {
    private val spatial = Poc02SpatialDiagnostics()

    fun observeSpatial(frame: Frame, epoch: String) = spatial.observe(frame, epoch)
    fun breakSpatialContinuity(ns: Long, kind: String = "FRAME_ORDER_DISCONTINUITY") = spatial.discontinuity(ns, kind)
    fun closeSpatial() = spatial.close()
    data class Geometry(val width: Int, val height: Int, val rotation: Int,
                        val physicalRotation: Int, val revision: Long, val swapped: Boolean)

    data class Snapshot(val arNs: Long, val cameraNs: Long, val observedNs: Long,
                        val submittedNs: Long, val geometry: Geometry, val tracking: String,
                        val uv: FloatArray?, val pose: Pose?, val orderValid: Boolean,
                        val updateStartedNs: Long, val drawSuccessful: Boolean, val uvSource: String)

    data class Tap(val x: Float, val y: Float, val width: Int, val height: Int,
                   val epoch: String, val cameraId: String, val displayed: Snapshot?,
                   val queuedNs: Long, val eventUptimeMs: Long,
                   val id: String = UUID.randomUUID().toString(),
                   val cameraMode: String = "SHARED_CAMERA")

    private fun vector(values: FloatArray): JSONArray = JSONArray().apply {
        values.forEach { put(if (it.isFinite()) it.toDouble() else JSONObject.NULL) }
    }

    private fun time(ns: Long?) = if (ns != null && ns > 0L) ns.toString() else JSONObject.NULL

    private fun snapshot(s: Snapshot?): Any = s?.let {
        JSONObject().apply {
            put("ar_frame_ns", time(it.arNs))
            put("android_camera_ns", time(it.cameraNs))
            put("observed_elapsed_ns", time(it.observedNs))
            put("update_started_elapsed_ns", time(it.updateStartedNs))
            put("submitted_elapsed_ns", time(it.submittedNs))
            put("tracking", it.tracking)
            put("view_size", JSONArray(listOf(it.geometry.width, it.geometry.height)))
            put("rotation_degrees", it.geometry.rotation)
            put("physical_rotation_degrees", it.geometry.physicalRotation)
            put("surface_revision", it.geometry.revision)
            put("swap_dims", it.geometry.swapped)
            put("draw_successful", it.drawSuccessful)
            put("uv_source", it.uvSource)
            put("timestamp_order_valid", it.orderValid)
            put("texture_uv_quad", it.uv?.let(::vector) ?: JSONObject.NULL)
            put("camera_translation_world_m", it.pose?.translation?.let(::vector) ?: JSONObject.NULL)
            put("camera_quaternion_world_xyzw", it.pose?.rotationQuaternion?.let(::vector) ?: JSONObject.NULL)
        }
    } ?: JSONObject.NULL

    fun initialRejection(tap: Tap): String? {
        if (!tap.x.isFinite() || !tap.y.isFinite() || tap.width <= 0 || tap.height <= 0 ||
            tap.x < 0 || tap.x >= tap.width || tap.y < 0 || tap.y >= tap.height) return "INVALID_TAP"
        val shown = tap.displayed ?: return "DISPLAY_FRAME_UNAVAILABLE"
        if (!shown.orderValid) return "DISPLAY_FRAME_ORDER_INVALID"
        if (shown.submittedNs > tap.queuedNs) return "DISPLAY_FRAME_AFTER_TAP"
        if (tap.queuedNs - shown.observedNs !in 0..MAX_WAIT_NS) return "DISPLAY_FRAME_STALE"
        if (shown.tracking != TrackingState.TRACKING.name || shown.pose == null) return "TRACKING_UNAVAILABLE"
        if (shown.uv == null || shown.geometry.swapped || shown.geometry.rotation != shown.geometry.physicalRotation ||
            shown.geometry.width != tap.width || shown.geometry.height != tap.height) return "VIEW_MAPPING_UNAVAILABLE"
        return null
    }

    fun record(tap: Tap, frame: Frame?, processed: Snapshot?, unavailable: String? = null,
               session: Session? = null): String {
        val shown = tap.displayed
        val row = JSONObject().apply {
            put("schema_version", 1)
            put("sample_id", tap.id)
            put("ar_session_epoch_id", tap.epoch)
            put("camera_id", tap.cameraId)
            put("x_camera_session_mode", tap.cameraMode)
            put("depth_enabled", false)
            put("view_pixel", vector(floatArrayOf(tap.x, tap.y)))
            put("view_size", JSONArray(listOf(tap.width, tap.height)))
            put("tap_received_ns", time(tap.queuedNs))
            put("tap_event_uptime_ms", tap.eventUptimeMs.toString())
            put("received_ns", time(SystemClock.elapsedRealtimeNanos()))
            put("ar_frame_ns", time(processed?.arNs))
            put("display_frame", snapshot(shown))
            put("processing_frame", snapshot(processed))
            put("association_mode", "STATIC_MARKER_NEXT_NEW_FRAME")
            put("display_frame_semantics", "LAST_GL_DRAW_AT_TOUCH_CALLBACK_NOT_PRESENTATION_CONFIRMED")
            put("local_clock", "ELAPSED_REALTIME_NANOS")
            put("static_scene_required", true)
            put("max_wait_ns", MAX_WAIT_NS.toString())
            put("display_to_processing_ar_delta_ns",
                if (shown != null && processed != null) (processed.arNs - shown.arNs).toString() else JSONObject.NULL)
            put("display_to_processing_camera_delta_ns",
                if (shown != null && processed != null) (processed.cameraNs - shown.cameraNs).toString() else JSONObject.NULL)
        }
        val status = unavailable ?: try {
            when {
                frame == null || processed == null || shown == null -> "FRAME_UNAVAILABLE"
                !processed.orderValid || processed.updateStartedNs < tap.queuedNs || processed.arNs <= shown.arNs ||
                    processed.cameraNs <= shown.cameraNs -> "FRAME_ORDER_INVALID"
                processed.tracking != TrackingState.TRACKING.name || processed.pose == null -> "TRACKING_UNAVAILABLE"
                processed.geometry != shown.geometry || processed.uv == null || shown.uv == null ||
                    processed.uv.indices.any { abs(processed.uv[it] - shown.uv[it]) > UV_TOLERANCE } ->
                    "VIEW_MAPPING_CHANGED"
                else -> {
                    // Cross-frame world poses can also change with map refinement. This is a
                    // diagnostic, conservative screen for a static trial, not a calibrated motion estimate.
                    val a = shown.pose!!
                    val b = processed.pose
                    val delta = a.inverse().compose(b)
                    val t = delta.translation
                    val q = delta.rotationQuaternion
                    val translation = sqrt(t.sumOf { (it * it).toDouble() })
                    val angle = Math.toDegrees(2.0 * acos(abs(q[3].toDouble()).coerceIn(0.0, 1.0)))
                    row.put("pose_delta_translation_m", translation)
                    row.put("pose_delta_rotation_deg", angle)
                    row.put("static_translation_limit_m", STATIC_TRANSLATION_M)
                    row.put("static_rotation_limit_deg", STATIC_ROTATION_DEG)
                    if (translation > STATIC_TRANSLATION_M || angle > STATIC_ROTATION_DEG) "STATIC_LIMIT_EXCEEDED"
                    else collect(row, frame, tap, processed.uv)
                }
            }
        } catch (e: Exception) {
            row.put("error_kind", e.javaClass.simpleName)
            "SAMPLE_ERROR"
        }
        row.put("status", status)
        if (session != null && frame != null) {
            try {
                row.put("x_spatial_diagnostic", spatial.snapshot(session, frame, row.has("selected_hit_index"),
                    row.optJSONArray("hit_candidates")))
            } catch (e: Exception) {
                row.put("x_spatial_diagnostic_error", e.javaClass.simpleName)
            }
        }
        row.put("terminal", true)
        file.appendText(row.toString() + "\n", Charsets.UTF_8)
        if (row.has("x_spatial_diagnostic")) spatial.snapshotWritten()
        return "${tap.id} $status"
    }

    private fun collect(row: JSONObject, frame: Frame, tap: Tap, uv: FloatArray): String {
        val view = floatArrayOf(tap.x, tap.y)
        val imagePixel = FloatArray(2) { Float.NaN }
        val textureUv = FloatArray(2) { Float.NaN }
        val roundTrip = FloatArray(2) { Float.NaN }
        frame.transformCoordinates2d(Coordinates2d.VIEW, view, Coordinates2d.IMAGE_PIXELS, imagePixel)
        frame.transformCoordinates2d(Coordinates2d.VIEW, view, Coordinates2d.TEXTURE_NORMALIZED, textureUv)
        frame.transformCoordinates2d(Coordinates2d.IMAGE_PIXELS, imagePixel, Coordinates2d.VIEW, roundTrip)
        val intrinsics = frame.camera.imageIntrinsics
        val size = intrinsics.imageDimensions
        val fx = intrinsics.focalLength
        val pp = intrinsics.principalPoint
        row.put("image_pixel", vector(imagePixel))
        row.put("image_size", JSONArray(listOf(size[0], size[1])))
        row.put("focal_length", vector(fx))
        row.put("principal_point", vector(pp))
        row.put("tap_texture_uv", vector(textureUv))
        row.put("view_roundtrip_pixel", vector(roundTrip))
        if (size.any { it <= 0 } || fx.any { !it.isFinite() || it <= 0 } ||
            pp.any { !it.isFinite() } || imagePixel.any { !it.isFinite() } ||
            imagePixel[0] < 0 || imagePixel[0] >= size[0] || imagePixel[1] < 0 || imagePixel[1] >= size[1] ||
            roundTrip.indices.any { !roundTrip[it].isFinite() || abs(roundTrip[it] - view[it]) > 1f })
            return "IMAGE_MAPPING_INVALID"

        // Match the actual GL triangle strip (bottom-left, bottom-right, top-left, top-right).
        val x = tap.x / tap.width
        val y = 1f - tap.y / tap.height
        val weights = if (x + y <= 1f) floatArrayOf(1f - x - y, x, y, 0f)
                      else floatArrayOf(0f, 1f - y, 1f - x, x + y - 1f)
        val drawnUv = FloatArray(2) { k -> (0..3).sumOf { (weights[it] * uv[2 * it + k]).toDouble() }.toFloat() }
        row.put("drawn_texture_uv", vector(drawnUv))
        if (textureUv.indices.any { !textureUv[it].isFinite() || abs(textureUv[it] - drawnUv[it]) > UV_TOLERANCE })
            return "TEXTURE_MAPPING_MISMATCH"

        // Keep all hit outcomes, including nearer disqualified planes and non-plane trackables.
        val hits = frame.hitTest(tap.x, tap.y)
        val diagnostics = JSONArray()
        row.put("hit_candidates", diagnostics)
        row.put("hit_count", hits.size)
        var selectedIndex: Int? = null
        for ((index, hit) in hits.withIndex()) {
            val trackable = hit.trackable
            val p = trackable as? Plane
            val tracking = trackable.trackingState
            val inside = if (p != null && tracking == TrackingState.TRACKING)
                p.isPoseInPolygon(hit.hitPose) else null
            val reason = when {
                p == null -> "NON_PLANE"
                tracking != TrackingState.TRACKING -> "NOT_TRACKING"
                p.subsumedBy != null -> "SUBSUMED"
                p.type != Plane.Type.HORIZONTAL_UPWARD_FACING -> "NOT_UPWARD_HORIZONTAL"
                inside != true -> "OUTSIDE_POLYGON"
                !hit.distance.isFinite() || hit.distance <= 0 -> "INVALID_DISTANCE"
                else -> "ELIGIBLE"
            }
            diagnostics.put(JSONObject().apply {
                put("index", index)
                put("trackable_type", trackable.javaClass.simpleName)
                put("tracking", tracking.name)
                put("plane_type", p?.type?.name ?: JSONObject.NULL)
                put("subsumed", p?.let { it.subsumedBy != null } ?: JSONObject.NULL)
                put("inside_polygon", inside ?: JSONObject.NULL)
                put("distance_m", if (hit.distance.isFinite()) hit.distance.toDouble() else JSONObject.NULL)
                put("reason", reason)
                put("x_plane_id", p?.let(spatial::planeId) ?: JSONObject.NULL)
            })
            if (selectedIndex == null && reason == "ELIGIBLE") selectedIndex = index
        }
        row.put("selected_hit_index", selectedIndex ?: JSONObject.NULL)
        if (selectedIndex == null) {
            spatial.select(null, null, frame)
            return "PLANE_UNAVAILABLE"
        }
        val hit = hits[selectedIndex]
        val plane = hit.trackable as Plane
        spatial.select(plane, null, frame)
        val cameraFromPlane = frame.camera.pose.inverse().compose(plane.centerPose)
        val origin = cameraFromPlane.translation
        val normal = cameraFromPlane.rotateVector(floatArrayOf(0f, 1f, 0f))
        val polygon = plane.polygon.duplicate()
        polygon.rewind()
        val vertices = JSONArray()
        if (polygon.remaining() < 6 || polygon.remaining() % 2 != 0 ||
            origin.any { !it.isFinite() } || normal.any { !it.isFinite() }) return "PLANE_GEOMETRY_INVALID"
        while (polygon.remaining() >= 2) {
            val vertex = cameraFromPlane.transformPoint(floatArrayOf(polygon.get(), 0f, polygon.get()))
            if (vertex.any { !it.isFinite() }) return "PLANE_GEOMETRY_INVALID"
            vertices.put(vector(vertex))
        }
        row.put("plane_origin_camera_ar_m", vector(origin))
        row.put("plane_normal_camera_ar", vector(normal))
        row.put("support_vertices_camera_ar_m", vertices)
        row.put("hit_distance_m", hit.distance.toDouble())
        spatial.select(plane, hit, frame)
        // Optional same-frame diagnostic; never changes candidate eligibility.
        val comparison = JSONObject()
        row.put("x_hit_distance_comparison", comparison)
        try {
            val cameraPose = frame.camera.pose
            val cameraFromWorld = cameraPose.inverse()
            val screenPoint = cameraFromWorld.compose(hit.hitPose).translation
            val ray = floatArrayOf((imagePixel[0] - pp[0]) / fx[0],
                -(imagePixel[1] - pp[1]) / fx[1], -1f)
            val length = sqrt(ray.sumOf { (it * it).toDouble() })
            val unitRay = FloatArray(3) { (ray[it] / length).toFloat() }
            val worldRay = cameraPose.rotateVector(unitRay)
            comparison.put("screen_hit_camera_ar_m", vector(screenPoint))
            comparison.put("screen_hit_camera_distance_m", sqrt(screenPoint.sumOf { (it * it).toDouble() }))
            comparison.put("explicit_ray_camera_ar", vector(unitRay))
            val explicitHits = frame.hitTest(cameraPose.translation, 0, worldRay, 0)
            comparison.put("explicit_hit_count", explicitHits.size)
            val samePlaneHit = explicitHits.firstOrNull { it.trackable == plane }
            comparison.put("explicit_same_plane_found", samePlaneHit != null)
            if (samePlaneHit != null) {
                val point = cameraFromWorld.compose(samePlaneHit.hitPose).translation
                comparison.put("explicit_hit_camera_ar_m", vector(point))
                comparison.put("explicit_hit_camera_distance_m", sqrt(point.sumOf { (it * it).toDouble() }))
                comparison.put("explicit_hit_distance_m", samePlaneHit.distance.toDouble())
                comparison.put("explicit_inside_polygon", plane.isPoseInPolygon(samePlaneHit.hitPose))
            }
        } catch (e: Exception) {
            comparison.put("error_kind", e.javaClass.simpleName)
        }
        return "CANDIDATE" // An upward plane can be a table; ground semantics require independent truth.
    }

    companion object {
        const val MAX_WAIT_NS = 500_000_000L
        private const val UV_TOLERANCE = 0.001f
        private const val STATIC_TRANSLATION_M = 0.02
        private const val STATIC_ROTATION_DEG = 2.0
    }
}
