"""C↔A 几何契约对齐测试（依据 A 的 A_geometry_contract_qa.md，2026-11-30）。

A 的六条口径：
  Q1 orientation = 转正所需顺时针角度 0/90/180/270，等价 EXIF 1/6/3/8；
     display_rotation 是 Surface 常量 0..3，仅溯源
  Q2 crop_rect 半开 [left,right)×[top,bottom)
  Q3 width/height = 当前 image 实际缓冲区；canonical 由 01 定
  Q4 ARCORE_RUNTIME 不给 H，给 projection；只支持 H 的消费方应拒绝整帧
  Q5 mirrored 默认 false，只有像素真翻转才 true，另有 mirror_source
  Q6 ref_* 是 K 基准，width/height 是实际像素，按比例缩放；宽高比不一致必须走 crop/mapping
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from algorithms.vision.geometry import (
    CanonicalMapping,
    GeometryUnavailable,
    ImageGeometryLike,
    Intrinsics,
    is_mirrored,
    map_point,
    point_in_polygon,
    remap_pose,
    resolve_orientation,
)
from algorithms.vision.pose_mapper import SourcePose2D

REPO = Path(__file__).resolve().parents[3]
SAMPLE = REPO / "contracts" / "local_frame_bundle.sample.json"


@pytest.fixture(scope="module")
def bundle() -> dict:
    return json.loads(SAMPLE.read_text(encoding="utf-8"))


@pytest.fixture(scope="module")
def geometry(bundle) -> ImageGeometryLike:
    return ImageGeometryLike.from_contract(bundle["geometry"])


def identity_geometry(**kw) -> ImageGeometryLike:
    """不依赖 sample 的换算用几何：满幅、无映射。"""
    data = dict(image_id="img-1", width=1000, height=800, orientation=0,
                orientation_kind="DEGREES_CW",
                mapping=CanonicalMapping(kind="HOMOGRAPHY", H=[1,0,0,0,1,0,0,0,1], valid=True))
    data.update(kw)
    return ImageGeometryLike(**data)


# --- Q1: orientation 语义 ---------------------------------------------------

def test_sample_declares_clockwise_degrees_to_upright(geometry):
    assert geometry.orientation == 90
    assert geometry.orientation_kind == "DEGREES_CW"


def test_display_rotation_is_trace_only_not_orientation(geometry):
    """A 的 Q1：display_rotation 是 Surface 常量 0..3，禁止拿去当角度用。"""
    assert geometry.display_rotation == 0          # Surface.ROTATION_0
    assert geometry.sensor_orientation == 90
    assert geometry.orientation == 90              # 转正角度，不是 display_rotation
    # 若误把 display_rotation 当角度，90° 帧会被算成 0°；这里断言二者独立
    assert geometry.orientation != geometry.display_rotation


def test_unknown_orientation_definition_is_rejected():
    base = {"image_id": "i", "width": 100, "height": 100, "orientation": 90}
    with pytest.raises(GeometryUnavailable):
        ImageGeometryLike.from_contract({**base, "orientation_definition": "EXIF_CODE"})
    # 声明正确时不报错
    g = ImageGeometryLike.from_contract(
        {**base, "orientation_definition": "CLOCKWISE_DEGREES_TO_UPRIGHT"}
    )
    assert g.orientation == 90


def test_degrees_and_exif_equivalents(geometry):
    """Q1: 0/90/180/270 等价 EXIF 1/6/3/8。"""
    pairs = [(0, 1), (90, 6), (180, 3), (270, 8)]
    for degrees, exif in pairs:
        g_deg = identity_geometry(orientation=degrees, orientation_kind="DEGREES_CW")
        g_exif = identity_geometry(orientation=exif, orientation_kind="EXIF")
        assert map_point(0.2, 0.7, g_deg) == pytest.approx(map_point(0.2, 0.7, g_exif))


def test_wrong_orientation_kind_declaration_is_rejected():
    with pytest.raises(GeometryUnavailable):
        resolve_orientation(0, "EXIF")       # EXIF 无 0
    with pytest.raises(GeometryUnavailable):
        resolve_orientation(6, "DEGREES_CW")  # 度数无 6


# --- Q2: crop_rect 半开区间 ------------------------------------------------

def test_sample_crop_is_declared_half_open(geometry):
    assert geometry.crop_rect["bounds"] == "HALF_OPEN"


def test_closed_interval_declaration_is_rejected():
    base = {"image_id": "i", "width": 100, "height": 100, "orientation": 0}
    with pytest.raises(GeometryUnavailable):
        ImageGeometryLike.from_contract(
            {**base, "crop_rect": {"left": 0, "top": 0, "right": 100, "bottom": 100, "bounds": "CLOSED"}}
        )


def test_half_open_crop_width_is_right_minus_left():
    """半开区间：宽 = right - left，不含右边界。"""
    g = identity_geometry(crop_rect={"left": 0, "top": 0, "right": 500, "bottom": 800})
    assert map_point(0.5, 0.5, g) == pytest.approx((1.0, 0.5))
    g2 = identity_geometry(crop_rect=(0.0, 0.0, 500.0, 800.0))
    assert map_point(0.5, 0.5, g2) == pytest.approx((1.0, 0.5))


def test_crop_outside_region_is_not_clamped():
    g = identity_geometry(crop_rect={"left": 500, "top": 0, "right": 1000, "bottom": 800})
    # 源图左侧不在裁剪区内，映射后为负值；由调用方判 invalid，不夹到 0
    u, _v = map_point(0.1, 0.5, g)
    assert u < 0


# --- Q3: canonical 由 01 定，C 侧不自行选 ----------------------------------

def test_sample_exposes_canonical_size_and_valid_polygon(geometry):
    assert geometry.canonical_width == 2880
    assert geometry.canonical_height == 3840
    assert geometry.valid_polygon is not None
    assert len(geometry.valid_polygon) == 4


def test_point_outside_valid_polygon_is_rejected():
    poly = [[0.25, 0.0], [0.75, 0.0], [0.75, 1.0], [0.25, 1.0]]
    g = identity_geometry(valid_polygon=poly)
    assert map_point(0.5, 0.5, g) == pytest.approx((0.5, 0.5))  # 落在中间带内
    with pytest.raises(GeometryUnavailable):
        map_point(0.05, 0.5, g)  # 落在带外


def test_polygon_rule_marks_points_invalid_instead_of_guessing():
    poly = [[0.25, 0.0], [0.75, 0.0], [0.75, 1.0], [0.25, 1.0]]
    payload = {
        "topology": "MEDIAPIPE_33",
        "image_id": "img-1",
        "coord_frame": "SOURCE_IMAGE_NORM",
        "points": [
            {"index": 0, "u": 0.5, "v": 0.2, "valid": True, "visibility": 0.99, "presence": 0.99},
            {"index": 11, "u": 0.05, "v": 0.3, "valid": True, "visibility": 0.99, "presence": 0.99},
        ],
        "required_visible": [],
        "view_condition": None,
    }
    out = remap_pose(SourcePose2D.model_validate(payload), identity_geometry(valid_polygon=poly))
    by_index = {p.index: p for p in out.points}
    assert by_index[0].valid is True
    assert by_index[11].valid is False
    assert by_index[11].u is None and by_index[11].v is None


def test_point_in_polygon_basic_shapes():
    square = [[0, 0], [1, 0], [1, 1], [0, 1]]
    assert point_in_polygon(0.5, 0.5, square) is True
    assert point_in_polygon(1.5, 0.5, square) is False
    assert point_in_polygon(0.5, 0.5, []) is True  # 无多边形约束


# --- Q4: ARCORE_RUNTIME 拒绝整帧映射 --------------------------------------

def test_camera2_sample_maps_both_shoulders_once(geometry):
    pose = SourcePose2D.model_validate({
        "topology": "MEDIAPIPE_33", "image_id": geometry.image_id, "coord_frame": "SOURCE_IMAGE_NORM",
        "points": [{"index": i, "u": u, "v": .40, "valid": True} for i, u in [(11, .60), (12, .40)]],
    })
    mapped = remap_pose(pose, geometry)
    assert all(p.valid for p in mapped.points)
    assert [(p.u, p.v) for p in mapped.points] == [(.6, .633333), (.6, .366667)]
    with pytest.raises(GeometryUnavailable):
        remap_pose(mapped, geometry)
    from dataclasses import replace
    runtime = replace(geometry, mapping=CanonicalMapping(kind="ARCORE_RUNTIME", valid=True))
    with pytest.raises(GeometryUnavailable, match="ARCORE_RUNTIME"):
        remap_pose(pose, runtime)


def test_unavailable_mapping_refuses_frame():
    g = ImageGeometryLike("img-1", 1000, 800, mapping=CanonicalMapping(kind="UNAVAILABLE", valid=False))
    with pytest.raises(GeometryUnavailable):
        map_point(0.25, 0.75, g)


def test_homography_still_applies_when_declared():
    H = [0.5, 0, 0, 0, 0.5, 0, 0, 0, 1]
    g = identity_geometry(mapping=CanonicalMapping(kind="HOMOGRAPHY", H=H, valid=True))
    assert map_point(0.4, 0.8, g) == pytest.approx((0.2, 0.4))


def test_homography_without_coefficients_is_rejected():
    g = identity_geometry(mapping=CanonicalMapping(kind="HOMOGRAPHY", H=None, valid=True))
    with pytest.raises(GeometryUnavailable):
        map_point(0.5, 0.5, g)


# --- Q5: mirrored 与 mirror_source -----------------------------------------

def test_sample_mirror_fields(geometry):
    assert geometry.mirrored is False
    assert geometry.mirror_source == "NONE"


def test_mirrored_flag_swaps_left_right(geometry):
    payload = {
        "topology": "MEDIAPIPE_33",
        "image_id": "img-1",
        "coord_frame": "SOURCE_IMAGE_NORM",
        "points": [
            {"index": 11, "u": 0.3, "v": 0.4, "valid": True, "visibility": 0.99, "presence": 0.99}
        ],
        "required_visible": [],
        "view_condition": None,
    }
    g = identity_geometry(mirrored=True)
    out = remap_pose(SourcePose2D.model_validate(payload), g)
    assert [p.index for p in out.points] == [12], "mirrored=true 必须交换左右语义"
    assert out.points[0].u == pytest.approx(0.7)



def test_degrees_rotation_is_not_a_mirror():
    assert is_mirrored(identity_geometry(orientation=90)) is False
    assert is_mirrored(identity_geometry(orientation=90, mirrored=True)) is True


# --- Q6: 内参按 ref_* 缩放，宽高比不一致必须拒绝 ---------------------------

def test_intrinsics_scale_proportionally():
    k = Intrinsics(fx=1000, fy=1000, cx=500, cy=400, ref_width=1000, ref_height=800)
    scaled = k.scaled_for(500, 400)
    assert scaled.fx == pytest.approx(500)
    assert scaled.cx == pytest.approx(250)
    assert (scaled.ref_width, scaled.ref_height) == (500, 400)


def test_intrinsics_refuse_aspect_change():
    """Q6：16:9 vs 4:3 不是缩放，必须走 crop/mapping。"""
    k = Intrinsics(fx=1000, fy=1000, cx=500, cy=400, ref_width=1920, ref_height=1080)
    with pytest.raises(GeometryUnavailable):
        k.scaled_for(3840, 2880)  # 4:3


def test_intrinsics_reject_missing_reference_size():
    k = Intrinsics(fx=1000, fy=1000, cx=500, cy=400, ref_width=0, ref_height=0)
    with pytest.raises(GeometryUnavailable):
        k.scaled_for(1920, 1080)


def test_intrinsics_from_contract(geometry):
    assert geometry.intrinsics is not None
    assert geometry.intrinsics.ref_width == 1920
    scaled = geometry.intrinsics.scaled_for(960, 540)
    assert scaled.fx == pytest.approx(geometry.intrinsics.fx / 2)


def test_mirror_reflects_supported_region_and_coordinates_together():
    g = identity_geometry(mirrored=True, valid_polygon=[[.1, 0], [.4, 0], [.4, 1], [.1, 1]])
    assert map_point(.2, .5, g) == pytest.approx((.8, .5))
    with pytest.raises(GeometryUnavailable):
        map_point(.8, .5, g)
