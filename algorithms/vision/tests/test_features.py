"""C04 可解释属性测试：方向性、未知不补零、阈值标注未校准。"""

from __future__ import annotations

import numpy as np
import pytest
from PIL import Image, ImageFilter

from algorithms.vision.features import (
    EDGE_MARGIN,
    SOURCES,
    THRESHOLDS_VERSION,
    UNITS,
    extract,
    laplacian_var,
    to_luma,
)
from algorithms.vision.pose_mapper import Pose2D


def save_image(tmp_path, arr: np.ndarray, name: str = "img-1.png"):
    path = tmp_path / name
    Image.fromarray(arr, mode="RGB").save(path)
    return path


def flat(value: int, size=(64, 48)) -> np.ndarray:
    return np.full((size[1], size[0], 3), value, dtype=np.uint8)


def checker(size=(64, 48), block=4) -> np.ndarray:
    h, w = size[1], size[0]
    yy, xx = np.mgrid[0:h, 0:w]
    mask = ((yy // block) + (xx // block)) % 2 == 0
    arr = np.zeros((h, w, 3), dtype=np.uint8)
    arr[mask] = 255
    return arr


def pose_with(points, image_id="img-1", required_visible=None) -> dict:
    return {
        "topology": "MEDIAPIPE_33",
        "image_id": image_id,
        "coord_frame": "P_CANONICAL_NORM",
        "points": points,
        "required_visible": required_visible or [],
        "view_condition": None,
    }


def pt(index, u, v, valid=True):
    return {"index": index, "u": u, "v": v, "valid": valid, "visibility": 0.99, "presence": 0.99}


# --- 亮度与清晰度代理 -------------------------------------------------------

def test_luma_weights_are_documented_values():
    red = np.zeros((1, 1, 3), dtype=np.float32)
    red[0, 0, 0] = 1.0
    assert to_luma(red)[0, 0] == pytest.approx(0.2126, abs=1e-6)


def test_flat_gray_has_zero_blur_variance_and_mid_exposure(tmp_path):
    img = save_image(tmp_path, flat(128))
    feat = extract(img, image_id="img-1")
    assert feat.blur_laplacian_var == pytest.approx(0.0, abs=1e-9)
    assert feat.exposure_mean == pytest.approx(128 / 255, abs=2e-3)
    assert feat.clip_low == 0.0 and feat.clip_high == 0.0
    assert feat.validity["exposure_mean"] is True


def test_sharp_image_scores_higher_blur_variance_than_blurred(tmp_path):
    arr = checker()
    sharp = save_image(tmp_path, arr, "sharp.png")
    blurred_path = tmp_path / "blurred.png"
    Image.fromarray(arr, mode="RGB").filter(ImageFilter.GaussianBlur(2)).save(blurred_path)

    v_sharp = extract(sharp, image_id="a").blur_laplacian_var
    v_blur = extract(blurred_path, image_id="b").blur_laplacian_var
    assert v_sharp > v_blur, "清晰图必须比模糊图得分高"


def test_white_image_is_fully_clipped(tmp_path):
    img = save_image(tmp_path, flat(255))
    feat = extract(img, image_id="img-1")
    assert feat.clip_high == pytest.approx(1.0)


def test_black_image_is_fully_clipped_low(tmp_path):
    img = save_image(tmp_path, flat(0))
    feat = extract(img, image_id="img-1")
    assert feat.clip_low == pytest.approx(1.0)
    assert feat.exposure_mean == pytest.approx(0.0)


def test_laplacian_var_of_too_small_image_is_zero_not_error():
    assert laplacian_var(np.zeros((2, 2), dtype=np.float32)) == 0.0


# --- 构图属性 ---------------------------------------------------------------

def test_centered_subject_has_near_zero_offset(tmp_path):
    img = save_image(tmp_path, flat(128))
    pose = pose_with([pt(23, 0.4, 0.3), pt(24, 0.6, 0.3), pt(27, 0.45, 0.9), pt(28, 0.55, 0.9)])
    feat = extract(img, pose)
    assert feat.subject_center_u == pytest.approx(0.5)
    assert feat.subject_center_v == pytest.approx(0.6)
    assert feat.center_offset == pytest.approx(
        float(np.hypot(0.0, 0.1) / np.hypot(0.5, 0.5)), abs=1e-6
    )
    assert feat.subject_area_ratio == pytest.approx(0.2 * 0.6, abs=1e-6)


def test_subject_at_corner_has_large_offset(tmp_path):
    img = save_image(tmp_path, flat(128))
    pose = pose_with([pt(23, 0.02, 0.02), pt(24, 0.10, 0.10)])
    feat = extract(img, pose)
    assert feat.center_offset > 0.8


def test_bbox_touching_edge_flags_boundary_crop(tmp_path):
    img = save_image(tmp_path, flat(128))
    # 关键点齐全（不触发 missing_key），但左髋贴边
    pose = pose_with(
        [
            pt(0, 0.5, 0.10),
            pt(11, 0.30, 0.30),
            pt(12, 0.70, 0.30),
            pt(23, 0.001, 0.50),
            pt(24, 0.55, 0.50),
            pt(27, 0.40, 0.95),
            pt(28, 0.60, 0.95),
        ]
    )
    feat = extract(img, pose)
    assert feat.boundary_crop is True
    assert feat.reasons["boundary_crop"] == "bbox_touches_edge"


def test_missing_key_points_flag_crop_with_reasons(tmp_path):
    img = save_image(tmp_path, flat(128))
    pose = pose_with([pt(23, 0.4, 0.3), pt(24, 0.6, 0.3)])  # 没有鼻/肩/踝
    feat = extract(img, pose)
    assert feat.boundary_crop is True
    assert "missing_key_points" in feat.reasons["boundary_crop"]


# --- 未知不补零 -------------------------------------------------------------

def test_no_pose_leaves_composition_none_not_zero(tmp_path):
    img = save_image(tmp_path, flat(128))
    feat = extract(img, None, image_id="img-1")
    for key in ("subject_center_u", "subject_center_v", "center_offset", "subject_area_ratio", "boundary_crop"):
        assert getattr(feat, key) is None, f"{key} 必须是 None，不能是 0"
        assert feat.validity[key] is False
        assert feat.reasons[key] == "no_pose"
    # 技术属性仍然可用
    assert feat.validity["exposure_mean"] is True


def test_single_valid_point_is_not_enough(tmp_path):
    img = save_image(tmp_path, flat(128))
    feat = extract(img, pose_with([pt(23, 0.4, 0.3)]))
    assert feat.subject_area_ratio is None
    assert feat.reasons["subject_area_ratio"] == "too_few_points"


def test_image_id_required_without_pose(tmp_path):
    img = save_image(tmp_path, flat(128))
    with pytest.raises(ValueError):
        extract(img, None)


def test_mismatched_pose_is_rejected_with_explicit_or_implicit_image_id(tmp_path):
    img = save_image(tmp_path, flat(128))
    pose = pose_with([pt(11, .40, .4), pt(12, .60, .4)], image_id="other")
    for explicit in ("img-1", None):
        with pytest.raises(ValueError, match="belong"):
            extract(img, pose, image_id=explicit)


def test_half_body_does_not_require_ankles(tmp_path):
    img = save_image(tmp_path, flat(128))
    pose = pose_with([pt(0, .5, .2), pt(11, .4, .4), pt(12, .6, .4)])
    assert extract(img, pose, framing="half_body").boundary_crop is False
    assert extract(img, pose, framing="full_body").boundary_crop is True


# --- 元数据必须是"未校准"口径 ------------------------------------------------

def test_thresholds_are_marked_uncalibrated():
    meta = extract.__doc__ is not None  # 占位，确保模块可导入
    from algorithms.vision import features as f

    assert f.THRESHOLDS_VERSION.startswith("uncalibrated")
    assert f.FrameFeatures(image_id="x").as_metadata()["thresholds"]["calibrated"] is False


def test_every_feature_declares_source_and_unit():
    expected = {
        "subject_center_u", "subject_center_v", "center_offset", "subject_area_ratio",
        "boundary_crop", "exposure_mean", "clip_low", "clip_high", "blur_laplacian_var",
    }
    assert set(SOURCES) == expected
    assert set(UNITS) == expected
    assert SOURCES["exposure_mean"] == "DIRECT_IMAGE_MEASUREMENT"
    assert SOURCES["subject_center_u"] == "MODEL_DETECTION"


def test_edge_margin_is_small_and_declared():
    assert 0.0 < EDGE_MARGIN < 0.05


def test_pose2d_object_and_dict_give_same_result(tmp_path):
    img = save_image(tmp_path, flat(128))
    payload = pose_with([pt(23, 0.4, 0.3), pt(24, 0.6, 0.6)])
    a = extract(img, Pose2D.model_validate(payload))
    b = extract(img, payload)
    assert a.to_row() == b.to_row()
