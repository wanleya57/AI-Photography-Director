"""C02 坐标映射测试：镜像、旋转、裁剪、单应、越界、缺失点、不可用映射。"""

from __future__ import annotations

import pytest

from algorithms.vision.geometry import (
    LEFT_RIGHT_PAIRS,
    SWAP_MAP,
    CanonicalMapping,
    GeometryUnavailable,
    ImageGeometryLike,
    is_mirrored,
    map_point,
    remap_pose,
)
from algorithms.vision.pose_mapper import SourcePose2D


def geometry(**overrides) -> ImageGeometryLike:
    base = dict(image_id="img-1", width=1000, height=800, orientation=1)
    base.update(overrides)
    return ImageGeometryLike(**base)


def pose_payload(points, required_visible=None, image_id="img-1") -> dict:
    return {
        "topology": "MEDIAPIPE_33",
        "image_id": image_id,
        "coord_frame": "SOURCE_IMAGE_NORM",
        "points": points,
        "required_visible": required_visible or [],
        "view_condition": None,
    }


def pt(index, u, v, valid=True, visibility=0.99, presence=0.99):
    return {"index": index, "u": u, "v": v, "valid": valid, "visibility": visibility, "presence": presence}


# --- EXIF 旋转 -------------------------------------------------------------

@pytest.mark.parametrize(
    "orientation,expected",
    [
        (1, (0.25, 0.75)),
        (3, (0.75, 0.25)),   # 180°
        (6, (0.25, 0.25)),   # 90° CW: (u,v) -> (1-v, u)
        (8, (0.75, 0.75)),   # 270° CW: (u,v) -> (v, 1-u)
    ],
)
def test_rotation_only(orientation, expected):
    got = map_point(0.25, 0.75, geometry(orientation=orientation))
    assert got == pytest.approx(expected)


def test_mirror_horizontal_flips_u():
    got = map_point(0.25, 0.75, geometry(orientation=2))
    assert got == pytest.approx((0.75, 0.75))


def test_unknown_orientation_is_rejected():
    with pytest.raises(GeometryUnavailable):
        map_point(0.5, 0.5, geometry(orientation=9))


def test_non_finite_source_is_rejected():
    with pytest.raises(GeometryUnavailable):
        map_point(float("nan"), 0.5, geometry())


# --- 裁剪 ------------------------------------------------------------------

def test_crop_offsets_and_rescales():
    # 裁掉左一半：原图 u=0.75 落在裁剪内 0.5
    g = geometry(crop_rect=(500.0, 0.0, 500.0, 800.0))
    u, v = map_point(0.75, 0.75, g)
    assert u == pytest.approx(0.5)
    assert v == pytest.approx(0.75)


def test_crop_with_zero_size_is_rejected():
    with pytest.raises(GeometryUnavailable):
        map_point(0.5, 0.5, geometry(crop_rect=(0.0, 0.0, 0.0, 800.0)))


# --- 单应 ------------------------------------------------------------------

def test_homography_applied_after_orientation():
    # 单位阵：结果应与 orientation 一致
    g = geometry(orientation=3, mapping=CanonicalMapping(kind="HOMOGRAPHY", H=[1, 0, 0, 0, 1, 0, 0, 0, 1], valid=True))
    assert map_point(0.25, 0.75, g) == pytest.approx((0.75, 0.25))


def test_homography_scale():
    H = [0.5, 0, 0, 0, 0.5, 0, 0, 0, 1]
    g = geometry(mapping=CanonicalMapping(kind="HOMOGRAPHY", H=H, valid=True))
    assert map_point(0.4, 0.8, g) == pytest.approx((0.2, 0.4))


def test_unavailable_mapping_refuses_frame():
    g = ImageGeometryLike("img-1", 1000, 800, mapping=CanonicalMapping(kind="UNAVAILABLE", valid=False))
    with pytest.raises(GeometryUnavailable):
        map_point(0.25, 0.75, g)


def test_nonnumeric_mapping_kind_is_rejected():
    """ARCORE_RUNTIME / CALIBRATED_NONLINEAR 有映射但 C 侧无数值形式，必须拒绝。"""
    for kind in ("ARCORE_RUNTIME", "CALIBRATED_NONLINEAR"):
        g = geometry(mapping=CanonicalMapping(kind=kind, valid=True))
        with pytest.raises(GeometryUnavailable):
            map_point(0.5, 0.5, g)


def test_declared_kind_but_invalid_is_rejected():
    g = geometry(mapping=CanonicalMapping(kind="HOMOGRAPHY", H=[1, 0, 0, 0, 1, 0, 0, 0, 1], valid=False))
    with pytest.raises(GeometryUnavailable):
        map_point(0.5, 0.5, g)


def test_homography_with_wrong_coefficient_count_is_rejected():
    g = geometry(mapping=CanonicalMapping(kind="HOMOGRAPHY", H=[1, 0, 0], valid=True))
    with pytest.raises(GeometryUnavailable):
        map_point(0.5, 0.5, g)


# --- 镜像的左右语义 ---------------------------------------------------------

def test_swap_map_is_symmetric_and_covers_all_pairs():
    for left, right in LEFT_RIGHT_PAIRS:
        assert SWAP_MAP[left] == right
        assert SWAP_MAP[right] == left
    assert 0 not in SWAP_MAP  # nose 不成对


def test_mirrored_pose_swaps_left_right_indices():
    payload = pose_payload([pt(11, 0.30, 0.40), pt(12, 0.70, 0.40)])
    mirrored = remap_pose(SourcePose2D.model_validate(payload), geometry(orientation=2))
    by_index = {p.index: p for p in mirrored.points}
    # 左肩的点搬到右肩索引上，且 u 被镜像
    assert by_index[12].u == pytest.approx(0.70)   # 0.30 -> 1-0.30 = 0.70
    assert by_index[11].u == pytest.approx(0.30)   # 0.70 -> 0.30
    assert by_index[12].valid and by_index[11].valid


def test_non_mirrored_pose_keeps_indices():
    payload = pose_payload([pt(11, 0.30, 0.40)])
    out = remap_pose(SourcePose2D.model_validate(payload), geometry(orientation=1))
    assert [p.index for p in out.points] == [11]
    assert out.points[0].u == pytest.approx(0.30)


def test_is_mirrored_covers_exif_mirror_orientations():
    for orientation in (2, 4, 5, 7):
        assert is_mirrored(geometry(orientation=orientation)) is True
    for orientation in (1, 3, 6, 8):
        assert is_mirrored(geometry(orientation=orientation)) is False
    assert is_mirrored(geometry(mirrored=True)) is True


def test_required_visible_indices_follow_the_swap():
    payload = pose_payload([pt(11, 0.30, 0.40), pt(12, 0.70, 0.40)], required_visible=[11])
    out = remap_pose(SourcePose2D.model_validate(payload), geometry(orientation=2))
    assert out.required_visible == [12]


# --- 越界与缺失 -------------------------------------------------------------

def test_out_of_range_after_mapping_becomes_null_not_clamped():
    # u=0.9 经 180° 后仍是 0.1；用单应放大 3 倍把它推出范围
    g = geometry(mapping=CanonicalMapping(kind="HOMOGRAPHY", H=[3, 0, 0, 0, 1, 0, 0, 0, 1], valid=True))
    out = remap_pose(SourcePose2D.model_validate(pose_payload([pt(0, 0.9, 0.5)])), g)
    p0 = out.points[0]
    assert p0.u is None and p0.v is None
    assert p0.valid is False
    assert p0.visibility == pytest.approx(0.99)  # 诊断信息保留


def test_missing_point_stays_missing():
    payload = pose_payload([{"index": 27, "u": None, "v": None, "valid": False, "visibility": 0.1, "presence": 0.1}])
    out = remap_pose(SourcePose2D.model_validate(payload), geometry())
    assert out.points[0].u is None and out.points[0].v is None
    assert out.points[0].valid is False


def test_no_person_pose_remaps_to_empty():
    out = remap_pose(SourcePose2D.model_validate(pose_payload([])), geometry())
    assert out.points == []


def test_image_id_mismatch_is_rejected():
    payload = pose_payload([pt(0, 0.5, 0.5)], image_id="img-other")
    with pytest.raises(GeometryUnavailable):
        remap_pose(SourcePose2D.model_validate(payload), geometry(image_id="img-1"))


def test_points_are_sorted_after_swap():
    payload = pose_payload([pt(12, 0.70, 0.40), pt(11, 0.30, 0.40)])
    out = remap_pose(SourcePose2D.model_validate(payload), geometry(orientation=2))
    assert [p.index for p in out.points] == [11, 12]
