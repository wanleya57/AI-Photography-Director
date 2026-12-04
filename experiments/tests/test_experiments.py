"""实验件测试：run 记录口径 + 盲评随机化。"""

from __future__ import annotations

import csv
import re

import pytest
from pydantic import ValidationError

from experiments.randomize import (
    PAIR_COLUMNS,
    build_pairs,
    left_counts,
    make_codes,
    write_pairs,
)
from experiments.run_record import RunRecord, is_valid, load_run, save_run, template

METHODS = ["R0", "R1", "R2", "R3"]
COMPARISONS = [("R3", "R0"), ("R3", "R1")]
SUBJECTS = [("S01", "U01"), ("S01", "U02"), ("S02", "U01"), ("S02", "U02")]


# --- run 记录 -------------------------------------------------------------

def test_default_record_is_not_run():
    rec = template("C01-model-pose")
    assert rec.status == "NOT_RUN"
    assert rec.decision == "PENDING"
    assert rec.results is None


def test_not_run_cannot_carry_results():
    with pytest.raises(ValidationError):
        RunRecord(run_id="x", status="NOT_RUN", results={"auc": 0.9})


def test_done_requires_decision():
    with pytest.raises(ValidationError):
        RunRecord(run_id="x", status="DONE", results={"note": "ok"})
    ok = RunRecord(run_id="x", status="DONE", results={"note": "ok"}, decision="INCONCLUSIVE")
    assert ok.decision == "INCONCLUSIVE"


def test_protocol_version_locked_to_2():
    assert is_valid({"run_id": "x", "protocol_version": 3}) is False
    assert is_valid({"run_id": "x"}) is True


def test_unknown_field_rejected():
    assert is_valid({"run_id": "x", "fake_field": 1}) is False


def test_failure_cases_accept_strings_and_structured_records():
    as_text = RunRecord(run_id="x", failure_cases=["固定机位重复拍到 0 点"])
    assert as_text.failure_cases == ["固定机位重复拍到 0 点"]

    structured = RunRecord(
        run_id="x",
        failure_cases=[
            {
                "case": "仅腿部入画",
                "observed": "0/33 点",
                "cause": "缺少头部/肩部上下文",
                "disposition": "记录为已知限制",
            }
        ],
    )
    assert structured.failure_cases[0]["case"] == "仅腿部入画"


def test_roundtrip_yaml(tmp_path):
    rec = RunRecord(
        run_id="C06-blind-calib-001",
        hypothesis="校准后的局部排序在留出场景优于简单属性基线",
        owner="C",
        commit="deadbeef",
        seed=20261128,
        protocol_version=2,
    )
    path = save_run(rec, tmp_path / "runs" / "C06" / "run.yaml")
    again = load_run(path)
    assert again.run_id == rec.run_id
    assert again.seed == 20261128
    assert again.status == "NOT_RUN"


# --- 盲评随机化 -----------------------------------------------------------

def test_codes_are_short_and_unique():
    import random

    rng = random.Random(1)
    codes = make_codes(METHODS, rng)
    assert len(set(codes.values())) == len(METHODS)
    assert all(len(c) == 3 for c in codes.values())
    for method in METHODS:
        assert method not in codes[method]


def test_pairs_never_leak_method_names():
    pairs, mapping = build_pairs(SUBJECTS, COMPARISONS, METHODS, seed=7)
    blob = " ".join(str(v) for row in pairs for v in row.values())
    for method in METHODS:
        assert not re.search(rf"\b{method}\b", blob), f"{method} 泄漏进评审表"
    assert set(mapping["codes_to_methods"]) == {c for c in mapping["methods_to_codes"].values()}


def test_same_seed_is_reproducible():
    a, ma = build_pairs(SUBJECTS, COMPARISONS, METHODS, seed=42)
    b, mb = build_pairs(SUBJECTS, COMPARISONS, METHODS, seed=42)
    assert a == b
    assert ma == mb


def test_different_seed_changes_assignment():
    a, _ = build_pairs(SUBJECTS, COMPARISONS, METHODS, seed=1)
    b, _ = build_pairs(SUBJECTS, COMPARISONS, METHODS, seed=2)
    assert [r["left_code"] for r in a] != [r["left_code"] for r in b]


def test_left_right_balanced_per_comparison():
    pairs, mapping = build_pairs(SUBJECTS, COMPARISONS, METHODS, seed=11, reps=2)
    codes = mapping["methods_to_codes"]
    counts = left_counts(pairs)
    # R3 参与两组对比，每组 8 次（4 subject × 2 reps），左右各半 → 8 次在左
    assert counts[codes["R3"]] == 8
    for method in ("R0", "R1"):
        assert counts[codes[method]] == 4


def test_pair_ids_unique_and_csv_shape(tmp_path):
    pairs, _ = build_pairs(SUBJECTS, COMPARISONS, METHODS, seed=3)
    ids = [p["pair_id"] for p in pairs]
    assert len(set(ids)) == len(ids)
    path = write_pairs(pairs, tmp_path / "blind" / "pairs.csv")
    with path.open(encoding="utf-8") as fh:
        rows = list(csv.DictReader(fh))
    assert list(rows[0].keys()) == PAIR_COLUMNS
    assert len(rows) == len(pairs)
    assert rows[0]["winner"] == "" and rows[0]["tie"] == ""


def test_unrated_rows_are_empty_not_zero():
    pairs, _ = build_pairs(SUBJECTS, COMPARISONS, METHODS, seed=5)
    for row in pairs:
        assert row["winner"] == ""
        assert row["tie"] == ""
        assert row["rated_at"] == ""


def test_go_requires_positive_sample_count_results_and_log():
    assert not is_valid({"run_id": "empty", "status": "DONE", "decision": "GO"})
    assert is_valid({"run_id": "gate", "status": "DONE", "decision": "GO", "sample_count": 1,
                     "results": {"frames": 1}, "raw_log_ref": "gate.csv"})
