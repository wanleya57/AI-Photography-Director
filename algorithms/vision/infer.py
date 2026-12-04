"""MediaPipe Pose -> Pose2D（11 号子合同）离线推理。

职责边界：
  - 只做"图 → 关键点 → 合规 JSON"，不做美学判断，不输出任何分数；
  - 坐标越界不强裁：要么原样给出（在范围内），要么 u/v 同时为 null 并 valid=false；
  - 缺失/低置信点不补零，写 valid=false + visibility/presence 原值；
  - 阈值是**待校准占位**（C06 校准前不得当作结论）。

用法：
    python -m algorithms.vision.infer --image data/authorized/x.jpg \
        --model models/pose_landmarker_full.task --out out/keypoints.json
"""

from __future__ import annotations

import argparse
import json
import math
import time
from pathlib import Path

from .pose_mapper import TOPOLOGY, TOPOLOGY_SIZE, SourcePose2D
from .geometry import ImageGeometryLike, remap_pose

# 占位阈值：未校准。C06 前只用于"明显无效"的过滤，不用于任何质量结论。
DEFAULT_MIN_VISIBILITY = 0.5
DEFAULT_MIN_PRESENCE = 0.5

REASON_BELOW_VISIBILITY = "BELOW_VISIBILITY_THRESHOLD"
REASON_OUT_OF_RANGE = "COORDINATE_OUT_OF_RANGE"
REASON_NO_PERSON = "NO_PERSON_DETECTED"


def _lm_attr(lm, name: str, default: float = 0.0) -> float:
    value = getattr(lm, name, None)
    if value is None:
        return default
    try:
        value = float(value)
    except (TypeError, ValueError):
        return default
    return value if math.isfinite(value) else default


def landmarks_to_pose2d(
    landmarks: list,
    image_id: str,
    min_visibility: float = DEFAULT_MIN_VISIBILITY,
    min_presence: float = DEFAULT_MIN_PRESENCE,
    view_condition: str | None = None,
    required_visible: list[int] | None = None,
) -> dict:
    """把 MediaPipe 的 NormalizedLandmark 列表转成 Pose2D 载荷（未经校验的 dict）。"""
    points: list[dict] = []
    for index, lm in enumerate(landmarks[:TOPOLOGY_SIZE]):
        x = _lm_attr(lm, "x", float("nan"))
        y = _lm_attr(lm, "y", float("nan"))
        visibility = _lm_attr(lm, "visibility", 0.0)
        presence = _lm_attr(lm, "presence", 0.0)

        finite = math.isfinite(x) and math.isfinite(y)
        in_range = finite and 0.0 <= x <= 1.0 and 0.0 <= y <= 1.0
        confident = visibility >= min_visibility and presence >= min_presence
        valid = bool(in_range and confident)

        point = {
            "index": index,
            "visibility": round(visibility, 4),
            "presence": round(presence, 4),
            "valid": valid,
        }
        if in_range:
            # 不裁剪、不四舍五入到"看起来合理"的值
            point["u"] = round(x, 6)
            point["v"] = round(y, 6)
        else:
            point["u"] = None
            point["v"] = None
        points.append(point)

    return {
        "topology": TOPOLOGY,
        "image_id": image_id,
        "coord_frame": "SOURCE_IMAGE_NORM",
        "points": points,
        "required_visible": list(required_visible or []),
        "view_condition": view_condition,
    }


def diagnose(payload: dict, min_visibility: float = DEFAULT_MIN_VISIBILITY) -> dict:
    """给日志用的诊断信息，不进入 Pose2D 本身。"""
    points = payload["points"]
    valid = [p["index"] for p in points if p["valid"]]
    reasons: list[str] = []
    if not points:
        reasons.append(REASON_NO_PERSON)
    else:
        if len(valid) == 0:
            reasons.append(REASON_NO_PERSON)
        if any(p["u"] is None for p in points):
            reasons.append(REASON_OUT_OF_RANGE)
        if any(p["visibility"] < min_visibility and p["u"] is not None for p in points):
            reasons.append(REASON_BELOW_VISIBILITY)
    return {
        "point_count": len(points),
        "valid_count": len(valid),
        "valid_indices": valid,
        "reasons": sorted(set(reasons)),
        "validity": "VALID" if valid else "NOT_OBSERVED",
    }


def run(
    image_path: str | Path,
    model_path: str | Path,
    image_id: str | None = None,
    min_visibility: float = DEFAULT_MIN_VISIBILITY,
    min_presence: float = DEFAULT_MIN_PRESENCE,
    num_poses: int = 1,
    geometry: ImageGeometryLike | None = None,
) -> tuple[dict, dict]:
    """跑一次推理。返回 (Pose2D 载荷, 诊断/元信息)。

    mediapipe 为延迟导入：没有安装 mediapipe 时，导入本模块和跑单元测试都不受影响。
    """
    import mediapipe as mp
    from mediapipe.tasks import python as mp_python
    from mediapipe.tasks.python import vision

    image_path = Path(image_path)
    model_path = Path(model_path)
    if not image_path.exists():
        raise FileNotFoundError(f"image not found: {image_path}")
    if not model_path.exists():
        raise FileNotFoundError(f"model not found: {model_path}")

    image_id = image_id or image_path.stem
    started = time.perf_counter()

    base_options = mp_python.BaseOptions(model_asset_path=str(model_path))
    options = vision.PoseLandmarkerOptions(
        base_options=base_options,
        running_mode=vision.RunningMode.IMAGE,
        num_poses=num_poses,
        min_pose_detection_confidence=0.5,
        min_pose_presence_confidence=0.5,
        min_tracking_confidence=0.5,
    )

    with vision.PoseLandmarker.create_from_options(options) as landmarker:
        mp_image = mp.Image.create_from_file(str(image_path))
        if geometry is not None and (mp_image.width, mp_image.height) != (geometry.width, geometry.height):
            raise ValueError("decoded image dimensions differ from frame geometry")
        result = landmarker.detect(mp_image)
        poses = list(getattr(result, "pose_landmarks", []) or [])

    elapsed_ms = (time.perf_counter() - started) * 1000.0
    landmarks = poses[0] if poses else []

    payload = landmarks_to_pose2d(
        landmarks,
        image_id=image_id,
        min_visibility=min_visibility,
        min_presence=min_presence,
    )
    source = SourcePose2D.model_validate(payload)
    if geometry is not None:
        payload = remap_pose(source, geometry).model_dump()

    meta = {
        "image_id": image_id,
        "image_path": str(image_path),
        "model_path": str(model_path),
        "num_poses": len(poses),
        "elapsed_ms": round(elapsed_ms, 2),
        "thresholds": {
            "min_visibility": min_visibility,
            "min_presence": min_presence,
            "calibrated": False,
        },
        **diagnose(payload, min_visibility),
    }
    return payload, meta


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="MediaPipe Pose -> Pose2D(keypoints.json)")
    ap.add_argument("--image", required=True)
    ap.add_argument("--model", default="models/pose_landmarker_full.task")
    ap.add_argument("--out", default=None)
    ap.add_argument("--image-id", default=None)
    ap.add_argument("--frame-bundle", type=Path, help="包含本图 geometry 的 A 帧记录；提供时输出成片坐标")
    ap.add_argument("--min-visibility", type=float, default=DEFAULT_MIN_VISIBILITY)
    ap.add_argument("--min-presence", type=float, default=DEFAULT_MIN_PRESENCE)
    args = ap.parse_args(argv)

    geometry = None
    if args.frame_bundle:
        bundle = json.loads(args.frame_bundle.read_text(encoding="utf-8"))
        geometry = ImageGeometryLike.from_contract(bundle["geometry"])
    payload, meta = run(
        args.image,
        args.model,
        image_id=args.image_id,
        geometry=geometry,
        min_visibility=args.min_visibility,
        min_presence=args.min_presence,
    )

    text = json.dumps(payload, ensure_ascii=False, indent=2)
    if args.out:
        out = Path(args.out)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(text, encoding="utf-8")
        print(f"[OK] pose2d -> {out}")
    else:
        print(text)
    print(json.dumps({"meta": meta}, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
