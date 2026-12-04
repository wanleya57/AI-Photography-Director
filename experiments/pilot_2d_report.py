"""2027-01-15 MVP pilot report & blind-vote aggregator (docs/development/mvp-2027-01-15/pilot.md).

Strictly enforces pilot.md methodology:
- Separates HUMAN_OPERATOR vs ON_DEVICE evidence modes (never mixes them).
- Preserves raw anonymized blind votes ("GUIDED", "BASELINE", "TIE") and aggregates
  per pair by majority rule (e.g., >= 2 of 3 judges -> winner, else TIE).
- Enforces frozen required_judges_per_pair when specified so under-voted pairs are
  routed to pending_review_pairs rather than prematurely counted as wins/losses.
- Keeps incomplete/failed pairs separate from photo blind-rating pairs and reports
  BOTH total attempted pairs and complete rated pairs.
- Parses GuidanceTrialRecorder CSV exports for 12/08 lateral-walk verification.
"""

import csv
from dataclasses import dataclass
import io
from typing import Sequence


@dataclass(frozen=True)
class BlindPairRecord:
    pair_id: str
    person_id: str
    scene_id: str
    evidence_mode: str  # "HUMAN_OPERATOR" or "ON_DEVICE"
    guided_artifact_valid: bool
    baseline_artifact_valid: bool
    # Each vote in ("GUIDED", "BASELINE", "TIE") after unblinding left/right
    votes: tuple[str, ...] = ()
    failure_reason: str | None = None
    judge_ids: tuple[str, ...] = ()

    def __post_init__(self):
        if self.evidence_mode not in ("HUMAN_OPERATOR", "ON_DEVICE"):
            raise ValueError(f"Unsupported evidence_mode: {self.evidence_mode}")
        for v in self.votes:
            if v not in ("GUIDED", "BASELINE", "TIE"):
                raise ValueError(f"Unsupported blind vote: {v}")
        if self.judge_ids:
            if len(self.judge_ids) != len(self.votes):
                raise ValueError("judge_ids length must match votes length when provided")
            if len(set(self.judge_ids)) != len(self.judge_ids):
                raise ValueError("Duplicate judge_id within the same pair")


def aggregate_pair_votes(
    votes: Sequence[str],
    *,
    required_judges_per_pair: int | None = 3,
) -> str:
    """Majority vote rule from pilot.md: strict majority (> n/2) wins, else TIE."""
    if not votes:
        return "UNRATED"
    if required_judges_per_pair is not None:
        if required_judges_per_pair < 1:
            raise ValueError("required_judges_per_pair must be >= 1")
        if len(votes) > required_judges_per_pair:
            raise ValueError("More votes than the frozen panel size")
        if len(votes) < required_judges_per_pair:
            return "PENDING_REVIEW"
    n = len(votes)
    g = sum(1 for v in votes if v == "GUIDED")
    b = sum(1 for v in votes if v == "BASELINE")
    if g > n / 2.0:
        return "WIN_GUIDED"
    if b > n / 2.0:
        return "LOSS_GUIDED"
    return "TIE"


def summarize_pilot_pairs(
    records: Sequence[BlindPairRecord],
    *,
    evidence_mode: str = "ON_DEVICE",
    expected_pair_ids: Sequence[str] | None = None,
    required_judges_per_pair: int | None = 3,
) -> dict:
    """Summarize pilot win/tie/loss, coverage, pending reviews, failures, and missing pairs."""
    if evidence_mode not in ("HUMAN_OPERATOR", "ON_DEVICE"):
        raise ValueError(f"Unsupported evidence_mode: {evidence_mode}")
    if required_judges_per_pair is not None and required_judges_per_pair < 1:
        raise ValueError("required_judges_per_pair must be >= 1")

    filtered = [r for r in records if r.evidence_mode == evidence_mode]
    seen_ids: set[str] = set()
    for r in filtered:
        if r.pair_id in seen_ids:
            raise ValueError(f"Duplicate pair_id '{r.pair_id}' in mode '{evidence_mode}'")
        seen_ids.add(r.pair_id)

    planned = None if expected_pair_ids is None else set(expected_pair_ids)
    if planned is not None and len(planned) != len(expected_pair_ids):
        raise ValueError("Duplicate pre-registered pair ID")
    missing_pair_ids = sorted(planned - seen_ids) if planned is not None else []
    extra_ids = sorted(seen_ids - planned) if planned is not None else []
    if planned is not None:
        filtered = [record for record in filtered if record.pair_id in planned]

    wins = ties = losses = unrated_complete = pending_review = incomplete = 0
    participants: set[str] = set()
    failures: list[dict] = []

    for r in filtered:
        participants.add(r.person_id)
        if not (r.guided_artifact_valid and r.baseline_artifact_valid):
            incomplete += 1
            failures.append(
                {
                    "pair_id": r.pair_id,
                    "person_id": r.person_id,
                    "scene_id": r.scene_id,
                    "guided_valid": r.guided_artifact_valid,
                    "baseline_valid": r.baseline_artifact_valid,
                    "reason": r.failure_reason or "artifact_missing",
                }
            )
            continue
        verdict = aggregate_pair_votes(
            r.votes,
            required_judges_per_pair=required_judges_per_pair,
        )
        if verdict == "WIN_GUIDED":
            wins += 1
        elif verdict == "LOSS_GUIDED":
            losses += 1
        elif verdict == "TIE":
            ties += 1
        elif verdict == "PENDING_REVIEW":
            pending_review += 1
        else:
            unrated_complete += 1

    total_attempted = len(filtered)
    complete_pairs = total_attempted - incomplete
    rated_pairs = wins + ties + losses
    return {
        "evidence_mode": evidence_mode,
        "unique_participants": len(participants),
        "total_attempted_pairs": total_attempted,
        "complete_pairs": complete_pairs,
        "incomplete_pairs": incomplete,
        "rated_pairs": rated_pairs,
        "pending_review_pairs": pending_review,
        "unrated_complete_pairs": unrated_complete,
        "wins_guided": wins,
        "ties": ties,
        "losses_guided": losses,
        "completion_rate": (complete_pairs / total_attempted) if total_attempted > 0 else None,
        "missing_expected_pair_ids": missing_pair_ids,
        "unexpected_pair_ids": extra_ids,
        "planned_pairs": len(planned) if planned is not None else None,
        "planned_completion_rate": complete_pairs / len(planned) if planned else None,
        "failures": failures,
    }


def summarize_trial_csv(csv_text: str, *, utterance_starts_csv: str | None = None) -> dict:
    """Parse GuidanceTrialRecorder CSV export for 12/08 gate verification."""
    reader = csv.DictReader(io.StringIO(csv_text))
    rows = list(reader)
    actual_starts = orphan_starts = duplicate_starts = None
    if utterance_starts_csv is not None:
        starts = csv.DictReader(io.StringIO(utterance_starts_csv))
        keys = ("round_id", "frame_id", "utterance_id")
        if not {*keys, "started_at_ns"}.issubset(starts.fieldnames or []):
            raise ValueError("Invalid utterance-start CSV")
        if {*keys, "now_ns"}.issubset(reader.fieldnames or []):
            requested = {
                tuple(row[k] for k in keys): int(row["now_ns"])
                for row in rows if row["should_speak"].lower() == "true" and all(row[k] for k in keys)
            }
            seen = set()
            orphan_starts = duplicate_starts = 0
            for event in starts:
                key = tuple(event[k] for k in keys)
                if key not in requested or int(event["started_at_ns"]) < requested[key]:
                    orphan_starts += 1
                elif key in seen:
                    duplicate_starts += 1
                else:
                    seen.add(key)
            actual_starts = len(seen)
    if not rows:
        return {
            "total_frames": 0,
            "spoken_cues": 0,
            "actually_started_cues": actual_starts,
            "unmatched_starts": orphan_starts,
            "duplicate_starts": duplicate_starts,
            "direction_reversals": 0,
            "time_to_first_ready_ms": None,
            "ready_frames": 0,
            "missing_or_invalid_frames": 0,
        }
    t0 = int(rows[0]["timestamp_ns"])
    first_ready_ms = None
    spoken = reversals = ready_count = missing_count = 0
    last_dir = None
    for row in rows:
        ts = int(row["timestamp_ns"])
        cue = row["cue"]
        readiness = row["readiness"]
        if row["should_speak"].lower() == "true":
            spoken += 1
        if readiness == "READY":
            ready_count += 1
            if first_ready_ms is None:
                first_ready_ms = (ts - t0) / 1e6
        if readiness == "UNKNOWN":
            missing_count += 1
        if cue in ("MOVE_LEFT_A_BIT", "MOVE_RIGHT_A_BIT"):
            if last_dir is not None and last_dir != cue:
                reversals += 1
            last_dir = cue
    return {
        "total_frames": len(rows),
        "spoken_cues": spoken,
        "actually_started_cues": actual_starts,
        "unmatched_starts": orphan_starts,
        "duplicate_starts": duplicate_starts,
        "direction_reversals": reversals,
        "time_to_first_ready_ms": first_ready_ms,
        "ready_frames": ready_count,
        "missing_or_invalid_frames": missing_count,
    }
