"""视觉契约（03 多模态视觉）。

当前只覆盖 11 号「补充类型」中的 Pose2D 子合同与 03 号的 VlmAdvice 子对象。
完整 VisualObservation 见 vision/observation.py（后续补齐）。
"""

from .pose_mapper import (
    MEDIAPIPE_33_NAMES,
    Keypoint2D,
    Pose2D,
    VlmAdvice,
    observed_indices,
    missing_required,
    parse_pose2d,
)

__all__ = [
    "MEDIAPIPE_33_NAMES",
    "Keypoint2D",
    "Pose2D",
    "VlmAdvice",
    "observed_indices",
    "missing_required",
    "parse_pose2d",
]
