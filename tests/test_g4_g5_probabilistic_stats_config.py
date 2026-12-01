"""G4 & G5 TDD failing reproduction tests for F08 (Probabilistic), F09 (Stats/Ledger), and F10 (Config/Manifest)."""

import math
from pathlib import Path
import tempfile
import unittest

import numpy as np

from algorithms.planning.runtime_config import (
    RuntimePolicySwitch,
    build_reproducibility_manifest,
)
from experiments.analysis import (
    TrialOutcome,
    cluster_bootstrap_ci,
    compare_paired_policies,
    evaluate_preregistered_suite,
    holm_bonferroni,
    quality_cost_curve,
)
from experiments.planning.ledger_reconciler import reconcile_with_external_ledger


class TestF09StatsAndLedger(unittest.TestCase):
    def test_empty_ledger_must_not_pass_completeness(self):
        rep = reconcile_with_external_ledger([], [])
        self.assertFalse(rep.passed)
        self.assertTrue(any(i.code == "EMPTY_LEDGER" for i in rep.issues))

    def test_cluster_bootstrap_rejects_mismatched_length_and_single_cluster(self):
        # Mismatched lengths MUST raise ValueError (previously returned (1, 3)!)
        with self.assertRaises(ValueError):
            cluster_bootstrap_ci(np.array([1.0, 3.0, 100.0]), ["x", "y"])
        # Single cluster MUST NOT return zero-width cross-scene CI
        lo, hi = cluster_bootstrap_ci(np.array([1.0, 2.0, 3.0]), ["c1", "c1", "c1"])
        self.assertTrue(math.isnan(lo) and math.isnan(hi))

    def test_paired_comparison_rejects_duplicate_pair_id_and_nan_quality(self):
        outcomes = [
            TrialOutcome("p1", "c1", "A", 0.8, 0.1, True, False),
            TrialOutcome("p1", "c1", "A", 0.9, 0.1, True, False),  # duplicate!
            TrialOutcome("p1", "c1", "B", 0.7, 0.1, True, False),
        ]
        with self.assertRaises(ValueError):
            compare_paired_policies(outcomes, "A", "B")

        outcomes_nan = [
            TrialOutcome("p1", "c1", "A", float("nan"), 0.1, True, False),
            TrialOutcome("p1", "c1", "B", 0.7, 0.1, True, False),
        ]
        with self.assertRaises(ValueError):
            compare_paired_policies(outcomes_nan, "A", "B")

    def test_holm_bonferroni_rejects_invalid_p_values(self):
        with self.assertRaises(ValueError):
            holm_bonferroni([-0.1, 0.5])
        with self.assertRaises(ValueError):
            holm_bonferroni([float("nan"), 0.5])

    def test_missing_registered_pairs_cannot_produce_a_significant_conclusion(self):
        outcomes = [
            TrialOutcome(f"p{i}", f"scene{i}", policy, quality, 0.1, True, False)
            for i in range(9)
            for policy, quality in (("A", 0.9), ("B", 0.1))
        ]
        expected = [f"p{i}" for i in range(8)] + ["missing"]
        result, = evaluate_preregistered_suite(outcomes, [("A", "B")], expected_pair_ids=expected)
        self.assertEqual(result.n_pairs, 8)
        self.assertEqual(result.missing_pair_ids, ("missing",))
        self.assertEqual(result.conclusion, "INCOMPLETE_PREREGISTERED_PAIRS")


class TestF10RuntimeConfigAndManifest(unittest.TestCase):
    def test_runtime_switch_rejects_nan_latency_and_invalid_threads(self):
        with self.assertRaises(ValueError):
            RuntimePolicySwitch(max_plan_latency_ms=float("nan"))
        with self.assertRaises(ValueError):
            RuntimePolicySwitch(openblas_num_threads=0)

    def test_manifest_strictly_rejects_missing_tracked_file(self):
        with tempfile.TemporaryDirectory() as td:
            with self.assertRaises(FileNotFoundError):
                build_reproducibility_manifest(
                    Path(td),
                    ["non_existent_file.py"],
                    RuntimePolicySwitch(),
                )


if __name__ == "__main__":
    unittest.main()
