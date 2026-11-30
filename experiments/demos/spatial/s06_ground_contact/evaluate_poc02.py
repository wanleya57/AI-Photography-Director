"""Evaluate PoC-02 marker attempts against independent measured truth.

The acceptance gate uses manual contact and ground evidence. Neither it nor
the raw ARCore geometry establishes calibrated or automatic metric validity.
"""

import argparse
from collections import Counter, defaultdict
import csv
import json
import math
from pathlib import Path
import re

import numpy as np

from algorithms.spatial.geometry import cv_to_ar
from algorithms.spatial.ground_contact import intersection_and_jacobian, pixel_ray_cv
from contracts.timepoint import INT64_MAX


BASE_FIELDS = {
    "schema_version", "sample_id", "ar_session_epoch_id", "camera_id",
    "depth_enabled", "view_pixel", "view_size", "tap_received_ns",
    "received_ns", "ar_frame_ns", "status", "terminal",
    "display_frame", "processing_frame", "association_mode",
    "display_frame_semantics", "static_scene_required", "max_wait_ns",
    "display_to_processing_ar_delta_ns", "display_to_processing_camera_delta_ns",
    "tap_event_uptime_ms", "local_clock",
}
IMAGE_FIELDS = {
    "image_pixel", "image_size", "focal_length", "principal_point",
    "tap_texture_uv", "view_roundtrip_pixel", "drawn_texture_uv",
}
PLANE_FIELDS = {
    "plane_origin_camera_ar_m", "plane_normal_camera_ar",
    "support_vertices_camera_ar_m", "hit_distance_m",
}
STATIC_FIELDS = {
    "pose_delta_translation_m", "pose_delta_rotation_deg",
    "static_translation_limit_m", "static_rotation_limit_deg",
}
HIT_FIELDS = {"hit_candidates", "hit_count", "selected_hit_index"}
SNAPSHOT_TIMES = {
    "ar_frame_ns", "android_camera_ns", "observed_elapsed_ns", "submitted_elapsed_ns",
    "update_started_elapsed_ns",
}
SNAPSHOT_VECTORS = {
    "texture_uv_quad": 8, "camera_translation_world_m": 3,
    "camera_quaternion_world_xyzw": 4,
}
SNAPSHOT_GEOMETRY = {
    "view_size", "rotation_degrees", "physical_rotation_degrees",
    "surface_revision", "swap_dims",
}
SNAPSHOT_FIELDS = (SNAPSHOT_TIMES | SNAPSHOT_VECTORS.keys() | SNAPSHOT_GEOMETRY
                   | {"tracking", "timestamp_order_valid", "draw_successful", "uv_source"})
HIT_ENTRY_FIELDS = {
    "index", "trackable_type", "tracking", "plane_type", "subsumed",
    "inside_polygon", "distance_m", "reason",
}
TRACKING_STATES = {"TRACKING", "PAUSED", "STOPPED"}
PLANE_TYPES = {"HORIZONTAL_UPWARD_FACING", "HORIZONTAL_DOWNWARD_FACING", "VERTICAL"}
HIT_REASONS = {
    "NON_PLANE", "NOT_TRACKING", "SUBSUMED", "NOT_UPWARD_HORIZONTAL",
    "OUTSIDE_POLYGON", "INVALID_DISTANCE", "ELIGIBLE",
}
# Explicitly synchronized with Poc02Sampler and ArSharedCameraController.
CAPTURE_STATUSES = {
    "CANDIDATE", "FRAME_UNAVAILABLE", "TRACKING_UNAVAILABLE",
    "VIEW_MAPPING_UNAVAILABLE", "IMAGE_MAPPING_INVALID", "PLANE_UNAVAILABLE",
    "SAMPLE_ERROR", "SESSION_STOPPED", "TAP_EXPIRED", "INVALID_TAP",
    "DISPLAY_FRAME_UNAVAILABLE", "DISPLAY_FRAME_ORDER_INVALID", "DISPLAY_FRAME_STALE",
    "DISPLAY_FRAME_AFTER_TAP",
    "FRAME_ORDER_INVALID", "VIEW_MAPPING_CHANGED", "STATIC_LIMIT_EXCEEDED",
    "TEXTURE_MAPPING_MISMATCH", "PLANE_GEOMETRY_INVALID",
    "SESSION_UNAVAILABLE", "BUSY", "SURFACE_CHANGED",
    "AR_SESSION_FAILED", "AR_CAMERA_DISCONNECTED", "AR_CAMERA_ERROR",
    "AR_SESSION_CONFIG_FAILED", "AR_PREVIEW_FAILED", "AR_RESUME_FAILED",
}
OPTIONAL_FIELDS = IMAGE_FIELDS | PLANE_FIELDS | STATIC_FIELDS | HIT_FIELDS | {"error_kind"}
MAX_WAIT_NS = 500_000_000
UV_TOLERANCE = 0.001
STATIC_TRANSLATION_M = 0.02
STATIC_ROTATION_DEG = 2.0
TRUTH_FIELDS = {
    "sample_id", "split", "scenario", "expected_valid",
    "contact_confirmed", "plane_ground_confirmed", "truth_slant_m",
}
TRUTH_FLAGS = ("expected_valid", "contact_confirmed", "plane_ground_confirmed")


def _unique_object(pairs):
    row = {}
    for key, value in pairs:
        if key in row:
            raise ValueError(f"Duplicate JSON key: {key}")
        row[key] = value
    return row


def _reject_constant(value):
    raise ValueError(f"Non-finite JSON constant: {value}")


def _finite_float(value):
    number = float(value)
    if not math.isfinite(number):
        raise ValueError("Non-finite JSON number")
    return number


def _text(value, field, *, identifier=False):
    if (not isinstance(value, str) or not value or value != value.strip()
            or any(ord(c) < 32 or ord(c) == 127 for c in value)
            or (identifier and any(c.isspace() for c in value))):
        raise ValueError(f"Invalid {field}")
    return value


def _number(value, field):
    if type(value) not in (int, float):
        raise ValueError(f"{field} must be a JSON number")
    try:
        number = float(value)
    except OverflowError as exc:
        raise ValueError(f"{field} must be finite") from exc
    if not math.isfinite(number):
        raise ValueError(f"{field} must be finite")
    return number


def _vector(value, length, field, *, nullable=False):
    if not isinstance(value, list) or len(value) != length:
        raise ValueError(f"{field} must be an array of {length} numbers")
    return [_number(item, field) if item is not None or not nullable else None
            for item in value]


def _integer(value, field, low=0, high=INT64_MAX):
    if type(value) is not int or not low <= value <= high:
        raise ValueError(f"{field} must be an integer in [{low}, {high}]")
    return value


def _size(value, field, *, rejected=False):
    if not isinstance(value, list) or len(value) != 2:
        raise ValueError(f"{field} must contain two int32 dimensions")
    for item in value:
        _integer(item, field, -(2**31) if rejected else 1, 2**31 - 1)


def _timestamp(value, field, *, nullable=False, signed=False):
    # Android serializes Long nanoseconds as decimal strings, using null for
    # unavailable timestamps. A frame delta can be negative on rejected rows.
    if value is None and nullable:
        return None
    pattern = r"0|-?[1-9][0-9]*" if signed else r"[1-9][0-9]*"
    if (not isinstance(value, str) or len(value) > 20
            or re.fullmatch(pattern, value) is None):
        raise ValueError(f"{field} must be a canonical decimal int64 string")
    ns = int(value)
    if not (-(1 << 63) if signed else 1) <= ns <= INT64_MAX:
        raise ValueError(f"{field} outside allowed int64 range")
    return ns


def _fields(row, required, optional, name):
    if not isinstance(row, dict):
        raise ValueError(f"{name} must be a JSON object")
    missing = required - row.keys()
    if missing:
        raise ValueError(f"{name} missing fields: {sorted(missing)}")
    # Explicit extension convention: x_ prefixed metadata has no gate effect.
    unknown = {key for key in row.keys() - required - optional
               if not isinstance(key, str) or not key.startswith("x_") or len(key) <= 2}
    if unknown:
        raise ValueError(f"{name} unknown fields: {sorted(map(str, unknown))}")


def _enum(value, choices, field):
    if not isinstance(value, str) or value not in choices:
        raise ValueError(f"Unknown {field}: {value!r}")


def _boolean(value, field, *, nullable=False):
    if type(value) is not bool and not (nullable and value is None):
        raise ValueError(f"{field} must be a JSON boolean")


def _validate_snapshot(snapshot, field, *, rejected):
    if snapshot is None and rejected:
        return
    _fields(snapshot, SNAPSHOT_FIELDS, set(), field)
    for key in SNAPSHOT_TIMES:
        _timestamp(snapshot[key], f"{field}.{key}", nullable=rejected)
    _enum(snapshot["tracking"], TRACKING_STATES, f"{field}.tracking")
    _size(snapshot["view_size"], f"{field}.view_size", rejected=rejected)
    for key in ("rotation_degrees", "physical_rotation_degrees"):
        _integer(snapshot[key], key, -(2**31), 2**31 - 1)
    _integer(snapshot["surface_revision"], "surface_revision")
    for key in ("swap_dims", "timestamp_order_valid", "draw_successful"):
        _boolean(snapshot[key], f"{field}.{key}")
    _enum(snapshot["uv_source"], {"", "tf", "fixed-flip"}, f"{field}.uv_source")
    for key, length in SNAPSHOT_VECTORS.items():
        if snapshot[key] is not None or not rejected:
            _vector(snapshot[key], length, f"{field}.{key}", nullable=rejected)


def _validate_hits(row, *, rejected):
    if "hit_count" in row:
        _integer(row["hit_count"], "hit_count", 0, 2**31 - 1)
    if "selected_hit_index" in row and row["selected_hit_index"] is not None:
        _integer(row["selected_hit_index"], "selected_hit_index", 0, 2**31 - 1)
    if "hit_candidates" not in row:
        return
    hits = row["hit_candidates"]
    if not isinstance(hits, list):
        raise ValueError("hit_candidates must be an array")
    for index, hit in enumerate(hits):
        _fields(hit, HIT_ENTRY_FIELDS, set(), "hit candidate")
        _integer(hit["index"], "hit index", 0, 2**31 - 1)
        if hit["index"] != index:
            raise ValueError("Hit candidate indices must follow array order")
        _text(hit["trackable_type"], "trackable_type")
        _enum(hit["tracking"], TRACKING_STATES, "hit tracking")
        if hit["plane_type"] is not None:
            _enum(hit["plane_type"], PLANE_TYPES, "plane_type")
        for field in ("subsumed", "inside_polygon"):
            _boolean(hit[field], field, nullable=True)
        if hit["distance_m"] is not None:
            _number(hit["distance_m"], "hit distance_m")
        _enum(hit["reason"], HIT_REASONS, "hit reason")
    # SAMPLE_ERROR can interrupt hit enumeration before all hits are recorded.
    if "hit_count" in row:
        count = row["hit_count"]
        if len(hits) > count or (row["status"] != "SAMPLE_ERROR" and len(hits) != count):
            raise ValueError("hit_count disagrees with hit_candidates")
    selected = row.get("selected_hit_index")
    if selected is not None and selected >= len(hits):
        raise ValueError("selected_hit_index outside hit_candidates")
    if not rejected and selected is None:
        raise ValueError("CANDIDATE requires selected_hit_index")


def _validate_sample(row):
    _fields(row, BASE_FIELDS, OPTIONAL_FIELDS, "sample")
    for field in ("sample_id", "ar_session_epoch_id", "camera_id"):
        _text(row[field], field, identifier=True)
    if type(row["schema_version"]) is not int or row["schema_version"] != 1:
        raise ValueError("Unsupported schema_version")
    if row["depth_enabled"] is not False:
        raise ValueError("depth_enabled must be false")
    if row["terminal"] is not True:
        raise ValueError("terminal must be true")
    status = row["status"]
    _enum(status, CAPTURE_STATUSES, "capture status")
    rejected = status != "CANDIDATE"
    tap = _timestamp(row["tap_received_ns"], "tap_received_ns")
    event_uptime = _timestamp(row["tap_event_uptime_ms"], "tap_event_uptime_ms", signed=True)
    if event_uptime < 0 or row["local_clock"] != "ELAPSED_REALTIME_NANOS":
        raise ValueError("Invalid touch uptime or local clock")
    received = _timestamp(row["received_ns"], "received_ns")
    if received < tap:
        raise ValueError("received_ns precedes tap_received_ns")
    _timestamp(row["ar_frame_ns"], "ar_frame_ns", nullable=rejected)
    if row["association_mode"] != "STATIC_MARKER_NEXT_NEW_FRAME":
        raise ValueError("Unsupported association_mode")
    if row["display_frame_semantics"] != "LAST_GL_DRAW_AT_TOUCH_CALLBACK_NOT_PRESENTATION_CONFIRMED":
        raise ValueError("Unsupported display_frame_semantics")
    if row["static_scene_required"] is not True:
        raise ValueError("static_scene_required must be true")
    if _timestamp(row["max_wait_ns"], "max_wait_ns") != MAX_WAIT_NS:
        raise ValueError("Unsupported max_wait_ns")
    _timestamp(row["display_to_processing_ar_delta_ns"],
               "display_to_processing_ar_delta_ns", nullable=rejected, signed=True)
    _timestamp(row["display_to_processing_camera_delta_ns"],
               "display_to_processing_camera_delta_ns", nullable=rejected, signed=True)
    for field in ("display_frame", "processing_frame"):
        _validate_snapshot(row[field], field, rejected=rejected)
    processing = row["processing_frame"]
    if row["ar_frame_ns"] != (processing["ar_frame_ns"] if processing else None):
        raise ValueError("ar_frame_ns disagrees with processing_frame")
    if not rejected:
        required = IMAGE_FIELDS | PLANE_FIELDS | STATIC_FIELDS | HIT_FIELDS
        if required - row.keys():
            raise ValueError(f"CANDIDATE missing fields: {sorted(required - row.keys())}")
    # Kotlin emits null components for non-finite floats. Rejection geometry
    # may contain invalid dimensions or values, but its wire types stay strict.
    for field in ("view_pixel", "image_pixel", "focal_length", "principal_point",
                  "tap_texture_uv", "view_roundtrip_pixel", "drawn_texture_uv"):
        if field in row:
            _vector(row[field], 2, field, nullable=rejected)
    for field in ("view_size", "image_size"):
        if field in row:
            _size(row[field], field, rejected=rejected)
    for field in ("plane_origin_camera_ar_m", "plane_normal_camera_ar"):
        if field in row:
            _vector(row[field], 3, field, nullable=rejected)
    if "support_vertices_camera_ar_m" in row:
        vertices = row["support_vertices_camera_ar_m"]
        if not isinstance(vertices, list):
            raise ValueError("support_vertices_camera_ar_m must be an array")
        for vertex in vertices:
            _vector(vertex, 3, "support vertex", nullable=rejected)
    for field in STATIC_FIELDS | {"hit_distance_m"}:
        if field in row:
            _number(row[field], field)
    if "error_kind" in row:
        _text(row["error_kind"], "error_kind")
    _validate_hits(row, rejected=rejected)
    return row


def read_samples(path):
    rows = {}
    with Path(path).open(encoding="utf-8-sig") as file:
        for line_number, line in enumerate(file, 1):
            if not line.strip():
                continue
            try:
                row = _validate_sample(json.loads(
                    line, object_pairs_hook=_unique_object,
                    parse_constant=_reject_constant, parse_float=_finite_float,
                ))
                key = row["sample_id"]
                if key in rows:
                    raise ValueError(f"Duplicate sample ID: {key}")
                rows[key] = row
            except ValueError as exc:
                raise ValueError(f"Invalid sample at line {line_number}: {exc}") from exc
    if not rows:
        raise ValueError("No captured samples")
    return rows


def _validate_truth(row):
    if not isinstance(row, dict) or row.keys() != TRUTH_FIELDS:
        raise ValueError("Truth row must contain exactly the required fields")
    _text(row["sample_id"], "sample_id", identifier=True)
    _text(row["scenario"], "scenario")
    if row["split"] not in ("dev", "test"):
        raise ValueError("split must be dev or test")
    for field in TRUTH_FLAGS:
        if type(row[field]) is not bool:
            raise ValueError(f"{field} must be boolean")
    value = row["truth_slant_m"]
    if value is not None and _number(value, "truth_slant_m") <= 0:
        raise ValueError("truth_slant_m must be positive when supplied")
    if row["expected_valid"] and value is None:
        raise ValueError("Positive case requires independently measured slant range")
    return row


def read_truth(path):
    rows = {}
    with Path(path).open(encoding="utf-8-sig", newline="") as file:
        reader = csv.reader(file, strict=True)
        try:
            header = next(reader, None)
            if (header is None or len(header) != len(TRUTH_FIELDS)
                    or set(header) != TRUTH_FIELDS):
                raise ValueError("Truth CSV must contain each required column exactly once")
            for values in reader:
                if len(values) != len(header):
                    raise ValueError("Truth CSV row has wrong number of columns")
                row = dict(zip(header, values))
                for field in TRUTH_FLAGS:
                    if row[field] not in ("0", "1"):
                        raise ValueError(f"{field} must be 0 or 1")
                    row[field] = row[field] == "1"
                value = row["truth_slant_m"]
                if value:
                    if re.fullmatch(r"[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?", value) is None:
                        raise ValueError("truth_slant_m must be a decimal number or empty")
                    row["truth_slant_m"] = _finite_float(value)
                else:
                    row["truth_slant_m"] = None
                _validate_truth(row)
                key = row["sample_id"]
                if key in rows:
                    raise ValueError(f"Duplicate truth ID: {key}")
                rows[key] = row
        except (csv.Error, ValueError) as exc:
            raise ValueError(f"Invalid truth CSV at line {reader.line_num}: {exc}") from exc
    if not rows:
        raise ValueError("No truth rows")
    return rows


def _inside_support(point, normal, vertices):
    vertices = np.asarray(vertices, dtype=float)
    if (vertices.ndim != 2 or vertices.shape[1] != 3 or len(vertices) < 3
            or not np.all(np.isfinite(vertices))):
        raise ValueError("Invalid support vertices")
    if np.any(np.abs((vertices - point) @ normal) > 1e-4):
        raise ValueError("Nonplanar support vertices")
    edges = np.roll(vertices, -1, axis=0) - vertices
    inward = np.cross(normal, edges)
    lengths = np.linalg.norm(inward, axis=1)
    if not np.all(np.isfinite(lengths)) or np.any(lengths <= 1e-8):
        raise ValueError("Degenerate support edges")
    inward /= lengths[:, None]
    sides = np.einsum("ijk,ik->ij", vertices[None, :, :] - vertices[:, None, :], inward)
    if not np.all(np.isfinite(sides)):
        raise ValueError("Nonfinite support margins")
    if np.all(sides <= 1e-6):
        inward, sides = -inward, -sides
    # Every nonincident vertex must be strictly inside every directed edge.
    # This rejects concavity, self-intersection, repeated and collinear vertices.
    identity = np.eye(len(vertices), dtype=bool)
    incident = identity | np.roll(identity, 1, axis=1)
    if np.any(sides[~incident] <= 1e-6):
        raise ValueError("Support must be a strictly convex ordered polygon")
    margins = np.einsum("ij,ij->i", point - vertices, inward)
    return bool(np.all(margins >= -1e-6))


def _candidate_association_valid(row):
    display, processing = row["display_frame"], row["processing_frame"]
    tap = int(row["tap_received_ns"])
    received = int(row["received_ns"])
    if row["ar_session_epoch_id"] == "unstarted" or row["camera_id"] == "unknown":
        return False
    if any(display[field] != processing[field] for field in SNAPSHOT_GEOMETRY):
        return False
    if (display["view_size"] != row["view_size"] or display["swap_dims"]
            or display["rotation_degrees"] not in (0, 90, 180, 270)
            or display["rotation_degrees"] != display["physical_rotation_degrees"]):
        return False
    for frame in (display, processing):
        if (frame["tracking"] != "TRACKING" or not frame["timestamp_order_valid"]
                or not frame["draw_successful"] or frame["uv_source"] != "tf"
                or int(frame["update_started_elapsed_ns"]) > int(frame["submitted_elapsed_ns"])
                or int(frame["observed_elapsed_ns"]) > int(frame["submitted_elapsed_ns"])):
            return False
    if not (int(display["observed_elapsed_ns"]) <= int(display["submitted_elapsed_ns"])
            <= tap <= int(processing["update_started_elapsed_ns"])
            <= int(processing["observed_elapsed_ns"])
            <= int(processing["submitted_elapsed_ns"]) <= received):
        return False
    if (tap - int(display["observed_elapsed_ns"]) > MAX_WAIT_NS
            or int(processing["submitted_elapsed_ns"]) - tap >= MAX_WAIT_NS):
        return False
    # Compare each pair only in its own clock domain.
    ar_delta = int(processing["ar_frame_ns"]) - int(display["ar_frame_ns"])
    camera_delta = int(processing["android_camera_ns"]) - int(display["android_camera_ns"])
    if (ar_delta <= 0 or ar_delta != int(row["display_to_processing_ar_delta_ns"])
            or camera_delta <= 0 or camera_delta != int(row["display_to_processing_camera_delta_ns"])):
        return False

    quads = []
    for frame in (display, processing):
        quad = np.asarray(frame["texture_uv_quad"], dtype=float).reshape(4, 2)
        if np.any(quad < -UV_TOLERANCE) or np.any(quad > 1 + UV_TOLERANCE):
            return False
        a, b = quad[1] - quad[0], quad[2] - quad[0]
        c, d = quad[3] - quad[2], quad[3] - quad[1]
        first = a[0] * b[1] - a[1] * b[0]
        second = c[0] * d[1] - c[1] * d[0]
        if min(abs(first), abs(second)) < 1e-6 or first * second <= 0:
            return False
        quads.append(quad)
    if np.any(np.abs(quads[0] - quads[1]) > UV_TOLERANCE):
        return False

    if (row["static_translation_limit_m"] != STATIC_TRANSLATION_M
            or row["static_rotation_limit_deg"] != STATIC_ROTATION_DEG
            or not 0 <= row["pose_delta_translation_m"] <= STATIC_TRANSLATION_M
            or not 0 <= row["pose_delta_rotation_deg"] <= STATIC_ROTATION_DEG):
        return False
    t1, t2 = (np.asarray(frame["camera_translation_world_m"], dtype=float)
              for frame in (display, processing))
    q1, q2 = (np.asarray(frame["camera_quaternion_world_xyzw"], dtype=float)
              for frame in (display, processing))
    n1, n2 = np.linalg.norm(q1), np.linalg.norm(q2)
    if not all(np.isclose(n, 1, atol=1e-4, rtol=0) for n in (n1, n2)):
        return False
    translation = np.linalg.norm(t2 - t1)
    rotation = math.degrees(2 * math.acos(min(1., abs(float((q1 / n1) @ (q2 / n2))))))
    # ARCore serializes float32 poses; allow a small numerical discrepancy in
    # its relative quaternion angle and world-translation calculation.
    return bool(abs(translation - row["pose_delta_translation_m"]) <= 1e-4
                and abs(rotation - row["pose_delta_rotation_deg"]) <= .1
                and translation <= STATIC_TRANSLATION_M + 1e-4
                and rotation <= STATIC_ROTATION_DEG + .1)


def _candidate_mapping_valid(row):
    view = np.asarray(row["view_pixel"], dtype=float)
    if np.any(np.abs(np.asarray(row["view_roundtrip_pixel"]) - view) > 1):
        return False
    x, y = view / row["view_size"]
    y = 1 - y
    weights = ([1 - x - y, x, y, 0] if x + y <= 1
               else [0, 1 - y, 1 - x, x + y - 1])
    quad = np.asarray(row["processing_frame"]["texture_uv_quad"]).reshape(4, 2)
    predicted_uv = np.asarray(weights) @ quad
    drawn = np.asarray(row["drawn_texture_uv"])
    actual = np.asarray(row["tap_texture_uv"])
    return bool(np.all(np.abs(predicted_uv - drawn) <= UV_TOLERANCE)
                and np.all(np.abs(drawn - actual) <= UV_TOLERANCE))


def _hit_reason(hit):
    if hit["plane_type"] is None:
        return "NON_PLANE"
    if hit["tracking"] != "TRACKING":
        return "NOT_TRACKING"
    if hit["subsumed"]:
        return "SUBSUMED"
    if hit["plane_type"] != "HORIZONTAL_UPWARD_FACING":
        return "NOT_UPWARD_HORIZONTAL"
    if hit["inside_polygon"] is not True:
        return "OUTSIDE_POLYGON"
    if hit["distance_m"] is None or hit["distance_m"] <= 0:
        return "INVALID_DISTANCE"
    return "ELIGIBLE"


def _candidate_hit_valid(row):
    hits = row["hit_candidates"]
    for hit in hits:
        is_plane = hit["plane_type"] is not None
        if (is_plane != (hit["subsumed"] is not None)
                or is_plane != (hit["inside_polygon"] is not None)
                or hit["reason"] != _hit_reason(hit)):
            return False
    eligible = next((hit for hit in hits if hit["reason"] == "ELIGIBLE"), None)
    return bool(eligible is not None and eligible["index"] == row["selected_hit_index"]
                and eligible["distance_m"] == row["hit_distance_m"])


def _predict_geometry(row, result, min_incidence):
    if row["status"] != "CANDIDATE":
        return row["status"]
    try:
        with np.errstate(over="raise", invalid="raise", divide="raise"):
            if not _candidate_association_valid(row):
                return "ASSOCIATION_INVALID"
            fx, fy = row["focal_length"]
            cx, cy = row["principal_point"]
            w, h = row["image_size"]
            u, v = row["image_pixel"]
            x, y = row["view_pixel"]
            vw, vh = row["view_size"]
            if not (0 <= x < vw and 0 <= y < vh and 0 <= u < w and 0 <= v < h
                    and fx > 0 and fy > 0 and 0 <= cx < w and 0 <= cy < h
                    and row["hit_distance_m"] > 0):
                raise ValueError("Invalid pixel, intrinsics or hit distance")
            if not _candidate_mapping_valid(row):
                return "IMAGE_MAPPING_INVALID"
            if not _candidate_hit_valid(row):
                return "HIT_SELECTION_INVALID"
            ray = cv_to_ar(pixel_ray_cv([u, v], [[fx, 0, cx], [0, fy, cy], [0, 0, 1]]))
            n = np.asarray(row["plane_normal_camera_ar"], dtype=float)
            origin = np.asarray(row["plane_origin_camera_ar_m"], dtype=float)
            norm = np.linalg.norm(n)
            if not np.isclose(norm, 1., atol=1e-4, rtol=0):
                raise ValueError("Plane normal must be unit length")
            n = n / norm
            incidence = min(1., abs(float(n @ ray)))
            result["incidence_deg"] = float(np.degrees(np.arcsin(incidence)))
            # A parallel ray has no finite forward intersection. Keep its
            # incidence rejection distinct from malformed geometry.
            if incidence <= 1e-12:
                return "RAY_NEAR_PARALLEL"
            point, distance, _ = intersection_and_jacobian(
                np.zeros(3), ray, n, -float(n @ origin))
            result["raw_slant_m"] = distance
            result["raw_intersection_succeeded"] = True
            inside = _inside_support(point, n, row["support_vertices_camera_ar_m"])
            if incidence < min_incidence:
                return "RAY_NEAR_PARALLEL"
            if not inside:
                return "OUTSIDE_SUPPORT"
            return "GEOMETRY_PASS"
    except (ValueError, FloatingPointError, OverflowError, np.linalg.LinAlgError):
        return "GEOMETRY_INVALID"


def predict(row, truth, min_incidence):
    result = {
        "sample_id": row["sample_id"], "split": truth["split"],
        "scenario": truth["scenario"], "capture_status": row["status"],
        "expected_valid": truth["expected_valid"],
        "contact_confirmed": truth["contact_confirmed"],
        "plane_ground_confirmed": truth["plane_ground_confirmed"],
        "truth_slant_m": truth["truth_slant_m"], "raw_slant_m": None,
        "raw_abs_error_m": None, "incidence_deg": None,
        "raw_intersection_succeeded": False, "geometry_passed": False,
        "accepted": False,
    }
    geometry_reason = _predict_geometry(row, result, min_incidence)
    result["geometry_reason"] = geometry_reason
    result["geometry_passed"] = geometry_reason == "GEOMETRY_PASS"
    if result["raw_intersection_succeeded"] and truth["expected_valid"]:
        result["raw_abs_error_m"] = abs(result["raw_slant_m"] - truth["truth_slant_m"])
    if not result["geometry_passed"]:
        result["reason"] = geometry_reason
    elif not truth["contact_confirmed"]:
        result["reason"] = "CONTACT_UNCONFIRMED"
    elif not truth["plane_ground_confirmed"]:
        result["reason"] = "GROUND_UNCONFIRMED"
    else:
        result.update(accepted=True, reason="DIAGNOSTIC_ACCEPT")
    return result


def summarize(rows):
    positives = [r for r in rows if r["expected_valid"]]
    negatives = [r for r in rows if not r["expected_valid"]]
    accepted = [r for r in rows if r["accepted"]]
    confirmed = [r for r in rows if r["contact_confirmed"] and r["plane_ground_confirmed"]]

    def rate(count, total):
        return count / total if total else None

    def errors(items):
        values = [r["raw_abs_error_m"] for r in items if r["raw_abs_error_m"] is not None]
        return {"count": len(values), "p50_m": float(np.percentile(values, 50)) if values else None,
                "p90_m": float(np.percentile(values, 90)) if values else None}

    def acceptance(items):
        count = sum(r["accepted"] for r in items)
        return {"samples": len(items), "accepted": count,
                "acceptance_rate": rate(count, len(items)),
                "rejection_rate": rate(len(items) - count, len(items))}

    def geometry(items):
        raw_count = sum(r["raw_intersection_succeeded"] for r in items)
        pass_count = sum(r["geometry_passed"] for r in items)
        return {"samples": len(items), "raw_intersection_count": raw_count,
                "raw_intersection_success_rate": rate(raw_count, len(items)),
                "geometry_success_count": pass_count,
                "geometry_success_rate": rate(pass_count, len(items))}

    return {
        "samples": len(rows), "positive_samples": len(positives), "negative_samples": len(negatives),
        "geometry": {"overall": geometry(rows), "positive": geometry(positives),
                     "negative": geometry(negatives)},
        "manual_assisted": {
            "overall": acceptance(rows), "positive": acceptance(positives),
            "negative": acceptance(negatives),
            "positive_coverage": rate(sum(r["accepted"] for r in positives), len(positives)),
            "negative_false_accept_rate": rate(sum(r["accepted"] for r in negatives), len(negatives)),
            "confirmed_evidence": {
                "overall": acceptance(confirmed),
                "positive": acceptance([r for r in confirmed if r["expected_valid"]]),
                "negative": acceptance([r for r in confirmed if not r["expected_valid"]]),
            },
            "accepted_errors": errors([r for r in accepted if r["expected_valid"]]),
        },
        "raw_errors": errors(positives),
        "capture_statuses": dict(Counter(r["capture_status"] for r in rows)),
        "geometry_reasons": dict(Counter(r["geometry_reason"] for r in rows)),
        "reasons": dict(Counter(r["reason"] for r in rows)),
    }


def evaluate(samples, truth, split, min_incidence):
    if set(samples) != set(truth):
        raise ValueError("Sample and truth IDs must match exactly; retain all rejected attempts")
    min_incidence = _number(min_incidence, "min_incidence")
    if split not in ("dev", "test") or not 0 < min_incidence <= 1:
        raise ValueError("Explicit split and incidence threshold required")
    session_splits = defaultdict(set)
    for key, row in samples.items():
        _validate_sample(row)
        _validate_truth(truth[key])
        if key != row["sample_id"] or key != truth[key]["sample_id"]:
            raise ValueError("Sample/truth dictionary key must equal sample_id")
        session_splits[row["ar_session_epoch_id"]].add(truth[key]["split"])
    if any(len(splits) > 1 for splits in session_splits.values()):
        raise ValueError("AR session overlaps development and test splits")
    rows = [predict(row, truth[key], min_incidence) for key, row in samples.items()
            if truth[key]["split"] == split]
    if not rows:
        raise ValueError(f"No samples for split {split}")
    groups = defaultdict(list)
    for row in rows:
        groups[row["scenario"]].append(row)
    return {
        "split": split, "min_incidence_sine": min_incidence, "metric_calibrated": False,
        "automatic_performance": None, "acceptance_uses_manual_evidence": True,
        "uncertainty_interval_coverage": None, "overall": summarize(rows),
        "by_scenario": {key: summarize(items) for key, items in sorted(groups.items())},
        "rows": rows,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("samples")
    parser.add_argument("truth")
    parser.add_argument("--split", choices=["dev", "test"], required=True)
    parser.add_argument("--min-incidence", type=float, required=True)
    parser.add_argument("--out", required=True)
    args = parser.parse_args()
    try:
        report = evaluate(read_samples(args.samples), read_truth(args.truth), args.split, args.min_incidence)
        # Serialize before touching the destination. Never emit NaN/Infinity.
        payload = json.dumps(report, indent=2, allow_nan=False)
        overall = json.dumps(report["overall"], indent=2, allow_nan=False)
        Path(args.out).write_text(payload + "\n", encoding="utf-8")
    except (OSError, ValueError) as exc:
        parser.error(str(exc))
    print(overall)


if __name__ == "__main__":
    main()
