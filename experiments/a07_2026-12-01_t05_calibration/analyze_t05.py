#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""T05 标定板几何/重投影分析（GT7 / RMX6688 / camera 0）。

棋盘：10x7 个方格，9x6 个内角点，单格 18 mm。
输入：同一目录下的原始 JPEG（从 App 的 files/captures 导出）。
输出：t05_results.json + overlay_*.jpg。

坐标系：先把每个方向旋转到 3840x2880 的 sensor landscape 帧，再检测；
K 由 CameraCharacteristics 的 physical_size / active_array / focal_length 推导，
不是用这几张近正面图自由标定出来的（自由标定会病态，见 README）。
"""
from __future__ import annotations

import datetime as _dt
import json
import os
from typing import Any

import cv2
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
SQ_MM = 18.0
COLS, ROWS = 9, 6
IMAGE_SIZE = (3840, 2880)

# 来自 files/capability/latest.json（camera 0）
SENSOR_W_MM, SENSOR_H_MM = 8.192, 6.144
ACTIVE_W, ACTIVE_H = 4096, 3072
FOCAL_MM = 5.59
FX = FOCAL_MM / (SENSOR_W_MM / ACTIVE_W) * IMAGE_SIZE[0] / ACTIVE_W
FY = FOCAL_MM / (SENSOR_H_MM / ACTIVE_H) * IMAGE_SIZE[1] / ACTIVE_H
K0 = np.array([[FX, 0.0, IMAGE_SIZE[0] / 2.0],
               [0.0, FY, IMAGE_SIZE[1] / 2.0],
               [0.0, 0.0, 1.0]], np.float32)

CASES = [
    # name, file, rotate-to-landscape, status, actual_size, jpeg_orientation
    ("landscape", "4d05231a-aadd-47fd-8a5e-3b2318a08287.jpg", None,
     "accepted", (3840, 2880), 0),
    ("portrait", "227b4a6a-c4ed-4a28-8cd8-739d70fd9c11.jpg", 90,
     "accepted", (2880, 3840), 90),
    ("reverse_portrait", "f4a61ff0-dc39-4861-87c9-1e8f9189ad72.jpg", 90,
     "accepted", (2880, 3840), 270),
    ("reverse_landscape", "9a301313-1851-42c6-8aae-e542aaa74989.jpg", 180,
     "accepted", (3840, 2880), 180),
    ("reverse_landscape_postfix", "8f1cc0e8-e7d0-403c-9e0d-377fb9194cd6.jpg", 180,
     "accepted_confirmation", (3840, 2880), 180),
    ("reverse_landscape_first", "dc13ef42-c27b-45f2-baef-1acf51b62d3d.jpg", 180,
     "invalid_first_capture", (3840, 2880), 180),
    ("landscape_reflection", "c4d3b311-31bb-4982-8499-c568219ec578.jpg", None,
     "invalid_reflection", (3840, 2880), 0),
]

PREVIEWS = [
    ("preview_before_fix", "t05_ready2.jpg", "2624x1200"),
    ("preview_after_fix", "t05_preview_fixed.jpg", "1920x1440"),
]


def imread(path: str) -> np.ndarray:
    data = np.fromfile(path, dtype=np.uint8)
    img = cv2.imdecode(data, cv2.IMREAD_COLOR)
    if img is None:
        raise RuntimeError(f"cannot decode {path}")
    return img


def imwrite(path: str, img: np.ndarray, quality: int = 88) -> None:
    ext = os.path.splitext(path)[1].lower()
    if ext in (".jpg", ".jpeg"):
        ok, buf = cv2.imencode(ext, img, [cv2.IMWRITE_JPEG_QUALITY, quality])
    else:
        ok, buf = cv2.imencode(ext, img)
    if not ok:
        raise RuntimeError(f"cannot encode {path}")
    buf.tofile(path)


def rotate_to_landscape(img: np.ndarray, rotate: int | None) -> np.ndarray:
    if rotate == 90:
        return cv2.rotate(img, cv2.ROTATE_90_CLOCKWISE)
    if rotate == 180:
        return cv2.rotate(img, cv2.ROTATE_180)
    return img


def object_variants(cols: int, rows: int) -> list[tuple[str, np.ndarray]]:
    base = np.zeros((cols * rows, 3), np.float32)
    base[:, :2] = np.mgrid[0:cols, 0:rows].T.reshape(-1, 2) * SQ_MM
    return [
        ("normal", base),
        ("flipx", base * np.array([-1, 1, 1]) + np.array([(cols - 1) * SQ_MM, 0, 0])),
        ("flipy", base * np.array([1, -1, 1]) + np.array([0, (rows - 1) * SQ_MM, 0])),
        ("rot180", base * np.array([-1, -1, 1]) +
         np.array([(cols - 1) * SQ_MM, (rows - 1) * SQ_MM, 0])),
    ]


def detect(gray: np.ndarray, pattern: tuple[int, int]) -> tuple[str, np.ndarray] | None:
    ok, corners = cv2.findChessboardCornersSB(
        gray, pattern, flags=cv2.CALIB_CB_NORMALIZE_IMAGE
    )
    method = "SB"
    if not ok:
        ok, corners = cv2.findChessboardCorners(
            gray, pattern,
            flags=cv2.CALIB_CB_ADAPTIVE_THRESH + cv2.CALIB_CB_NORMALIZE_IMAGE
        )
        method = "classic"
    if not ok or corners is None or len(corners) != pattern[0] * pattern[1]:
        return None
    corners = cv2.cornerSubPix(
        gray, corners, (11, 11), (-1, -1),
        (cv2.TERM_CRITERIA_EPS + cv2.TERM_CRITERIA_MAX_ITER, 30, 0.001)
    )
    return method, corners.reshape(-1, 2).astype(np.float32)


def fit_case(name: str, filename: str, rotate: int | None, status: str,
             actual_size: tuple[int, int], jpeg_orientation: int) -> dict[str, Any]:
    path = os.path.join(HERE, filename)
    raw = imread(path)
    img = rotate_to_landscape(raw, rotate)
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)

    patterns = [(COLS, ROWS), (ROWS, COLS)] if status == "invalid_first_capture" else [(COLS, ROWS)]
    best: dict[str, Any] | None = None
    for pattern in patterns:
        found = detect(gray, pattern)
        if not found:
            continue
        method, corners = found
        for grid_name, obj in object_variants(*pattern):
            H, mask = cv2.findHomography(obj[:, :2], corners, cv2.RANSAC, 3.0)
            if H is None:
                continue
            proj = cv2.perspectiveTransform(obj[:, :2].reshape(-1, 1, 2), H).reshape(-1, 2)
            err = np.linalg.norm(proj - corners, axis=1)
            rms = float(np.sqrt(np.mean(err ** 2)))
            if best is None or rms < best["homography_rms_px"]:
                best = {
                    "pattern": pattern,
                    "method": method,
                    "grid": grid_name,
                    "object_points": obj,
                    "corners": corners,
                    "homography_rms_px": rms,
                    "homography_max_px": float(err.max()),
                    "inliers": int(mask.sum()) if mask is not None else 0,
                }

    if best is None:
        return {
            "name": name, "file": filename, "status": status,
            "actual_size": list(actual_size), "jpeg_orientation": jpeg_orientation,
            "raw_size": [int(raw.shape[1]), int(raw.shape[0])],
            "detected": False,
        }

    obj = best["object_points"]
    corners = best["corners"]
    ok_pnp, rvec, tvec = cv2.solvePnP(obj, corners, K0, None, flags=cv2.SOLVEPNP_IPPE)
    if ok_pnp:
        rvec, tvec = cv2.solvePnPRefineLM(obj, corners, K0, None, rvec, tvec)
        proj, _ = cv2.projectPoints(obj, rvec, tvec, K0, None)
        per = np.linalg.norm(proj.reshape(-1, 2) - corners, axis=1)
        pnp_rms = float(np.sqrt(np.mean(per ** 2)))
        pnp_max = float(per.max())
        pose = {
            "rvec": [round(float(v), 6) for v in rvec.ravel()],
            "tvec_mm": [round(float(v), 2) for v in tvec.ravel()],
        }
    else:
        pnp_rms = pnp_max = None
        pose = None

    # 可视化
    vis = img.copy()
    cv2.drawChessboardCorners(vis, best["pattern"], corners.reshape(-1, 1, 2), True)
    label = (f"{name} {best['method']} {best['pattern'][0]}x{best['pattern'][1]} "
             f"grid={best['grid']} Hrms={best['homography_rms_px']:.3f}px")
    cv2.putText(vis, label, (40, 70), cv2.FONT_HERSHEY_SIMPLEX, 1.5, (0, 0, 255), 3,
                cv2.LINE_AA)
    imwrite(os.path.join(HERE, f"overlay_{name}.jpg"), vis)

    return {
        "name": name,
        "file": filename,
        "status": status,
        "raw_size": [int(raw.shape[1]), int(raw.shape[0])],
        "actual_size": list(actual_size),
        "jpeg_orientation": jpeg_orientation,
        "detected": True,
        "pattern": list(best["pattern"]),
        "detect_method": best["method"],
        "object_grid": best["grid"],
        "corners": int(len(corners)),
        "homography_rms_px": round(best["homography_rms_px"], 4),
        "homography_max_px": round(best["homography_max_px"], 4),
        "homography_inliers": best["inliers"],
        "pnp_rms_px_fixed_K": round(pnp_rms, 4) if pnp_rms is not None else None,
        "pnp_max_px_fixed_K": round(pnp_max, 4) if pnp_max is not None else None,
        "pose": pose,
    }


def measure_preview(label: str, filename: str, stream: str) -> dict[str, Any]:
    path = os.path.join(HERE, filename)
    if not os.path.exists(path):
        return {"label": label, "file": filename, "available": False}
    img = imread(path)
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    found = detect(gray, (COLS, ROWS))
    if not found:
        return {"label": label, "file": filename, "stream": stream,
                "available": True, "detected": False,
                "size": [int(img.shape[1]), int(img.shape[0])]}
    _, corners = found
    grid = corners.reshape(ROWS, COLS, 2)
    dx = np.linalg.norm(np.diff(grid, axis=1), axis=2)
    dy = np.linalg.norm(np.diff(grid, axis=0), axis=2)
    return {
        "label": label,
        "file": filename,
        "stream": stream,
        "available": True,
        "detected": True,
        "size": [int(img.shape[1]), int(img.shape[0])],
        "median_dx_px": round(float(np.median(dx)), 3),
        "median_dy_px": round(float(np.median(dy)), 3),
        "square_ratio_dx_dy": round(float(np.median(dx) / np.median(dy)), 4),
    }


def calibrate(accepted: list[dict[str, Any]]) -> dict[str, Any]:
    objp = []
    imgp = []
    for c in accepted:
        path = os.path.join(HERE, c["file"])
        img = rotate_to_landscape(imread(path), 90 if c["jpeg_orientation"] in (90, 270) else
                                  (180 if c["jpeg_orientation"] == 180 else None))
        gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
        found = detect(gray, (COLS, ROWS))
        if not found:
            continue
        _, corners = found
        best = None
        for grid_name, obj in object_variants(COLS, ROWS):
            H, _ = cv2.findHomography(obj[:, :2], corners, cv2.RANSAC, 3.0)
            proj = cv2.perspectiveTransform(obj[:, :2].reshape(-1, 1, 2), H).reshape(-1, 2)
            rms = float(np.sqrt(np.mean(np.sum((proj - corners) ** 2, axis=1))))
            if best is None or rms < best[0]:
                best = (rms, obj)
        objp.append(best[1].astype(np.float32))
        imgp.append(corners)

    flags = (cv2.CALIB_USE_INTRINSIC_GUESS | cv2.CALIB_FIX_FOCAL_LENGTH |
             cv2.CALIB_FIX_PRINCIPAL_POINT | cv2.CALIB_ZERO_TANGENT_DIST |
             cv2.CALIB_FIX_K3)
    rms, K, dist, rvecs, tvecs = cv2.calibrateCamera(
        objp, imgp, IMAGE_SIZE, K0.copy(), None, flags=flags
    )
    per = []
    for i, (obj, corners) in enumerate(zip(objp, imgp)):
        proj, _ = cv2.projectPoints(obj, rvecs[i], tvecs[i], K, dist)
        err = np.linalg.norm(proj.reshape(-1, 2) - corners, axis=1)
        per.append({
            "case_index": i,
            "rms_px": round(float(np.sqrt(np.mean(err ** 2))), 4),
            "max_px": round(float(err.max()), 4),
        })
    return {
        "flags": "CALIB_USE_INTRINSIC_GUESS | FIX_FOCAL_LENGTH | FIX_PRINCIPAL_POINT | ZERO_TANGENT_DIST | FIX_K3",
        "rms_px": round(float(rms), 4),
        "K": [[round(float(v), 4) for v in row] for row in K],
        "dist": [round(float(v), 8) for v in dist.ravel()],
        "per_view": per,
        "note": "K 由物理尺寸/焦距固定，仅估 k1/k2；四张近正面图对畸变约束弱，不能当全画幅标定。",
    }


def main() -> None:
    results: dict[str, Any] = {
        "schema_version": 1,
        "generated_at_utc": _dt.datetime.now(_dt.timezone.utc).isoformat(timespec="seconds"),
        "board": {
            "squares": [10, 7],
            "inner_corners": [COLS, ROWS],
            "square_mm": SQ_MM,
            "board_mm": [10 * SQ_MM, 7 * SQ_MM],
            "print": "A4 100% / actual size; 100 mm check ruler measured 100 mm",
        },
        "device": {
            "model": "realme RMX6688 (GT7)",
            "android": 16,
            "camera_id": "0",
            "sensor_physical_mm": [SENSOR_W_MM, SENSOR_H_MM],
            "active_array": [ACTIVE_W, ACTIVE_H],
            "focal_mm": FOCAL_MM,
            "sensor_orientation": 90,
        },
        "intrinsics": {
            "source": "CameraCharacteristics physical size + focal length; principal point assumed active-array center",
            "ref_size": list(IMAGE_SIZE),
            "fx": round(float(FX), 4),
            "fy": round(float(FY), 4),
            "cx": IMAGE_SIZE[0] / 2.0,
            "cy": IMAGE_SIZE[1] / 2.0,
        },
        "preview": [measure_preview(*p) for p in PREVIEWS],
        "cases": [],
    }

    accepted_meta = []
    for name, fn, rot, status, actual, ori in CASES:
        c = fit_case(name, fn, rot, status, actual, ori)
        results["cases"].append(c)
        if c.get("status") == "accepted" and c.get("detected"):
            accepted_meta.append(c)

    results["calibration"] = calibrate(accepted_meta)
    out = os.path.join(HERE, "t05_results.json")
    with open(out, "w", encoding="utf-8") as f:
        json.dump(results, f, ensure_ascii=False, indent=2)
    print(out)


if __name__ == "__main__":
    main()
