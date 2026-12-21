"""两套半身姿势模板与控制图测试（C-vision.md #2/#3）。"""

from __future__ import annotations

import numpy as np
import pytest
from PIL import Image

from algorithms.vision.pose_templates import (
    DEFAULT_TEMPLATES,
    FRONT_RELAXED,
    SLIGHT_TURN,
    TEMPLATE_INDEX,
    NormBox,
    assess_against_kotlin_rules,
    check_templates_distinguishable,
    is_within_topology,
    render_control_image,
    save_template_assets,
    skeleton_in_box,
    template_metrics,
    to_openpose18,
)


# --- 模板身份与端侧 ID 对齐 -------------------------------------------------

def test_template_ids_match_kotlin_specs():
    """Kotlin HalfBodyPoseAssessor 的两个 id 必须在这里存在，否则端云词汇不一致。"""
    assert FRONT_RELAXED.template_id == "half_body_front_relaxed"
    assert SLIGHT_TURN.template_id == "half_body_slight_turn"
    assert (FRONT_RELAXED.version, SLIGHT_TURN.version) == ("v1", "v1")
    assert set(TEMPLATE_INDEX) == {("half_body_front_relaxed", "v1"), ("half_body_slight_turn", "v1")}


def test_two_default_templates_only():
    assert len(DEFAULT_TEMPLATES) == 2


def test_skeleton_indices_within_topology():
    for template in DEFAULT_TEMPLATES:
        assert is_within_topology(template), f"{template.template_id} 使用了越界索引"


# --- 模板必须能通过自己的判据 ---------------------------------------------

@pytest.mark.parametrize("template", DEFAULT_TEMPLATES)
def test_template_passes_its_own_assessor(template):
    """如果模板本身判不过 Kotlin 的阈值，用户摆对了 App 还会喊调整。"""
    status, hint = assess_against_kotlin_rules(template)
    assert status == "SATISFIED", f"{template.template_id} 未通过自己的判据：{status} / {hint}"


def test_templates_are_distinguishable():
    report = check_templates_distinguishable()
    assert report["distinct"] is True, report
    assert report["shoulder_span_delta"] >= 0.04
    assert report["shoulder_tilt_delta"] >= 0.03


def test_shoulder_span_ordering_matches_turn():
    """侧身模板的 canonical 肩宽必须比正面窄，这是 HalfBodyPoseAssessor 判侧身的依据。"""
    front = template_metrics(FRONT_RELAXED)
    turn = template_metrics(SLIGHT_TURN)
    assert turn["shoulder_span"] < front["shoulder_span"]
    # 侧身肩宽仍须低于端侧的 TURN_SPAN_LIMIT，否则模板自己判不过
    assert turn["shoulder_span"] <= 0.34
    # 正面肩线倾角必须低于 FRONT_TILT_LIMIT
    assert abs(front["shoulder_tilt"]) <= 0.045


# --- 骨架落点 ---------------------------------------------------------------

def test_skeleton_stays_inside_box():
    box = NormBox(0.25, 0.08, 0.75, 0.95)
    for template in DEFAULT_TEMPLATES:
        for index, (u, v) in skeleton_in_box(template, box).items():
            assert box.x0 <= u <= box.x1, f"{template.template_id}[{index}].u 越界"
            assert box.y0 <= v <= box.y1, f"{template.template_id}[{index}].v 越界"


def test_head_is_above_hips_in_both_templates():
    for template in DEFAULT_TEMPLATES:
        nose = template.skeleton[0]
        hips = template.skeleton[23]
        assert nose[1] < hips[1], f"{template.template_id} 头部不在髋部之上"


def test_invalid_box_is_rejected():
    with pytest.raises(ValueError):
        NormBox(0.5, 0.0, 0.4, 1.0)
    with pytest.raises(ValueError):
        NormBox(0.0, 0.0, 1.2, 1.0)


# --- OpenPose-18 转换 -------------------------------------------------------

def test_neck_is_midpoint_of_shoulders():
    box = NormBox(0.2, 0.1, 0.8, 0.95)
    pose18 = to_openpose18(skeleton_in_box(FRONT_RELAXED, box))
    ls, rs, neck = pose18[5], pose18[2], pose18[1]
    assert neck[0] == pytest.approx((ls[0] + rs[0]) / 2)
    assert neck[1] == pytest.approx((ls[1] + rs[1]) / 2)


def test_no_leg_joints_when_absent():
    """半身不画下肢：OpenPose 的 9/10/12/13（膝踝）不应出现。"""
    pose18 = to_openpose18(skeleton_in_box(FRONT_RELAXED, NormBox(0.2, 0.1, 0.8, 0.95)))
    for leg_index in (9, 10, 12, 13):
        assert leg_index not in pose18


def test_openpose_indices_are_sorted_and_small():
    pose18 = to_openpose18(skeleton_in_box(SLIGHT_TURN, NormBox(0.2, 0.1, 0.8, 0.95)))
    assert list(pose18) == sorted(pose18)
    assert max(pose18) < 18


# --- 控制图 ---------------------------------------------------------------

def test_control_image_is_black_background_with_drawn_pose():
    img = render_control_image(FRONT_RELAXED, width=192, height=256)
    arr = np.asarray(img)
    assert img.size == (192, 256)
    assert arr.shape == (256, 192, 3)
    non_black = int(np.any(arr > 0, axis=-1).sum())
    assert non_black > 200, "控制图上几乎没画出东西"


def test_two_templates_render_different_images():
    a = np.asarray(render_control_image(FRONT_RELAXED, width=192, height=256))
    b = np.asarray(render_control_image(SLIGHT_TURN, width=192, height=256))
    diff = int(np.any(a != b, axis=-1).sum())
    assert diff > 100, "两个模板的控制图差别太小，用户/模型都分不出"


def test_without_face_removes_eye_and_ear_edges():
    with_face = np.asarray(render_control_image(FRONT_RELAXED, width=256, height=256, with_face=True))
    no_face = np.asarray(render_control_image(FRONT_RELAXED, width=256, height=256, with_face=False))
    assert int(np.any(with_face > 0, axis=-1).sum()) > int(np.any(no_face > 0, axis=-1).sum())


def test_box_controls_placement():
    narrow = render_control_image(FRONT_RELAXED, box=NormBox(0.4, 0.1, 0.6, 0.9), width=200, height=200)
    arr = np.asarray(narrow)
    xs = np.where(np.any(arr > 0, axis=-1))[1]
    assert xs.min() >= 78 and xs.max() <= 122, "骨架应落在窄框内"


def test_save_template_assets(tmp_path):
    files = save_template_assets(tmp_path, size=(256, 320))
    assert len(files) == 2
    for path in files:
        assert path.exists()
        with Image.open(path) as im:
            assert im.size == (256, 320)
            assert im.mode == "RGB"
