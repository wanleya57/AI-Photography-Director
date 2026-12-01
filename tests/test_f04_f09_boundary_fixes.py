"""TDD reproduction tests for F04-01 (immutable tuple cost), F04-02 (IN_FLIGHT settlement),
and F09 (cluster-equal estimand alignment for unequal cluster sizes)."""

import unittest
import numpy as np

from algorithms.planning.budget_adapter import BudgetAdapter
from experiments.analysis import TrialOutcome, cluster_bootstrap_ci, compare_paired_policies


class TestF0401AndF0402Boundaries(unittest.TestCase):
    def test_f04_01_reservation_cost_is_immutable_tuple_cannot_bypass_with_setflags(self):
        b = BudgetAdapter([10, 0, 0, 0, 0], intent_id="i")
        r = b.reserve("a", "s", "OBSERVE", [5, 0, 0, 0, 0])
        self.assertIsInstance(r.cost, tuple)
        self.assertEqual(r.cost, (5, 0, 0, 0, 0))
        with self.assertRaises((AttributeError, TypeError)):
            r.cost.setflags(write=True)  # type: ignore[attr-defined]
        self.assertEqual(b.remaining.tolist(), [5, 0, 0, 0, 0])

    def test_f04_02_in_flight_task_remains_settleable_after_sibling_overspend(self):
        b = BudgetAdapter([10, 1000, 1000, 1, 1], intent_id="i")
        b.reserve("A", "sA", "OBSERVE", [5, 400, 200, 0, 0])
        b.reserve("B", "sB", "OBSERVE", [5, 400, 200, 0, 0])
        b.mark_in_flight("B")

        # Task A overspends 8 (budget was 10, B reserved 5)
        rem_after_a = b.settle("A", [8, 400, 200, 0, 0], succeeded=True)
        self.assertTrue(np.all(rem_after_a >= 0))
        self.assertTrue(b.reconciliation_required)

        # B is IN_FLIGHT -> must NOT be deleted; its real spend MUST still be settleable!
        rem_after_b = b.settle("B", [4, 300, 150, 0, 0], succeeded=True)
        self.assertTrue(np.all(rem_after_b >= 0))
        self.assertEqual(b.settled_total.tolist(), [12, 700, 350, 0, 0])
        self.assertEqual(b.overspend_deficit.tolist(), [2, 0, 0, 0, 0])


class TestF09UnequalClusterEstimandAlignment(unittest.TestCase):
    def test_bootstrap_and_point_estimate_align_on_cluster_equal_mean(self):
        # Cluster c1 has 10 samples of +0.10 (mean +0.10)
        # Cluster c2 has 1 sample of +0.90 (mean +0.90)
        # Cluster-equal mean is (0.10 + 0.90) / 2 = 0.50 (NOT sample-weighted 1.9/11 = 0.1727!)
        outcomes = []
        for i in range(10):
            outcomes.append(TrialOutcome(f"p1_{i}", "c1", "A", 0.60, 0.1, True, False))
            outcomes.append(TrialOutcome(f"p1_{i}", "c1", "B", 0.50, 0.1, True, False))
        outcomes.append(TrialOutcome("p2_0", "c2", "A", 1.00, 0.1, True, False))
        outcomes.append(TrialOutcome("p2_0", "c2", "B", 0.10, 0.1, True, False))

        res = compare_paired_policies(outcomes, "A", "B", n_boot=500, seed=42)
        # Point estimate must match cluster-equal mean (0.50), aligned with cluster Wilcoxon
        self.assertAlmostEqual(res.mean_diff_a_minus_b, 0.50, places=6)
        self.assertEqual(res.estimand, "cluster_equal")
        # Cluster-equal bootstrap CI over {0.10, 0.90} must lie within [0.10, 0.90]
        self.assertGreaterEqual(res.ci_low, 0.10 - 1e-9)
        self.assertLessEqual(res.ci_high, 0.90 + 1e-9)


if __name__ == "__main__":
    unittest.main()
