"""PoC-02 wire schema, static association, geometry and reporting regressions."""

import copy
import csv
import json
import math
from pathlib import Path
import subprocess
import sys

import pytest

from experiments.demos.spatial.s06_ground_contact import evaluate_poc02 as ev


def snapshot(ar, camera, elapsed):
    return {
        "ar_frame_ns": str(ar), "android_camera_ns": str(camera),
        "observed_elapsed_ns": str(elapsed), "submitted_elapsed_ns": str(elapsed),
        "update_started_elapsed_ns": str(elapsed), "draw_successful": True, "uv_source": "tf",
        "tracking": "TRACKING", "view_size": [640, 480],
        "rotation_degrees": 0, "physical_rotation_degrees": 0,
        "surface_revision": 1, "swap_dims": False, "timestamp_order_valid": True,
        "texture_uv_quad": [0, 0, 1, 0, 0, 1, 1, 1],
        "camera_translation_world_m": [0, 0, 0],
        "camera_quaternion_world_xyzw": [0, 0, 0, 1],
    }


def candidate(key="a", epoch="session-a"):
    return {
        "schema_version": 1, "sample_id": key, "ar_session_epoch_id": epoch,
        "camera_id": "0", "depth_enabled": False, "terminal": True,
        "status": "CANDIDATE", "view_pixel": [320, 360], "view_size": [640, 480],
        "tap_received_ns": "1000", "tap_event_uptime_ms": "1", "local_clock": "ELAPSED_REALTIME_NANOS",
        "received_ns": "1200", "ar_frame_ns": "200",
        "display_frame": snapshot(100, 9000, 900),
        "processing_frame": snapshot(200, 9100, 1100),
        "association_mode": "STATIC_MARKER_NEXT_NEW_FRAME",
        "display_frame_semantics": "LAST_GL_DRAW_AT_TOUCH_CALLBACK_NOT_PRESENTATION_CONFIRMED",
        "static_scene_required": True, "max_wait_ns": "500000000",
        "display_to_processing_ar_delta_ns": "100", "display_to_processing_camera_delta_ns": "100",
        "pose_delta_translation_m": 0., "pose_delta_rotation_deg": 0.,
        "static_translation_limit_m": .02, "static_rotation_limit_deg": 2.,
        "image_pixel": [320, 360], "image_size": [640, 480],
        "focal_length": [400, 400], "principal_point": [320, 240],
        "tap_texture_uv": [.5, .25], "drawn_texture_uv": [.5, .25],
        "view_roundtrip_pixel": [320, 360],
        "plane_origin_camera_ar_m": [0, -1.5, -5],
        "plane_normal_camera_ar": [0, 1, 0],
        "support_vertices_camera_ar_m": [[-1, -1.5, -6], [1, -1.5, -6],
                                         [1, -1.5, -4], [-1, -1.5, -4]],
        "hit_candidates": [
            {"index": 0, "trackable_type": "Point", "tracking": "TRACKING",
             "plane_type": None, "subsumed": None, "inside_polygon": None,
             "distance_m": None, "reason": "NON_PLANE"},
            {"index": 1, "trackable_type": "Plane", "tracking": "TRACKING",
             "plane_type": "HORIZONTAL_UPWARD_FACING", "subsumed": False,
             "inside_polygon": True, "distance_m": 5.2, "reason": "ELIGIBLE"},
        ],
        "hit_count": 2, "selected_hit_index": 1, "hit_distance_m": 5.2,
    }


def test_spatial_diagnostic_extension_and_relative_pose_audit(tmp_path):
    from experiments.demos.spatial.s06_ground_contact.audit_spatial_diagnostics import audit

    def pose(x):
        return {'translation_m': [x, 0, 0], 'quaternion_xyzw': [0, 0, 0, 1]}

    rows = [candidate('old'), candidate('first'), candidate('second')]
    for i, row in enumerate(rows[1:]):
        row['ar_frame_ns'] = str(200 + i)
        row['processing_frame']['ar_frame_ns'] = row['ar_frame_ns']
        row['processing_frame']['camera_translation_world_m'] = [i + 1, 0, 0]
        pid = f'plane-{i + 1}'
        row['hit_candidates'][1]['x_plane_id'] = pid
        row['x_spatial_diagnostic'] = {
            'version': 1, 'ar_frame_ns': row['ar_frame_ns'], 'selection_observed': True,
            'selected_plane_id': pid, 'planes': [{'id': pid, 'distance_camera_m': 1.5}],
            'anchor_id': 'anchor-1', 'map_epoch_id': 'map-1', 'anchor_tracking': 'TRACKING',
            'camera_tracking': 'TRACKING', 'anchor_world': pose(i), 'camera_anchor': pose(1),
            'event_counts_since_previous_snapshot': {'SELECTED_PLANE_CHANGED': 1},
        }
    path = tmp_path / 'samples.jsonl'
    path.write_text(''.join(json.dumps(row) + '\n' for row in rows), encoding='utf-8')
    report = audit(ev.read_samples(path).values())['session-a']
    assert report['diagnostic_samples'] == 2
    assert report['valid_diagnostic_samples'] == 2
    assert report['selected_plane_counts'] == {'plane-1': 1, 'plane-2': 1}
    assert report['event_counts']['SELECTED_PLANE_CHANGED'] == 2
    assert report['max_relative_translation_residual_m'] == 0
    assert report['max_relative_rotation_residual_rad'] == 0
    assert report['errors'] == []
    assert report['metric_calibrated'] is False

    # Common world rotation and translation leave the anchor-relative pose invariant.
    from copy import deepcopy
    from math import sqrt
    moved = deepcopy(rows[2])
    diagnostic = moved['x_spatial_diagnostic']
    q = [0, 0, sqrt(0.5), sqrt(0.5)]
    diagnostic['anchor_world'] = {'translation_m': [3, 4, 0], 'quaternion_xyzw': q}
    moved['processing_frame']['camera_translation_world_m'] = [3, 5, 0]
    moved['processing_frame']['camera_quaternion_world_xyzw'] = [-v for v in q]
    diagnostic['anchor_reference_continuity_confirmed'] = True
    report = audit([moved])['session-a']
    assert report['anchor_reference_continuous_samples'] == 1
    assert report['max_relative_translation_residual_m'] < 1e-12
    assert report['max_relative_rotation_residual_rad'] < 1e-12

    diagnostic['anchor_tracking_interrupted'] = True
    report = audit([moved])['session-a']
    assert report['valid_diagnostic_samples'] == 0
    assert report['anchor_relative_samples'] == 0
    assert report['selected_plane_counts'] == {}
    assert report['event_counts'] == {}
    assert len(report['errors']) == 1


def test_reference_plane_policy_replay():
    from experiments.demos.spatial.s06_ground_contact.audit_spatial_diagnostics import reference_plane_policy

    root = {'subsumed_by': None, 'tracking': 'TRACKING', 'type': 'HORIZONTAL_UPWARD_FACING'}
    planes = {'old': dict(root, subsumed_by='mid'), 'mid': dict(root, subsumed_by='floor'),
              'floor': root, 'other': root}
    diagnostic = {'anchor_source_plane_id': 'old', 'anchor_reference_continuity_confirmed': True}
    row = {'hit_candidates': [{'index': 0, 'reason': 'ELIGIBLE', 'x_plane_id': 'other'},
                              {'index': 1, 'reason': 'ELIGIBLE', 'x_plane_id': 'floor'}]}
    assert reference_plane_policy(row, diagnostic, planes) == {
        'status': 'AMBIGUOUS_REFERENCE_HIT', 'reference_root_id': 'floor',
        'eligible_root_ids': ['floor', 'other'], 'reference_hit_index': 1}
    row['hit_candidates'][1]['reason'] = 'OUTSIDE_POLYGON'
    assert reference_plane_policy(row, diagnostic, planes)['status'] == 'REFERENCE_NOT_IN_HIT'
    row['hit_candidates'][1]['reason'] = 'ELIGIBLE'
    row['hit_candidates'][0]['reason'] = 'OUTSIDE_POLYGON'
    assert reference_plane_policy(row, diagnostic, planes)['status'] == 'REFERENCE_MATCH'
    row['hit_candidates'][0]['reason'] = 'ELIGIBLE'
    planes['other'] = dict(root, tracking='PAUSED')
    assert reference_plane_policy(row, diagnostic, planes)['status'] == 'UNRESOLVED_CANDIDATE'
    planes['other'] = dict(root, type='VERTICAL')
    assert reference_plane_policy(row, diagnostic, planes)['status'] == 'UNRESOLVED_CANDIDATE'
    diagnostic['anchor_reference_continuity_confirmed'] = False
    assert reference_plane_policy(row, diagnostic, planes)['status'] == 'REFERENCE_CONTINUITY_LOST'
    diagnostic['anchor_reference_continuity_confirmed'] = True
    planes['mid'] = dict(root, subsumed_by='old')
    assert reference_plane_policy(row, diagnostic, planes)['status'] == 'REFERENCE_UNAVAILABLE'


def test_reference_plane_audit_rejects_inconsistent_source_and_policy():
    from experiments.demos.spatial.s06_ground_contact.audit_spatial_diagnostics import audit

    first = candidate('first')
    first['hit_candidates'][1]['x_plane_id'] = 'floor'
    pose = {'translation_m': [0, 0, 0], 'quaternion_xyzw': [0, 0, 0, 1]}
    first['x_spatial_diagnostic'] = {
        'version': 1, 'ar_frame_ns': first['ar_frame_ns'], 'selection_observed': True,
        'selected_plane_id': 'floor', 'planes': [
            {'id': 'floor', 'subsumed_by': None, 'tracking': 'TRACKING',
             'type': 'HORIZONTAL_UPWARD_FACING', 'center_world': pose}],
        'anchor_id': 'anchor-1', 'map_epoch_id': 'map-1', 'anchor_source_plane_id': 'floor',
        'anchor_tracking': 'TRACKING', 'camera_tracking': 'TRACKING',
        'anchor_world': pose, 'camera_anchor': pose, 'anchor_reference_continuity_confirmed': True,
        'event_counts_since_previous_snapshot': {},
        'reference_plane_policy': {'status': 'REFERENCE_MATCH', 'reference_root_id': 'floor',
                                   'eligible_root_ids': ['floor'], 'reference_hit_index': 1},
    }
    changed = copy.deepcopy(first)
    changed['sample_id'] = 'changed'
    changed['x_spatial_diagnostic']['anchor_source_plane_id'] = 'other'
    malformed = copy.deepcopy(first)
    malformed['sample_id'] = 'malformed'
    malformed['x_spatial_diagnostic']['reference_plane_policy']['reference_hit_index'] = True
    report = audit([first, changed, malformed])['session-a']
    assert report['valid_diagnostic_samples'] == 1
    assert report['device_policy_verified_samples'] == 1
    assert report['reference_plane_policy_counts'] == {'REFERENCE_MATCH': 1}
    assert [error['reason'] for error in report['errors']] == [
        'Anchor source plane changed within session', 'Reference plane policy mismatch']


def test_anchor_plane_stability_and_common_mode_replay():
    from experiments.demos.spatial.s06_ground_contact.audit_spatial_diagnostics import audit

    identity = [0, 0, 0, 1]
    rotated = [0, 0, math.sqrt(.5), math.sqrt(.5)]

    def pose(t, q=identity):
        return {'translation_m': t, 'quaternion_xyzw': q}

    def sample(key, ns, anchor, camera, plane, relative_y, continuous=True):
        row = candidate(key)
        row['ar_frame_ns'] = str(ns)
        row['processing_frame'].update(ar_frame_ns=str(ns),
            camera_translation_world_m=camera['translation_m'],
            camera_quaternion_world_xyzw=camera['quaternion_xyzw'])
        row['hit_candidates'][1]['x_plane_id'] = 'floor'
        floor = {'id': 'floor', 'subsumed_by': None, 'tracking': 'TRACKING',
                 'type': 'HORIZONTAL_UPWARD_FACING', 'center_world': plane,
                 'center_anchor': pose([0, -.3, 0]),
                 'equation_anchor': {'normal_xyz': [0, 1, 0], 'offset_m': .3,
                                     'camera_signed_distance_m': relative_y + .3}}
        row['x_spatial_diagnostic'] = {
            'version': 1, 'ar_frame_ns': str(ns), 'selection_observed': True,
            'selected_plane_id': 'floor', 'planes': [floor, dict(floor, id='merged', subsumed_by='floor')],
            'anchor_id': 'a', 'map_epoch_id': 'm', 'anchor_source_plane_id': 'floor',
            'anchor_tracking': 'TRACKING', 'camera_tracking': 'TRACKING',
            'anchor_world': anchor, 'camera_anchor': pose([1, relative_y, 0]),
            'anchor_reference_continuity_confirmed': continuous,
            'event_counts_since_previous_snapshot': {},
        }
        return row

    first = sample('first', 200, pose([0, 0, 0]), pose([1, 2, 0]), pose([0, -.3, 0]), 2)
    second = sample('second', 300, pose([3, 4, 0], rotated), pose([1, 5, 0], rotated),
                    pose([3.3, 4, 0], rotated), 2)
    third = sample('third', 400, pose([3, 4, 0], rotated), pose([.9, 5, 0], rotated),
                   pose([3.3, 4, 0], rotated), 2.1)
    report = audit([first, second])['session-a']
    assert report['errors'] == []
    assert report['device_anchor_plane_equations_verified'] == 4
    assert set(report['anchor_root_plane_stability']) == {'floor'}
    stability = report['anchor_root_plane_stability']['floor']
    assert stability['observations'] == 2
    assert stability['offset_span_m'] < 1e-12
    assert stability['max_normal_change_from_first_deg'] < 1e-10
    changes = report['sampled_pose_change']
    assert changes['pairs'] == 1
    assert changes['maxima']['camera_world_delta']['translation_m'] == pytest.approx(3)
    assert changes['maxima']['anchor_predicted_camera_delta']['rotation_deg'] == pytest.approx(90)
    assert changes['maxima']['camera_prediction_residual']['translation_m'] < 1e-12

    report = audit([first, second, third])['session-a']
    assert report['sampled_pose_change']['pairs'] == 2
    assert report['sampled_pose_change']['maxima']['camera_prediction_residual']['translation_m'] == pytest.approx(.1)
    assert report['anchor_root_plane_stability']['floor']['camera_signed_distance_span_m'] == pytest.approx(.1)

    # Malformed device evidence must not contribute to stability or bridge pose pairs.
    malformed = copy.deepcopy(second)
    malformed['x_spatial_diagnostic']['planes'][0]['equation_anchor']['offset_m'] = -.3
    report = audit([first, malformed, third])['session-a']
    assert report['valid_diagnostic_samples'] == 2
    assert report['device_anchor_plane_equations_verified'] == 4
    assert report['sampled_pose_change']['pairs'] == 0
    assert report['errors'][0]['reason'] == 'Anchor plane equation mismatch'
    second['x_spatial_diagnostic']['anchor_reference_continuity_confirmed'] = False
    report = audit([first, second])['session-a']
    assert report['sampled_pose_change']['pairs'] == 0
    assert report['anchor_root_plane_stability']['floor']['observations'] == 1


def rejected(status, key="r", epoch="session-a"):
    row = {field: value for field, value in candidate(key, epoch).items()
           if field in ev.BASE_FIELDS}
    row.update(status=status, ar_frame_ns=None, processing_frame=None,
               display_to_processing_ar_delta_ns=None, display_to_processing_camera_delta_ns=None)
    return row


def truth(key, *, split="dev", valid=True, contact=True, ground=True):
    return {
        "sample_id": key, "split": split, "scenario": "marker",
        "expected_valid": valid, "contact_confirmed": contact,
        "plane_ground_confirmed": ground,
        "truth_slant_m": math.sqrt(27.25) if valid else None,
    }


def files(tmp_path, rows, labels):
    sample_path = tmp_path / "samples.jsonl"
    sample_path.write_text("".join(json.dumps(row) + "\n" for row in rows),
                           encoding="utf-8")
    truth_path = tmp_path / "truth.csv"
    with truth_path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=list(truth("a")))
        writer.writeheader()
        for label in labels:
            writer.writerow({key: int(value) if type(value) is bool else value
                             for key, value in label.items()})
    return sample_path, truth_path


def evaluate_rows(rows, labels=None, split="dev", threshold=.05):
    if labels is None:
        labels = [truth(row["sample_id"]) for row in rows]
    return ev.evaluate({r["sample_id"]: r for r in rows},
                       {r["sample_id"]: r for r in labels}, split, threshold)


def test_current_wire_and_manual_metrics(tmp_path):
    rows = [candidate("accepted"), candidate("no-contact"), candidate("false-accept"),
            rejected("BUSY", "busy"), rejected("TRACKING_UNAVAILABLE", "tracking")]
    labels = [truth("accepted"), truth("no-contact", valid=False, contact=False),
              truth("false-accept", valid=False), truth("busy"),
              truth("tracking", valid=False)]
    paths = files(tmp_path, rows, labels)
    report = ev.evaluate(ev.read_samples(paths[0]), ev.read_truth(paths[1]), "dev", .05)
    overall = report["overall"]
    assert overall["samples"] == 5
    assert overall["geometry"]["overall"]["raw_intersection_success_rate"] == .6
    assert overall["geometry"]["overall"]["geometry_success_rate"] == .6
    assert overall["manual_assisted"]["overall"]["acceptance_rate"] == .4
    assert overall["manual_assisted"]["positive_coverage"] == .5
    assert overall["manual_assisted"]["negative_false_accept_rate"] == pytest.approx(1/3)
    assert overall["manual_assisted"]["confirmed_evidence"]["overall"]["samples"] == 4
    assert overall["manual_assisted"]["confirmed_evidence"]["overall"]["acceptance_rate"] == .5
    assert overall["raw_errors"]["p50_m"] == pytest.approx(0)
    assert report["automatic_performance"] is None
    assert report["metric_calibrated"] is False
    assert report["uncertainty_interval_coverage"] is None
    assert report["rows"][1]["reason"] == "CONTACT_UNCONFIRMED"
    assert report["rows"][1]["geometry_passed"]
    assert report["by_scenario"]["marker"] == overall
    json.dumps(report, allow_nan=False)


@pytest.mark.parametrize("status", sorted(ev.CAPTURE_STATUSES - {"CANDIDATE"}))
def test_terminal_rejections_retained(status):
    row = rejected(status)
    if status in {"DISPLAY_FRAME_UNAVAILABLE", "SESSION_UNAVAILABLE"}:
        row["display_frame"] = None
    result = evaluate_rows([row])
    assert result["rows"][0]["reason"] == status
    assert result["overall"]["geometry"]["overall"]["geometry_success_rate"] == 0
    assert result["overall"]["manual_assisted"]["positive_coverage"] == 0


def test_invalid_wire_geometry_in_terminal_rows(tmp_path):
    invalid_tap = rejected("INVALID_TAP", "tap")
    invalid_tap.update(view_pixel=[None, -5], view_size=[0, -1])
    mapping = candidate("mapping")
    mapping.update(status="IMAGE_MAPPING_INVALID", image_pixel=[None, 999],
                   image_size=[0, -3], focal_length=[None, -1],
                   view_roundtrip_pixel=[None, None])
    mapping["processing_frame"]["camera_translation_world_m"] = [None, 0, 0]
    order = rejected("FRAME_ORDER_INVALID", "order")
    order.update(processing_frame=snapshot(50, 8000, 1100),
                 ar_frame_ns="50", display_to_processing_ar_delta_ns="-50",
                 display_to_processing_camera_delta_ns="-1000")
    order["processing_frame"]["timestamp_order_valid"] = False
    error = candidate("error")
    error.update(status="SAMPLE_ERROR", error_kind="RuntimeException",
                 hit_candidates=error["hit_candidates"][:1])
    del error["selected_hit_index"]
    paths = files(tmp_path, [invalid_tap, mapping, order, error],
                  [truth(key) for key in ("tap", "mapping", "order", "error")])
    report = ev.evaluate(ev.read_samples(paths[0]), ev.read_truth(paths[1]), "dev", .05)
    assert report["overall"]["samples"] == 4
    assert not any(r["accepted"] for r in report["rows"])


@pytest.mark.parametrize("field,value", [
    ("schema_version", True), ("schema_version", 1.0), ("depth_enabled", 0),
    ("terminal", False), ("status", "UNRECOGNIZED"), ("sample_id", " "),
    ("camera_id", 0), ("ar_session_epoch_id", "a b"), ("tap_received_ns", 1000),
    ("tap_received_ns", "01"), ("tap_received_ns", str(2**63)),
    ("received_ns", "999"), ("ar_frame_ns", "201"), ("view_size", [640., 480]),
    ("image_pixel", [True, 360]), ("image_pixel", ["320", 360]),
    ("image_pixel", [None, 360]), ("hit_distance_m", float("inf")),
    ("display_frame", None), ("selected_hit_index", True),
    ("selected_hit_index", 2), ("hit_count", 3), ("max_wait_ns", "499999999"),
    ("static_scene_required", False), ("association_mode", "unrecognized"),
    ("unexpected_field", 1),
])
def test_bad_sample_schema(field, value):
    row = candidate()
    row[field] = value
    with pytest.raises(ValueError):
        evaluate_rows([row])


def test_schema_missing_and_nested_extensions():
    row = candidate()
    row["x_diagnostic"] = {"example": True}
    row["display_frame"]["x_extension"] = 1
    assert evaluate_rows([row])["rows"][0]["accepted"]
    row["display_frame"]["typo"] = 1
    with pytest.raises(ValueError, match="unknown fields"):
        evaluate_rows([row])
    row = candidate()
    del row["processing_frame"]
    with pytest.raises(ValueError, match="missing fields"):
        evaluate_rows([row])
    row = candidate()
    del row["hit_candidates"]
    with pytest.raises(ValueError, match="missing fields"):
        evaluate_rows([row])


@pytest.mark.parametrize("field,value", [
    ("timestamp_order_valid", False), ("tracking", "PAUSED"),
    ("surface_revision", 2), ("swap_dims", True), ("rotation_degrees", 90),
    ("android_camera_ns", "8999"), ("ar_frame_ns", "50"),
    ("submitted_elapsed_ns", "999"), ("observed_elapsed_ns", "999"),
    ("update_started_elapsed_ns", "999"), ("draw_successful", False),
    ("uv_source", "fixed-flip"),
    ("texture_uv_quad", [0, 0, 0, 0, 0, 0, 0, 0]),
    ("camera_translation_world_m", [.1, 0, 0]),
    ("camera_quaternion_world_xyzw", [0, 0, 0, 2]),
])
def test_candidate_association_rechecks(field, value):
    row = candidate()
    row["processing_frame"][field] = value
    if field == "ar_frame_ns":
        row["ar_frame_ns"] = value
    result = evaluate_rows([row])["rows"][0]
    assert result["reason"] == "ASSOCIATION_INVALID"
    assert not result["raw_intersection_succeeded"]


@pytest.mark.parametrize("field,value,reason", [
    ("display_to_processing_ar_delta_ns", "99", "ASSOCIATION_INVALID"),
    ("display_to_processing_camera_delta_ns", "99", "ASSOCIATION_INVALID"),
    ("pose_delta_rotation_deg", 3, "ASSOCIATION_INVALID"),
    ("static_translation_limit_m", .5, "ASSOCIATION_INVALID"),
    ("view_roundtrip_pixel", [322, 360], "IMAGE_MAPPING_INVALID"),
    ("drawn_texture_uv", [.4, .25], "IMAGE_MAPPING_INVALID"),
    ("tap_texture_uv", [.5, .35], "IMAGE_MAPPING_INVALID"),
    ("selected_hit_index", 0, "HIT_SELECTION_INVALID"),
    ("hit_distance_m", 4, "HIT_SELECTION_INVALID"),
    ("focal_length", [0, 400], "GEOMETRY_INVALID"),
    ("plane_normal_camera_ar", [0, 2, 0], "GEOMETRY_INVALID"),
])
def test_candidate_rechecks(field, value, reason):
    row = candidate()
    row[field] = value
    assert evaluate_rows([row])["rows"][0]["reason"] == reason


def test_convex_support_and_raw_intersection():
    row = candidate()
    vertices = row["support_vertices_camera_ar_m"]
    assert evaluate_rows([row])["rows"][0]["accepted"]
    row["support_vertices_camera_ar_m"] = vertices[::-1]
    assert evaluate_rows([row])["rows"][0]["accepted"]
    for bad in ([vertices[i] for i in [0, 2, 1, 3]], vertices + [vertices[0]],
                [vertices[0], [0, -1.5, -6], *vertices[1:]],
                [vertices[0], vertices[1], [0, -1.5, -5], *vertices[2:]],
                [*vertices[:3], [-1, -1.4, -4]]):
        row["support_vertices_camera_ar_m"] = bad
        result = evaluate_rows([row])["rows"][0]
        assert result["reason"] == "GEOMETRY_INVALID"
        assert result["raw_intersection_succeeded"]
    row["support_vertices_camera_ar_m"] = [[x+3, y, z] for x, y, z in vertices]
    assert evaluate_rows([row])["rows"][0]["reason"] == "OUTSIDE_SUPPORT"
    row["support_vertices_camera_ar_m"] = vertices
    result = evaluate_rows([row], threshold=.9)["rows"][0]
    assert result["raw_intersection_succeeded"]
    assert result["reason"] == "RAY_NEAR_PARALLEL"


def test_split_isolation_and_exact_ids():
    a, b = candidate("a"), rejected("BUSY", "b")
    labels = [truth("a"), truth("b", split="test")]
    with pytest.raises(ValueError, match="overlaps"):
        evaluate_rows([a, b], labels)
    b["ar_session_epoch_id"] = "session-b"
    assert evaluate_rows([a, b], labels)["overall"]["samples"] == 1
    assert evaluate_rows([a, b], labels, split="test")["rows"][0]["reason"] == "BUSY"
    with pytest.raises(ValueError, match="match exactly"):
        evaluate_rows([a, b], labels[:1])
    with pytest.raises(ValueError, match="No samples"):
        evaluate_rows([a], labels[:1], split="test")
    with pytest.raises(ValueError, match="dictionary key"):
        ev.evaluate({"bad": a}, {"bad": labels[0]}, "dev", .05)


@pytest.mark.parametrize("threshold", [True, 0, -1, 1.01, "0.05", float("nan")])
def test_bad_threshold(threshold):
    with pytest.raises(ValueError):
        evaluate_rows([candidate()], threshold=threshold)


@pytest.mark.parametrize("payload", [
    '{"sample_id":"a","sample_id":"b"}',
    '{"x":{"a":1,"a":2}}', '{"x":NaN}', '{"x":Infinity}', '{"x":1e999}',
    "[]", "null",
])
def test_invalid_jsonl(tmp_path, payload):
    path = tmp_path / "bad.jsonl"
    path.write_text(payload, encoding="utf-8")
    with pytest.raises(ValueError, match="line 1"):
        ev.read_samples(path)


def test_duplicate_sample_id(tmp_path):
    path, _ = files(tmp_path, [candidate(), candidate()], [truth("a")])
    with pytest.raises(ValueError, match="Duplicate sample ID"):
        ev.read_samples(path)


@pytest.mark.parametrize("line", [
    "a,dev,marker,1,1,1,", "a,dev,marker,1,1,1,NaN",
    "a,dev,marker,0,1,1,-1", "a,dev,marker,0,1,1,1e999",
    "a,dev,marker,true,1,1,5", "a,train,marker,1,1,1,5",
    "a,dev,marker,1,1,1,5,extra", "a,dev,marker,1,1,1",
    " a,dev,marker,1,1,1,5", "a,dev,,1,1,1,5",
    "a,dev,marker,1,1,1, 5",
])
def test_invalid_truth_csv(tmp_path, line):
    path = tmp_path / "bad.csv"
    path.write_text(",".join(truth("a")) + "\n" + line + "\n", encoding="utf-8")
    with pytest.raises(ValueError):
        ev.read_truth(path)


def test_truth_csv_header_duplicate_and_empty(tmp_path):
    path = tmp_path / "bad.csv"
    header = ",".join(truth("a"))
    for content in ("", header + "\n", header + ",sample_id\n",
                    header + "\na,dev,m,1,1,1,5\na,test,m,1,1,1,5\n"):
        path.write_text(content, encoding="utf-8")
        with pytest.raises(ValueError):
            ev.read_truth(path)


def test_cli_strict_json(tmp_path):
    sample_path, truth_path = files(tmp_path, [rejected("SESSION_STOPPED")], [truth("r")])
    output = tmp_path / "report.json"
    command = [sys.executable, "-m", ev.__name__, str(sample_path), str(truth_path),
               "--split", "dev", "--min-incidence", ".05", "--out", str(output)]
    result = subprocess.run(command, cwd=Path(__file__).resolve().parents[1],
                            capture_output=True, text=True, check=True)
    report = json.loads(output.read_text(encoding="utf-8"), parse_constant=ev._reject_constant)
    assert json.loads(result.stdout, parse_constant=ev._reject_constant) == report["overall"]
    assert report["overall"]["raw_errors"]["p90_m"] is None
    old = output.read_bytes()
    command[command.index(".05")] = "nan"
    result = subprocess.run(command, cwd=Path(__file__).resolve().parents[1],
                            capture_output=True, text=True)
    assert result.returncode == 2
    assert output.read_bytes() == old
