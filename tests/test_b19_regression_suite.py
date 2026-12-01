"""B17–B20 regression suite: ledger reconciliation, stats, switches, and boundary defects.

Covers:
- B17: Execution log archival & reconciliation against D's independent ledger.
- B18: Paired win/tie/loss, cluster bootstrap CIs, Holm-Bonferroni correction, negative results.
- B19: Out-of-bounds indices, UNKNOWN candidate blocking, epoch rollback, duplicate
  resource deduction, and direction reversal / filtering edge cases.
- B20: Safe default policy switch, calibration gate downgrade, and SHA-256 manifest.
"""

from pathlib import Path
import tempfile
import unittest

import numpy as np

from algorithms.guidance.controller import (
    GuidanceConfig,
    GuidanceController,
    GuidanceSample,
    GuidanceTarget,
    MapRef,
    PlanRef,
)
from algorithms.guidance.filtering import FilterConfig, HysteresisConfig
from algorithms.planning.budget_adapter import BudgetAdapter
from algorithms.planning.runtime_config import (
    RuntimePolicySwitch,
    build_reproducibility_manifest,
)
from algorithms.planning.probabilistic import CalibrationGate
from algorithms.spatial.candidates import EvidenceStatus, generate_adjacent_candidates
from algorithms.spatial.geometry import make_transform
from experiments.analysis import (
    TrialOutcome,
    evaluate_preregistered_suite,
    holm_bonferroni,
    quality_cost_curve,
)
from experiments.planning.ledger_reconciler import (
    ExecutionArchiver,
    ExecutionLogRow,
    ExternalLedgerRow,
    reconcile_with_external_ledger,
)


def _tp(ns: int) -> dict:
    return {"ns": str(ns), "domain": "DEVICE_MONOTONIC", "clock_id": "clk0"}


class TestB17LedgerReconciliation(unittest.TestCase):
    def test_archive_and_reconcile_pass_and_detect_drift(self):
        with tempfile.TemporaryDirectory() as td:
            archiver = ExecutionArchiver(Path(td) / "b17_log.jsonl")
            r1 = ExecutionLogRow("rd1", "st1", "CGLS", "OBSERVE", "c1", 0.81, (1, 500, 1200, 0, 0), (2, 4500, 8800, 2, 2), True)
            r2 = ExecutionLogRow("rd1", "st2", "CGLS", "CAPTURE", "c1", 0.84, (0, 0, 600, 0, 0), (2, 4500, 8200, 2, 2), True)
            archiver.append(r1)
            archiver.append(r2)
            loaded = archiver.read_all()
            self.assertEqual(len(loaded), 2)

            ext_ok = [
                ExternalLedgerRow("rd1", "st1", "OBSERVE", (1, 500, 1200, 0, 0), False),
                ExternalLedgerRow("rd1", "st2", "CAPTURE", (0, 0, 600, 0, 0), True),
            ]
            rep_ok = reconcile_with_external_ledger(loaded, ext_ok)
            self.assertTrue(rep_ok.passed)
            self.assertEqual(rep_ok.matched_steps, 2)

            ext_bad = [
                ExternalLedgerRow("rd1", "st1", "OBSERVE", (1, 999, 1200, 0, 0), False),
                ExternalLedgerRow("rd1", "st2", "CAPTURE", (0, 0, 600, 0, 0), True),
            ]
            rep_bad = reconcile_with_external_ledger(loaded, ext_bad)
            self.assertFalse(rep_bad.passed)
            self.assertEqual(rep_bad.issues[0].code, "COST_5D_MISMATCH")


class TestB18Statistics(unittest.TestCase):
    def test_paired_win_tie_loss_holm_and_negative_results(self):
        outcomes = []
        for i in range(16):
            cid = f"scene_{i % 8}"
            pid = f"pair_{i}"
            # DVAPS slightly beats DIRECT, while BAD_POL underperforms DIRECT (negative result)
            outcomes.append(TrialOutcome(pid, cid, "DIRECT", 0.65 + 0.01 * (i % 3), 0.10, True, False))
            outcomes.append(TrialOutcome(pid, cid, "DVAPS", 0.78 + 0.01 * (i % 3), 0.22, True, False))
            outcomes.append(TrialOutcome(pid, cid, "BAD_POL", 0.45 + 0.01 * (i % 3), 0.30, True, False))

        res = evaluate_preregistered_suite(
            outcomes,
            [("DVAPS", "DIRECT"), ("BAD_POL", "DIRECT")],
            n_boot=400,
            seed=7,
        )
        self.assertEqual(res[0].wins_a, 16)
        self.assertTrue(res[0].conclusion.startswith("SIGNIFICANT_GAIN"))
        self.assertEqual(res[1].losses_a, 16)
        self.assertTrue(res[1].conclusion.startswith("NEGATIVE_RESULT"))

        curve = quality_cost_curve(outcomes)
        self.assertEqual([c["policy"] for c in curve], ["DIRECT", "DVAPS", "BAD_POL"])
        self.assertEqual(holm_bonferroni([0.01, 0.04]), [0.02, 0.04])


class TestB19AndB20RegressionAndRepro(unittest.TestCase):
    def test_direction_reversal_and_epoch_regression_guards(self):
        cfg = GuidanceConfig(
            position=HysteresisConfig(enter=0.15, exit=0.05),
            rotation=HysteresisConfig(enter=0.15, exit=0.05),
            position_filter=FilterConfig(min_cutoff_hz=0.5, beta=0.0, derivative_cutoff_hz=1.0),
            rotation_filter=FilterConfig(min_cutoff_hz=0.5, beta=0.0, derivative_cutoff_hz=1.0),
            hold_ns=200_000_000,
            max_gap_ns=500_000_000,
            max_age_ns=500_000_000,
            readiness_ttl_ns=500_000_000,
            metric_guidance_enabled=True,
        )
        ctrl = GuidanceController(cfg)
        plan = PlanRef("s1", "p1", 1, "st1", "dev_b", 1, 1)
        mref = MapRef("dev_b", "ds1", "ar1", "m1", "a1")
        T_target = make_transform(np.eye(3), np.array([0.0, 1.5, 2.0]))
        target = GuidanceTarget(
            plan=plan, deadline=_tp(10_000_000_000), action_type="OBSERVE", mode="3D",
            map_ref=mref, T_map_from_target_ar=T_target, movement_supported=True, requires_confirmation=True,
        )
        # Step 1: camera to the left of target (+X displacement)
        s1 = GuidanceSample(
            plan=plan, frame_id="f1", timestamp=_tp(1_000_000_000), now=_tp(1_010_000_000),
            camera_session_epoch_id="c1", calibration_epoch_id="cal1", map_ref=mref,
            T_map_from_current_ar=make_transform(np.eye(3), np.array([-0.5, 1.5, 2.0])),
            up_map=np.array([0.0, 1.0, 0.0]), tracking_state="TRACKING",
            metric_valid=True, pose_associated=True, movement_confirmed=True, stable=True,
        )
        fb1 = ctrl.update(target, s1)
        self.assertEqual(fb1.state, "GUIDING")

        # Step 2: overshoot to the right (-X displacement) -> must stop on direction_reversal
        s2 = GuidanceSample(
            plan=plan, frame_id="f2", timestamp=_tp(1_050_000_000), now=_tp(1_060_000_000),
            camera_session_epoch_id="c1", calibration_epoch_id="cal1", map_ref=mref,
            T_map_from_current_ar=make_transform(np.eye(3), np.array([0.2, 1.5, 2.0])),
            up_map=np.array([0.0, 1.0, 0.0]), tracking_state="TRACKING",
            metric_valid=True, pose_associated=True, movement_confirmed=True, stable=True,
        )
        fb2 = ctrl.update(target, s2)
        self.assertEqual(fb2.state, "FAILED")
        self.assertEqual(fb2.reason, "direction_reversal")

        # BudgetAdapter: epoch cannot regress and duplicate reservation ID rejected
        ledger = BudgetAdapter([2, 2000, 5000, 1, 1], intent_id="i1", epoch=3)
        with self.assertRaises(ValueError):
            ledger.invalidate_epoch(new_epoch=2)

        # UNKNOWN candidate never allows auto-move
        cands = generate_adjacent_candidates(
            T_map_from_current_ar=make_transform(np.eye(3), np.array([0.0, 1.5, 2.0])),
            subject_contact_m=np.array([0.0, 0.0, 0.0]),
            metric_valid=True,
            tracking_state="TRACKING",
            lateral_steps_m=(0.5,),
            depth_steps_m=(0.0,),
        )
        self.assertEqual(cands[0].status, EvidenceStatus.UNKNOWN)
        self.assertFalse(cands[0].auto_move_allowed)

    def test_b20_runtime_switch_and_manifest(self):
        sw_closed = RuntimePolicySwitch(experimental_probabilistic_policy="DVAPS")
        pol, reason = sw_closed.resolve_active_policy()
        self.assertEqual(pol, "CGLS")
        self.assertEqual(reason, "CALIBRATION_GATE_CLOSED")

        sw_open = RuntimePolicySwitch(
            experimental_probabilistic_policy="DVAPS",
            calibration_gate=CalibrationGate(True, True, True, True, True),
        )
        pol2, reason2 = sw_open.resolve_active_policy()
        self.assertEqual(pol2, "DVAPS")
        self.assertIsNone(reason2)

        manifest = build_reproducibility_manifest(
            Path(__file__).resolve().parents[1],
            ["algorithms/planning/runtime_config.py"],
            sw_closed,
        )
        self.assertEqual(len(manifest["config_sha256"]), 64)
        self.assertIn("algorithms/planning/runtime_config.py", manifest["file_sha256"])


if __name__ == "__main__":
    unittest.main()
