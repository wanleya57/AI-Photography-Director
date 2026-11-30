"""C↔A 几何契约对齐测试：直接用 A 侧真实 sample 当 fixture。

来源：contracts/local_frame_bundle.sample.json（A 的相机模块产出格式）。
目的：把我 geometry.py 的假设钉死在 A 的实际字段上，而不是我脑补的格式。
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from algorithms.vision.geometry import (
    CanonicalMapping,
    GeometryUnavailable,
    ImageGeometryLike,
    is_mirrored,
    map_point,
    resolve_orientation,
)

REPO = Path(__file__).resolve().parents[3]
SAMPLE = REPO / "contracts" / "local_frame_bundle.sample.json"


@pytest.fixture(scope="module")
def bundle() -> dict:
    return json.loads(SAMPLE.read_text(encoding="utf-8"))


@pytest.fixture(scope="module")
def geometry(bundle) -> ImageGeometryLike:
    return ImageGeometryLike.from_contract(bundle["geometry"])


# --- 直接从 A 的 sample 构造 -------------------------------------------------

def test_sample_file_exists_and_has_geometry():
    assert SAMPLE.exists(), "A 侧契约样例缺失，先确认 contracts/ 是否被移动"
    data = json.loads(SAMPLE.read_text(encoding="utf-8"))
    assert "geometry" in data
    assert data["geometry"]["image_id"]


def test_from_contract_reads_real_sample(geometry):
    assert geometry.image_id == "img-7f3a-000042"
    assert (geometry.width, geometry.height) == (1920, 1080)
    assert geometry.orientation == 90
    assert geometry.orientation_kind == "DEGREES_CW"
    assert geometry.mirrored is False


def test_sample_crop_rect_is_dict_and_parsed_as_full_frame(geometry):
    # A 的写法是像素边界对象，不是 (x,y,w,h)
    assert isinstance(geometry.crop_rect, dict)
    u, v = map_point(0.25, 0.75, geometry)
    # 满幅裁剪 + 90° 顺时针：(u,v) -> (1-v, u)
    assert u == pytest.approx(0.25)
    assert v == pytest.approx(0.25)


def test_sample_mapping_unavailable_means_no_mapping(geometry):
    """A 侧满幅帧的 mapping_to_canonical 恒为 UNAVAILABLE；语义是"不需要映射"。

    早期实现把它当错误，结果所有真实帧都无法做坐标映射；对齐 A 的契约后改为恒等。
    """
    assert geometry.mapping is not None
    assert geometry.mapping.is_identity is True
    # 不抛错，且等同于"不做映射"
    assert map_point(0.25, 0.75, geometry) == pytest.approx((0.25, 0.25))
    # 但真正不可数值化的 kinds 仍然必须拒绝
    for kind in ("ARCORE_RUNTIME", "CALIBRATED_NONLINEAR"):
        bad = ImageGeometryLike(
            image_id="i", width=100, height=100, orientation=0,
            orientation_kind="DEGREES_CW",
            mapping=CanonicalMapping(kind=kind, valid=True),
        )
        with pytest.raises(GeometryUnavailable):
            map_point(0.5, 0.5, bad)


# --- 两套 orientation 编码的等价性 ------------------------------------------

@pytest.mark.parametrize(
    "degrees,exif",
    [(0, 1), (90, 6), (180, 3), (270, 8)],
)
def test_degrees_and_exif_are_equivalent(degrees, exif):
    g_deg = ImageGeometryLike(image_id="i", width=100, height=100, orientation=degrees, orientation_kind="DEGREES_CW")
    g_exif = ImageGeometryLike(image_id="i", width=100, height=100, orientation=exif, orientation_kind="EXIF")
    point = (0.2, 0.7)
    assert map_point(*point, g_deg) == pytest.approx(map_point(*point, g_exif))


def test_auto_kind_resolves_both_domains_without_ambiguity():
    for value in (1, 3, 6, 8):
        kind, _t, _m = resolve_orientation(value, "AUTO")
        assert kind == "EXIF"
    for value in (0, 90, 180, 270):
        kind, _t, _m = resolve_orientation(value, "AUTO")
        assert kind == "DEGREES_CW"


def test_declaring_the_wrong_kind_is_rejected():
    # EXIF 没有 0，度数没有 6；显式声明错误种类时必须报错，不能猜
    with pytest.raises(GeometryUnavailable):
        resolve_orientation(0, "EXIF")
    with pytest.raises(GeometryUnavailable):
        resolve_orientation(6, "DEGREES_CW")


def test_degrees_90_is_not_treated_as_mirror():
    assert is_mirrored(ImageGeometryLike(image_id="i", width=10, height=10, orientation=90, orientation_kind="DEGREES_CW")) is False
    # 但 EXIF 2/4/5/7 是镜像
    assert is_mirrored(ImageGeometryLike(image_id="i", width=10, height=10, orientation=2, orientation_kind="EXIF")) is True


def test_degrees_orientation_does_not_swap_left_right_landmarks():
    from algorithms.vision.geometry import remap_pose
    from algorithms.vision.pose_mapper import Pose2D

    payload = {
        "topology": "MEDIAPIPE_33",
        "image_id": "i",
        "coord_frame": "P_CANONICAL_NORM",
        "points": [{"index": 11, "u": 0.3, "v": 0.4, "valid": True, "visibility": 0.9, "presence": 0.9}],
        "required_visible": [],
        "view_condition": None,
    }
    g = ImageGeometryLike(image_id="i", width=100, height=100, orientation=90, orientation_kind="DEGREES_CW")
    out = remap_pose(Pose2D.model_validate(payload), g)
    assert [p.index for p in out.points] == [11], "90° 旋转不是镜像，不得交换左右索引"
    assert out.points[0].u == pytest.approx(0.6)  # (1-0.4)


# --- 与 A 契约的往返 --------------------------------------------------------

def test_to_contract_roundtrip_preserves_crop_shape(geometry):
    payload = geometry.to_contract()
    assert payload["orientation"] == 90
    assert payload["orientation_kind"] == "DEGREES_CW"
    assert set(payload["crop_rect"]) == {"left", "top", "right", "bottom"}
    again = ImageGeometryLike.from_contract(payload)
    assert map_point(0.3, 0.6, again) == pytest.approx(map_point(0.3, 0.6, geometry))


def test_contract_geometry_with_homography_h_is_usable():
    payload = {
        "image_id": "img-x",
        "width": 1000,
        "height": 1000,
        "orientation": 0,
        "crop_rect": {"left": 0, "top": 0, "right": 1000, "bottom": 1000},
        "mapping_to_canonical": {
            "kind": "HOMOGRAPHY",
            "H": [1, 0, 0, 0, 1, 0, 0, 0, 1],
            "mapping_revision": 3,
            "valid": True,
        },
    }
    g = ImageGeometryLike.from_contract(payload)
    assert isinstance(g.mapping, CanonicalMapping)
    assert map_point(0.5, 0.5, g) == pytest.approx((0.5, 0.5))


def test_partial_crop_rect_object_maps_correctly():
    payload = {
        "image_id": "img-y",
        "width": 1000,
        "height": 800,
        "orientation": 0,
        "crop_rect": {"left": 500, "top": 0, "right": 1000, "bottom": 800},
    }
    g = ImageGeometryLike.from_contract(payload)
    u, v = map_point(0.75, 0.5, g)
    assert u == pytest.approx(0.5)
    assert v == pytest.approx(0.5)


def test_zero_size_crop_object_is_rejected():
    payload = {
        "image_id": "img-z",
        "width": 100,
        "height": 100,
        "crop_rect": {"left": 10, "top": 10, "right": 10, "bottom": 50},
    }
    g = ImageGeometryLike.from_contract(payload)
    with pytest.raises(GeometryUnavailable):
        map_point(0.5, 0.5, g)
