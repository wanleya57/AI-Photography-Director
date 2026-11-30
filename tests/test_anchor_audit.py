"""Offline checks using constructed poses and tracking histories."""

import math
from dataclasses import replace

import numpy as np
import pytest

from algorithms.spatial.anchor_audit import audit_anchor_samples, relative_pose_errors
from algorithms.spatial.anchor_reader import parse_anchor_row
from algorithms.spatial.geometry import make_transform, rotation_x, rotation_z


def make_sample(index=1, camera="TRACKING", anchor="TRACKING"):
    available = camera == anchor == "TRACKING"
    identity = {"translation_m": [0, 0, 0], "quaternion_xyzw": [0, 0, 0, 1]}
    return parse_anchor_row({
        "ar_session_epoch_id": "session-1",
        "map_epoch_id": "map-1",
        "anchor_id": "anchor-1",
        "sample_index": index,
        "ar_frame_ns": str(100_000_000 * index),
        "received_ns": str(10_000_000 * index),
        "camera_tracking_state": camera,
        "anchor_tracking_state": anchor,
        "relative_pose_available": available,
        "T_world_from_camera": identity if available else None,
        "T_world_from_anchor": identity if available else None,
        "T_anchor_from_camera": identity if available else None,
    })


def test_same_frame_relative_transform_and_world_correction():
    # Independent construction: camera position is anchor origin plus R_A*[1,2,3].
    anchor_r = rotation_z(math.pi / 2)
    relative_r = rotation_x(math.pi / 3)
    anchor_t = np.array([4., 5., 6.])
    relative_t = np.array([1., 2., 3.])
    world_anchor = make_transform(anchor_r, anchor_t)
    world_camera = make_transform(anchor_r @ relative_r, anchor_t + anchor_r @ relative_t)
    relative = make_transform(relative_r, relative_t)
    first = replace(
        make_sample(),
        T_world_from_camera=world_camera,
        T_world_from_anchor=world_anchor,
        T_anchor_from_camera=relative,
    )
    correction = make_transform(rotation_x(-0.8), [-7, 3, 2])
    second = replace(
        first, sample_index=2, ar_frame_ns=200_000_000, received_ns=20_000_000,
        T_world_from_camera=correction @ world_camera,
        T_world_from_anchor=correction @ world_anchor,
    )
    result = audit_anchor_samples([first, second])
    assert result["offline_pass"]
    assert result["verified_samples"] == 2
    assert result["translation_error_m"]["max"] < 1e-12
    assert result["rotation_error_rad"]["max"] < 1e-12


def test_quaternion_sign_equivalence():
    sample = make_sample()
    row = {
        "ar_session_epoch_id": sample.ar_session_epoch_id,
        "map_epoch_id": sample.map_epoch_id,
        "anchor_id": sample.anchor_id,
        "sample_index": 1, "ar_frame_ns": "1", "received_ns": "2",
        "camera_tracking_state": "TRACKING", "anchor_tracking_state": "TRACKING",
        "relative_pose_available": True,
    }
    for field in ("T_world_from_camera", "T_world_from_anchor", "T_anchor_from_camera"):
        row[field] = {"translation_m": [0, 0, 0], "quaternion_xyzw": [0, 0, 0, 1]}
    row["T_anchor_from_camera"]["quaternion_xyzw"] = [0, 0, 0, -1]
    assert relative_pose_errors(parse_anchor_row(row)) == (0, 0)


@pytest.mark.parametrize("translation,angle", [(0.001, 0), (0, 0.001), (0, math.pi)])
def test_detect_wrong_relative_pose(translation, angle):
    sample = replace(
        make_sample(2),
        T_anchor_from_camera=make_transform(rotation_x(angle), [translation, 0, 0]),
    )
    result = audit_anchor_samples([make_sample(), sample, make_sample(3)])
    assert not result["offline_pass"]
    assert result["sequence_integrity_ok"]
    assert result["counts"]["relative_pose_mismatch"] == 1
    assert result["segments"] == [[0], [2]]
    assert result["translation_error_m"]["max"] == pytest.approx(translation)
    assert result["rotation_error_rad"]["max"] == pytest.approx(angle)


def test_small_error_respects_configured_tolerance():
    sample = replace(make_sample(), T_anchor_from_camera=make_transform(
        rotation_x(5e-5), [5e-5, 0, 0]))
    assert audit_anchor_samples([sample])["offline_pass"]
    assert not audit_anchor_samples([sample], rotation_atol_rad=1e-6)["offline_pass"]


@pytest.mark.parametrize("reported", [np.diag([2., 2., 2., 1.]), np.eye(3), None])
def test_invalid_reported_transform_cannot_pass_audit(reported):
    sample = replace(make_sample(), T_anchor_from_camera=reported)
    result = audit_anchor_samples([sample])
    assert not result["offline_pass"]
    assert result["counts"]["relative_pose_computation_error"] == 1
    assert result["verified_samples"] == 0


def test_pause_recovery_availability_and_anchor_stopped():
    samples = [
        make_sample(), make_sample(2, camera="PAUSED"), make_sample(3),
        make_sample(4, anchor="PAUSED"), make_sample(5),
        make_sample(6, anchor="STOPPED"),
    ]
    result = audit_anchor_samples(samples)
    assert result["offline_pass"]
    assert result["anchor_stopped"]
    assert result["availability_ratio"] == 0.5
    assert result["verified_ratio"] == 0.5
    assert result["segments"] == [[0], [2], [4]]
    assert result["tracking_pairs"] == {
        "TRACKING/TRACKING": 3, "PAUSED/TRACKING": 1,
        "TRACKING/PAUSED": 1, "TRACKING/STOPPED": 1,
    }
    assert len(result["tracking_transitions"]) == 6


def test_no_available_poses_is_not_a_pass():
    result = audit_anchor_samples([make_sample(camera="PAUSED")])
    assert result["sequence_integrity_ok"]
    assert not result["offline_pass"]
    assert result["availability_ratio"] == 0
    assert result["translation_error_m"] is None
    assert result["rotation_error_rad"] is None


@pytest.mark.parametrize("changes,reason", [
    ({"sample_index": 1}, "duplicate_sample"),
    ({"ar_frame_ns": 100_000_000}, "duplicate_frame"),
    ({"ar_frame_ns": 50_000_000}, "frame_out_of_order"),
    ({"received_ns": 10_000_000}, "received_time_error"),
    ({"received_ns": 5_000_000}, "received_time_error"),
])
def test_order_errors(changes, reason):
    samples = [make_sample(), replace(make_sample(2), **changes)]
    result = audit_anchor_samples(samples)
    assert result["counts"][reason] == 1
    assert not result["sequence_integrity_ok"]
    assert not result["offline_pass"]
    assert result["segments"] == [[0]]


def test_missing_samples_split_segments_even_at_start():
    result = audit_anchor_samples([make_sample(2), make_sample(5), make_sample(6)])
    assert result["counts"]["missing_samples"] == 3
    assert result["segments"] == [[0], [1, 2]]
    assert result["verified_samples"] == 3
    assert not result["offline_pass"]


def test_older_duplicate_and_out_of_order_are_excluded():
    samples = [
        make_sample(1), make_sample(4),
        replace(make_sample(1), received_ns=50_000_000),
        replace(make_sample(3), received_ns=60_000_000),
        replace(make_sample(5), received_ns=70_000_000),
    ]
    result = audit_anchor_samples(samples)
    assert result["counts"]["duplicate_sample"] == 1
    assert result["counts"]["duplicate_frame"] == 1
    assert result["counts"]["sample_out_of_order"] == 1
    assert result["counts"]["frame_out_of_order"] == 1
    assert result["segments"] == [[0], [1], [4]]


def test_anchor_stop_is_terminal():
    result = audit_anchor_samples([make_sample(anchor="STOPPED"), make_sample(2)])
    assert result["counts"]["after_anchor_stopped"] == 1
    assert result["verified_samples"] == 0
    assert not result["offline_pass"]


def test_camera_stop_cannot_resume_in_same_session():
    result = audit_anchor_samples([make_sample(camera="STOPPED"), make_sample(2)])
    assert result["counts"]["camera_restarted_after_stopped"] == 1
    assert not result["offline_pass"]


@pytest.mark.parametrize("field", ["ar_session_epoch_id", "map_epoch_id", "anchor_id"])
def test_audit_rejects_mixed_identity(field):
    with pytest.raises(ValueError, match="Mixed AR session"):
        audit_anchor_samples([make_sample(), replace(make_sample(2), **{field: "new"})])


@pytest.mark.parametrize("value", [-1, float("inf"), float("nan")])
def test_invalid_tolerance(value):
    with pytest.raises(ValueError, match="tolerances"):
        audit_anchor_samples([make_sample()], translation_atol_m=value)


def test_empty_audit():
    with pytest.raises(ValueError, match="Empty"):
        audit_anchor_samples([])
