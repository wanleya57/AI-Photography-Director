"""端侧观察导出检查器（给 A/D 用，不需要 C 到场）。

输入：手机导出的 JSONL，每行一条人体观察记录（Kotlin 序列化的 camelCase 或
Python 参考的 snake_case 都接受）。

输出：逐条验收项 PASS / FAIL / INCONCLUSIVE 与原因，外加一份 JSON 摘要。

检查的正是 C-vision.md 12/08 那一条验收：
  「真实帧输出正确转正、肩线可定位、髋缺失时记录未观测」
外加目标机处理频率、延迟 P50/P95、低光/漏检的分母。

用法：
    python scripts/check_observation_export.py --input observations.jsonl
    python scripts/check_observation_export.py --input obs.jsonl --json out/summary.json
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from statistics import median

REQUIRED_FIELDS = (
    "frameId",
    "cameraSessionId",
    "timestampNs",
    "clockId",
    "coordinateSpace",
    "subjectStatus",
)

SHOULDER_FIELDS = ("leftShoulder", "rightShoulder")
HIP_FIELDS = ("leftHip", "rightHip")

MIN_VISIBILITY = 0.50
MIN_PRESENCE = 0.50
MIN_SHOULDER_OK_RATE = 0.80      # 试点门槛：至少 8 成真实帧能定位肩线
MAX_LATENCY_P95_MS = 200.0       # 端侧观察延迟上限，未校准占位
MIN_FPS = 5.0                    # 分析帧最低可用频率，未校准占位


def _norm_frames(record: dict) -> dict:
    """把 camelCase / snake_case 统一成 camelCase 键。"""
    out: dict = {}
    for key, value in record.items():
        if "_" in key:
            parts = key.split("_")
            key = parts[0] + "".join(p.title() for p in parts[1:])
        out[key] = value
    return out


def _point_ok(point) -> bool:
    if not isinstance(point, dict):
        return False
    point = _norm_frames(point)
    try:
        visibility = float(point.get("visibility", 0.0))
        presence = float(point.get("presence", 0.0))
    except (TypeError, ValueError):
        return False
    return (
        bool(point.get("valid", False))
        and visibility >= MIN_VISIBILITY
        and presence >= MIN_PRESENCE
    )


def _percentile(values, pct: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    if len(ordered) == 1:
        return float(ordered[0])
    rank = (len(ordered) - 1) * pct / 100.0
    low = int(rank)
    high = min(low + 1, len(ordered) - 1)
    weight = rank - low
    return ordered[low] * (1 - weight) + ordered[high] * weight


def analyse(records: list[dict]) -> dict:
    frames = [_norm_frames(r) for r in records]
    total = len(frames)

    missing_fields: dict[str, int] = {}
    for frame in frames:
        for field in REQUIRED_FIELDS:
            if not frame.get(field):
                missing_fields[field] = missing_fields.get(field, 0) + 1

    shoulders_ok = sum(
        1 for f in frames if all(_point_ok(f.get(name)) for name in SHOULDER_FIELDS)
    )
    hips_ok = sum(1 for f in frames if all(_point_ok(f.get(name)) for name in HIP_FIELDS))
    hips_absent = total - hips_ok
    hips_absent_with_reason = sum(
        1
        for f in frames
        if not all(_point_ok(f.get(name)) for name in HIP_FIELDS)
        and (f.get("missingReason") or "").strip()
    )

    orientation_verified = sum(1 for f in frames if f.get("orientationVerified") is True)
    mirrored_true = sum(1 for f in frames if f.get("imageHorizontallyMirrored") is True)

    timestamps = sorted(
        int(f["timestampNs"]) for f in frames if str(f.get("timestampNs", "")).isdigit()
    )
    deltas_ns = [b - a for a, b in zip(timestamps, timestamps[1:]) if b > a]
    median_delta_ms = median(deltas_ns) / 1e6 if deltas_ns else None
    fps = 1000.0 / median_delta_ms if median_delta_ms else None

    latencies_ms = []
    for f in frames:
        for key in ("observationLatencyNs", "latencyNs", "inferenceLatencyNs"):
            value = f.get(key)
            if isinstance(value, (int, float)) and value > 0:
                latencies_ms.append(value / 1e6)
                break

    statuses: dict[str, int] = {}
    for f in frames:
        key = str(f.get("subjectStatus", "UNKNOWN"))
        statuses[key] = statuses.get(key, 0) + 1

    clock_ids = {str(f.get("clockId", "")) for f in frames if f.get("clockId")}

    checks = []

    def add(name: str, status: str, detail: str) -> None:
        checks.append({"check": name, "status": status, "detail": detail})

    if total == 0:
        add("有真实帧", "FAIL", "没有记录")
        return {"frames": 0, "checks": checks, "metrics": {}}

    add("有真实帧", "PASS", f"{total} 条记录")

    if missing_fields:
        add("必填字段齐备", "FAIL", f"缺字段计数：{missing_fields}")
    else:
        add("必填字段齐备", "PASS", "frameId/cameraSessionId/timestampNs/clockId/coordinateSpace/subjectStatus 均在")

    if len(clock_ids) > 1:
        add("时钟域唯一", "FAIL", f"出现 {len(clock_ids)} 个 clockId，跨域不能直接比较")
    elif not clock_ids:
        add("时钟域唯一", "FAIL", "clockId 为空")
    else:
        add("时钟域唯一", "PASS", next(iter(clock_ids)))

    ok_rate = shoulders_ok / total
    if ok_rate >= MIN_SHOULDER_OK_RATE:
        add("肩线可定位", "PASS", f"{shoulders_ok}/{total} = {ok_rate:.1%} ≥ {MIN_SHOULDER_OK_RATE:.0%}")
    else:
        add("肩线可定位", "FAIL", f"{shoulders_ok}/{total} = {ok_rate:.1%} < {MIN_SHOULDER_OK_RATE:.0%}")

    if hips_absent == 0:
        add("髋缺失记未观测", "INCONCLUSIVE", "样本里没有髋缺失的帧，无法验证降级路径")
    elif hips_absent_with_reason == hips_absent:
        add("髋缺失记未观测", "PASS", f"{hips_absent_with_reason}/{hips_absent} 条缺失帧都写了 missingReason")
    else:
        add(
            "髋缺失记未观测",
            "FAIL",
            f"只有 {hips_absent_with_reason}/{hips_absent} 条缺失帧写了 missingReason",
        )

    if orientation_verified == total:
        add("真实帧正确转正", "PASS", f"{orientation_verified}/{total}")
    elif orientation_verified == 0:
        add("真实帧正确转正", "FAIL", "没有任何帧标记 orientationVerified")
    else:
        add("真实帧正确转正", "FAIL", f"仅 {orientation_verified}/{total} 标记已转正")

    if fps is None:
        add("分析帧频率", "INCONCLUSIVE", "时间戳不足或非单调")
    elif fps >= MIN_FPS:
        add("分析帧频率", "PASS", f"{fps:.1f} fps（中位帧间隔 {median_delta_ms:.0f} ms）")
    else:
        add("分析帧频率", "FAIL", f"{fps:.1f} fps 低于 {MIN_FPS}")

    p95 = _percentile(latencies_ms, 95)
    if p95 is None:
        add("观察延迟 P50/P95", "INCONCLUSIVE", "记录里没有延迟字段")
    else:
        p50 = _percentile(latencies_ms, 50)
        status = "PASS" if p95 <= MAX_LATENCY_P95_MS else "FAIL"
        add("观察延迟 P50/P95", status, f"P50={p50:.1f} ms，P95={p95:.1f} ms（上限 {MAX_LATENCY_P95_MS}）")

    low_light = sum(1 for f in frames if str(f.get("lightingState", "")).upper() in ("LOW", "DARK"))
    add(
        "低光/漏检分母",
        "PASS" if low_light else "INCONCLUSIVE",
        f"低光标 {low_light} 条；主体状态分布 {statuses}",
    )

    metrics = {
        "frames": total,
        "shoulder_ok": shoulders_ok,
        "shoulder_ok_rate": round(ok_rate, 4),
        "hips_ok": hips_ok,
        "hips_absent": hips_absent,
        "hips_absent_with_reason": hips_absent_with_reason,
        "orientation_verified": orientation_verified,
        "mirrored_true": mirrored_true,
        "median_frame_interval_ms": None if median_delta_ms is None else round(median_delta_ms, 2),
        "fps": None if fps is None else round(fps, 2),
        "latency_p50_ms": None if p95 is None else round(_percentile(latencies_ms, 50), 2),
        "latency_p95_ms": None if p95 is None else round(p95, 2),
        "subject_status_counts": statuses,
        "low_light_frames": low_light,
    }
    return {"frames": total, "checks": checks, "metrics": metrics, "missing_fields": missing_fields}


def load_jsonl(path: Path) -> list[dict]:
    records = []
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        line = line.strip()
        if not line:
            continue
        try:
            records.append(json.loads(line))
        except json.JSONDecodeError as exc:
            raise ValueError(f"第 {number} 行不是合法 JSON：{exc}") from exc
    return records


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="端侧观察导出检查（C 验收口径）")
    ap.add_argument("--input", required=True, help="JSONL：每行一条人体观察")
    ap.add_argument("--json", default=None, help="把摘要另存为 JSON")
    args = ap.parse_args(argv)

    path = Path(args.input)
    if not path.exists():
        print(f"[FAIL] 找不到输入文件：{path}")
        return 2

    try:
        records = load_jsonl(path)
    except ValueError as exc:
        print(f"[FAIL] {exc}")
        return 2

    report = analyse(records)

    width = max(len(c["check"]) for c in report["checks"]) if report["checks"] else 10
    print(f"\n端侧观察检查：{path}")
    print("=" * 72)
    for check in report["checks"]:
        print(f"{check['check']:<{width}}  {check['status']:<12} {check['detail']}")
    print("=" * 72)

    metrics = report.get("metrics", {})
    if metrics:
        print(f"帧数 {metrics['frames']}｜肩线 {metrics['shoulder_ok']}｜"
              f"髋缺失 {metrics['hips_absent']}（有原因 {metrics['hips_absent_with_reason']}）｜"
              f"fps {metrics['fps']}｜延迟 P95 {metrics['latency_p95_ms']} ms")

    failed = [c for c in report["checks"] if c["status"] == "FAIL"]
    inconclusive = [c for c in report["checks"] if c["status"] == "INCONCLUSIVE"]
    print(f"\n结论：{len(failed)} 项 FAIL，{len(inconclusive)} 项 INCONCLUSIVE。"
          "INCONCLUSIVE 不等于通过，需要在报告里单列。")

    if args.json:
        out = Path(args.json)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"[OK] 摘要 -> {out}")

    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
