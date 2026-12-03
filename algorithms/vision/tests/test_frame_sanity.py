"""帧方向自检的测试：用人体先验判 orientation 约定，不依赖 A 的口头确认。"""

from __future__ import annotations

import pytest

from algorithms.vision.frame_sanity import (
    check_orientation,
    upright_invariants,
)
from algorithms.vision.geometry import ImageGeometryLike
from algorithms.vision.pose_mapper import SourcePose2D


def geometry(orientation: int = 0, **kw) -> ImageGeometryLike:
    data = dict(image_id="img-1", width=1000, height=1000,
                orientation=orientation, orientation_kind="DEGREES_CW")
    data.update(kw)
    return ImageGeometryLike(**data)


def standing_pose(overrides: dict | None = None, drop: tuple[int, ...] = ()) -> SourcePose2D:
    """一张正立全身照的规范布局（u,v 归一化，v 向下）。"""
    base = {
        0: (0.50, 0.10),   # nose
        11: (0.42, 0.22),  # L shoulder
        12: (0.58, 0.22),  # R shoulder
        23: (0.44, 0.50),  # L hip
        24: (0.56, 0.50),  # R hip
        27: (0.44, 0.92),  # L ankle
        28: (0.56, 0.92),  # R ankle
    }
    if overrides:
        base.update({int(k): tuple(v) for k, v in overrides.items()})
    for index in drop:
        base.pop(index, None)
    points = [
        {"index": i, "u": u, "v": v, "valid": True, "visibility": 0.99, "presence": 0.99}
        for i, (u, v) in sorted(base.items())
    ]
    return SourcePose2D.model_validate(
        {
            "topology": "MEDIAPIPE_33",
            "image_id": "img-1",
            "coord_frame": "SOURCE_IMAGE_NORM",
            "points": points,
            "required_visible": [],
            "view_condition": None,
        }
    )


# --- 不变量本身 -------------------------------------------------------------

def test_upright_pose_passes():
    ok, metrics, reasons = upright_invariants(standing_pose())
    assert ok is True
    assert reasons == []
    assert metrics["nose_v"] < metrics["hip_v"] < metrics["ankle_v"]


def test_upside_down_pose_fails():
    flipped = {i: (u, 1.0 - v) for i, (u, v) in {
        0: (0.50, 0.10), 11: (0.42, 0.22), 12: (0.58, 0.22),
        23: (0.44, 0.50), 24: (0.56, 0.50), 27: (0.44, 0.92), 28: (0.56, 0.92),
    }.items()}
    ok, _m, reasons = upright_invariants(standing_pose(flipped))
    assert ok is False
    assert "SHOULDERS_BELOW_HIPS" in reasons


def test_wide_bbox_with_ankles_is_suspected_sidways():
    # 躺倒：人横着，宽 > 高
    lying = {0: (0.10, 0.50), 11: (0.25, 0.45), 12: (0.25, 0.55),
             23: (0.55, 0.45), 24: (0.55, 0.55), 27: (0.92, 0.45), 28: (0.92, 0.55)}
    ok, metrics, reasons = upright_invariants(standing_pose(lying))
    assert ok is False
    assert metrics["bbox_w"] > metrics["bbox_h"]
    assert "BBOX_WIDER_THAN_TALL" in reasons


def test_insufficient_trunk_points_is_not_a_pass():
    half_body = {0: (0.5, 0.2), 11: (0.42, 0.35), 12: (0.58, 0.35)}
    ok, _m, reasons = upright_invariants(standing_pose(half_body, drop=(23, 24, 27, 28)))
    assert ok is False, "没有髋部点时不能宣称通过"
    assert "INSUFFICIENT_TRUNK_POINTS" in reasons


# --- 方向约定判定 -----------------------------------------------------------

def test_correct_orientation_is_confirmed():
    result = check_orientation(standing_pose(), geometry(orientation=0))
    assert result.configured_ok is True
    assert result.orientation_mismatch is False
    assert 0 in result.passing_orientations


def test_wrong_orientation_convention_is_detected():
    """构造"图像实际需要转 90° 才正立"的姿态，但配置写 90 时结果反而躺倒。

    这正是 A 侧与 C 侧约定相反时会出现的情形：配置值不满足，另一个值满足。
    """
    pose = standing_pose()  # 已在 canonical 中正立
    result = check_orientation(pose, geometry(orientation=90))
    assert result.configured_ok is False
    assert result.orientation_mismatch is True
    assert 0 in result.passing_orientations
    assert 90 not in result.passing_orientations


def test_all_four_fail_means_pose_is_bad_not_orientation():
    """姿态本身不可信（关键点乱序）时，不应把锅甩给 orientation。"""
    broken = {0: (0.9, 0.9), 11: (0.1, 0.1), 12: (0.2, 0.15),
              23: (0.05, 0.05), 24: (0.07, 0.08), 27: (0.02, 0.02), 28: (0.03, 0.04)}
    result = check_orientation(standing_pose(broken), geometry(orientation=0))
    assert result.passing_orientations == []
    assert result.orientation_mismatch is False, "没有替代解时不能瞎指方向"


def test_180_and_270_are_distinguished():
    pose = standing_pose()
    r180 = check_orientation(pose, geometry(orientation=180))
    r270 = check_orientation(pose, geometry(orientation=270))
    # 180 与 270 都不该通过，且二者都不在通过列表中
    assert r180.configured_ok is False and r270.configured_ok is False
    assert 180 not in r180.passing_orientations
    assert 270 not in r270.passing_orientations


def test_orientation_uses_the_same_supported_polygon_as_remap():
    outside = geometry(valid_polygon=[[0, 0], [.1, 0], [.1, .1], [0, .1]])
    result = check_orientation(standing_pose(), outside)
    assert not result.configured_ok
    assert not result.passing_orientations
