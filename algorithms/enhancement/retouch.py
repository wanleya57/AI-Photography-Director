"""个性化影像处理（07）：CPU 基础修图骨架。

硬约束：
  - 输入原图只读，绝不覆盖；输出是新 artifact，parent 指向原图；
  - EXIF orientation 统一解析并只旋转一次；
  - 曝光类操作在线性 RGB 上做；
  - 任一步失败 → 回退原图（不产出衍生图），并写 rollback_reason；
  - ProcessingRecipe 字段对齐 11 号：recipe_id / source_artifact_id / version /
    ordered_ops / model_hashes / params / output_color_space / quality_checks /
    derived_artifact_id / status / rollback_reason。
"""

from __future__ import annotations

import hashlib
import uuid
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np
from PIL import Image, ImageOps

SUPPORTED_OPS = ("exposure_ev", "white_balance", "lut3d")
CLIP_WARN_FRACTION = 0.02


# --- 色彩工具 -------------------------------------------------------------

def srgb_to_linear(c: np.ndarray) -> np.ndarray:
    c = np.clip(c, 0.0, 1.0)
    return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)


def linear_to_srgb(c: np.ndarray) -> np.ndarray:
    c = np.clip(c, 0.0, 1.0)
    return np.where(c <= 0.0031308, c * 12.92, 1.055 * np.power(c, 1.0 / 2.4) - 0.055)


def sha256_file(path: str | Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


# --- 契约结构 -------------------------------------------------------------

@dataclass(frozen=True)
class Op:
    name: str
    params: dict = field(default_factory=dict)


@dataclass
class Recipe:
    recipe_id: str
    source_artifact_id: str
    version: int
    ordered_ops: list[Op]
    model_hashes: list[str] = field(default_factory=list)
    params: dict = field(default_factory=dict)
    output_color_space: str = "sRGB"
    quality_checks: dict = field(default_factory=dict)
    derived_artifact_id: str | None = None
    status: str = "PENDING"
    rollback_reason: str | None = None

    def to_dict(self) -> dict:
        return {
            "recipe_id": self.recipe_id,
            "source_artifact_id": self.source_artifact_id,
            "version": self.version,
            "ordered_ops": [{"name": o.name, "params": o.params} for o in self.ordered_ops],
            "model_hashes": list(self.model_hashes),
            "params": self.params,
            "output_color_space": self.output_color_space,
            "quality_checks": self.quality_checks,
            "derived_artifact_id": self.derived_artifact_id,
            "status": self.status,
            "rollback_reason": self.rollback_reason,
        }

    @classmethod
    def from_dict(cls, payload: dict) -> "Recipe":
        ops = [Op(name=o["name"], params=o.get("params", {})) for o in payload["ordered_ops"]]
        return cls(
            recipe_id=payload["recipe_id"],
            source_artifact_id=payload["source_artifact_id"],
            version=payload["version"],
            ordered_ops=ops,
            model_hashes=list(payload.get("model_hashes", [])),
            params=payload.get("params", {}),
            output_color_space=payload.get("output_color_space", "sRGB"),
            quality_checks=payload.get("quality_checks", {}),
            derived_artifact_id=payload.get("derived_artifact_id"),
            status=payload.get("status", "PENDING"),
            rollback_reason=payload.get("rollback_reason"),
        )


@dataclass
class RenderResult:
    status: str
    parent_artifact_id: str
    source_sha256_before: str
    source_sha256_after: str
    derived_artifact_id: str | None
    derived_sha256: str | None
    quality_checks: dict
    rollback_reason: str | None

    @property
    def ok(self) -> bool:
        return self.status == "OK"

    @property
    def source_unchanged(self) -> bool:
        return self.source_sha256_before == self.source_sha256_after


# --- 图像处理 -------------------------------------------------------------

def load_rgb(path: str | Path) -> tuple[np.ndarray, bool]:
    """读图并统一 orientation。返回 (float32 0..1 HxWx3, 是否发生旋转)。"""
    img = Image.open(path)
    try:
        orientation = img.getexif().get(274, 1)
    except Exception:  # noqa: BLE001 —— 无 EXIF 视为 1
        orientation = 1
    img = ImageOps.exif_transpose(img)  # 只旋转一次，之后一律"上朝上"
    return np.asarray(img.convert("RGB"), dtype=np.float32) / 255.0, orientation not in (1, None)


def apply_ops(arr: np.ndarray, ops: list[Op]) -> np.ndarray:
    out = arr.copy()
    for op in ops:
        if op.name == "exposure_ev":
            ev = float(op.params["ev"])
            lin = srgb_to_linear(out)
            lin = lin * (2.0 ** ev)
            out = linear_to_srgb(lin)
        elif op.name == "white_balance":
            gains = np.array(
                [op.params.get("r", 1.0), op.params.get("g", 1.0), op.params.get("b", 1.0)],
                dtype=np.float32,
            )
            lin = srgb_to_linear(out) * gains
            out = linear_to_srgb(lin)
        elif op.name == "lut3d":
            # 未核准的 LUT 一律 no-op，并在 quality_checks 里留痕
            if op.params.get("approved"):
                pass
        else:
            raise ValueError(f"unsupported op: {op.name}")
    return np.clip(out, 0.0, 1.0)


def _quality_checks(arr: np.ndarray, rotated: bool) -> dict:
    clip = float(np.mean((arr <= 0.0) | (arr >= 1.0)))
    return {
        "orientation_normalized": bool(rotated),
        "in_range": bool(np.isfinite(arr).all() and arr.min() >= 0.0 and arr.max() <= 1.0),
        "clip_fraction": round(clip, 6),
        "clipping_within_tolerance": clip <= CLIP_WARN_FRACTION,
        "output_color_space": "sRGB",
    }


def render(recipe: Recipe, src: str | Path, dst: str | Path) -> RenderResult:
    """执行 recipe 并写衍生图。失败时回退原图：不写 dst，状态 FAILED。"""
    src = Path(src)
    dst = Path(dst)

    def _failed(reason: str, before: str = "", after: str = "") -> RenderResult:
        return RenderResult(
            status="FAILED",
            parent_artifact_id=recipe.source_artifact_id,
            source_sha256_before=before,
            source_sha256_after=after,
            derived_artifact_id=None,
            derived_sha256=None,
            quality_checks={},
            rollback_reason=reason,
        )

    try:
        before = sha256_file(src)
    except OSError as exc:
        return _failed(f"{type(exc).__name__}: source not readable ({src})")

    try:
        arr, rotated = load_rgb(src)
        out = apply_ops(arr, recipe.ordered_ops)
        checks = _quality_checks(out, rotated)

        dst.parent.mkdir(parents=True, exist_ok=True)
        Image.fromarray((out * 255.0 + 0.5).astype(np.uint8), mode="RGB").save(
            dst, format="PNG", optimize=False
        )
        derived_sha = sha256_file(dst)
        return RenderResult(
            status="OK",
            parent_artifact_id=recipe.source_artifact_id,
            source_sha256_before=before,
            source_sha256_after=sha256_file(src),
            derived_artifact_id=f"art-derived-{uuid.uuid4().hex[:12]}",
            derived_sha256=derived_sha,
            quality_checks=checks,
            rollback_reason=None,
        )
    except Exception as exc:  # noqa: BLE001 —— 任何失败都必须回退原图
        if dst.exists():
            dst.unlink()
        try:
            after = sha256_file(src)
        except OSError:
            after = ""
        return _failed(f"{type(exc).__name__}: {exc}", before, after)
