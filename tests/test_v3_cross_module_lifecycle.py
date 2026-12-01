"""TDD cross-module reproduction tests for V3 review findings (F05-01, F05-02, F05-03).

Tests the full SingleDeviceLoop + BudgetAdapter + GuidanceController lifecycle across:
- normal execution
- pre-start cancel vs in-flight rejection with unknown spend (F05-01)
- consecutive epoch switches + late receipt channel without belief pollution (F05-02)
- duplicate late receipt rejection
- failed capture attempt vs commit
- production vs offline simulation capture authority receipts (F05-03)
"""

import unittest
import numpy as np

from algorithms.guidance.controller import (
    GuidanceConfig,
    GuidanceController,
    GuidanceSample,
    GuidanceTarget,
)
from algorithms.guidance.filtering import FilterConfig, HysteresisConfig
from algorithms.planning.adapter import ApprovedEdge, PlannerAdapter, VisualObservation
from algorithms.planning.budget_adapter import BudgetAdapter, ReservationState
from algorithms.planning.probabilistic import ProbabilisticPolicyRouter
from algorithms.planning.single_device_loop import SingleDeviceLoop
from algorithms.spatial.candidates import generate_adjacent_candidates
from algorithms.spatial.geometry import make_transform


def _tp(ns: int) -> dict:
    return {"ns": str(ns), "domain": "DEVICE_MONOTONIC", "clock_id": "clk0"}


def _make_loop(*, production_mode: bool = True) -> SingleDeviceLoop:
    T_cur = make_transform(np.eye(3), np.array([0.0, 1.5, 2.5]))
    sup = np.array([[-4., 0., -4.], [4., 0., -4.], [4., 0., 4.], [-4., 0., 4.]])
    cands = generate_adjacent_candidates(
        T_map_from_current_ar=T_cur,
        subject_contact_m=np.zeros(3),
        metric_valid=True,
        tracking_state="TRACKING",
        support_vertices_m=sup,
        plane_normal=np.array([0., 1., 0.]),
        lateral_steps_m=(0.0, 0.5),
        depth_steps_m=(0.0,),
    )
    c0, c1 = cands[0].candidate_id, cands[1].candidate_id
    prob = PlannerAdapter().build(
        candidates=cands,
        current_candidate_id=c0,
        remaining_budget=[3, 5000, 15000, 2, 2],
        approved_edges=[ApprovedEdge(c0, c1, 0.5, 1.0)],
        observations={
            c0: VisualObservation(c0, 0.5, (0.5, 0.5, 0.5, 0.5, 0.5), observed=True),
            c1: VisualObservation(c1, None, (0.9, 0.9, 0.9, 0.9, 0.9), observed=False),
        },
    )
    gcfg = GuidanceConfig(
        position=HysteresisConfig(0.15, 0.05),
        rotation=HysteresisConfig(0.15, 0.05),
        position_filter=FilterConfig(1.5, 0.05, 1.0),
        rotation_filter=FilterConfig(1.5, 0.05, 1.0),
        hold_ns=200_000_000,
        max_gap_ns=500_000_000,
        max_age_ns=500_000_000,
        readiness_ttl_ns=500_000_000,
        metric_guidance_enabled=False,
    )
    return SingleDeviceLoop(
        problem=prob,
        budget=BudgetAdapter([3, 5000, 15000, 2, 2], intent_id="intent_01"),
        guidance=GuidanceController(gcfg),
        router=ProbabilisticPolicyRouter(),
        session_id="sess_1",
        plan_id="plan_1",
        device_id="dev_b",
        production_mode=production_mode,
    )


class TestV3CrossModuleLifecycle(unittest.TestCase):
    def test_f05_01_in_flight_reject_with_unknown_spend_never_auto_settles_zero(self):
        loop = _make_loop()
        step1, _ = loop.propose_step(policy_name="CGLS")
        plan_ref = loop.current_plan_ref(step1)
        target = GuidanceTarget(plan=plan_ref, deadline=_tp(10_000_000_000), action_type="2D_GUIDE", mode="2D")
        s_start = GuidanceSample(
            plan=plan_ref, frame_id="f1", timestamp=_tp(1_000_000_000), now=_tp(1_010_000_000),
            camera_session_epoch_id="c1", calibration_epoch_id="cal1", tracking_state="TRACKING", stable=False,
        )
        feedback, _ = loop.step_guidance(target=target, sample=s_start)
        self.assertEqual(feedback.reason, "2d_step_unavailable")
        loop.begin_execution(step1)
        self.assertEqual(loop.budget.active_reservations[0].state, ReservationState.IN_FLIGHT)

        # User rejects while IN_FLIGHT without an actual spend receipt -> MUST NOT auto-settle [0,0,0,0,0]!
        s_rej = GuidanceSample(
            plan=plan_ref, frame_id="f2", timestamp=_tp(1_050_000_000), now=_tp(1_060_000_000),
            camera_session_epoch_id="c1", calibration_epoch_id="cal1", tracking_state="TRACKING", cancelled=True,
        )
        fb, _ = loop.step_guidance(target=target, sample=s_rej)
        self.assertEqual(fb.state, "REJECTED")
        # Reservation must remain pending (CANCEL_PENDING), NOT silently settled to 0!
        self.assertEqual(len(loop.budget.active_reservations), 1)
        self.assertEqual(loop.budget.active_reservations[0].state, ReservationState.CANCEL_PENDING)
        # New proposal MUST be blocked until pending started task receipt arrives
        with self.assertRaises(RuntimeError):
            loop.propose_step(policy_name="CGLS")

        # Late actual spend receipt arrives and settles cleanly
        loop.settle_late_receipt(step_id=step1, actual_cost=[1, 300, 800, 0, 0], succeeded=False)
        self.assertEqual(len(loop.budget.active_reservations), 0)
        self.assertEqual(loop.budget.settled_total.tolist(), [1, 300, 800, 0, 0])
        self.assertEqual(loop.state.B.tolist(), loop.budget.remaining.tolist())

    def test_f05_02_consecutive_epoch_switches_and_late_receipt_without_belief_pollution(self):
        loop = _make_loop()
        step1, _ = loop.propose_step(policy_name="CGLS")
        loop.begin_execution(step1)
        mu_before = loop.state.mu.copy()
        pos_before = loop.state.pos
        obs_before = loop.state.observed

        # Two consecutive epoch switches while step1 is IN_FLIGHT
        loop.invalidate_and_reset()
        loop.invalidate_and_reset()
        self.assertEqual(len(loop.budget.active_reservations), 1)
        self.assertEqual(loop.budget.active_reservations[0].state, ReservationState.CANCEL_PENDING)

        # Cannot start new task while old unstopped task is still pending receipt
        with self.assertRaises(RuntimeError):
            loop.propose_step(policy_name="CGLS")

        # Late receipt for step1 settles real cost, syncs budget, NEVER mutates pos/mu/observed
        loop.settle_late_receipt(step_id=step1, actual_cost=[1, 600, 1200, 0, 0], succeeded=False)
        self.assertEqual(loop.state.pos, pos_before)
        self.assertTrue(np.array_equal(loop.state.mu, mu_before))
        self.assertEqual(loop.state.observed, obs_before)
        self.assertEqual(loop.state.B.tolist(), loop.budget.remaining.tolist())

        # Duplicate late receipt MUST be rejected
        with self.assertRaises(ValueError):
            loop.settle_late_receipt(step_id=step1, actual_cost=[1, 600, 1200, 0, 0], succeeded=False)

        # F05-R03: Re-confirm physical position before proposing new task
        loop.relocalize(loop.problem.candidate_ids[0])
        step2, _ = loop.propose_step(policy_name="DIRECT")
        self.assertEqual(step2, "step_002")

    def test_f05_03_production_finalize_capture_rejects_missing_or_offline_receipt(self):
        from algorithms.planning.single_device_loop import CaptureAuthorityReceipt

        loop = _make_loop(production_mode=True)
        step1, _ = loop.propose_step(policy_name="DIRECT")
        # Missing receipt MUST raise ValueError (no fake default placeholder!)
        with self.assertRaises(ValueError):
            loop.finalize_capture(step_id=step1, succeeded=True)
        # Offline simulation receipt MUST be rejected in production mode
        offline_rec = CaptureAuthorityReceipt.offline_simulation(plan_id="plan_1", step_id=step1)
        with self.assertRaises(PermissionError):
            loop.finalize_capture(step_id=step1, succeeded=True, authority_receipt=offline_rec)
        # Valid PRODUCTION_AD receipt succeeds (even on capture failure -> capture_attempted=True, committed=False)
        prod_rec = CaptureAuthorityReceipt.production_ad(receipt_id="ad_tx_991", plan_id="plan_1", step_id=step1)
        rec = loop.finalize_capture(step_id=step1, succeeded=False, actual_cost=[0, 0, 600, 0, 0], authority_receipt=prod_rec)
        self.assertEqual(rec.status, "CAPTURE_FAILED")
        self.assertTrue(loop.budget.capture_attempted)
        self.assertFalse(loop.budget.final_capture_committed)


if __name__ == "__main__":
    unittest.main()
