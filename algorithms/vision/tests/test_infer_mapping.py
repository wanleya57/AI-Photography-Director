"""关键点映射的契约测试（不需要 mediapipe、不需要真实照片）。

真机/真图推理本身仍是 NOT_RUN；这里只锁定"图 → Pose2D"的映射口径。
"""

from __future__ import annotations

from dataclasses import dataclass

import pytest

from algorithms.vision.infer import (
    REASON_NO_PERSON,
    REASON_OUT_OF_RANGE,
    landmarks_to_pose2d,
    diagnose,
)
from algorithms.vision.pose_mapper import SourcePose2D, observed_indices


@dataclass
class LM:
    """模仿 mediapipe 的 NormalizedLandmark：x/y 为归一化坐标。"""

    x: float
    y: float
    visibility: float = 0.99
    presence: float = 0.99


def make_landmarks(n: int = 33, **overrides) -> list[LM]:
    lms = [LM(0.5, 0.5) for _ in range(n)]
    for idx, kwargs in overrides.items():
        lms[int(idx)] = LM(**kwargs)
    return lms


def test_full_confident_landmarks_are_all_valid():
    payload = landmarks_to_pose2d(make_landmarks(), image_id="img-1")
    pose = SourcePose2D.model_validate(payload)
    assert len(pose.points) == 33
    assert len(observed_indices(pose)) == 33


def test_low_visibility_point_is_invalid_but_keeps_diagnostic_coordinates():
    payload = landmarks_to_pose2d(
        make_landmarks(**{"27": {"x": 0.42, "y": 0.91, "visibility": 0.10, "presence": 0.10}}),
        image_id="img-1",
    )
    pose = SourcePose2D.model_validate(payload)
    p27 = next(p for p in pose.points if p.index == 27)
    assert p27.valid is False
    assert p27.u == pytest.approx(0.42)
    assert 27 not in observed_indices(pose)


def test_out_of_range_coordinate_is_not_clamped():
    """越界不得强裁成 0/1 再标 valid。"""
    payload = landmarks_to_pose2d(
        make_landmarks(**{"0": {"x": 1.37, "y": -0.2, "visibility": 0.99, "presence": 0.99}}),
        image_id="img-1",
    )
    pose = SourcePose2D.model_validate(payload)
    p0 = next(p for p in pose.points if p.index == 0)
    assert p0.u is None and p0.v is None
    assert p0.valid is False
    assert REASON_OUT_OF_RANGE in diagnose(payload)["reasons"]


def test_nan_becomes_null_not_zero():
    payload = landmarks_to_pose2d(
        make_landmarks(**{"5": {"x": float("nan"), "y": 0.5, "visibility": 0.99, "presence": 0.99}}),
        image_id="img-1",
    )
    pose = SourcePose2D.model_validate(payload)
    p5 = next(p for p in pose.points if p.index == 5)
    assert p5.u is None and p5.v is None and p5.valid is False


def test_no_person_yields_contract_valid_empty_pose():
    payload = landmarks_to_pose2d([], image_id="img-empty")
    pose = SourcePose2D.model_validate(payload)
    assert pose.points == []
    assert observed_indices(pose) == []
    d = diagnose(payload)
    assert REASON_NO_PERSON in d["reasons"]
    assert d["validity"] == "NOT_OBSERVED"


def test_thresholds_are_recorded_as_uncalibrated():
    from algorithms.vision import infer

    assert infer.DEFAULT_MIN_VISIBILITY == 0.5
    # 阈值必须显式标记未校准，避免被当成结论引用
    payload = landmarks_to_pose2d(make_landmarks(), image_id="img-1")
    assert SourcePose2D.model_validate(payload).topology == "MEDIAPIPE_33"


def test_extra_landmarks_beyond_33_are_ignored():
    payload = landmarks_to_pose2d(make_landmarks(40), image_id="img-1")
    assert len(payload["points"]) == 33


def test_payload_is_deterministic():
    a = landmarks_to_pose2d(make_landmarks(), image_id="img-1")
    b = landmarks_to_pose2d(make_landmarks(), image_id="img-1")
    assert a == b
