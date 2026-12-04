"""Pose2D 子合同（11 号「补充类型」+ 03 号 r1 参考实现）。

要点（不得自行放宽）：
  - index 唯一且在 topology 范围内；
  - u/v 要么同时有限且位于归一化范围，要么同时 null；
  - valid=True 必须有坐标对；
  - valid=False 可保留诊断坐标，但禁止参与投影/匹配/自动触发（本模块只校验，不消费）；
  - 缺失索引 = 未观测，不是 0；
  - required_visible 只是约束，执行端必须逐个检查。
"""

from __future__ import annotations

from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, ValidationError, model_validator

TOPOLOGY = "MEDIAPIPE_33"
TOPOLOGY_SIZE = 33

# BlazePose 33 点顺序（index -> 名称），仅用于日志与可视化，不参与校验
MEDIAPIPE_33_NAMES: tuple[str, ...] = (
    "nose",
    "left_eye_inner",
    "left_eye",
    "left_eye_outer",
    "right_eye_inner",
    "right_eye",
    "right_eye_outer",
    "left_ear",
    "right_ear",
    "mouth_left",
    "mouth_right",
    "left_shoulder",
    "right_shoulder",
    "left_elbow",
    "right_elbow",
    "left_wrist",
    "right_wrist",
    "left_pinky",
    "right_pinky",
    "left_index",
    "right_index",
    "left_thumb",
    "right_thumb",
    "left_hip",
    "right_hip",
    "left_knee",
    "right_knee",
    "left_ankle",
    "right_ankle",
    "left_heel",
    "right_heel",
    "left_foot_index",
    "right_foot_index",
)


class Keypoint2D(BaseModel):
    model_config = ConfigDict(extra="forbid", allow_inf_nan=False)

    index: int = Field(ge=0, strict=True)
    u: float | None = Field(None, ge=0.0, le=1.0)
    v: float | None = Field(None, ge=0.0, le=1.0)
    valid: bool = Field(strict=True)
    visibility: float | None = Field(None, ge=0.0, le=1.0)
    presence: float | None = Field(None, ge=0.0, le=1.0)

    @model_validator(mode="after")
    def _check_coordinate_pair(self) -> "Keypoint2D":
        if (self.u is None) != (self.v is None):
            raise ValueError("coordinates must be a pair or both null")
        if self.valid and self.u is None:
            raise ValueError("valid point requires coordinates")
        return self


class _Landmarks(BaseModel):
    model_config = ConfigDict(extra="forbid", allow_inf_nan=False)

    topology: Literal["MEDIAPIPE_33"]
    image_id: str = Field(min_length=1)
    points: list[Keypoint2D]
    required_visible: list[int] = Field(default_factory=list)
    view_condition: str | None = None

    @model_validator(mode="after")
    def _check_indices(self) -> "Pose2D":
        idx = [p.index for p in self.points]
        if len(set(idx)) != len(idx):
            raise ValueError("duplicate landmark index")
        if any(i >= TOPOLOGY_SIZE for i in idx):
            raise ValueError("landmark index out of topology range")
        if any(i < 0 or i >= TOPOLOGY_SIZE for i in self.required_visible):
            raise ValueError("invalid required_visible index")
        return self


class SourcePose2D(_Landmarks):
    coord_frame: Literal["SOURCE_IMAGE_NORM"]


class Pose2D(_Landmarks):
    coord_frame: Literal["P_CANONICAL_NORM"]


class VlmAdvice(BaseModel):
    """VLM 建议子对象。未知枚举、缺 frame_id 一律拒绝，不给 04 消费。"""

    model_config = ConfigDict(extra="forbid")

    frame_id: str = Field(min_length=1)
    action_class: Literal[
        "KEEP",
        "POSE_ADJUSTMENT",
        "CAMERA_ADJUSTMENT_CANDIDATE",
        "POSTPROCESS_ONLY",
        "UNSURE",
    ]
    evidence_ids: list[str]
    prohibited_geometry_claims: list[str] = Field(default_factory=list)


def parse_pose2d(payload: dict) -> Pose2D:
    """解析并校验一个 Pose2D 载荷；不合法直接抛 ValidationError。"""
    return Pose2D.model_validate(payload)


def observed_indices(pose: Pose2D) -> list[int]:
    """真正被观测到的索引（valid=True 且坐标存在）。"""
    return [p.index for p in pose.points if p.valid and p.u is not None and p.v is not None]


def missing_required(pose: Pose2D) -> list[int]:
    """required_visible 中尚未被有效观测的索引——执行端据此停步，不得自动触发。"""
    seen = set(observed_indices(pose))
    return [i for i in pose.required_visible if i not in seen]


def is_valid(payload: dict) -> bool:
    try:
        Pose2D.model_validate(payload)
        return True
    except ValidationError:
        return False
