"""试点设计与聚合测试（pilot.md）。"""

from __future__ import annotations

import csv

import pytest

from experiments.pilot import (
    ARM_BASELINE,
    ARM_GUIDED,
    CaptureEvent,
    PairPlan,
    PilotError,
    build_blind_items,
    build_design,
    hash_config,
    majority_outcome,
    order_balance,
    pair_coverage,
    pair_outcome,
    summarize,
    write_blind_csv,
    write_plan_csv,
)

RUN = "run-2026-12-23"
PEOPLE = ["U01", "U02", "U03", "U04", "U05", "U06"]
SCENES = ["S_room_5f", "S_room_3f"]


# --- 设计 --------------------------------------------------------------

def test_design_has_twelve_pairs():
    pairs = build_design(PEOPLE, SCENES, RUN)
    assert len(pairs) == 12
    assert len({p.pair_id for p in pairs}) == 12


def test_design_covers_every_person_scene_once():
    pairs = build_design(PEOPLE, SCENES, RUN)
    combos = {(p.person_id, p.scene_id) for p in pairs}
    assert len(combos) == 12


def test_order_is_balanced():
    pairs = build_design(PEOPLE, SCENES, RUN, seed=7)
    balance = order_balance(pairs)
    assert balance["balanced"] is True
    assert balance["total"] == 12


def test_arm_order_alternates_within_a_pair():
    for pair in build_design(PEOPLE, SCENES, RUN):
        order = pair.arm_order
        assert set(order) == {ARM_BASELINE, ARM_GUIDED}
        assert order[0] == pair.first_arm


def test_design_is_reproducible_with_seed():
    a = build_design(PEOPLE, SCENES, RUN, seed=42)
    b = build_design(PEOPLE, SCENES, RUN, seed=42)
    assert [(p.person_id, p.scene_id, p.first_arm) for p in a] == [
        (p.person_id, p.scene_id, p.first_arm) for p in b
    ]


def test_different_seed_changes_order():
    a = build_design(PEOPLE, SCENES, RUN, seed=1)
    b = build_design(PEOPLE, SCENES, RUN, seed=2)
    assert [(p.person_id, p.scene_id) for p in a] != [(p.person_id, p.scene_id) for p in b]


def test_design_rejects_bad_input():
    with pytest.raises(PilotError):
        build_design(["only-one"], SCENES, RUN)
    with pytest.raises(PilotError):
        build_design(PEOPLE, [], RUN)


def test_pair_rejects_unknown_arm():
    with pytest.raises(PilotError):
        PairPlan(RUN, "p1", "U01", "S1", first_arm="NOPE")


def test_plan_csv_roundtrip(tmp_path):
    pairs = build_design(PEOPLE, SCENES, RUN)
    path = write_plan_csv(pairs, hash_config({"seed": 1}), tmp_path / "plan.csv")
    rows = list(csv.DictReader(path.open(encoding="utf-8-sig")))
    assert len(rows) == 12
    assert rows[0]["config_hash"]
    assert rows[0]["arm_order"].count(",") == 1


def test_config_hash_is_stable_and_order_independent():
    assert hash_config({"a": 1, "b": 2}) == hash_config({"b": 2, "a": 1})
    assert hash_config({"a": 1}) != hash_config({"a": 2})


# --- 事件与覆盖 ---------------------------------------------------------

def event(pair_id, arm, status="CAPTURED", artifact="art-1", reason=None, person="U01", scene="S_room_5f"):
    return CaptureEvent(
        run_id=RUN, pair_id=pair_id, person_id=person, scene_id=scene, arm=arm,
        device="XT2175-2", apk_commit="abc123", config_hash="cfg123",
        artifact_id=artifact if status == "CAPTURED" else None,
        final_status=status, failure_reason=reason,
    )


def test_event_requires_artifact_when_captured():
    with pytest.raises(PilotError):
        CaptureEvent(RUN, "p1", "U01", "S1", ARM_GUIDED, "d", "c", "h", final_status="CAPTURED")


def test_event_requires_reason_when_failed():
    with pytest.raises(PilotError):
        CaptureEvent(RUN, "p1", "U01", "S1", ARM_GUIDED, "d", "c", "h", final_status="FAILED")


def test_coverage_needs_both_arms():
    pairs = build_design(PEOPLE, SCENES, RUN)
    first = pairs[0]
    events = [event(first.pair_id, ARM_BASELINE), event(first.pair_id, ARM_GUIDED)]
    coverage = pair_coverage(pairs, events)
    assert coverage["complete_count"] == 1
    assert first.pair_id in coverage["complete_pairs"]


def test_partial_pair_is_not_complete():
    pairs = build_design(PEOPLE, SCENES, RUN)
    first = pairs[0]
    coverage = pair_coverage(pairs, [event(first.pair_id, ARM_BASELINE)])
    assert coverage["complete_count"] == 0
    assert first.pair_id in coverage["partial_pairs"]


def test_missing_pairs_are_listed():
    pairs = build_design(PEOPLE, SCENES, RUN)
    coverage = pair_coverage(pairs, [])
    assert coverage["complete_count"] == 0
    assert len(coverage["not_attempted_pairs"]) == 12


# --- 盲评 --------------------------------------------------------------

def test_blind_items_hide_arms():
    pairs = build_design(PEOPLE, SCENES, RUN)
    ids = [p.pair_id for p in pairs]
    items, mapping = build_blind_items(ids, pairs, seed=3)
    blob = " ".join(f"{i.left_code}{i.right_code}{i.pair_id}" for i in items)
    assert ARM_GUIDED not in blob and ARM_BASELINE not in blob
    assert len(mapping) == 12


def test_blind_left_right_balanced():
    pairs = build_design(PEOPLE, SCENES, RUN)
    items, _ = build_blind_items([p.pair_id for p in pairs], pairs, seed=5)
    guided_left = sum(1 for i in items if i.left_arm == ARM_GUIDED)
    assert guided_left == 6


def test_blind_codes_unique():
    pairs = build_design(PEOPLE, SCENES, RUN)
    items, _ = build_blind_items([p.pair_id for p in pairs], pairs, seed=9)
    codes = [c for i in items for c in (i.left_code, i.right_code)]
    assert len(set(codes)) == len(codes)


def test_blind_csv_has_no_arm_column(tmp_path):
    pairs = build_design(PEOPLE, SCENES, RUN)
    items, _ = build_blind_items([p.pair_id for p in pairs], pairs)
    path = write_blind_csv(items, tmp_path / "blind.csv")
    header = next(csv.reader(path.open(encoding="utf-8-sig")))
    assert "arm" not in header
    assert header[:3] == ["pair_id", "left_code", "right_code"]


# --- 投票聚合 -----------------------------------------------------------

@pytest.mark.parametrize(
    "votes,expected",
    [
        (["LEFT", "LEFT", "RIGHT"], "LEFT"),
        (["RIGHT", "RIGHT", "LEFT"], "RIGHT"),
        (["LEFT", "RIGHT", "TIE"], "TIE"),
        (["LEFT", "LEFT", "TIE"], "LEFT"),
        (["TIE", "TIE", "LEFT"], "TIE"),
    ],
)
def test_majority_rule(votes, expected):
    assert majority_outcome(votes) == expected


def test_majority_rejects_unknown_vote():
    with pytest.raises(PilotError):
        majority_outcome(["LEFT", "UP", "TIE"])


def test_pair_outcome_maps_to_guided_arm():
    item_left_guided = type("I", (), {"left_arm": ARM_GUIDED, "right_arm": ARM_BASELINE})()
    assert pair_outcome(item_left_guided, ["LEFT", "LEFT", "TIE"]) == "WIN"
    assert pair_outcome(item_left_guided, ["RIGHT", "RIGHT", "LEFT"]) == "LOSS"
    assert pair_outcome(item_left_guided, ["LEFT", "RIGHT", "TIE"]) == "TIE"


def test_three_way_split_is_a_tie():
    item = type("I", (), {"left_arm": ARM_GUIDED, "right_arm": ARM_BASELINE})()
    assert pair_outcome(item, ["LEFT", "RIGHT", "TIE"]) == "TIE"


# --- 汇总 --------------------------------------------------------------

def test_summary_reports_all_attempts_and_failures():
    pairs = build_design(PEOPLE, SCENES, RUN)
    first, second = pairs[0], pairs[1]
    events = [
        event(first.pair_id, ARM_BASELINE),
        event(first.pair_id, ARM_GUIDED),
        event(second.pair_id, ARM_BASELINE, status="FAILED", reason="SHUTTER_UNKNOWN"),
    ]
    summary = summarize(pairs, events, {first.pair_id: "WIN"})
    assert summary.planned_pairs == 12
    assert summary.complete_pairs == 1
    assert summary.photo_pairs == 1
    assert summary.wins == 1
    assert summary.failures_by_reason["SHUTTER_UNKNOWN"] == 1
    assert summary.failures_by_reason["NOT_ATTEMPTED"] == 10


def test_win_rate_excludes_ties():
    pairs = build_design(PEOPLE, SCENES, RUN)
    ids = [p.pair_id for p in pairs[:3]]
    summary = summarize(pairs, [], {ids[0]: "WIN", ids[1]: "LOSS", ids[2]: "TIE"})
    assert summary.win_rate_of_decided == pytest.approx(0.5)
