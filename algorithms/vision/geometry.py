"""Pose2D 坐标映射：源图 → P_CANONICAL_NORM（C02 核心交付物）。

处理顺序（顺序本身就是合同的一部分，A 侧必须与之一致）：

    u_px/v_px  ──(crop_rect)──▶  裁剪内归一化  ──(EXIF orientation)──▶  正立归一化
               ──(mapping_to_canonical: H)──▶  P_CANONICAL_NORM

不可妥协的几条：
  - 越界**不裁剪、不夹取**：结果不在 [0,1] 或非有限值 → u/v 置 null、valid=false；
  - 镜像（EXIF 2/4/5/7 或 mirrored=True）会反转左右语义，必须交换左右地标索引；
  - `mapping_to_canonical.valid=false` 或 `kind=UNAVAILABLE` → 拒绝映射并抛错，
    不返回"看起来还行"的坐标；
  - 缺失点保持缺失，不补、不插值。
"""

from __future__ import annotations

import math
from dataclasses import dataclass
from typing import Sequence

from .pose_mapper import Pose2D, TOPOLOGY_SIZE

# MEDIAPIPE_33 左右成对索引（0=nose 不成对）
LEFT_RIGHT_PAIRS: tuple[tuple[int, int], ...] = (
    (1, 4), (2, 5), (3, 6),           # eyes
    (7, 8),                            # ears
    (9, 10),                           # mouth
    (11, 12),                          # shoulders
    (13, 14),                          # elbows
    (15, 16),                          # wrists
    (17, 18), (19, 20), (21, 22),      # pinky / index / thumb
    (23, 24),                          # hips
    (25, 26),                          # knees
    (27, 28),                          # ankles
    (29, 30),                          # heels
    (31, 32),                          # foot index
)

SWAP_MAP: dict[int, int] = {}
for _l, _r in LEFT_RIGHT_PAIRS:
    SWAP_MAP[_l] = _r
    SWAP_MAP[_r] = _l

# EXIF orientation -> (旋转函数, 是否镜像)
MIRRORED_ORIENTATIONS = frozenset({2, 4, 5, 7})
VALID_ORIENTATIONS = frozenset(range(1, 9))


def _rotate_identity(u: float, v: float) -> tuple[float, float]:
    return u, v


def _rotate_90cw(u: float, v: float) -> tuple[float, float]:
    return 1.0 - v, u


def _rotate_180(u: float, v: float) -> tuple[float, float]:
    return 1.0 - u, 1.0 - v


def _rotate_270cw(u: float, v: float) -> tuple[float, float]:
    return v, 1.0 - u


def _mirror_h(u: float, v: float) -> tuple[float, float]:
    return 1.0 - u, v


def _mirror_v(u: float, v: float) -> tuple[float, float]:
    return u, 1.0 - v


def _transpose(u: float, v: float) -> tuple[float, float]:
    return v, u


def _antitranspose(u: float, v: float) -> tuple[float, float]:
    return 1.0 - v, 1.0 - u


# 单步完成"镜像 + 旋转"，避免两段式实现里的顺序错误
ORIENTATION_TRANSFORM = {
    1: _rotate_identity,
    2: _mirror_h,
    3: _rotate_180,
    4: _mirror_v,
    5: _transpose,
    6: _rotate_90cw,
    7: _antitranspose,
    8: _rotate_270cw,
}


class GeometryUnavailable(ValueError):
    """坐标映射不可用（缺失 H、无效标定等）。禁止用兜底坐标继续。"""


@dataclass(frozen=True)
class CanonicalMapping:
    """对应 11 号 ImageGeometry.mapping_to_canonical。"""

    kind: str = "UNAVAILABLE"  # HOMOGRAPHY | ARCORE_RUNTIME | CALIBRATED_NONLINEAR | UNAVAILABLE
    H: Sequence[float] | None = None  # 3x3 row-major
    mapping_revision: int = 0
    valid: bool = False

    def require_usable(self) -> None:
        if not self.valid or self.kind == "UNAVAILABLE":
            raise GeometryUnavailable(
                f"mapping_to_canonical unavailable (kind={self.kind}, valid={self.valid})"
            )
        if self.kind == "HOMOGRAPHY":
            if self.H is None or len(self.H) != 9:
                raise GeometryUnavailable("HOMOGRAPHY mapping requires 9 coefficients")
            if not all(math.isfinite(float(c)) for c in self.H):
                raise GeometryUnavailable("HOMOGRAPHY contains non-finite coefficient")


@dataclass(frozen=True)
class ImageGeometryLike:
    """对应 11 号 ImageGeometry 的 C 侧最小子集。"""

    image_id: str
    width: int
    height: int
    orientation: int = 1
    mirrored: bool = False
    crop_rect: tuple[float, float, float, float] | None = None  # x, y, w, h（像素，源图坐标）
    mapping: CanonicalMapping | None = None


def _apply_crop(u: float, v: float, crop_rect, width: int, height: int) -> tuple[float, float]:
    if crop_rect is None:
        return u, v
    cx, cy, cw, ch = crop_rect
    if cw <= 0 or ch <= 0:
        raise GeometryUnavailable("crop_rect has non-positive size")
    return (u - cx / width) * (width / cw), (v - cy / height) * (height / ch)


def _apply_h(u: float, v: float, H: Sequence[float]) -> tuple[float, float]:
    h = [float(c) for c in H]
    denom = h[6] * u + h[7] * v + h[8]
    if not math.isfinite(denom) or abs(denom) < 1e-12:
        raise GeometryUnavailable("homography denominator is zero")
    nu = (h[0] * u + h[1] * v + h[2]) / denom
    nv = (h[3] * u + h[4] * v + h[5]) / denom
    return nu, nv


def map_point(
    u: float,
    v: float,
    geometry: ImageGeometryLike,
    orientation_transform=None,
) -> tuple[float, float]:
    """源图归一化坐标 -> P_CANONICAL_NORM。越界由调用方判定，这里只做换算。"""
    orientation = geometry.orientation
    if orientation not in VALID_ORIENTATIONS:
        raise GeometryUnavailable(f"unknown EXIF orientation: {orientation}")
    if not (math.isfinite(u) and math.isfinite(v)):
        raise GeometryUnavailable("non-finite source coordinate")

    u1, v1 = _apply_crop(u, v, geometry.crop_rect, geometry.width, geometry.height)
    transform = orientation_transform or ORIENTATION_TRANSFORM[orientation]
    u2, v2 = transform(u1, v1)
    if geometry.mapping is not None:
        mapping = geometry.mapping
        mapping.require_usable()
        if mapping.kind == "HOMOGRAPHY" and mapping.H is not None:
            u2, v2 = _apply_h(u2, v2, mapping.H)
    return u2, v2


def is_mirrored(geometry: ImageGeometryLike) -> bool:
    return bool(geometry.mirrored) or geometry.orientation in MIRRORED_ORIENTATIONS


def remap_pose(
    pose: Pose2D,
    geometry: ImageGeometryLike,
) -> Pose2D:
    """把源图坐标的 Pose2D 映射到 P_CANONICAL_NORM，并处理镜像的左右语义。"""
    if pose.image_id != geometry.image_id:
        raise GeometryUnavailable(
            f"image_id mismatch: pose={pose.image_id} geometry={geometry.image_id}"
        )

    mirrored = is_mirrored(geometry)
    out_points: list[dict] = []

    for point in pose.points:
        target_index = SWAP_MAP.get(point.index, point.index) if mirrored else point.index
        if target_index >= TOPOLOGY_SIZE:
            raise GeometryUnavailable(f"index out of topology after swap: {target_index}")

        if point.u is None or point.v is None:
            # 源图就没观测到：保持缺失，不插值
            out_points.append(
                {
                    "index": target_index,
                    "u": None,
                    "v": None,
                    "valid": False,
                    "visibility": point.visibility,
                    "presence": point.presence,
                }
            )
            continue

        try:
            nu, nv = map_point(point.u, point.v, geometry)
        except GeometryUnavailable:
            nu = nv = float("nan")

        in_range = (
            math.isfinite(nu)
            and math.isfinite(nv)
            and 0.0 <= nu <= 1.0
            and 0.0 <= nv <= 1.0
        )
        if not in_range:
            # 越界不夹取：降级为未观测，保留原置信度供诊断
            out_points.append(
                {
                    "index": target_index,
                    "u": None,
                    "v": None,
                    "valid": False,
                    "visibility": point.visibility,
                    "presence": point.presence,
                }
            )
            continue

        out_points.append(
            {
                "index": target_index,
                "u": round(nu, 6),
                "v": round(nv, 6),
                "valid": bool(point.valid),
                "visibility": point.visibility,
                "presence": point.presence,
            }
        )

    out_points.sort(key=lambda p: p["index"])
    required = sorted(SWAP_MAP.get(i, i) for i in pose.required_visible) if mirrored else list(
        pose.required_visible
    )

    return Pose2D.model_validate(
        {
            "topology": pose.topology,
            "image_id": pose.image_id,
            "coord_frame": "P_CANONICAL_NORM",
            "points": out_points,
            "required_visible": required,
            "view_condition": pose.view_condition,
        }
    )
