"""云端生成式预览：输入/输出契约与验收门禁（cloud-preview.md）。

C 的职责边界（该文件第 31 行）：
  - **C 负责图像与姿势质量**；D 负责云端任务与 App 接线；A 提供全身照与现场快照；
    B 提供同一坐标语义下的目标框与模板引用。
  - 所以这里只定义**契约与判定**，不实现任务队列、不存凭据、不写 App 逻辑。

三条必须在代码里钉死的规则：
  1. 快速改选时只展示最新版本的结果——迟到结果不得覆盖当前选择（cloud-preview.md「返回」段）；
  2. 每个结果必须回带它对应的输入版本，版本不符即视为过期，不得展示；
  3. 只有**全部阶段**（上传/排队/推理/下载/显示）都记录到，才能进入时延门禁统计。

门禁数字来自 cloud-preview.md「首周验证与上线门槛」：
  - 首版至少 10/12 张能被评审用于取景参考，计入所有失败；
  - 暖请求 P50 ≤ 5 s、P95 ≤ 12 s；冷启动、弱网、取消/改选另行列出。
这些是**试点目标**，不是已验证结果。
"""

from __future__ import annotations

import statistics
from dataclasses import dataclass, field
from typing import Iterable, Sequence

# --- 枚举与常量 ------------------------------------------------------------

STATUSES = ("QUEUED", "RUNNING", "SUCCEEDED", "FAILED", "TIMEOUT", "CANCELLED")
TERMINAL_STATUSES = ("SUCCEEDED", "FAILED", "TIMEOUT", "CANCELLED")
STAGE_KEYS = ("upload_ms", "queue_ms", "infer_ms", "download_ms", "display_ms")
FAILURE_CLASSES = (
    "IDENTITY_DRIFT",     # 人脸/体型失真，认不出本人
    "POSE_WRONG",         # 姿势不是所选模板
    "LIMB_ARTIFACT",      # 多肢/断肢
    "BACKGROUND_REWRITE",  # 背景被大幅改写
    "CLOTHING_DRIFT",     # 衣着不保真
    "LIGHTING_MISMATCH",  # 光影与现场不符
    "SCALE_GROUNDING",     # 人物大小/接地错误
    "OTHER",
)

WARM_P50_MS = 5000
WARM_P95_MS = 12000
MIN_USABLE_FIRST_BATCH = 10
FIRST_BATCH_SIZE = 12


class ContractError(ValueError):
    """请求/结果不满足契约；调用方必须拒绝，不得降级猜测。"""


# --- 请求 ------------------------------------------------------------------

@dataclass(frozen=True)
class PreviewRequest:
    """一次生成请求。版本字段全部必需：任一变动都必须体现为新请求。"""

    request_id: str
    session_id: str
    request_revision: int
    appearance_asset_id: str          # 授权的本人全身照（服务端校验归属与有效期）
    scene_asset_id: str               # 同机位现场快照
    camera_revision: str              # 机位/裁切/曝光版本
    target_box: tuple[float, float, float, float]  # P_CANONICAL_NORM 下的 x0,y0,x1,y1
    pose_template_id: str
    pose_template_version: str
    control_image_asset_id: str       # C 渲染的 OpenPose-18 控制图
    consent_scope: str = "INTERNAL_AND_DEMO_AND_SUBMISSION"

    def validate(self) -> None:
        for name in ("request_id", "session_id", "appearance_asset_id", "scene_asset_id",
                     "camera_revision", "pose_template_id", "pose_template_version",
                     "control_image_asset_id"):
            value = getattr(self, name)
            if not isinstance(value, str) or not value.strip():
                raise ContractError(f"{name} must be a non-empty string")
        if self.request_revision < 1:
            raise ContractError("request_revision must be >= 1")
        x0, y0, x1, y1 = self.target_box
        if not (0.0 <= x0 < x1 <= 1.0 and 0.0 <= y0 < y1 <= 1.0):
            raise ContractError(f"target_box out of range: {self.target_box}")
        if (x1 - x0) * (y1 - y0) < 0.01:
            raise ContractError("target_box too small to generate into")

    @property
    def input_versions(self) -> dict:
        """结果必须回带的输入版本指纹。"""
        return {
            "appearance_asset_id": self.appearance_asset_id,
            "scene_asset_id": self.scene_asset_id,
            "camera_revision": self.camera_revision,
            "target_box": list(self.target_box),
            "pose_template_id": self.pose_template_id,
            "pose_template_version": self.pose_template_version,
            "control_image_asset_id": self.control_image_asset_id,
        }


# --- 结果 ------------------------------------------------------------------

@dataclass
class PreviewResult:
    request_id: str
    request_revision: int
    status: str
    input_versions: dict
    model_id: str = ""
    weights_version: str = ""
    output_asset_id: str | None = None
    output_expires_in_s: int | None = None
    stage_ms: dict = field(default_factory=dict)
    failure_class: str | None = None
    failure_reason: str | None = None

    def validate(self) -> None:
        if self.status not in STATUSES:
            raise ContractError(f"unknown status {self.status!r}")
        if self.request_revision < 1:
            raise ContractError("request_revision must be >= 1")
        if self.status == "SUCCEEDED":
            if not self.output_asset_id:
                raise ContractError("SUCCEEDED requires output_asset_id")
            if not (self.output_expires_in_s and self.output_expires_in_s > 0):
                raise ContractError("SUCCEEDED requires a positive output_expires_in_s")
            if not self.model_id or not self.weights_version:
                raise ContractError("SUCCEEDED requires model_id and weights_version")
        if self.status in ("FAILED", "TIMEOUT"):
            if not self.failure_class:
                raise ContractError(f"{self.status} requires failure_class")
            if self.failure_class not in FAILURE_CLASSES:
                raise ContractError(f"unknown failure_class {self.failure_class!r}")
            if self.output_asset_id:
                raise ContractError("failed result must not carry an output asset")
        bad = [k for k in self.stage_ms if k not in STAGE_KEYS]
        if bad:
            raise ContractError(f"unknown timing stage keys: {bad}")

    @property
    def warm_complete(self) -> bool:
        """暖请求时延统计要求五个阶段齐全。"""
        return self.status == "SUCCEEDED" and all(k in self.stage_ms for k in STAGE_KEYS)

    @property
    def end_to_end_ms(self) -> int | None:
        if not self.warm_complete:
            return None
        return int(sum(self.stage_ms[k] for k in STAGE_KEYS))


def result_matches_request(result: PreviewResult, request: PreviewRequest) -> bool:
    """版本指纹必须逐项一致；不一致即过期，不得展示。"""
    if result.request_id != request.request_id:
        return False
    if result.request_revision != request.request_revision:
        return False
    return result.input_versions == request.input_versions


def is_displayable(
    result: PreviewResult,
    current: PreviewRequest | None,
    pending_request_id: str | None = None,
) -> tuple[bool, str]:
    """快速改选时只展示当前版本的结果；迟到旧图一律不展示。"""
    if current is None:
        return False, "NO_CURRENT_REQUEST"
    if not result_matches_request(result, current):
        return False, "STALE_INPUT_VERSIONS"
    if pending_request_id is not None and pending_request_id != current.request_id:
        return False, "SUPERSEDED"
    if result.status != "SUCCEEDED":
        return False, f"NOT_SUCCESSFUL:{result.status}"
    return True, "OK"


def latest_by_revision(results: Iterable[PreviewResult]) -> dict[str, PreviewResult]:
    """同一 session 内按 request_revision 取最新，用于丢弃乱序到达。"""
    latest: dict[str, PreviewResult] = {}
    for result in results:
        key = result.request_id.rsplit("-r", 1)[0] if "-r" in result.request_id else result.request_id
        current = latest.get(key)
        if current is None or result.request_revision > current.request_revision:
            latest[key] = result
    return latest


# --- 验收门禁 --------------------------------------------------------------

@dataclass(frozen=True)
class GateThresholds:
    min_usable: int = MIN_USABLE_FIRST_BATCH
    batch_size: int = FIRST_BATCH_SIZE
    warm_p50_ms: int = WARM_P50_MS
    warm_p95_ms: int = WARM_P95_MS


def percentile(values: Sequence[int], pct: float) -> int:
    """线性插值分位数（与 numpy.percentile 默认一致，避免引入依赖）。"""
    if not values:
        raise ValueError("empty sample")
    ordered = sorted(values)
    if len(ordered) == 1:
        return int(ordered[0])
    rank = (len(ordered) - 1) * pct / 100.0
    low = int(rank)
    high = min(low + 1, len(ordered) - 1)
    weight = rank - low
    value = ordered[low] * (1 - weight) + ordered[high] * weight
    # 四舍五入取整；避免 Python 银行家舍入在 .5 上给出意外结果
    return int(value + 0.5)


@dataclass(frozen=True)
class GateReport:
    passed: bool
    reasons: list[str]
    metrics: dict


def evaluate_preview_gate(
    results: Sequence[PreviewResult],
    usable_flags: Sequence[bool],
    thresholds: GateThresholds = GateThresholds(),
) -> GateReport:
    """按 cloud-preview.md 判定首批是否达标。

    usable_flags 由评审对每张生成图给"能否用于取景参考"，长度必须与 attempts 对齐；
    失败、超时、取消都计入分母——不允许把失败样本从统计里删掉。
    """
    if len(results) != len(usable_flags):
        raise ContractError("usable_flags must align 1:1 with results")

    total = len(results)
    usable = sum(1 for flag in usable_flags if flag)
    e2e = [r.end_to_end_ms for r in results if r.warm_complete is True and r.end_to_end_ms is not None]

    reasons: list[str] = []
    if total < thresholds.batch_size:
        reasons.append(f"ATTEMPTS_BELOW_BATCH: {total}/{thresholds.batch_size}")
    if usable < thresholds.min_usable:
        reasons.append(f"USABLE_BELOW_TARGET: {usable}/{thresholds.min_usable} (of {total} attempts)")

    p50 = percentile(e2e, 50) if e2e else None
    p95 = percentile(e2e, 95) if e2e else None
    if p50 is None:
        reasons.append("NO_COMPLETE_WARM_SAMPLES")
    else:
        if p50 > thresholds.warm_p50_ms:
            reasons.append(f"WARM_P50_TOO_HIGH: {p50}ms > {thresholds.warm_p50_ms}ms")
        if p95 is not None and p95 > thresholds.warm_p95_ms:
            reasons.append(f"WARM_P95_TOO_HIGH: {p95}ms > {thresholds.warm_p95_ms}ms")

    metrics = {
        "attempts": total,
        "usable": usable,
        "usable_ratio": round(usable / total, 4) if total else 0.0,
        "warm_samples": len(e2e),
        "warm_p50_ms": p50,
        "warm_p95_ms": p95,
        "failures_by_class": _failure_counts(results),
    }
    return GateReport(passed=not reasons, reasons=reasons, metrics=metrics)


def _failure_counts(results: Sequence[PreviewResult]) -> dict:
    counts: dict[str, int] = {}
    for result in results:
        if result.status == "SUCCEEDED":
            continue
        key = result.failure_class or result.status
        counts[key] = counts.get(key, 0) + 1
    return counts


def timing_summary(results: Sequence[PreviewResult]) -> dict:
    """分阶段统计，便于 D 定位是排队还是推理慢。"""
    summary: dict = {}
    for key in STAGE_KEYS:
        values = [r.stage_ms[key] for r in results if key in r.stage_ms]
        if values:
            summary[key] = {
                "n": len(values),
                "p50": percentile(values, 50),
                "p95": percentile(values, 95),
                "max": max(values),
            }
    return summary


def median_stage_ms(results: Sequence[PreviewResult]) -> dict:
    out = {}
    for key in STAGE_KEYS:
        values = [r.stage_ms[key] for r in results if key in r.stage_ms]
        if values:
            out[key] = int(statistics.median(values))
    return out
