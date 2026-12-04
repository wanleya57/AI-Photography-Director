"""C04：可解释构图 / 技术属性（纯几何 + 像素统计，不加载任何评分模型）。

来源说明：本模块的初版由另一会话写在 D 盘的草稿区（`vision/features.py`），
经审阅后并入仓库。审阅结论与改动见 `docs/reviews/2026-11-28-c04-features-review.md`。

定位：这些是**代理指标**，不是美学分数。
  - 未知一律 None + valid=False，绝不补 0 后交给 04 当有效值；
  - 阈值是**未校准占位**，`thresholds.calibrated=False`，校准前不得作为结论；
  - 每个字段带 source（来源）与 unit（单位），便于 03 的 EvidenceKind 追溯；
  - 模糊度只能同设备、同尺寸、同缩放比较，不提供绝对通过/失败阈值。

用法：
    python -m algorithms.vision.features --img data/samples/x.jpg \
        --pose experiments/C01/x.json --out experiments/C04/features.csv
"""

from __future__ import annotations

import argparse
import csv
import json
from dataclasses import asdict, dataclass, field
from pathlib import Path

import numpy as np
from PIL import Image, ImageOps

from .pose_mapper import Pose2D

# 判断"人是否出画"的关键点：鼻、双肩、双髋、双踝
KEY_INDICES: tuple[int, ...] = (0, 11, 12, 23, 24, 27, 28)

# --- 未校准阈值（占位） -----------------------------------------------------
THRESHOLDS_VERSION = "uncalibrated-2026-11-28"
EDGE_MARGIN = 0.01
CLIP_LOW = 0.02
CLIP_HIGH = 0.98
MAX_SIDE_FOR_BLUR = 1024

SOURCES = {
    "subject_center_u": "MODEL_DETECTION",
    "subject_center_v": "MODEL_DETECTION",
    "center_offset": "GEOMETRIC_DERIVATION",
    "subject_area_ratio": "GEOMETRIC_DERIVATION",
    "boundary_crop": "GEOMETRIC_DERIVATION",
    "exposure_mean": "DIRECT_IMAGE_MEASUREMENT",
    "clip_low": "DIRECT_IMAGE_MEASUREMENT",
    "clip_high": "DIRECT_IMAGE_MEASUREMENT",
    "blur_laplacian_var": "DIRECT_IMAGE_MEASUREMENT",
}

UNITS = {
    "subject_center_u": "P_CANONICAL_NORM",
    "subject_center_v": "P_CANONICAL_NORM",
    "center_offset": "ratio_of_half_diagonal",
    "subject_area_ratio": "fraction_of_frame",
    "boundary_crop": "bool",
    "exposure_mean": "luma_0_1",
    "clip_low": "fraction_of_pixels",
    "clip_high": "fraction_of_pixels",
    "blur_laplacian_var": "laplacian_variance_0_1_scale",
}


def to_luma(rgb: np.ndarray) -> np.ndarray:
    """sRGB 数值上的近似亮度（不是线性光亮度；作为代理指标够用，已注明来源）。"""
    return 0.2126 * rgb[..., 0] + 0.7152 * rgb[..., 1] + 0.0722 * rgb[..., 2]


def load_rgb(path: str | Path, max_side: int | None = None) -> np.ndarray:
    with Image.open(path) as im:
        arr = np.asarray(ImageOps.exif_transpose(im).convert("RGB"), dtype=np.float32) / 255.0
    if max_side and max(arr.shape[:2]) > max_side:
        with Image.fromarray((arr * 255).astype(np.uint8)) as im2:
            im2.thumbnail((max_side, max_side))
            arr = np.asarray(im2, dtype=np.float32) / 255.0
    return arr


def laplacian_var(gray: np.ndarray) -> float:
    """4 邻域拉普拉斯方差（不依赖 scipy/cv2，结果可复现）。"""
    if gray.shape[0] < 3 or gray.shape[1] < 3:
        return 0.0
    g = gray.astype(np.float32)
    lap = (
        -4.0 * g[1:-1, 1:-1]
        + g[:-2, 1:-1] + g[2:, 1:-1] + g[1:-1, :-2] + g[1:-1, 2:]
    )
    return float(lap.var())


@dataclass
class FrameFeatures:
    image_id: str
    subject_center_u: float | None = None
    subject_center_v: float | None = None
    center_offset: float | None = None
    subject_area_ratio: float | None = None
    boundary_crop: bool | None = None
    exposure_mean: float | None = None
    clip_low: float | None = None
    clip_high: float | None = None
    blur_laplacian_var: float | None = None
    validity: dict = field(default_factory=dict)
    reasons: dict = field(default_factory=dict)

    def as_metadata(self) -> dict:
        return {
            "sources": SOURCES,
            "units": UNITS,
            "thresholds_version": THRESHOLDS_VERSION,
            "thresholds": {
                "edge_margin": EDGE_MARGIN,
                "clip_low": CLIP_LOW,
                "clip_high": CLIP_HIGH,
                "max_side_for_blur": MAX_SIDE_FOR_BLUR,
                "calibrated": False,
            },
        }

    def to_row(self) -> dict:
        row = asdict(self)
        row["validity"] = json.dumps(row["validity"], ensure_ascii=False)
        row["reasons"] = json.dumps(row["reasons"], ensure_ascii=False)
        return row

    def to_dict(self) -> dict:
        payload = asdict(self)
        payload.update(self.as_metadata())
        return payload


def _mark_unavailable(feat: FrameFeatures, keys, reason: str) -> FrameFeatures:
    for key in keys:
        feat.validity[key] = False
        feat.reasons[key] = reason
    return feat


def composition_from_pose(
    pose: Pose2D | dict | None, feat: FrameFeatures, *, framing: str = "full_body"
) -> FrameFeatures:
    """Measure framing in the declared still-image coordinate system."""
    if framing not in ("full_body", "half_body"):
        raise ValueError("unknown framing")

    keys = (
        "subject_center_u",
        "subject_center_v",
        "center_offset",
        "subject_area_ratio",
        "boundary_crop",
    )
    if pose is None:
        return _mark_unavailable(feat, keys, "no_pose")

    if isinstance(pose, dict):
        pose = Pose2D.model_validate(pose) if "points" in pose else None
        if pose is None:
            return _mark_unavailable(feat, keys, "pose_payload_without_points")

    if pose.coord_frame != "P_CANONICAL_NORM" or pose.image_id != feat.image_id:
        raise ValueError("pose must belong to this image in canonical coordinates")
    points = {p.index: p for p in pose.points}
    usable = [p for p in points.values() if p.valid and p.u is not None and p.v is not None]
    if len(usable) < 2:
        return _mark_unavailable(feat, keys, "too_few_points")

    us = np.array([p.u for p in usable], dtype=np.float32)
    vs = np.array([p.v for p in usable], dtype=np.float32)
    u0, u1 = float(us.min()), float(us.max())
    v0, v1 = float(vs.min()), float(vs.max())

    feat.subject_center_u = round((u0 + u1) / 2.0, 6)
    feat.subject_center_v = round((v0 + v1) / 2.0, 6)
    feat.center_offset = round(
        float(np.hypot(feat.subject_center_u - 0.5, feat.subject_center_v - 0.5) / np.hypot(0.5, 0.5)),
        6,
    )
    feat.subject_area_ratio = round(max(0.0, u1 - u0) * max(0.0, v1 - v0), 6)
    for key in ("subject_center_u", "subject_center_v", "center_offset", "subject_area_ratio"):
        feat.validity[key] = True

    # 出画判定：关键点缺失 或 包围盒贴边（只说"可能被裁切"，不推断是谁的责任）
    missing_key = []
    required = KEY_INDICES if framing == "full_body" else (0, 11, 12)
    for i in sorted(set(required).union(pose.required_visible)):
        point = points.get(i)
        if point is None or not point.valid:
            missing_key.append(i)
    touches_edge = min(u0, v0) <= EDGE_MARGIN or max(u1, v1) >= 1.0 - EDGE_MARGIN
    feat.boundary_crop = bool(missing_key or touches_edge)
    feat.validity["boundary_crop"] = True
    if missing_key:
        feat.reasons["boundary_crop"] = "missing_key_points:" + ",".join(map(str, missing_key))
    elif touches_edge:
        feat.reasons["boundary_crop"] = "bbox_touches_edge"
    return feat


def technical_from_pixels(rgb: np.ndarray) -> dict:
    gray = to_luma(rgb)
    return {
        "exposure_mean": round(float(gray.mean()), 6),
        "clip_low": round(float(np.mean(gray <= CLIP_LOW)), 6),
        "clip_high": round(float(np.mean(gray >= CLIP_HIGH)), 6),
        "blur_laplacian_var": round(laplacian_var(gray), 6),
    }


def extract(
    img_path: str | Path,
    pose: Pose2D | dict | None = None,
    image_id: str | None = None,
    *, framing: str = "full_body",
) -> FrameFeatures:
    rgb = load_rgb(img_path, max_side=MAX_SIDE_FOR_BLUR)
    if image_id is None:
        if pose is None:
            raise ValueError("image_id required when no pose is supplied")
        image_id = Path(img_path).stem
    feat = FrameFeatures(image_id=image_id)
    for key, value in technical_from_pixels(rgb).items():
        setattr(feat, key, value)
        feat.validity[key] = True

    composition_from_pose(pose, feat, framing=framing)
    return feat


CSV_FIELDS = [
    "image_id",
    "subject_center_u",
    "subject_center_v",
    "center_offset",
    "subject_area_ratio",
    "boundary_crop",
    "exposure_mean",
    "clip_low",
    "clip_high",
    "blur_laplacian_var",
    "validity",
    "reasons",
]


def append_csv(path: str | Path, rows: list[FrameFeatures]) -> Path:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    new = not path.exists()
    with path.open("a", newline="", encoding="utf-8-sig") as fh:
        writer = csv.DictWriter(fh, fieldnames=CSV_FIELDS)
        if new:
            writer.writeheader()
        for row in rows:
            writer.writerow(row.to_row())
    return path


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="C04 explainable composition/technical features")
    ap.add_argument("--img", required=True)
    ap.add_argument("--pose", default=None, help="Pose2D json; omit to compute technical features only")
    ap.add_argument("--image-id", default=None)
    ap.add_argument("--out", default="experiments/C04/features.csv")
    ap.add_argument("--framing", choices=("half_body", "full_body"), default="full_body")
    args = ap.parse_args(argv)

    pose = json.loads(Path(args.pose).read_text(encoding="utf-8")) if args.pose else None
    feat = extract(args.img, pose, image_id=args.image_id, framing=args.framing)
    out = append_csv(args.out, [feat])
    print(
        f"[OK] image_id={feat.image_id} center_offset={feat.center_offset} "
        f"area={feat.subject_area_ratio} crop={feat.boundary_crop} -> {out}"
    )
    print(json.dumps({"meta": feat.as_metadata()}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
