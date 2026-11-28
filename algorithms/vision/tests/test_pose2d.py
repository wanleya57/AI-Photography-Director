"""Pose2D / VlmAdvice 合同回归测试。

用例直接来自 13 号「历史 14 项参考检查」表，全部通过才允许冻结该子合同。
"""

from __future__ import annotations

import pytest
from pydantic import ValidationError

from algorithms.vision.pose_mapper import (
    MEDIAPIPE_33_NAMES,
    Pose2D,
    VlmAdvice,
    missing_required,
    observed_indices,
    parse_pose2d,
)
from algorithms.vision.pose_mapper import is_valid as pose_is_valid


def kp(index: int, u=None, v=None, valid=True, **extra):
    payload = {"index": index, "valid": valid}
    if u is not None or v is not None:
        payload["u"] = u
        payload["v"] = v
    payload.update(extra)
    return payload


def pose_payload(points, required_visible=None):
    return {
        "topology": "MEDIAPIPE_33",
        "image_id": "img-0001",
        "coord_frame": "P_CANONICAL_NORM",
        "points": points,
        "required_visible": required_visible or [],
        "view_condition": "half_body",
    }


def validate_advice(payload: dict) -> bool:
    try:
        VlmAdvice.model_validate(payload)
        return True
    except ValidationError:
        return False


# --- 13 号 14 项用例 -------------------------------------------------------

def test_case01_valid_point():
    """valid point -> True"""
    assert pose_is_valid(pose_payload([kp(0, 0.51, 0.12)]))


def test_case02_missing_point_is_observed_as_absent():
    """missing point -> True：33 点缺项允许，缺失即未观测。"""
    pose = parse_pose2d(pose_payload([kp(0, 0.5, 0.1), kp(11, 0.44, 0.30)]))
    assert observed_indices(pose) == [0, 11]
    assert 27 not in observed_indices(pose)
    assert len(pose.points) == 2


def test_case03_missing_valid_field_rejected():
    """missing valid -> False：valid 必填，不能静默缺省。"""
    bad = pose_payload([{"index": 0, "u": 0.5, "v": 0.1}])
    assert pose_is_valid(bad) is False


def test_case04_half_pair_rejected():
    """half pair -> False：u/v 必须成对。"""
    assert pose_is_valid(pose_payload([{"index": 0, "u": 0.5, "v": None, "valid": True}])) is False
    assert pose_is_valid(pose_payload([{"index": 0, "u": None, "v": 0.5, "valid": False}])) is False


def test_case05_out_of_bounds_rejected():
    """out of bounds -> False：越界不强裁成有效观测。"""
    assert pose_is_valid(pose_payload([kp(0, 1.4, 0.5)])) is False
    assert pose_is_valid(pose_payload([kp(0, -0.1, 0.5)])) is False


def test_case06_nan_rejected():
    """NaN -> False"""
    assert pose_is_valid(pose_payload([kp(0, float("nan"), 0.5)])) is False
    assert pose_is_valid(pose_payload([kp(0, 0.5, float("inf"))])) is False


def test_case07_unknown_extra_state_rejected():
    """unknown extra state -> False：extra=forbid。"""
    assert pose_is_valid(pose_payload([kp(0, 0.5, 0.5, state="OK")])) is False


def test_case08_diagnostic_pair_allowed():
    """diagnostic pair -> True：valid=False 可保留坐标，但不参与消费。"""
    pose = parse_pose2d(pose_payload([kp(27, 0.5, 0.9, valid=False)]))
    assert pose.points[0].u == 0.5
    assert observed_indices(pose) == []


def test_case09_string_valid_rejected():
    """string valid -> False：bool 严格类型。"""
    assert pose_is_valid(pose_payload([{"index": 0, "u": 0.5, "v": 0.5, "valid": "true"}])) is False


def test_case10_example_pose2d_accepted():
    """example Pose2D -> True"""
    payload = {
        "topology": "MEDIAPIPE_33",
        "image_id": "img-0001",
        "coord_frame": "P_CANONICAL_NORM",
        "points": [
            {"index": 0, "u": 0.51, "v": 0.12, "valid": True, "visibility": 0.98, "presence": 0.99},
            {"index": 27, "u": None, "v": None, "valid": False, "presence": False},
        ],
        "required_visible": [0, 27],
    }
    pose = parse_pose2d(payload)
    assert missing_required(pose) == [27]


def test_case11_duplicate_index_rejected():
    """duplicate index -> False"""
    assert pose_is_valid(pose_payload([kp(0, 0.1, 0.1), kp(0, 0.2, 0.2)])) is False


def test_case12_out_of_topology_rejected():
    """out of topology -> False"""
    assert pose_is_valid(pose_payload([kp(33, 0.5, 0.5)])) is False
    assert pose_is_valid(pose_payload([kp(0, 0.5, 0.5)], required_visible=[40])) is False


def test_case13_valid_vlm_advice_accepted():
    """valid VLM advice -> True"""
    assert validate_advice(
        {
            "frame_id": "frame-0007",
            "action_class": "POSE_ADJUSTMENT",
            "evidence_ids": ["obs-1"],
            "prohibited_geometry_claims": ["world_position"],
        }
    )


def test_case14_bad_vlm_enum_rejected():
    """bad VLM enum -> False"""
    assert validate_advice(
        {"frame_id": "frame-0007", "action_class": "MOVE_LEFT_LOVELY", "evidence_ids": []}
    ) is False


# --- 契约口径的补充断言 ---------------------------------------------------

def test_topology_size_is_33_and_names_complete():
    assert len(MEDIAPIPE_33_NAMES) == 33


def test_body_local_3d_never_treated_as_world_coordinates():
    """本子合同只承载归一化 2D；出现 3D/世界坐标字段必须被拒绝。"""
    bad = pose_payload([kp(0, 0.5, 0.5)])
    bad["points"][0]["z"] = -0.2
    assert pose_is_valid(bad) is False


def test_missing_required_blocks_auto_trigger():
    pose = parse_pose2d(pose_payload([kp(0, 0.5, 0.1)], required_visible=[0, 28, 29]))
    assert missing_required(pose) == [28, 29]


def test_coord_frame_must_be_canonical_norm():
    bad = pose_payload([kp(0, 0.5, 0.5)])
    bad["coord_frame"] = "P_IMG"
    assert pose_is_valid(bad) is False


@pytest.mark.parametrize("bad_image_id", ["", None, 123])
def test_image_id_required(bad_image_id):
    payload = pose_payload([kp(0, 0.5, 0.5)])
    payload["image_id"] = bad_image_id
    assert pose_is_valid(payload) is False
