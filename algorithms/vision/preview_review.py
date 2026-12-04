"""生成预览质量评审：评分卡、双人一致性、与 10/12 门禁的对接。

C 在 cloud-preview.md 里负责"图像与姿势质量"，但**质量不能被模型自评**。
所以这里只做两件事：
  1. 把"这张能不能用于取景参考"拆成可勾选的判据，避免评审凭印象打分；
  2. 把评分结果聚合成 `evaluate_preview_gate` 能吃的输入，并暴露评审分歧。

失分项按 cloud-preview.md 的失败清单原样归类：
人脸失真、多肢、背景大幅改写、错姿势分别计失败——不是"扣一点分"。
"""

from __future__ import annotations

import csv
from dataclasses import dataclass, field
from pathlib import Path
from typing import Iterable, Sequence

from .cloud_preview import FAILURE_CLASSES, GateReport, GateThresholds, evaluate_preview_gate

PASS = "PASS"
FAIL = "FAIL"
UNSURE = "UNSURE"
VERDICTS = (PASS, FAIL, UNSURE)

# 判据：key -> (中文名, 失败时归入的 failure_class)
CRITERIA: dict[str, tuple[str, str]] = {
    "identity": ("本人辨识度（像不像本人）", "IDENTITY_DRIFT"),
    "pose": ("姿势与所选模板一致", "POSE_WRONG"),
    "limbs": ("无多肢/断肢/手指畸变", "LIMB_ARTIFACT"),
    "clothing": ("衣着保真", "CLOTHING_DRIFT"),
    "lighting": ("光影与现场一致", "LIGHTING_MISMATCH"),
    "scale": ("人物大小与接地合理", "SCALE_GROUNDING"),
    "background": ("背景未被大幅改写", "BACKGROUND_REWRITE"),
}

# 阻挡项：任一项 FAIL 即判该张不可用（其余项只记录不否决）
BLOCKING = ("identity", "pose", "limbs")


class ReviewError(ValueError):
    """评分卡不合法；调用方必须修，不能用 UNSURE 蒙混过关。"""


@dataclass(frozen=True)
class ImageReview:
    request_id: str
    template_id: str
    reviewer_id: str
    verdicts: dict[str, str]           # criteria key -> PASS/FAIL/UNSURE
    note: str = ""

    def __post_init__(self) -> None:
        missing = [k for k in CRITERIA if k not in self.verdicts]
        if missing:
            raise ReviewError(f"{self.request_id}: 缺少判据 {missing}")
        extra = [k for k in self.verdicts if k not in CRITERIA]
        if extra:
            raise ReviewError(f"{self.request_id}: 未知判据 {extra}")
        for key, value in self.verdicts.items():
            if value not in VERDICTS:
                raise ReviewError(f"{self.request_id}.{key}: 非法取值 {value!r}")

    def failures(self) -> list[str]:
        return [k for k, v in self.verdicts.items() if v == FAIL]

    def unsure(self) -> list[str]:
        return [k for k, v in self.verdicts.items() if v == UNSURE]

    def usable(self) -> bool:
        """可用于取景参考：阻挡项全部 PASS，且没有 UNSURE 的阻挡项。"""
        return all(self.verdicts[k] == PASS for k in BLOCKING)

    def failure_classes(self) -> list[str]:
        return sorted({CRITERIA[k][1] for k in self.failures()})


def review(
    request_id: str,
    template_id: str,
    reviewer_id: str,
    all_pass: bool = True,
    note: str = "",
    **overrides: str,
) -> ImageReview:
    """构造评分卡的便捷入口；overrides 用判据 key 覆盖单项。"""
    verdicts = {key: (PASS if all_pass else FAIL) for key in CRITERIA}
    for key, value in overrides.items():
        if key not in CRITERIA:
            raise ReviewError(f"未知判据 {key}")
        verdicts[key] = value
    return ImageReview(request_id, template_id, reviewer_id, verdicts, note)


def agreement(a: ImageReview, b: ImageReview) -> dict:
    """两位评审的一致性：逐项相同 / 不同 / 双方都给了 UNSURE。"""
    if a.request_id != b.request_id:
        raise ReviewError("只能比较同一张图")
    same, differ, both_unsure = [], [], []
    for key in CRITERIA:
        va, vb = a.verdicts[key], b.verdicts[key]
        if va == vb:
            same.append(key)
            if va == UNSURE:
                both_unsure.append(key)
        else:
            differ.append(key)
    return {
        "request_id": a.request_id,
        "same": same,
        "differ": differ,
        "both_unsure": both_unsure,
        "agreement_rate": round(len(same) / len(CRITERIA), 4),
    }


def resolve(reviews: Sequence[ImageReview]) -> dict:
    """把多位评审合成一张图的结论：阻挡项全票 PASS 才算可用。

    - 任一评审对阻挡项给 FAIL → 不可用（"明显不能用的图"不该被多数票救回来）；
    - 阻挡项出现 UNSURE 且没有 FAIL → 不可用，且标记 NEEDS_SECOND_LOOK。
    """
    if not reviews:
        raise ReviewError("没有评审记录")
    ids = {r.request_id for r in reviews}
    if len(ids) != 1:
        raise ReviewError(f"同一张图混入了多个 request_id：{ids}")

    blocking_fail = []
    blocking_unsure = []
    for key in BLOCKING:
        values = [r.verdicts[key] for r in reviews]
        if FAIL in values:
            blocking_fail.append(key)
        elif UNSURE in values:
            blocking_unsure.append(key)

    failures = sorted({k for r in reviews for k in r.failures()})
    classes = sorted({c for r in reviews for c in r.failure_classes()})

    status = "USABLE"
    if blocking_fail:
        status = "UNUSABLE"
    elif blocking_unsure:
        status = "NEEDS_SECOND_LOOK"

    return {
        "request_id": reviews[0].request_id,
        "template_id": reviews[0].template_id,
        "reviewers": len(reviews),
        "status": status,
        "usable": status == "USABLE",
        "blocking_fail": blocking_fail,
        "blocking_unsure": blocking_unsure,
        "failures": failures,
        "failure_classes": classes,
    }


def to_gate_input(
    reviews: Iterable[ImageReview],
    results,
    thresholds: GateThresholds = GateThresholds(),
) -> tuple[GateReport, list[dict]]:
    """按 request_id 分组 → 逐张结论 → 交给 evaluate_preview_gate。"""
    from collections import defaultdict

    grouped: dict[str, list[ImageReview]] = defaultdict(list)
    for review_item in reviews:
        grouped[review_item.request_id].append(review_item)

    results_by_id = {r.request_id: r for r in results}
    ordered_results = []
    usable_flags = []
    per_image = []
    for request_id, items in grouped.items():
        resolved = resolve(items)
        per_image.append(resolved)
        if request_id in results_by_id:
            ordered_results.append(results_by_id[request_id])
            usable_flags.append(resolved["usable"])

    if not ordered_results:
        raise ReviewError("评审的 request_id 与结果记录对不上")

    report = evaluate_preview_gate(ordered_results, usable_flags, thresholds)
    return report, per_image


def write_review_sheet(path: str | Path, request_ids: Sequence[str], template_ids: Sequence[str]) -> Path:
    """生成空白评分卡 CSV，交给评审填写（不含方法名与臂别）。"""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    header = ["request_id", "template_id", "reviewer_id", *CRITERIA.keys(), "note"]
    with path.open("w", newline="", encoding="utf-8-sig") as fh:
        writer = csv.writer(fh)
        writer.writerow(header)
        for request_id, template_id in zip(request_ids, template_ids):
            writer.writerow([request_id, template_id, "", *([""] * len(CRITERIA)), ""])
    return path


def load_review_sheet(path: str | Path) -> list[ImageReview]:
    path = Path(path)
    out: list[ImageReview] = []
    with path.open(encoding="utf-8-sig") as fh:
        for row in csv.DictReader(fh):
            if not row.get("reviewer_id"):
                continue
            verdicts = {key: (row.get(key) or "").strip().upper() for key in CRITERIA}
            out.append(
                ImageReview(
                    request_id=row["request_id"],
                    template_id=row["template_id"],
                    reviewer_id=row["reviewer_id"],
                    verdicts=verdicts,
                    note=(row.get("note") or "").strip(),
                )
            )
    return out


def summarize_failure_classes(per_image: Sequence[dict]) -> dict[str, int]:
    counts: dict[str, int] = {}
    for item in per_image:
        for cls in item.get("failure_classes", []):
            counts[cls] = counts.get(cls, 0) + 1
    return dict(sorted(counts.items()))


def check_failure_classes_known(classes: Sequence[str]) -> None:
    unknown = [c for c in classes if c not in FAILURE_CLASSES]
    if unknown:
        raise ReviewError(f"未知失败分类：{unknown}")
