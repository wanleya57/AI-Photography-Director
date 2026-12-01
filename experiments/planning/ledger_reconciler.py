"""B17 / F09-R06 / F09-R07: Strategy execution archiver and independent ledger reconciler.

Fixes F09-R06 & F09-R07:
- Supports optional `expected_step_keys` so mutually omitted steps in both B and D
  ledgers fail completeness with `MISSING_EXPECTED_STEP`.
- Supports optional `initial_budget_5d` and overspend-aware balance continuity
  checking (`max(0, prev_rem - cost)` + explicit `overspend_deficit` tracking).
"""

from dataclasses import asdict, dataclass
import json
import math
from numbers import Integral
from pathlib import Path
from typing import Sequence


def _budget_vector(value: Sequence[int]) -> tuple[int, int, int, int, int]:
    if len(value) != 5 or any(isinstance(x, bool) or not isinstance(x, Integral) or x < 0 for x in value):
        raise ValueError("Expected five nonnegative integer resource amounts")
    return tuple(int(x) for x in value)


@dataclass(frozen=True)
class ExecutionLogRow:
    round_id: str
    step_id: str
    policy: str
    action_kind: str
    candidate_id: str | None
    decision_value: float | None
    cost_5d: tuple[int, int, int, int, int]
    remaining_budget_5d: tuple[int, int, int, int, int]
    succeeded: bool
    actual_position_m: tuple[float, float, float] | None = None
    failure_reason: str | None = None
    formal_capture_committed: bool | None = None
    overspend_deficit_5d: tuple[int, int, int, int, int] = (0, 0, 0, 0, 0)

    def __post_init__(self):
        for field in ("cost_5d", "remaining_budget_5d", "overspend_deficit_5d"):
            object.__setattr__(self, field, _budget_vector(getattr(self, field)))
        if type(self.succeeded) is not bool or (
            self.formal_capture_committed is not None and type(self.formal_capture_committed) is not bool
        ):
            raise ValueError("Ledger outcomes must be explicit booleans")
        if self.formal_capture_committed and (self.action_kind != "CAPTURE" or not self.succeeded):
            raise ValueError("Capture commit requires a successful capture")
        if self.decision_value is not None and not math.isfinite(self.decision_value):
            raise ValueError("Decision value must be finite")
        if self.actual_position_m is not None and (
            len(self.actual_position_m) != 3 or not all(map(math.isfinite, self.actual_position_m))
        ):
            raise ValueError("Expected a finite 3D position")


@dataclass(frozen=True)
class ExternalLedgerRow:
    round_id: str
    step_id: str
    action_kind: str
    settled_cost_5d: tuple[int, int, int, int, int]
    formal_capture_committed: bool

    def __post_init__(self):
        object.__setattr__(self, "settled_cost_5d", _budget_vector(self.settled_cost_5d))
        if type(self.formal_capture_committed) is not bool or (
            self.formal_capture_committed and self.action_kind != "CAPTURE"
        ):
            raise ValueError("Invalid formal capture status")


@dataclass(frozen=True)
class ReconciliationIssue:
    round_id: str
    step_id: str | None
    code: str
    detail: str


@dataclass(frozen=True)
class ReconciliationReport:
    matched_steps: int
    total_local_steps: int
    total_external_steps: int
    consistency_passed: bool
    completeness_passed: bool
    issues: tuple[ReconciliationIssue, ...]

    @property
    def passed(self) -> bool:
        return self.consistency_passed and self.completeness_passed and len(self.issues) == 0


class ExecutionArchiver:
    def __init__(self, output_path: Path):
        self.output_path = Path(output_path)

    def append(self, row: ExecutionLogRow) -> None:
        self.output_path.parent.mkdir(parents=True, exist_ok=True)
        with self.output_path.open("a", encoding="utf-8") as f:
            f.write(json.dumps(asdict(row), ensure_ascii=False, allow_nan=False) + "\n")

    def read_all(self) -> list[ExecutionLogRow]:
        if not self.output_path.exists():
            return []
        rows: list[ExecutionLogRow] = []
        for line in self.output_path.read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            d = json.loads(line)
            rows.append(
                ExecutionLogRow(
                    round_id=d["round_id"],
                    step_id=d["step_id"],
                    policy=d["policy"],
                    action_kind=d["action_kind"],
                    candidate_id=d.get("candidate_id"),
                    decision_value=d.get("decision_value"),
                    cost_5d=d["cost_5d"],
                    remaining_budget_5d=d["remaining_budget_5d"],
                    succeeded=d["succeeded"],
                    actual_position_m=(
                        tuple(float(x) for x in d["actual_position_m"])
                        if d.get("actual_position_m") is not None
                        else None
                    ),
                    failure_reason=d.get("failure_reason"),
                    formal_capture_committed=d.get("formal_capture_committed"),
                    overspend_deficit_5d=d.get("overspend_deficit_5d", (0, 0, 0, 0, 0)),
                )
            )
        return rows


def reconcile_with_external_ledger(
    local_rows: Sequence[ExecutionLogRow],
    external_rows: Sequence[ExternalLedgerRow],
    *,
    expected_step_keys: Sequence[tuple[str, str]] | None = None,
    initial_budget_5d: tuple[int, int, int, int, int] | None = None,
) -> ReconciliationReport:
    """Compare B's execution log against D's ledger with completeness, expected steps, and deficit continuity."""
    issues: list[ReconciliationIssue] = []

    if len(local_rows) == 0 and len(external_rows) == 0:
        issues.append(ReconciliationIssue("", None, "EMPTY_LEDGER", "Both local and external ledgers are empty"))
        return ReconciliationReport(0, 0, 0, True, False, tuple(issues))

    local_by_key: dict[tuple[str, str], ExecutionLogRow] = {}
    ext_by_key: dict[tuple[str, str], ExternalLedgerRow] = {}
    captures_per_round: dict[str, int] = {}
    if initial_budget_5d is not None:
        initial_budget_5d = _budget_vector(initial_budget_5d)
    round_initial: dict[str, tuple[int, ...]] = {}
    cum_spent_per_round: dict[str, list[int]] = {}

    for row in local_rows:
        key = (row.round_id, row.step_id)
        if key in local_by_key:
            issues.append(ReconciliationIssue(row.round_id, row.step_id, "DUPLICATE_LOCAL_STEP", "Duplicate local step"))
        local_by_key[key] = row

        spent_acc = cum_spent_per_round.setdefault(row.round_id, [0, 0, 0, 0, 0])
        for i in range(5):
            spent_acc[i] += row.cost_5d[i]

        if row.round_id not in round_initial:
            round_initial[row.round_id] = initial_budget_5d if initial_budget_5d is not None else tuple(
                rem + spent - deficit
                for rem, spent, deficit in zip(row.remaining_budget_5d, spent_acc, row.overspend_deficit_5d)
            )
        initial = round_initial[row.round_id]
        exp_rem = tuple(max(0, budget - spent) for budget, spent in zip(initial, spent_acc))
        exp_def = tuple(max(0, spent - budget) for budget, spent in zip(initial, spent_acc))
        if any(x < 0 for x in initial) or row.remaining_budget_5d != exp_rem or row.overspend_deficit_5d != exp_def:
            issues.append(ReconciliationIssue(
                row.round_id, row.step_id, "BALANCE_CONTINUITY_ERROR",
                f"expected rem={exp_rem} def={exp_def}, got rem={row.remaining_budget_5d} def={row.overspend_deficit_5d}",
            ))

        committed = row.formal_capture_committed if row.formal_capture_committed is not None else (
            row.action_kind == "CAPTURE" and row.succeeded
        )
        if committed:
            captures_per_round[row.round_id] = captures_per_round.get(row.round_id, 0) + 1

    for rid, count in captures_per_round.items():
        if count > 1:
            issues.append(ReconciliationIssue(rid, None, "MULTIPLE_FORMAL_CAPTURES", f"Found {count} committed captures"))

    for row in external_rows:
        key = (row.round_id, row.step_id)
        if key in ext_by_key:
            issues.append(ReconciliationIssue(row.round_id, row.step_id, "DUPLICATE_EXTERNAL_STEP", "Duplicate external step"))
        ext_by_key[key] = row

    all_keys = set(local_by_key.keys()) | set(ext_by_key.keys())
    if expected_step_keys is not None:
        for exp_key in expected_step_keys:
            if exp_key not in all_keys:
                issues.append(
                    ReconciliationIssue(exp_key[0], exp_key[1], "MISSING_EXPECTED_STEP", "Absent from both B and D ledgers")
                )

    matched = 0
    for key in sorted(all_keys):
        rid, sid = key
        loc = local_by_key.get(key)
        ext = ext_by_key.get(key)
        if loc is None:
            issues.append(ReconciliationIssue(rid, sid, "MISSING_IN_LOCAL_LOG", "Present in D ledger only"))
            continue
        if ext is None:
            issues.append(ReconciliationIssue(rid, sid, "MISSING_IN_EXTERNAL_LEDGER", "Present in B log only"))
            continue
        if loc.action_kind != ext.action_kind:
            issues.append(
                ReconciliationIssue(rid, sid, "ACTION_KIND_MISMATCH", f"B={loc.action_kind} vs D={ext.action_kind}")
            )
            continue
        if loc.cost_5d != ext.settled_cost_5d:
            issues.append(
                ReconciliationIssue(rid, sid, "COST_5D_MISMATCH", f"B={loc.cost_5d} vs D={ext.settled_cost_5d}")
            )
            continue
        loc_committed = loc.formal_capture_committed if loc.formal_capture_committed is not None else (
            loc.action_kind == "CAPTURE" and loc.succeeded
        )
        if loc_committed != ext.formal_capture_committed:
            issues.append(
                ReconciliationIssue(rid, sid, "CAPTURE_COMMIT_MISMATCH", "Formal capture commit flag mismatch")
            )
            continue
        matched += 1

    expected_ok = expected_step_keys is None or all(k in local_by_key and k in ext_by_key for k in expected_step_keys)
    completeness_ok = (
        len(local_rows) > 0 and len(external_rows) > 0 and matched == len(local_rows) == len(external_rows) and expected_ok
    )
    consistency_ok = len(issues) == 0
    return ReconciliationReport(
        matched_steps=matched,
        total_local_steps=len(local_rows),
        total_external_steps=len(external_rows),
        consistency_passed=consistency_ok,
        completeness_passed=completeness_ok,
        issues=tuple(issues),
    )
