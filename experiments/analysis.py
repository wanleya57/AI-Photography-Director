"""B18 / F09: Controlled experiment statistics, cluster-level inference, and true Pareto frontier.

Fixes V4 consolidated review findings:
- F09-R01: Formal preregistered suite enforces weighting='cluster_equal' so mean,
  cluster bootstrap CI, and cluster Wilcoxon share the exact same estimand.
- F09-R02: pareto_frontier() sorts by (mean_cost ASC, -mean_overall_utility ASC)
  so same-cost lower-utility policies are strictly dominated and excluded.
- F09-R03: compare_paired_policies() accepts optional expected_pair_ids and reports
  missing_pair_ids explicitly.
- F09-R04: summarize_policies() computes mean_conditional_quality ONLY over covered,
  non-failed trials with valid quality_score.
"""

from dataclasses import dataclass
import math
from typing import Sequence

import numpy as np
from scipy import stats


@dataclass(frozen=True)
class TrialOutcome:
    pair_id: str
    cluster_id: str
    policy: str
    quality_score: float | None
    total_cost: float
    covered: bool
    failed: bool


@dataclass(frozen=True)
class PairedComparisonResult:
    policy_a: str
    policy_b: str
    n_pairs: int
    n_clusters: int
    wins_a: int
    ties: int
    losses_a: int
    mean_diff_a_minus_b: float
    ci_low: float
    ci_high: float
    raw_p_value: float
    adjusted_p_value: float | None = None
    conclusion: str = ""
    estimand: str = "cluster_equal"
    missing_pair_ids: tuple[str, ...] = ()


@dataclass(frozen=True)
class PolicySummary:
    policy: str
    n_trials: int
    mean_conditional_quality: float | None
    mean_overall_utility: float
    mean_cost: float
    coverage_rate: float
    failure_rate: float


def cluster_bootstrap_ci(
    diffs: np.ndarray,
    cluster_ids: Sequence[str],
    *,
    weighting: str = "cluster_equal",
    n_boot: int = 2000,
    alpha: float = 0.05,
    seed: int = 2026,
) -> tuple[float, float]:
    if weighting not in ("cluster_equal", "observation_equal"):
        raise ValueError(f"Unsupported weighting: {weighting}")
    diffs = np.asarray(diffs, dtype=np.float64)
    if diffs.ndim != 1:
        raise ValueError("diffs must be a 1D array")
    if len(diffs) != len(cluster_ids):
        raise ValueError(f"Length mismatch: len(diffs)={len(diffs)} != len(cluster_ids)={len(cluster_ids)}")
    if not np.all(np.isfinite(diffs)):
        raise ValueError("diffs must contain only finite values")
    if not (math.isfinite(alpha) and 0.0 < alpha < 1.0):
        raise ValueError("alpha must be in (0, 1)")
    if len(diffs) == 0:
        return (math.nan, math.nan)

    clusters: dict[str, list[float]] = {}
    for d, cid in zip(diffs, cluster_ids):
        clusters.setdefault(str(cid), []).append(float(d))
    keys = sorted(clusters.keys())
    if len(keys) < 2:
        return (math.nan, math.nan)

    rng = np.random.default_rng(seed)
    boot_means = np.empty(n_boot, dtype=np.float64)
    k = len(keys)
    if weighting == "cluster_equal":
        c_means = np.array([float(np.mean(clusters[key])) for key in keys], dtype=np.float64)
        for b in range(n_boot):
            sampled = rng.integers(0, k, size=k)
            boot_means[b] = float(np.mean(c_means[sampled]))
    else:
        for b in range(n_boot):
            sampled = rng.integers(0, k, size=k)
            vals = []
            for idx in sampled:
                vals.extend(clusters[keys[idx]])
            boot_means[b] = float(np.mean(vals))

    lo = float(np.quantile(boot_means, alpha / 2.0))
    hi = float(np.quantile(boot_means, 1.0 - alpha / 2.0))
    return (lo, hi)


def holm_bonferroni(p_values: Sequence[float]) -> list[float]:
    m = len(p_values)
    if m == 0:
        return []
    validated: list[float] = []
    for p in p_values:
        pf = float(p)
        if not math.isfinite(pf) or pf < 0.0 or pf > 1.0:
            raise ValueError(f"Invalid p-value: {p}")
        validated.append(pf)

    indexed = sorted(enumerate(validated), key=lambda kv: kv[1])
    adjusted = [0.0] * m
    running_max = 0.0
    for rank, (orig_idx, p) in enumerate(indexed):
        adj = min(1.0, p * (m - rank))
        running_max = max(running_max, adj)
        adjusted[orig_idx] = running_max
    return adjusted


def _validate_outcome_quality(o: TrialOutcome) -> None:
    if o.quality_score is not None and not math.isfinite(o.quality_score):
        raise ValueError(f"Non-finite quality_score in pair {o.pair_id}, policy {o.policy}")
    if not math.isfinite(o.total_cost) or o.total_cost < 0:
        raise ValueError(f"Invalid total_cost in pair {o.pair_id}, policy {o.policy}")


def summarize_policies(
    outcomes: Sequence[TrialOutcome],
    *,
    failure_utility: float = 0.0,
) -> dict[str, PolicySummary]:
    by_policy: dict[str, list[TrialOutcome]] = {}
    for o in outcomes:
        _validate_outcome_quality(o)
        by_policy.setdefault(o.policy, []).append(o)

    summaries: dict[str, PolicySummary] = {}
    for pol, rows in sorted(by_policy.items()):
        # F09-R04: Conditional quality includes ONLY covered, non-failed trials
        qs = [r.quality_score for r in rows if r.covered and not r.failed and r.quality_score is not None]
        utilities = [
            float(r.quality_score) if (r.covered and not r.failed and r.quality_score is not None) else float(failure_utility)
            for r in rows
        ]
        summaries[pol] = PolicySummary(
            policy=pol,
            n_trials=len(rows),
            mean_conditional_quality=float(np.mean(qs)) if qs else None,
            mean_overall_utility=float(np.mean(utilities)),
            mean_cost=float(np.mean([r.total_cost for r in rows])),
            coverage_rate=float(sum(1 for r in rows if r.covered) / len(rows)),
            failure_rate=float(sum(1 for r in rows if r.failed) / len(rows)),
        )
    return summaries


def compare_paired_policies(
    outcomes: Sequence[TrialOutcome],
    policy_a: str,
    policy_b: str,
    *,
    tie_eps: float = 1e-6,
    alpha: float = 0.05,
    failure_utility: float = 0.0,
    weighting: str = "cluster_equal",
    expected_pair_ids: Sequence[str] | None = None,
    n_boot: int = 2000,
    seed: int = 2026,
) -> PairedComparisonResult:
    if policy_a == policy_b:
        raise ValueError("Paired comparisons require distinct policies")
    if not math.isfinite(failure_utility) or not math.isfinite(tie_eps) or tie_eps < 0:
        raise ValueError("Invalid failure utility or tie tolerance")
    if weighting not in ("cluster_equal", "observation_equal"):
        raise ValueError(f"Unsupported weighting: {weighting}")

    a_map: dict[str, TrialOutcome] = {}
    b_map: dict[str, TrialOutcome] = {}
    for o in outcomes:
        _validate_outcome_quality(o)
        if o.policy == policy_a:
            if o.pair_id in a_map:
                raise ValueError(f"Duplicate pair_id '{o.pair_id}' for policy '{policy_a}'")
            a_map[o.pair_id] = o
        elif o.policy == policy_b:
            if o.pair_id in b_map:
                raise ValueError(f"Duplicate pair_id '{o.pair_id}' for policy '{policy_b}'")
            b_map[o.pair_id] = o

    common_set = a_map.keys() & b_map.keys()
    missing_ids: tuple[str, ...] = ()
    if expected_pair_ids is not None:
        expected = set(expected_pair_ids)
        if len(expected) != len(expected_pair_ids):
            raise ValueError("Duplicate preregistered pair IDs")
        missing_ids = tuple(sorted(expected - common_set))
        common_set &= expected

    diffs: list[float] = []
    clusters: list[str] = []
    cluster_buckets: dict[str, list[float]] = {}
    wins = ties = losses = 0

    for pid in sorted(common_set):
        oa, ob = a_map[pid], b_map[pid]
        if oa.cluster_id != ob.cluster_id:
            raise ValueError(f"Mismatched cluster_id for pair '{pid}': {oa.cluster_id} vs {ob.cluster_id}")
        ua = float(oa.quality_score) if (oa.covered and not oa.failed and oa.quality_score is not None) else float(failure_utility)
        ub = float(ob.quality_score) if (ob.covered and not ob.failed and ob.quality_score is not None) else float(failure_utility)
        d = ua - ub
        diffs.append(d)
        clusters.append(oa.cluster_id)
        cluster_buckets.setdefault(oa.cluster_id, []).append(d)
        if d > tie_eps:
            wins += 1
        elif d < -tie_eps:
            losses += 1
        else:
            ties += 1

    if not diffs:
        return PairedComparisonResult(
            policy_a, policy_b, 0, 0, 0, 0, 0, math.nan, math.nan, math.nan, 1.0,
            conclusion="INSUFFICIENT_PAIRED_DATA", estimand=weighting, missing_pair_ids=missing_ids,
        )

    arr = np.asarray(diffs, dtype=np.float64)
    cluster_means = np.array([float(np.mean(v)) for _, v in sorted(cluster_buckets.items())], dtype=np.float64)
    mean_diff = float(np.mean(cluster_means)) if weighting == "cluster_equal" else float(np.mean(arr))
    ci_lo, ci_hi = cluster_bootstrap_ci(arr, clusters, weighting=weighting, n_boot=n_boot, alpha=alpha, seed=seed)

    nonzero_clusters = cluster_means[np.abs(cluster_means) > tie_eps]
    if len(nonzero_clusters) < 2:
        p_val = 1.0
    else:
        _, p_val = stats.wilcoxon(nonzero_clusters, zero_method="wilcox", alternative="two-sided")
        p_val = float(p_val)

    return PairedComparisonResult(
        policy_a=policy_a,
        policy_b=policy_b,
        n_pairs=len(diffs),
        n_clusters=len(cluster_buckets),
        wins_a=wins,
        ties=ties,
        losses_a=losses,
        mean_diff_a_minus_b=mean_diff,
        ci_low=ci_lo,
        ci_high=ci_hi,
        raw_p_value=p_val,
        estimand=weighting,
        missing_pair_ids=missing_ids,
    )


def evaluate_preregistered_suite(
    outcomes: Sequence[TrialOutcome],
    comparisons: Sequence[tuple[str, str]],
    *,
    alpha: float = 0.05,
    failure_utility: float = 0.0,
    weighting: str = "cluster_equal",
    expected_pair_ids: Sequence[str] | None = None,
    n_boot: int = 1000,
    seed: int = 2026,
) -> list[PairedComparisonResult]:
    # F09-R01: Lock formal preregistered experiments strictly to cluster_equal
    if weighting != "cluster_equal":
        raise ValueError("Formal preregistered suite requires weighting='cluster_equal' for Wilcoxon/CI consistency")

    raw_results = [
        compare_paired_policies(
            outcomes, pa, pb, alpha=alpha, failure_utility=failure_utility,
            weighting=weighting, expected_pair_ids=expected_pair_ids, n_boot=n_boot, seed=seed + idx,
        )
        for idx, (pa, pb) in enumerate(comparisons)
    ]
    adj_ps = holm_bonferroni([1.0 if r.missing_pair_ids else r.raw_p_value for r in raw_results])
    final: list[PairedComparisonResult] = []
    for r, adj_p in zip(raw_results, adj_ps):
        if r.missing_pair_ids:
            concl = "INCOMPLETE_PREREGISTERED_PAIRS"
        elif r.n_pairs == 0:
            concl = "INSUFFICIENT_PAIRED_DATA"
        elif adj_p < alpha and r.mean_diff_a_minus_b > 0:
            concl = f"SIGNIFICANT_GAIN ({r.policy_a} > {r.policy_b})"
        elif adj_p < alpha and r.mean_diff_a_minus_b < 0:
            concl = f"NEGATIVE_RESULT ({r.policy_a} < {r.policy_b})"
        else:
            concl = "NO_SIGNIFICANT_DIFFERENCE"
        final.append(
            PairedComparisonResult(
                policy_a=r.policy_a,
                policy_b=r.policy_b,
                n_pairs=r.n_pairs,
                n_clusters=r.n_clusters,
                wins_a=r.wins_a,
                ties=r.ties,
                losses_a=r.losses_a,
                mean_diff_a_minus_b=r.mean_diff_a_minus_b,
                ci_low=r.ci_low,
                ci_high=r.ci_high,
                raw_p_value=r.raw_p_value,
                adjusted_p_value=adj_p,
                conclusion=concl,
                estimand=r.estimand,
                missing_pair_ids=r.missing_pair_ids,
            )
        )
    return final


def quality_cost_curve(outcomes: Sequence[TrialOutcome], *, failure_utility: float = 0.0) -> list[dict]:
    summaries = summarize_policies(outcomes, failure_utility=failure_utility)
    points = [
        {
            "policy": s.policy,
            "mean_cost": s.mean_cost,
            "mean_quality": s.mean_conditional_quality,
            "mean_overall_utility": s.mean_overall_utility,
            "coverage_rate": s.coverage_rate,
            "failure_rate": s.failure_rate,
            "n_trials": s.n_trials,
        }
        for s in summaries.values()
    ]
    points.sort(key=lambda item: (item["mean_cost"], -item["mean_overall_utility"]))
    return points


def pareto_frontier(outcomes: Sequence[TrialOutcome], *, failure_utility: float = 0.0) -> list[dict]:
    """F09-R02: True non-dominated Pareto frontier (minimize mean_cost, maximize mean_overall_utility)."""
    pts = quality_cost_curve(outcomes, failure_utility=failure_utility)
    frontier: list[dict] = []
    best_utility = -math.inf
    for pt in pts:
        # Because pts is sorted by (mean_cost ASC, mean_overall_utility DESC),
        # any same-cost lower-utility point has mean_overall_utility <= best_utility and is strictly dominated!
        if pt["mean_overall_utility"] > best_utility + 1e-12:
            frontier.append(pt)
            best_utility = pt["mean_overall_utility"]
    return frontier
