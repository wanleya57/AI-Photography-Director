"""Synthetic fixtures matching the Android AnchorLogger payload."""

import json
import math

import numpy as np
import pytest

from algorithms.spatial.anchor_reader import parse_anchor_row, read_anchor_log
from algorithms.spatial.geometry import is_se3


def make_row():
    return {
        "ar_session_epoch_id": "session-1",
        "anchor_id": "anchor-1",
        "map_epoch_id": "map-1",
        "sample_index": 1,
        "ar_frame_ns": "9007199254740993",
        "received_ns": "500000000",
        "camera_tracking_state": "TRACKING",
        "anchor_tracking_state": "TRACKING",
        "relative_pose_available": True,
        "T_world_from_camera": {
            "translation_m": [1, 3, 0],
            "quaternion_xyzw": [0, 0, math.sqrt(0.5), math.sqrt(0.5)],
        },
        "T_world_from_anchor": {
            "translation_m": [1, 2, 0],
            "quaternion_xyzw": [0, 0, math.sqrt(0.5), math.sqrt(0.5)],
        },
        "T_anchor_from_camera": {
            "translation_m": [1, 0, 0],
            "quaternion_xyzw": [0, 0, 0, 1],
        },
    }


def test_parse_logger_row():
    sample = parse_anchor_row(make_row())
    assert sample.identity == ("session-1", "map-1", "anchor-1")
    assert sample.ar_frame_ns == 9007199254740993
    assert sample.received_ns == 500000000
    assert sample.valid
    assert is_se3(sample.T_world_from_camera)
    assert is_se3(sample.T_world_from_anchor)
    assert is_se3(sample.T_anchor_from_camera)
    np.testing.assert_allclose(sample.T_anchor_from_camera[:3, 3], [1, 0, 0])


@pytest.mark.parametrize("camera,anchor", [
    ("PAUSED", "TRACKING"), ("TRACKING", "PAUSED"),
    ("PAUSED", "PAUSED"), ("STOPPED", "TRACKING"),
    ("TRACKING", "STOPPED"), ("STOPPED", "STOPPED"),
])
def test_unavailable_requires_null_poses(camera, anchor):
    row = make_row()
    row.update(camera_tracking_state=camera, anchor_tracking_state=anchor,
               relative_pose_available=False)
    with pytest.raises(ValueError, match="null poses"):
        parse_anchor_row(row)
    for name in ("T_world_from_camera", "T_world_from_anchor", "T_anchor_from_camera"):
        row[name] = None
    sample = parse_anchor_row(row)
    assert not sample.valid
    assert sample.T_anchor_from_camera is None


@pytest.mark.parametrize("field,value", [
    ("ar_session_epoch_id", ""),
    ("map_epoch_id", "  "),
    ("anchor_id", 17),
    ("sample_index", True),
    ("sample_index", 1.0),
    ("sample_index", 0),
    ("sample_index", 2**63),
    ("ar_frame_ns", 1),
    ("ar_frame_ns", "0"),
    ("ar_frame_ns", "01"),
    ("ar_frame_ns", "1e3"),
    ("ar_frame_ns", "1\n"),
    ("ar_frame_ns", str(2**63)),
    ("received_ns", "-1"),
    ("received_ns", "0"),
    ("received_ns", None),
    ("camera_tracking_state", "UNKNOWN"),
    ("anchor_tracking_state", []),
    ("anchor_tracking_state", "PAUSED"),
    ("relative_pose_available", 1),
    ("relative_pose_available", False),
    ("T_anchor_from_camera", None),
])
def test_reject_bad_field(field, value):
    row = make_row()
    row[field] = value
    with pytest.raises(ValueError):
        parse_anchor_row(row)


@pytest.mark.parametrize("field,value", [
    ("translation_m", [1, 2]),
    ("translation_m", [1, 2, "3"]),
    ("translation_m", [1, 2, True]),
    ("translation_m", [1, 2, float("nan")]),
    ("translation_m", [1, 2, float("inf")]),
    ("translation_m", [1, 2, 10**400]),
    ("quaternion_xyzw", [0, 0, 0, 2]),
    ("quaternion_xyzw", [0, 0, 0, 0]),
    ("quaternion_xyzw", [0, 0, 1]),
])
def test_reject_invalid_pose(field, value):
    row = make_row()
    row["T_world_from_anchor"][field] = value
    with pytest.raises(ValueError):
        parse_anchor_row(row)


def test_required_fields_including_null_poses():
    row = make_row()
    for key in row:
        incomplete = row.copy()
        del incomplete[key]
        with pytest.raises(ValueError, match="Missing fields"):
            parse_anchor_row(incomplete)


@pytest.mark.parametrize("prefix", [
    "", "ANCHOR_POSE,", "I/SpatialAnchor( 123): ANCHOR_POSE,",
    "11-30 12:34:56.789  123  456 I SpatialAnchor: ANCHOR_POSE,",
])
def test_read_jsonl_and_logcat(tmp_path, prefix):
    path = tmp_path / "anchor.jsonl"
    path.write_text(
        "--------- beginning of main\n"
        + "ANCHOR_CREATED,anchor-1,map-1\n"
        + prefix + json.dumps(make_row()) + "\n",
        encoding="utf-8-sig",
    )
    assert len(read_anchor_log(path)) == 1


@pytest.mark.parametrize("payload", [
    "garbage", "ANCHOR_POSE,", "[]",
    '{"anchor_id":"a","anchor_id":"b"}',
    '{"x":NaN}', '{"x":Infinity}', '{"x":-Infinity}',
    "I/SpatialAnchor( 123): ANCHOR_POSE,{truncated",
])
def test_bad_line_is_not_silently_ignored(tmp_path, payload):
    path = tmp_path / "anchor.jsonl"
    path.write_text(json.dumps(make_row()) + "\n" + payload, encoding="utf-8")
    with pytest.raises(ValueError, match="line 2"):
        read_anchor_log(path)


@pytest.mark.parametrize("field", ["ar_session_epoch_id", "map_epoch_id", "anchor_id"])
def test_reject_mixed_identity(tmp_path, field):
    first, second = make_row(), make_row()
    second[field] = "different"
    path = tmp_path / "mixed.jsonl"
    path.write_text(json.dumps(first) + "\n" + json.dumps(second), encoding="utf-8")
    with pytest.raises(ValueError, match="Mixed AR session"):
        read_anchor_log(path)


def test_no_records(tmp_path):
    path = tmp_path / "empty.jsonl"
    path.write_text("MAP_INVALIDATED\n", encoding="utf-8")
    with pytest.raises(ValueError, match="No anchor records"):
        read_anchor_log(path)


@pytest.mark.parametrize("marker", [
    "SESSION_CHANGED", "FRAME_TIME_REGRESSION", "MAP_INVALIDATED",
    "ANCHOR_CREATED,anchor-1,map-1",
])
def test_unexpected_lifecycle_marker_fails(tmp_path, marker):
    path = tmp_path / "anchor.log"
    path.write_text(json.dumps(make_row()) + "\nW/SpatialAnchor(123): " + marker,
                    encoding="utf-8")
    with pytest.raises(ValueError, match="line 2"):
        read_anchor_log(path)


def test_creation_marker_must_match_row(tmp_path):
    path = tmp_path / "anchor.log"
    path.write_text("ANCHOR_CREATED,another-anchor,map-1\n" + json.dumps(make_row()),
                    encoding="utf-8")
    with pytest.raises(ValueError, match="identity differs"):
        read_anchor_log(path)


def test_expected_map_invalidation(tmp_path):
    row = make_row()
    row.update(anchor_tracking_state="STOPPED", relative_pose_available=False,
               T_world_from_camera=None, T_world_from_anchor=None,
               T_anchor_from_camera=None)
    path = tmp_path / "anchor.log"
    content = "ANCHOR_POSE," + json.dumps(row) + "\nMAP_INVALIDATED\n"
    path.write_text(content, encoding="utf-8")
    assert not read_anchor_log(path)[0].valid
    path.write_text(content + "ANCHOR_POSE," + json.dumps(make_row()), encoding="utf-8")
    with pytest.raises(ValueError, match="after MAP_INVALIDATED"):
        read_anchor_log(path)
