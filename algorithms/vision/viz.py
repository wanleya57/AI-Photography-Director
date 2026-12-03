"""把 Pose2D 画回源图，用于 C02 的人工对齐检查。

要点：
  - 只画 valid=true 且坐标存在的点；`valid=false` 的诊断坐标**不画**，
    否则人工检查会被"看起来有点"的假象骗到；
  - 缺失点用空心小圈标出位置（如果有诊断坐标）或不画，绝不补到画面里假装可见；
  - 骨架连线仅用于肉眼核对，不参与任何几何计算；
  - EXIF 方向：MediaPipe 在**存储像素**上推理，本模块按 `--exif` 参数把图画到
    同一空间；默认读图片自带 EXIF（Pillow exif_transpose）。
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path

from PIL import Image, ImageDraw, ImageOps

from .pose_mapper import Pose2D, SourcePose2D

# MediaPipe 33 点骨架连接（仅可视化）
EDGES: tuple[tuple[int, int], ...] = (
    (0, 1), (1, 2), (2, 3), (3, 7), (0, 4), (4, 5), (5, 6), (6, 8),
    (9, 10), (11, 12), (11, 13), (13, 15), (15, 17), (15, 19), (15, 21),
    (17, 19), (12, 14), (14, 16), (16, 18), (16, 20), (16, 22), (18, 20),
    (11, 23), (12, 24), (23, 24), (23, 25), (24, 26), (25, 27), (26, 28),
    (27, 29), (28, 30), (29, 31), (30, 32), (27, 31), (28, 32),
)

VALID_COLOR = (255, 64, 64)
MISSING_COLOR = (255, 210, 0)
BONE_COLOR = (0, 200, 255)


def load_image(path: str | Path, apply_exif: bool = True) -> Image.Image:
    with Image.open(path) as im:
        img = ImageOps.exif_transpose(im) if apply_exif else im
        return img.convert("RGB")


def draw_pose(
    img: Image.Image,
    pose: Pose2D | SourcePose2D,
    labels: bool = False,
    radius: int = 4,
    line_width: int = 2,
) -> Image.Image:
    """在图像副本上画关键点；返回新图，不改原图。"""
    canvas = img.copy()
    draw = ImageDraw.Draw(canvas)
    w, h = canvas.size

    valid_xy: dict[int, tuple[float, float]] = {}
    missing_xy: dict[int, tuple[float, float]] = {}
    for point in pose.points:
        if point.u is None or point.v is None:
            continue
        xy = (point.u * w, point.v * h)
        if point.valid:
            valid_xy[point.index] = xy
        else:
            missing_xy[point.index] = xy  # 诊断坐标，单独用空心圈

    for a, b in EDGES:
        if a in valid_xy and b in valid_xy:
            draw.line([valid_xy[a], valid_xy[b]], fill=BONE_COLOR, width=line_width)

    for index, (x, y) in valid_xy.items():
        draw.ellipse(
            [x - radius, y - radius, x + radius, y + radius],
            fill=VALID_COLOR,
            outline=(255, 255, 255),
        )
        if labels:
            draw.text((x + radius + 2, y - radius - 2), str(index), fill=(255, 255, 0))

    for index, (x, y) in missing_xy.items():
        r = max(radius, 6)
        draw.ellipse([x - r, y - r, x + r, y + r], outline=MISSING_COLOR, width=2)
        if labels:
            draw.text((x + r + 2, y - r - 2), f"{index}?", fill=MISSING_COLOR)

    return canvas


def annotate(
    image_path: str | Path,
    pose: Pose2D | SourcePose2D | dict,
    out_path: str | Path,
    labels: bool = False,
    apply_exif: bool = True,
) -> Path:
    if isinstance(pose, dict):
        model = SourcePose2D if pose.get("coord_frame") == "SOURCE_IMAGE_NORM" else Pose2D
        pose = model.model_validate(pose)
    pose_obj = pose
    img = load_image(image_path, apply_exif=apply_exif)
    canvas = draw_pose(img, pose_obj, labels=labels)

    out = Path(out_path)
    out.parent.mkdir(parents=True, exist_ok=True)
    canvas.save(out, format="PNG")
    return out


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Pose2D -> overlay image (C02 manual alignment)")
    ap.add_argument("--image", required=True)
    ap.add_argument("--pose", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--labels", action="store_true")
    ap.add_argument("--no-exif", action="store_true", help="图片已转正时关闭 EXIF 二次旋转")
    args = ap.parse_args(argv)

    pose = json.loads(Path(args.pose).read_text(encoding="utf-8"))
    out = annotate(args.image, pose, args.out, labels=args.labels, apply_exif=not args.no_exif)
    print(f"[OK] {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
