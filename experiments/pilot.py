"""真人对照试点的设计与聚合（pilot.md）。

计划口径（pilot.md「冻结后配对试拍」）：
  - 6 名参与者 × 2 个场景 = 12 个配对；每人每景各一对；
  - 一对 = 基线（只听倒数）vs 引导（倒数前另有 2D 左右/停住提示）；
  - 平衡"先引导/先基线"的顺序，每轮从相同起点重来；
  - 3 位评审，随机打散左右、遮盖方法名，投 左/平/右；过半定胜负，无过半为平；
  - 两边都落盘的配对才进入照片盲评；无成片按失败/缺失单列，**不得从分母里删掉**。

本模块只做设计与聚合，不采集数据、不发起拍摄。
"""

from __future__ import annotations

import csv
import hashlib
import json
import random
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Iterable, Sequence

ARM_BASELINE = "BASELINE"
ARM_GUIDED = "GUIDED"
ARMS = (ARM_BASELINE, ARM_GUIDED)

EVIDENCE_MODES = ("HUMAN_OPERATOR", "ON_DEVICE")
OUTCOMES = ("WIN", "TIE", "LOSS")
VOTE_VALUES = ("LEFT", "TIE", "RIGHT")

PAIR_FIELDS = (
    "run_id", "pair_id", "person_id", "scene_id", "arm_order",
    "evidence_mode", "device", "apk_commit", "config_hash",
)


class PilotError(ValueError):
    """设计或聚合不合法；调用方必须修数据，不能糊过去。"""


@dataclass(frozen=True)
class PairPlan:
    run_id: str
    pair_id: str
    person_id: str
    scene_id: str
    first_arm: str          # 本轮先做哪一组
    evidence_mode: str = "HUMAN_OPERATOR"

    def __post_init__(self) -> None:
        if self.first_arm not in ARMS:
            raise PilotError(f"first_arm must be one of {ARMS}")
        if self.evidence_mode not in EVIDENCE_MODES:
            raise PilotError(f"evidence_mode must be one of {EVIDENCE_MODES}")

    @property
    def arm_order(self) -> list[str]:
        return [self.first_arm, ARM_GUIDED if self.first_arm == ARM_BASELINE else ARM_BASELINE]


def hash_config(config: dict) -> str:
    payload = json.dumps(config, ensure_ascii=False, sort_keys=True).encode("utf-8")
    return hashlib.sha256(payload).hexdigest()[:16]


def build_design(
    participants: Sequence[str],
    scenes: Sequence[str],
    run_id: str,
    seed: int = 20261201,
    evidence_mode: str = "HUMAN_OPERATOR",
) -> list[PairPlan]:
    """生成 12 个配对，并平衡"先引导/先基线"。"""
    if len(participants) < 2 or len(scenes) < 1:
        raise PilotError("need at least 2 participants and 1 scene")
    rng = random.Random(seed)
    pairs: list[PairPlan] = []
    index = 0
    for person in participants:
        for scene in scenes:
            first = ARM_GUIDED if index % 2 == 0 else ARM_BASELINE
            pairs.append(
                PairPlan(
                    run_id=run_id,
                    pair_id=f"{run_id}-P{index + 1:02d}",
                    person_id=person,
                    scene_id=scene,
                    first_arm=first,
                    evidence_mode=evidence_mode,
                )
            )
            index += 1
    rng.shuffle(pairs)
    # pair_id 与随机后的顺序一致，便于现场按序执行
    renumbered = [
        PairPlan(p.run_id, f"{run_id}-P{i:02d}", p.person_id, p.scene_id, p.first_arm, p.evidence_mode)
        for i, p in enumerate(pairs, start=1)
    ]
    return renumbered


def order_balance(pairs: Sequence[PairPlan]) -> dict:
    guided_first = sum(1 for p in pairs if p.first_arm == ARM_GUIDED)
    baseline_first = len(pairs) - guided_first
    return {
        "guided_first": guided_first,
        "baseline_first": baseline_first,
        "balanced": abs(guided_first - baseline_first) <= 1,
        "total": len(pairs),
    }


# --- 采集事件（pilot.md 最小字段） -----------------------------------------

@dataclass
class CaptureEvent:
    run_id: str
    pair_id: str
    person_id: str
    scene_id: str
    arm: str
    device: str
    apk_commit: str
    config_hash: str
    frame_id: str | None = None
    clock_id: str | None = None
    capture_request_id: str | None = None
    artifact_id: str | None = None
    final_status: str = "UNKNOWN"      # CAPTURED / FAILED / MISSING / UNKNOWN
    failure_reason: str | None = None
    timestamps: dict = field(default_factory=dict)

    def __post_init__(self) -> None:
        if self.arm not in ARMS:
            raise PilotError(f"arm must be one of {ARMS}")
        if self.final_status == "CAPTURED" and not self.artifact_id:
            raise PilotError("CAPTURED requires artifact_id")
        if self.final_status in ("FAILED", "MISSING") and not self.failure_reason:
            raise PilotError(f"{self.final_status} requires failure_reason")


def pair_coverage(pairs: Sequence[PairPlan], events: Iterable[CaptureEvent]) -> dict:
    """一对里两组都真实落盘，才进入照片盲评。

    区分三种情况：成对落盘、尝试过但不完整（含失败）、完全没有尝试。
    报告里"没做"和"做了但失败"必须分开，否则失败会被藏进缺失里。
    """
    captured: dict[str, set[str]] = {}
    attempted: set[str] = set()
    for event in events:
        attempted.add(event.pair_id)
        if event.final_status == "CAPTURED":
            captured.setdefault(event.pair_id, set()).add(event.arm)
    complete = [p.pair_id for p in pairs if captured.get(p.pair_id, set()) >= set(ARMS)]
    partial = [
        p.pair_id for p in pairs
        if p.pair_id in attempted and p.pair_id not in complete
    ]
    not_attempted = [p.pair_id for p in pairs if p.pair_id not in attempted]
    return {
        "planned_pairs": len(pairs),
        "complete_pairs": complete,
        "partial_pairs": partial,
        "not_attempted_pairs": not_attempted,
        "complete_count": len(complete),
        "coverage_ratio": round(len(complete) / len(pairs), 4) if pairs else 0.0,
    }


# --- 盲评 ----------------------------------------------------------------

@dataclass(frozen=True)
class BlindItem:
    pair_id: str
    left_arm: str
    right_arm: str
    left_code: str
    right_code: str


def build_blind_items(
    complete_pairs: Sequence[str],
    pairs: Sequence[PairPlan],
    seed: int = 20261201,
    code_length: int = 4,
) -> tuple[list[BlindItem], dict]:
    """把成对照片随机左右并编码；返回 (盲评列表, 受控映射)。

    评审端只看 code，看不到 arm。左右比例受控，避免位置偏倚。
    """
    from string import ascii_uppercase, digits

    alphabet = ascii_uppercase + digits
    rng = random.Random(seed)
    by_id = {p.pair_id: p for p in pairs}
    used: set[str] = set()

    def code() -> str:
        while True:
            candidate = "".join(rng.choice(alphabet) for _ in range(code_length))
            if candidate not in used:
                used.add(candidate)
                return candidate

    items: list[BlindItem] = []
    mapping: dict[str, dict] = {}
    for i, pair_id in enumerate(sorted(complete_pairs)):
        plan = by_id[pair_id]
        guided_left = i % 2 == 0
        left_arm, right_arm = (ARM_GUIDED, ARM_BASELINE) if guided_left else (ARM_BASELINE, ARM_GUIDED)
        left_code, right_code = code(), code()
        items.append(BlindItem(pair_id, left_arm, right_arm, left_code, right_code))
        mapping[pair_id] = {
            "left_arm": left_arm,
            "right_arm": right_arm,
            "left_code": left_code,
            "right_code": right_code,
        }
    rng.shuffle(items)
    return items, mapping


def write_blind_csv(items: Sequence[BlindItem], path: str | Path) -> Path:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", newline="", encoding="utf-8-sig") as fh:
        writer = csv.writer(fh)
        writer.writerow(["pair_id", "left_code", "right_code", "rater_1", "rater_2", "rater_3", "result"])
        for item in items:
            writer.writerow([item.pair_id, item.left_code, item.right_code, "", "", "", ""])
    return path


def majority_outcome(votes: Sequence[str]) -> str:
    """3 位评审：过半定胜负，无过半为平。"""
    if not votes:
        raise PilotError("no votes")
    for vote in votes:
        if vote not in VOTE_VALUES:
            raise PilotError(f"unknown vote {vote!r}")
    counts = {value: votes.count(value) for value in VOTE_VALUES}
    winner, top = max(counts.items(), key=lambda kv: kv[1])
    if top * 2 > len(votes):
        return "TIE" if winner == "TIE" else winner
    return "TIE"


def pair_outcome(item: BlindItem, votes: Sequence[str]) -> str:
    """把评审票折算成引导臂的 WIN/TIE/LOSS。"""
    majority = majority_outcome(votes)
    if majority == "TIE":
        return "TIE"
    chosen_arm = item.left_arm if majority == "LEFT" else item.right_arm
    return "WIN" if chosen_arm == ARM_GUIDED else "LOSS"


# --- 汇总 ----------------------------------------------------------------

@dataclass(frozen=True)
class PilotSummary:
    planned_pairs: int
    complete_pairs: int
    photo_pairs: int
    wins: int
    ties: int
    losses: int
    failures_by_reason: dict

    @property
    def win_rate_of_decided(self) -> float | None:
        decided = self.wins + self.losses
        return None if decided == 0 else self.wins / decided


def summarize(
    pairs: Sequence[PairPlan],
    events: Iterable[CaptureEvent],
    outcomes: dict[str, str],
) -> PilotSummary:
    """outcomes: pair_id -> WIN/TIE/LOSS（仅成对收录）。"""
    events = list(events)
    coverage = pair_coverage(pairs, events)
    failures: dict[str, int] = {}
    for event in events:
        if event.final_status in ("FAILED", "MISSING"):
            key = event.failure_reason or event.final_status
            failures[key] = failures.get(key, 0) + 1
    for pair_id in coverage["not_attempted_pairs"]:
        failures["NOT_ATTEMPTED"] = failures.get("NOT_ATTEMPTED", 0) + 1

    wins = sum(1 for v in outcomes.values() if v == "WIN")
    ties = sum(1 for v in outcomes.values() if v == "TIE")
    losses = sum(1 for v in outcomes.values() if v == "LOSS")
    return PilotSummary(
        planned_pairs=len(pairs),
        complete_pairs=coverage["complete_count"],
        photo_pairs=len(outcomes),
        wins=wins,
        ties=ties,
        losses=losses,
        failures_by_reason=failures,
    )


def to_row(pair: PairPlan, config_hash: str) -> dict:
    row = asdict(pair)
    row.pop("first_arm", None)
    row["arm_order"] = ",".join(pair.arm_order)
    row["config_hash"] = config_hash
    return row


def write_plan_csv(pairs: Sequence[PairPlan], config_hash: str, path: str | Path) -> Path:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", newline="", encoding="utf-8-sig") as fh:
        writer = csv.DictWriter(fh, fieldnames=list(PAIR_FIELDS))
        writer.writeheader()
        for pair in pairs:
            writer.writerow(to_row(pair, config_hash))
    return path
