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

from .pose_mapper import Pose2D, SourcePose2D, TOPOLOGY_SIZE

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


# EXIF orientation -> 单步完成"镜像 + 旋转"的函数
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

# A 侧（android/ 与 contracts/local_frame_bundle.sample.json）使用的**度数**编码：
# orientation = 把图像转正所需的顺时针角度，取值 0/90/180/270。
# 与 EXIF 的对应关系：6 <-> 90、8 <-> 270、3 <-> 180、1 <-> 0。
# 两套取值域不相交（1..8 vs 0/90/180/270），因此可无歧义共存。
ORIENTATION_DEGREES_CW = {
    0: _rotate_identity,
    90: _rotate_90cw,
    180: _rotate_180,
    270: _rotate_270cw,
}

# 兼容性别名：A 侧字段名不同，语义相同
ORIENTATION_ALIASES = {"EXIF": "EXIF", "DEGREES_CW": "DEGREES_CW", "DEGREE": "DEGREES_CW"}


def resolve_orientation(value: int, kind: str = "AUTO") -> tuple[str, object, bool]:
    """把 orientation 解析成 (编码种类, 变换函数, 是否镜像)。

    kind="AUTO" 时按取值域判断；调用方若明确知道来源，应显式传 "EXIF" 或 "DEGREES_CW"，
    避免"1 到底是 EXIF 1 还是 1 度"这类歧义。
    """
    normalized = str(kind or "AUTO").strip().upper()
    normalized = ORIENTATION_ALIASES.get(normalized, normalized)
    if normalized not in ("AUTO", "EXIF", "DEGREES_CW"):
        raise GeometryUnavailable(f"unknown orientation kind: {kind!r}")

    if normalized in ("AUTO", "EXIF") and value in ORIENTATION_TRANSFORM:
        return "EXIF", ORIENTATION_TRANSFORM[value], value in MIRRORED_ORIENTATIONS
    if normalized in ("AUTO", "DEGREES_CW") and value in ORIENTATION_DEGREES_CW:
        return "DEGREES_CW", ORIENTATION_DEGREES_CW[value], False
    raise GeometryUnavailable(
        f"unknown orientation: {value!r} (kind={normalized}); "
        f"expected EXIF 1..8 or clockwise degrees 0/90/180/270"
    )


class GeometryUnavailable(ValueError):
    """坐标映射不可用（缺失 H、无效标定等）。禁止用兜底坐标继续。"""


class PointOutsideGeometry(GeometryUnavailable):
    """Valid frame geometry, with no supported projection for this point."""


@dataclass(frozen=True)
class Intrinsics:
    """对应 11 号 intrinsics；ref_* 是 K 的定义域，width/height 是当前缓冲区尺寸（A 的 Q6）。"""

    fx: float
    fy: float
    cx: float
    cy: float
    ref_width: int
    ref_height: int

    def scaled_for(self, width: int, height: int, tolerance: float = 0.005) -> "Intrinsics":
        """按比例把 K 缩放到当前图像尺寸。

        宽高比与 ref_* 不一致（超出 tolerance）时**拒绝**：那不是缩放，必须走
        crop_rect + mapping_to_canonical，否则等于伪造内参。
        """
        if self.ref_width <= 0 or self.ref_height <= 0:
            raise GeometryUnavailable("intrinsics.ref_* missing or non-positive; K is invalid")
        if width <= 0 or height <= 0:
            raise GeometryUnavailable("image width/height missing; cannot scale intrinsics")

        sx = width / self.ref_width
        sy = height / self.ref_height
        if abs(sx - sy) / max(sx, sy) > tolerance:
            raise GeometryUnavailable(
                f"aspect ratio changed ({self.ref_width}x{self.ref_height} -> {width}x{height}); "
                "proportional scaling is invalid, crop_rect + mapping_to_canonical is required"
            )
        return Intrinsics(
            fx=self.fx * sx,
            fy=self.fy * sy,
            cx=self.cx * sx,
            cy=self.cy * sy,
            ref_width=width,
            ref_height=height,
        )

    def scale_factors(self, width: int, height: int) -> tuple[float, float]:
        return width / self.ref_width, height / self.ref_height

    @classmethod
    def from_contract(cls, payload: dict | None) -> "Intrinsics | None":
        if not payload:
            return None
        required = ("fx", "fy", "cx", "cy")
        if any(payload.get(k) is None for k in required):
            return None
        try:
            return cls(
                fx=float(payload["fx"]),
                fy=float(payload["fy"]),
                cx=float(payload["cx"]),
                cy=float(payload["cy"]),
                ref_width=int(payload.get("ref_width") or 0),
                ref_height=int(payload.get("ref_height") or 0),
            )
        except (TypeError, ValueError):
            return None


def point_in_polygon(u: float, v: float, polygon: Sequence[Sequence[float]]) -> bool:
    """射线法判断点是否在多边形内；polygon 为 [[u,v], ...]。"""
    if not polygon or len(polygon) < 3:
        return True
    inside = False
    n = len(polygon)
    j = n - 1
    for i in range(n):
        yi = float(polygon[i][1])
        yj = float(polygon[j][1])
        xi = float(polygon[i][0])
        xj = float(polygon[j][0])
        if (yi > v) != (yj > v):
            x_cross = xi + (v - yi) * (xj - xi) / (yj - yi)
            if u < x_cross:
                inside = not inside
        j = i
    return inside


@dataclass(frozen=True)
class CanonicalMapping:
    """对应 11 号 ImageGeometry.mapping_to_canonical。

    语义（与 A 的 Q4 对齐后确认）：
      - kind=UNAVAILABLE：成片映射未知，拒绝该帧；
      - kind=HOMOGRAPHY：必须给 9 个有限系数；
      - kind=ARCORE_RUNTIME / CALIBRATED_NONLINEAR：A 给的是投影参数/畸变参数，
        **不给 H**。C 侧目前只支持 H，按 A 的建议**拒绝整帧映射**，不拟合近似 H。
    """

    kind: str = "UNAVAILABLE"  # HOMOGRAPHY | ARCORE_RUNTIME | CALIBRATED_NONLINEAR | UNAVAILABLE
    H: Sequence[float] | None = None  # 3x3 row-major
    mapping_revision: int = 0
    valid: bool = False
    projection: dict | None = None  # ARCORE_RUNTIME 时的针孔参数，仅留存与溯源
    valid_polygon: Sequence[Sequence[float]] | None = None

    def require_numeric(self) -> None:
        if self.kind not in ("HOMOGRAPHY", "ARCORE_RUNTIME", "CALIBRATED_NONLINEAR") or not self.valid:
            raise GeometryUnavailable(f"GEOMETRY_UNAVAILABLE: mapping kind={self.kind!r}, valid={self.valid}")
        if self.kind in ("ARCORE_RUNTIME", "CALIBRATED_NONLINEAR"):
            raise GeometryUnavailable(
                f"mapping kind {self.kind} provides projection parameters, not H; "
                "the C side currently supports HOMOGRAPHY only, so this frame's "
                "geometry is rejected instead of approximated (per A-side Q4)"
            )
        if self.kind == "HOMOGRAPHY":
            if self.H is None or len(self.H) != 9:
                raise GeometryUnavailable("HOMOGRAPHY mapping requires 9 coefficients")
            if not all(math.isfinite(float(c)) for c in self.H):
                raise GeometryUnavailable("HOMOGRAPHY contains non-finite coefficient")


@dataclass(frozen=True)
class ImageGeometryLike:
    """11 号 ImageGeometry 的 C 侧最小子集。

    orientation 兼容两套编码（见 resolve_orientation）：
      - EXIF 1..8（Pillow/JPEG 元数据常用）
      - 顺时针度数 0/90/180/270（A 侧 contracts/local_frame_bundle.sample.json 使用）
    crop_rect 兼容两种写法：
      - (x, y, w, h) 元组（像素）
      - {"left","top","right","bottom"}（像素边界，A 侧写法）
    """

    image_id: str
    width: int
    height: int
    orientation: int = 1
    orientation_kind: str = "AUTO"
    mirrored: bool = False
    crop_rect: tuple[float, float, float, float] | dict | None = None
    mapping: CanonicalMapping | None = None
    # 以下字段只做溯源/校验，不参与坐标换算（A 的字段口径速查表）
    display_rotation: int | None = None
    sensor_orientation: int | None = None
    mirror_source: str | None = None
    stream_kind: str | None = None
    canonical_width: int | None = None
    canonical_height: int | None = None
    canonical_source: str | None = None
    valid_polygon: Sequence[Sequence[float]] | None = None
    intrinsics: Intrinsics | None = None

    @classmethod
    def from_contract(cls, geometry: dict) -> "ImageGeometryLike":
        """按 contracts/local_frame_bundle.sample.json 的 geometry 段构造。

        对 A 明确声明了语义的字段做校验，声明与实现不一致时**报错而不是猜**：
          - orientation_definition 必须是 CLOCKWISE_DEGREES_TO_UPRIGHT
          - crop_rect.bounds 必须是 HALF_OPEN
        """
        orientation_definition = geometry.get("orientation_definition")
        if orientation_definition not in (None, "CLOCKWISE_DEGREES_TO_UPRIGHT"):
            raise GeometryUnavailable(
                f"unsupported orientation_definition: {orientation_definition!r}; "
                "expected CLOCKWISE_DEGREES_TO_UPRIGHT"
            )

        crop = geometry.get("crop_rect")
        if isinstance(crop, dict) and crop.get("bounds") not in (None, "HALF_OPEN"):
            raise GeometryUnavailable(
                f"unsupported crop_rect.bounds: {crop.get('bounds')!r}; expected HALF_OPEN"
            )

        mapping_payload = geometry.get("mapping_to_canonical") or {}
        mapping = CanonicalMapping(
            kind=mapping_payload.get("kind", "UNAVAILABLE"),
            H=mapping_payload.get("H"),
            mapping_revision=int(mapping_payload.get("mapping_revision", 0) or 0),
            valid=mapping_payload.get("valid") is True,
            projection=mapping_payload.get("projection"),
            valid_polygon=mapping_payload.get("valid_polygon"),
        )

        return cls(
            image_id=geometry["image_id"],
            width=int(geometry["width"]),
            height=int(geometry["height"]),
            orientation=int(geometry.get("orientation", 0) or 0),
            orientation_kind="DEGREES_CW",
            mirrored=bool(geometry.get("mirrored", False)),
            crop_rect=crop,
            mapping=mapping,
            display_rotation=geometry.get("display_rotation"),
            sensor_orientation=geometry.get("sensor_orientation"),
            mirror_source=geometry.get("mirror_source"),
            stream_kind=geometry.get("stream_kind"),
            canonical_width=geometry.get("canonical_width"),
            canonical_height=geometry.get("canonical_height"),
            canonical_source=geometry.get("canonical_source"),
            valid_polygon=geometry.get("valid_polygon") or mapping.valid_polygon,
            intrinsics=Intrinsics.from_contract(geometry.get("intrinsics")),
        )

    def to_contract(self) -> dict:
        """反向输出，便于在日志里回写同一结构。"""
        crop = self.crop_rect
        if crop is None:
            crop_payload = None
        elif isinstance(crop, dict):
            crop_payload = dict(crop)
        else:
            x, y, w, h = crop
            crop_payload = {"left": x, "top": y, "right": x + w, "bottom": y + h}
        kind = "EXIF" if resolve_orientation(self.orientation, self.orientation_kind)[0] == "EXIF" else "DEGREES_CW"
        mapping = self.mapping or CanonicalMapping()
        payload = {
            "image_id": self.image_id,
            "width": self.width,
            "height": self.height,
            "orientation": self.orientation,
            "orientation_kind": kind,
            "mirrored": self.mirrored,
            "crop_rect": crop_payload,
            "mapping_to_canonical": {
                "kind": mapping.kind,
                "mapping_revision": mapping.mapping_revision,
                "valid": mapping.valid,
            },
        }
        if mapping.H is not None:
            payload["mapping_to_canonical"]["H"] = list(mapping.H)
        return payload


def _apply_crop(u: float, v: float, crop_rect, width: int, height: int) -> tuple[float, float]:
    if crop_rect is None:
        return u, v
    if isinstance(crop_rect, dict):
        left = float(crop_rect.get("left", 0))
        top = float(crop_rect.get("top", 0))
        right = float(crop_rect.get("right", width))
        bottom = float(crop_rect.get("bottom", height))
        cw, ch = right - left, bottom - top
        if cw <= 0 or ch <= 0:
            raise GeometryUnavailable("crop_rect has non-positive size")
        return (u - left / width) * (width / cw), (v - top / height) * (height / ch)

    cx, cy, cw, ch = crop_rect
    if cw <= 0 or ch <= 0:
        raise GeometryUnavailable("crop_rect has non-positive size")
    return (u - cx / width) * (width / cw), (v - cy / height) * (height / ch)


def _apply_h(u: float, v: float, H: Sequence[float]) -> tuple[float, float]:
    h = [float(c) for c in H]
    denom = h[6] * u + h[7] * v + h[8]
    if not math.isfinite(denom) or abs(denom) < 1e-12:
        raise PointOutsideGeometry("homography denominator is zero")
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
    if not (math.isfinite(u) and math.isfinite(v)):
        raise GeometryUnavailable("non-finite source coordinate")

    kind, transform, _mirrored = resolve_orientation(geometry.orientation, geometry.orientation_kind)

    u1, v1 = _apply_crop(u, v, geometry.crop_rect, geometry.width, geometry.height)
    transform = orientation_transform or transform
    u2, v2 = transform(u1, v1)
    if geometry.mapping is not None:
        mapping = geometry.mapping
        mapping.require_numeric()
        if mapping.kind == "HOMOGRAPHY" and mapping.H is not None:
            u2, v2 = _apply_h(u2, v2, mapping.H)

    # A 的 Q3/Q4：valid_polygon 之外的像素不是有效观测，不允许外推
    polygon = geometry.valid_polygon
    if polygon and not point_in_polygon(u2, v2, polygon):
        raise PointOutsideGeometry("point outside valid_polygon")
    # Q7: reflect both the support polygon and points. Membership is invariant
    # under reflection, so test in their common pre-reflection space above.
    if geometry.mirrored and not _mirrored:
        u2 = 1.0 - u2
    return u2, v2


def is_mirrored(geometry: ImageGeometryLike) -> bool:
    if bool(geometry.mirrored):
        return True
    _kind, _transform, mirrored_by_orientation = resolve_orientation(
        geometry.orientation, geometry.orientation_kind
    )
    return mirrored_by_orientation


def remap_pose(
    pose: SourcePose2D,
    geometry: ImageGeometryLike,
) -> Pose2D:
    """把源图坐标的 Pose2D 映射到 P_CANONICAL_NORM，并处理镜像的左右语义。"""
    if not isinstance(pose, SourcePose2D):
        raise GeometryUnavailable("remap_pose requires SOURCE_IMAGE_NORM; canonical poses cannot be mapped again")
    if geometry.mapping is not None:
        geometry.mapping.require_numeric()
    resolve_orientation(geometry.orientation, geometry.orientation_kind)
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
        except PointOutsideGeometry:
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
