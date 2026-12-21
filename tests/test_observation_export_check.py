"""端侧观察检查器的测试：用构造的 JSONL 验证每一条判定。

这些用例同时充当"应该长什么样"的规格：A/D 导出后如果 FAIL，看这里就知道缺什么。
"""

from __future__ import annotations

import json
import subprocess
import sys
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parents[1]
SCRIPT = REPO / "scripts" / "check_observation_export.py"
sys.path.insert(0, str(REPO / "scripts"))

from check_observation_export import analyse  # noqa: E402


def point(valid=True, visibility=0.9, presence=0.9, x=0.4, y=0.3):
    return {"x": x, "y": y, "visibility": visibility, "presence": presence, "valid": valid}


def frame(**overrides) -> dict:
    base = {
        "frameId": "f-1",
        "cameraSessionId": "cam-1",
        "timestampNs": 1_000_000_000,
        "clockId": "dev/boot-1",
        "coordinateSpace": "P_CANONICAL_NORM",
        "orientationVerified": True,
        "imageHorizontallyMirrored": False,
        "subjectStatus": "SINGLE",
        "leftShoulder": point(),
        "rightShoulder": point(),
        "leftHip": point(),
        "rightHip": point(),
        "missingReason": "",
    }
    base.update(overrides)
    return base


def checks_by_name(report) -> dict:
    return {c["check"]: c for c in report["checks"]}


# --- 正常样本 --------------------------------------------------------------

def test_clean_export_passes_core_checks():
    frames = [frame(timestampNs=1_000_000_000 + i * 33_000_000, frameId=f"f-{i}") for i in range(30)]
    report = analyse(frames)
    checks = checks_by_name(report)
    assert checks["有真实帧"]["status"] == "PASS"
    assert checks["必填字段齐备"]["status"] == "PASS"
    assert checks["肩线可定位"]["status"] == "PASS"
    assert checks["真实帧正确转正"]["status"] == "PASS"
    assert checks["分析帧频率"]["status"] == "PASS"


def test_snake_case_input_is_accepted():
    record = {
        "frame_id": "f-1",
        "camera_session_id": "cam-1",
        "timestamp_ns": 1_000_000_000,
        "clock_id": "dev/boot-1",
        "coordinate_space": "P_CANONICAL_NORM",
        "orientation_verified": True,
        "subject_status": "SINGLE",
        "left_shoulder": point(),
        "right_shoulder": point(),
        "left_hip": point(),
        "right_hip": point(),
    }
    report = analyse([record])
    assert checks_by_name(report)["必填字段齐备"]["status"] == "PASS"
    assert checks_by_name(report)["肩线可定位"]["status"] == "PASS"


# --- 失败路径 --------------------------------------------------------------

def test_missing_required_field_fails():
    record = frame()
    record.pop("clockId")
    report = analyse([record])
    assert checks_by_name(report)["必填字段齐备"]["status"] == "FAIL"


def test_low_visibility_shoulders_fail():
    frames = [frame(leftShoulder=point(visibility=0.2)) for _ in range(10)]
    report = analyse(frames)
    check = checks_by_name(report)["肩线可定位"]
    assert check["status"] == "FAIL"


def test_invalid_shoulder_flag_fails_even_if_visibility_high():
    frames = [frame(rightShoulder=point(valid=False)) for _ in range(10)]
    assert checks_by_name(analyse(frames))["肩线可定位"]["status"] == "FAIL"


def test_hip_absent_without_reason_fails():
    frames = [frame(leftHip=None, rightHip=None, missingReason="") for _ in range(5)]
    check = checks_by_name(analyse(frames))["髋缺失记未观测"]
    assert check["status"] == "FAIL"
    assert "0/5" in check["detail"]


def test_hip_absent_with_reason_passes():
    frames = [frame(leftHip=None, rightHip=None, missingReason="HIPS_NOT_VISIBLE") for _ in range(5)]
    check = checks_by_name(analyse(frames))["髋缺失记未观测"]
    assert check["status"] == "PASS"


def test_no_hip_absent_frames_is_inconclusive_not_pass():
    frames = [frame() for _ in range(5)]
    check = checks_by_name(analyse(frames))["髋缺失记未观测"]
    assert check["status"] == "INCONCLUSIVE"


def test_orientation_not_verified_fails():
    frames = [frame(orientationVerified=False) for _ in range(5)]
    check = checks_by_name(analyse(frames))["真实帧正确转正"]
    assert check["status"] == "FAIL"


def test_mixed_clock_ids_fail():
    frames = [frame(), frame(clockId="other/boot-2")]
    check = checks_by_name(analyse(frames))["时钟域唯一"]
    assert check["status"] == "FAIL"


def test_slow_frame_interval_fails_fps_gate():
    frames = [frame(timestampNs=1_000_000_000 + i * 500_000_000, frameId=f"f-{i}") for i in range(5)]
    check = checks_by_name(analyse(frames))["分析帧频率"]
    assert check["status"] == "FAIL"


def test_latency_gate():
    fast = [frame(observationLatencyNs=50_000_000) for _ in range(5)]
    assert checks_by_name(analyse(fast))["观察延迟 P50/P95"]["status"] == "PASS"
    slow = [frame(observationLatencyNs=900_000_000) for _ in range(5)]
    assert checks_by_name(analyse(slow))["观察延迟 P50/P95"]["status"] == "FAIL"
    none = [frame() for _ in range(5)]
    assert checks_by_name(analyse(none))["观察延迟 P50/P95"]["status"] == "INCONCLUSIVE"


def test_empty_input_fails_early():
    report = analyse([])
    assert checks_by_name(report)["有真实帧"]["status"] == "FAIL"


def test_low_light_frames_are_counted():
    frames = [frame(lightingState="LOW"), frame(lightingState="NORMAL")]
    metrics = analyse(frames)["metrics"]
    assert metrics["low_light_frames"] == 1


def test_subject_status_distribution_is_reported():
    frames = [frame(subjectStatus="SINGLE"), frame(subjectStatus="MULTIPLE"), frame(subjectStatus="SINGLE")]
    metrics = analyse(frames)["metrics"]
    assert metrics["subject_status_counts"] == {"SINGLE": 2, "MULTIPLE": 1}


# --- CLI ------------------------------------------------------------------

def test_cli_exit_codes(tmp_path):
    good = tmp_path / "good.jsonl"
    good.write_text("\n".join(json.dumps(frame(frameId=f"f-{i}",
                                               timestampNs=1_000_000_000 + i * 33_000_000))
                              for i in range(10)), encoding="utf-8")
    result = subprocess.run([sys.executable, str(SCRIPT), "--input", str(good),
                             "--json", str(tmp_path / "summary.json")],
                            capture_output=True, text=True, encoding="utf-8", errors="replace")
    assert result.returncode == 0, result.stdout + result.stderr
    assert (tmp_path / "summary.json").exists()

    bad = tmp_path / "bad.jsonl"
    bad.write_text(json.dumps(frame(orientationVerified=False)), encoding="utf-8")
    result = subprocess.run([sys.executable, str(SCRIPT), "--input", str(bad)],
                            capture_output=True, text=True, encoding="utf-8", errors="replace")
    assert result.returncode == 1


def test_cli_rejects_broken_json(tmp_path):
    broken = tmp_path / "broken.jsonl"
    broken.write_text("{not json}", encoding="utf-8")
    result = subprocess.run([sys.executable, str(SCRIPT), "--input", str(broken)],
                            capture_output=True, text=True, encoding="utf-8", errors="replace")
    assert result.returncode == 2
