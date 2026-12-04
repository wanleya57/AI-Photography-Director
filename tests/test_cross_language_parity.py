"""跨语言契约一致性：Kotlin 端与 Python 参考实现必须字段同构、阈值同值。

为什么要有这个测试：
  端上（Kotlin）是运行行为的唯一依据，Python 只是研究/离线对照。
  一旦端上加了字段或改了阈值而 Python 没跟上，离线验证就会得出"和 App 不一致"的结论，
  而且这种偏差在真机联调时最贵。所以这里**直接读 Kotlin 源码**做对照，
  而不是维护一份手抄的字段表。

覆盖：
  1. `Framing2DConfig` 的默认值（端上判据阈值）；
  2. `BodyObservation2D` / `FramingTargetSpec` / `GuidanceDecision` / `Keypoint2D` /
     `NormalizedBox` 的字段集合；
  3. C 侧两个姿势模板的肩宽必须落在端上允许的 [minShoulderSpanNorm, maxShoulderSpanNorm] 区间。
"""

from __future__ import annotations

import re
from pathlib import Path

import pytest

from algorithms.guidance import mvp_2d_guidance as py_guidance
from algorithms.vision.pose_templates import (
    DEFAULT_TEMPLATES,
    template_metrics,
)

REPO = Path(__file__).resolve().parents[1]
KOTLIN_CONTRACTS = (
    REPO / "android" / "app" / "src" / "main" / "java" / "com" / "dafeiyu"
    / "photodirector" / "guidance" / "MvpGuidanceContracts.kt"
)

# 已知且允许的命名差异：Kotlin -> Python
NAME_MAP = {
    "valid": "is_valid",
}

# 允许 Python 侧额外存在、但 Kotlin 不需要的字段（研究用扩展）
PYTHON_ONLY_FIELDS: dict[str, set[str]] = {}


def _kotlin_text() -> str:
    if not KOTLIN_CONTRACTS.exists():
        pytest.skip(f"Kotlin 契约文件不在：{KOTLIN_CONTRACTS}")
    return KOTLIN_CONTRACTS.read_text(encoding="utf-8")


def _snake(name: str) -> str:
    name = NAME_MAP.get(name, name)
    return re.sub(r"(?<!^)(?=[A-Z])", "_", name).lower()


def _kotlin_data_class_fields(text: str, class_name: str) -> list[str]:
    match = re.search(rf"data class {class_name}\(([\s\S]*?)\n\)", text)
    if not match:
        match = re.search(rf"data class {class_name}\(([\s\S]*?)\n\)\s*:?", text)
    assert match, f"没找到 Kotlin data class {class_name}"
    fields = []
    for line in match.group(1).splitlines():
        m = re.match(r"\s*val (\w+):", line)
        if m:
            fields.append(m.group(1))
    return fields


def _kotlin_defaults(text: str, class_name: str) -> dict[str, float | int | bool | str]:
    match = re.search(rf"data class {class_name}\(([\s\S]*?)\n\)", text)
    assert match, f"没找到 Kotlin data class {class_name}"
    defaults: dict[str, float | int | bool | str] = {}
    for line in match.group(1).splitlines():
        m = re.match(r"\s*val (\w+): ([\w.]+) = ([^,]+?)(?:,|$)", line.rstrip())
        if not m:
            continue
        raw = m.group(3).strip().replace("_", "")
        if raw.endswith("L"):
            raw = raw[:-1]
        try:
            value: float | int | bool | str = float(raw)
            if value.is_integer():
                value = int(value)
        except ValueError:
            if raw in ("true", "false"):
                value = raw == "true"
            else:
                value = raw
        defaults[m.group(1)] = value
    return defaults


def _python_fields(cls) -> list[str]:
    import dataclasses

    assert dataclasses.is_dataclass(cls), f"{cls} 不是 dataclass"
    return [f.name for f in dataclasses.fields(cls)]


# --- 字段集合 --------------------------------------------------------------

@pytest.mark.parametrize(
    "kotlin_class,python_class",
    [
        ("BodyObservation2D", py_guidance.BodyObservation2D),
        ("FramingTargetSpec", py_guidance.FramingTargetSpec),
        ("GuidanceDecision", py_guidance.GuidanceDecision),
        ("Keypoint2D", py_guidance.Keypoint2D),
        ("NormalizedBox", py_guidance.NormalizedBox),
    ],
)
def test_field_sets_match(kotlin_class, python_class):
    kotlin_fields = [_snake(f) for f in _kotlin_data_class_fields(_kotlin_text(), kotlin_class)]
    python_fields = set(_python_fields(python_class))
    missing = [f for f in kotlin_fields if f not in python_fields]
    assert not missing, (
        f"{kotlin_class} 在 Kotlin 侧有、Python 侧没有：{missing}；"
        "端上算出来的字段在离线参考里读不到，会让对照结果失真"
    )


def test_body_observation_has_person_box_from_kotlin():
    """personBox 是端上用来做"人是否出画"判定的，Python 侧必须有同名字段。"""
    assert "person_box" in _python_fields(py_guidance.BodyObservation2D)


def test_guidance_decision_has_utterance_id():
    assert "utterance_id" in _python_fields(py_guidance.GuidanceDecision)


# --- 阈值同值 --------------------------------------------------------------

def test_framing_config_defaults_match_kotlin():
    kotlin_defaults = _kotlin_defaults(_kotlin_text(), "Framing2DConfig")
    assert kotlin_defaults, "没解析到任何 Kotlin 默认值"
    config = py_guidance.Framing2DConfig()
    mismatches = []
    for kotlin_name, kotlin_value in kotlin_defaults.items():
        py_name = _snake(kotlin_name)
        if not hasattr(config, py_name):
            mismatches.append((kotlin_name, "字段缺失", None))
            continue
        py_value = getattr(config, py_name)
        if isinstance(kotlin_value, float):
            if abs(float(py_value) - kotlin_value) > 1e-9:
                mismatches.append((kotlin_name, py_value, kotlin_value))
        elif py_value != kotlin_value:
            mismatches.append((kotlin_name, py_value, kotlin_value))
    assert not mismatches, f"端上与 Python 的判据阈值不一致：{mismatches}"


def test_every_python_config_field_exists_in_kotlin():
    """Python 侧不能有端上不认识的配置项，否则离线验证调的是不存在的旋钮。"""
    kotlin_names = {_snake(n) for n in _kotlin_defaults(_kotlin_text(), "Framing2DConfig")}
    python_names = set(_python_fields(py_guidance.Framing2DConfig))
    extra = python_names - kotlin_names - PYTHON_ONLY_FIELDS.get("Framing2DConfig", set())
    assert not extra, f"Python 侧多出端上没有的配置：{sorted(extra)}"


# --- 模板与端上区间的一致性 ------------------------------------------------

def test_pose_templates_fit_end_device_span_limits():
    """模板肩宽必须落在端上 [minShoulderSpanNorm, maxShoulderSpanNorm] 之内。"""
    config = py_guidance.Framing2DConfig()
    for template in DEFAULT_TEMPLATES:
        span = template_metrics(template)["shoulder_span"]
        assert config.min_shoulder_span_norm <= span <= config.max_shoulder_span_norm, (
            f"{template.template_id} 肩宽 {span} 超出端上允许区间 "
            f"[{config.min_shoulder_span_norm}, {config.max_shoulder_span_norm}]"
        )


def test_pose_templates_meet_min_torso_height():
    """半身模板的头到髋距离必须超过端上要求的最小躯干高度。"""
    from algorithms.vision.pose_templates import skeleton_in_box

    config = py_guidance.Framing2DConfig()
    for template in DEFAULT_TEMPLATES:
        pts = skeleton_in_box(template)
        top = min(pts[11][1], pts[12][1])
        bottom = max(pts[23][1], pts[24][1])
        torso = bottom - top
        assert torso >= config.min_torso_height_norm, (
            f"{template.template_id} 躯干高度 {torso:.3f} 低于端上要求 {config.min_torso_height_norm}"
        )


def test_template_visibility_thresholds_match_end_device():
    config = py_guidance.Framing2DConfig()
    from algorithms.vision.pose_templates import MIN_PRESENCE, MIN_VISIBILITY

    assert MIN_VISIBILITY == config.min_shoulder_visibility
    assert MIN_PRESENCE == config.min_keypoint_presence
