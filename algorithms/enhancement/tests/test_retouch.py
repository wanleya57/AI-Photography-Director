"""修图模块测试：原图不变、衍生可追溯、可回退、幂等。"""

from __future__ import annotations

import numpy as np
import pytest
from PIL import Image

from algorithms.enhancement.retouch import (
    Op,
    Recipe,
    apply_ops,
    load_rgb,
    render,
    sha256_file,
    srgb_to_linear,
)


@pytest.fixture()
def src_image(tmp_path):
    rng = np.random.default_rng(20261128)
    arr = rng.integers(0, 256, size=(48, 64, 3), dtype=np.uint8)
    arr[:8, :] = 18  # 暗部
    arr[-8:, :] = 240  # 高光
    path = tmp_path / "orig.png"
    Image.fromarray(arr, mode="RGB").save(path)
    return path


def make_recipe(n_ops=1) -> Recipe:
    ops = [Op("exposure_ev", {"ev": 0.5})][:n_ops]
    return Recipe(
        recipe_id="recipe-demo-1",
        source_artifact_id="art-orig-0001",
        version=1,
        ordered_ops=ops,
    )


def test_source_hash_unchanged(src_image, tmp_path):
    before = sha256_file(src_image)
    result = render(make_recipe(), src_image, tmp_path / "derived" / "out.png")
    assert result.ok
    assert sha256_file(src_image) == before
    assert result.source_unchanged


def test_derived_is_new_artifact_with_parent(src_image, tmp_path):
    result = render(make_recipe(), src_image, tmp_path / "out.png")
    assert result.derived_artifact_id and result.derived_artifact_id != "art-orig-0001"
    assert result.parent_artifact_id == "art-orig-0001"
    assert (tmp_path / "out.png").exists()


def test_same_recipe_is_idempotent(src_image, tmp_path):
    r1 = render(make_recipe(), src_image, tmp_path / "a.png")
    r2 = render(make_recipe(), src_image, tmp_path / "b.png")
    a, _ = load_rgb(tmp_path / "a.png")
    b, _ = load_rgb(tmp_path / "b.png")
    assert r1.ok and r2.ok
    assert r1.derived_sha256 == r2.derived_sha256
    assert np.array_equal(a, b)


def test_unknown_op_rolls_back_to_original(src_image, tmp_path):
    bad = Recipe(
        recipe_id="recipe-bad",
        source_artifact_id="art-orig-0001",
        version=1,
        ordered_ops=[Op("beautify_face_v9", {"strength": 1.0})],
    )
    dst = tmp_path / "derived.png"
    result = render(bad, src_image, dst)
    assert result.status == "FAILED"
    assert result.derived_artifact_id is None
    assert "unsupported op" in (result.rollback_reason or "")
    assert not dst.exists(), "失败不得留下衍生图"
    assert result.source_unchanged


def test_exposure_moves_linear_values_not_gamma():
    mid = np.full((4, 4, 3), 0.5, dtype=np.float32)
    out = apply_ops(mid, [Op("exposure_ev", {"ev": 1.0})])
    lin_before = srgb_to_linear(mid)[0, 0, 0]
    lin_after = srgb_to_linear(out)[0, 0, 0]
    assert lin_after == pytest.approx(lin_before * 2.0, rel=1e-5)


def test_clipping_is_recorded_not_silently_accepted(src_image, tmp_path):
    result = render(make_recipe(), src_image, tmp_path / "out.png")
    assert "clip_fraction" in result.quality_checks
    assert "clipping_within_tolerance" in result.quality_checks
    assert result.quality_checks["output_color_space"] == "sRGB"


def test_unapproved_lut_is_noop(src_image, tmp_path):
    recipe = Recipe(
        recipe_id="recipe-lut",
        source_artifact_id="art-orig-0001",
        version=1,
        ordered_ops=[Op("lut3d", {"lut_id": "warm-01", "approved": False})],
    )
    result = render(recipe, src_image, tmp_path / "out.png")
    assert result.ok


def test_exif_orientation_applied_once(tmp_path):
    arr = np.zeros((40, 20, 3), dtype=np.uint8)
    arr[:, :10] = 255
    path = tmp_path / "rot.jpg"
    img = Image.fromarray(arr, mode="RGB")
    exif = Image.Exif()
    exif[274] = 6  # 顺时针 90°
    img.save(path, format="JPEG", exif=exif, quality=95)

    recipe = Recipe("recipe-rot", "art-orig-rot", 1, [])
    out_path = tmp_path / "rot_out.png"
    result = render(recipe, path, out_path)
    assert result.ok
    assert result.quality_checks["orientation_normalized"] is True
    with Image.open(out_path) as out:
        assert out.size == (40, 20), "旋转一次后宽高应互换且不得再转"


def test_recipe_roundtrip_dict():
    recipe = make_recipe()
    again = Recipe.from_dict(recipe.to_dict())
    assert again.to_dict() == recipe.to_dict()


def test_render_does_not_accept_missing_source(tmp_path):
    recipe = make_recipe()
    result = render(recipe, tmp_path / "nope.png", tmp_path / "out.png")
    assert result.status == "FAILED"
    assert result.rollback_reason
