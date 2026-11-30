"""帧方向自检：不依赖 A 回答"orientation 到底是哪种约定"，直接用人体先验判出来。

原理：人站直时，在 canonical 图里必然满足

    鼻.v < 肩.v < 髋.v < 踝.v        （v 越小越靠上）

把 orientation 的四个候选值（0/90/180/270）各试一遍，看哪个满足不变量：
  - 配置值与通过值一致 → 方向约定正确，可继续；
  - 配置值不满足、另一个值满足 → A 侧与 C 侧的约定差了一个方向，立刻可见；
  - 四个都不满足 → 姿态本身不可信（遮挡/坐姿/检出错误），不是方向问题。

这样"问 A"就从**阻塞项**变成**可并行确认项**：W3 第一次拿到真机帧时跑一次即可。
"""

from __future__ import annotations

from dataclasses import dataclass, field

from .geometry import GeometryUnavailable, ImageGeometryLike, remap_pose
from .pose_mapper import Pose2D

# 判正立用到的索引：鼻、双肩、双髋、双踝
NOSE = 0
SHOULDERS = (11, 12)
HIPS = (23, 24)
ANKLES = (27, 28)

CANDIDATE_ORIENTATIONS = (0, 90, 180, 270)


@dataclass
class SanityResult:
    upright: bool
    configured_orientation: int
    configured_ok: bool
    passing_orientations: list[int] = field(default_factory=list)
    reasons: list[str] = field(default_factory=list)
    metrics: dict = field(default_factory=dict)

    @property
    def orientation_mismatch(self) -> bool:
        """配置值不满足、但别的候选满足 —— 说明方向约定不一致。"""
        return (not self.configured_ok) and bool(self.passing_orientations)


def _points(pose: Pose2D) -> dict[int, tuple[float, float]]:
    return {
        p.index: (p.u, p.v)
        for p in pose.points
        if p.valid and p.u is not None and p.v is not None
    }


def _mean_v(points: dict, indices) -> float | None:
    vs = [points[i][1] for i in indices if i in points]
    return sum(vs) / len(vs) if vs else None


def upright_invariants(pose: Pose2D) -> tuple[bool, dict, list[str]]:
    """检查正立不变量，返回 (是否满足, 度量, 违反原因)。"""
    pts = _points(pose)
    reasons: list[str] = []
    metrics: dict = {}

    nose_v = pts[NOSE][1] if NOSE in pts else None
    shoulder_v = _mean_v(pts, SHOULDERS)
    hip_v = _mean_v(pts, HIPS)
    ankle_v = _mean_v(pts, ANKLES)

    metrics.update(
        {
            "nose_v": None if nose_v is None else round(nose_v, 4),
            "shoulder_v": None if shoulder_v is None else round(shoulder_v, 4),
            "hip_v": None if hip_v is None else round(hip_v, 4),
            "ankle_v": None if ankle_v is None else round(ankle_v, 4),
        }
    )

    if hip_v is not None and shoulder_v is not None:
        if shoulder_v >= hip_v:
            reasons.append("SHOULDERS_BELOW_HIPS")
    if nose_v is not None and shoulder_v is not None:
        if nose_v >= shoulder_v:
            reasons.append("HEAD_BELOW_SHOULDERS")
    if hip_v is not None and ankle_v is not None:
        if hip_v >= ankle_v:
            reasons.append("HIPS_BELOW_ANKLES")

    if len(pts) >= 2:
        us = [p[0] for p in pts.values()]
        vs = [p[1] for p in pts.values()]
        w = max(us) - min(us)
        h = max(vs) - min(vs)
        metrics["bbox_w"] = round(w, 4)
        metrics["bbox_h"] = round(h, 4)
        # 全身（有踝）时，高度应明显大于宽度，否则疑似躺倒/侧转
        if ankle_v is not None and h <= w:
            reasons.append("BBOX_WIDER_THAN_TALL")

    # 缺少躯干关键点时无法判定方向：既不算"通过"，也不算"方向错"，
    # 因此这里返回 ok=False 且只带 INSUFFICIENT_TRUNK_POINTS，
    # 调用方据此区分"证据不足"与"方向不符"。
    if shoulder_v is None or hip_v is None:
        reasons.append("INSUFFICIENT_TRUNK_POINTS")

    return (not reasons, metrics, reasons)


def check_orientation(
    pose: Pose2D,
    geometry: ImageGeometryLike,
    candidates: tuple[int, ...] = CANDIDATE_ORIENTATIONS,
) -> SanityResult:
    """对同一帧尝试四个方向，判断配置的 orientation 是否自洽。"""
    passing: list[int] = []
    last_metrics: dict = {}
    last_reasons: list[str] = []
    configured_ok = False

    for candidate in candidates:
        probe = ImageGeometryLike(
            image_id=geometry.image_id,
            width=geometry.width,
            height=geometry.height,
            orientation=candidate,
            orientation_kind="DEGREES_CW",
            mirrored=geometry.mirrored,
            crop_rect=geometry.crop_rect,
            mapping=geometry.mapping,
        )
        try:
            remapped = remap_pose(pose, probe)
        except GeometryUnavailable:
            continue
        ok, metrics, reasons = upright_invariants(remapped)
        if candidate == geometry.orientation:
            configured_ok = ok
            last_metrics = metrics
            last_reasons = reasons
        if ok:
            passing.append(candidate)

    return SanityResult(
        upright=configured_ok,
        configured_orientation=geometry.orientation,
        configured_ok=configured_ok,
        passing_orientations=passing,
        reasons=last_reasons,
        metrics=last_metrics,
    )
