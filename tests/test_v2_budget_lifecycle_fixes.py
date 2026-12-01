"""TDD reproduction tests for V2 review findings (Issues 1–4):
1. IN_FLIGHT -> CANCEL_PENDING cannot be deleted by cancel_reservation() without confirmed_zero_spend.
2. invalidate_epoch() preserves CANCEL_PENDING records across epoch transitions.
3. settle(CAPTURE, succeeded=False) sets capture_attempted=True but final_capture_committed=False.
4. single_device_loop.py wires budget.mark_in_flight() into the execution lifecycle.
"""

import unittest
from dataclasses import replace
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
from algorithms.planning.adapter import ApprovedEdge, PlannerAdapter, VisualObservation
from algorithms.planning.budget_adapter import BudgetAdapter, ReservationState
from algorithms.planning.probabilistic import ProbabilisticPolicyRouter
from algorithms.planning.single_device_loop import SingleDeviceLoop
from algorithms.spatial.candidates import generate_adjacent_candidates
from algorithms.spatial.geometry import make_transform


def _tp(ns: int) -> dict:
    return {"ns": str(ns), "domain": "DEVICE_MONOTONIC", "clock_id": "clk0"}


class TestV2BudgetLifecycleFixes(unittest.TestCase):
    def test_issue1_cancel_pending_from_in_flight_cannot_be_deleted_without_zero_spend_receipt(self):
        b = BudgetAdapter([10, 1000, 1000, 1, 1], intent_id="i1", epoch=1)
        b.reserve("A", "sA", "OBSERVE", [5, 400, 200, 0, 0])
        b.reserve("B", "sB", "OBSERVE", [5, 400, 200, 0, 0])
        b.mark_in_flight("B")
        # A overspends -> B becomes CANCEL_PENDING (with started=True)
        b.settle("A", [8, 400, 200, 0, 0], succeeded=True)

        # Unconfirmed cancel MUST be rejected so late actual spend of B is never lost
        with self.assertRaises(RuntimeError):
            b.cancel_reservation("B")
        self.assertEqual(len(b.active_reservations), 1)

        # Late actual spend of B can still be settled cleanly
        b.settle("B", [4, 300, 100, 0, 0], succeeded=True)
        self.assertEqual(b.settled_total.tolist(), [12, 700, 300, 0, 0])
        self.assertEqual(b.overspend_deficit.tolist(), [2, 0, 0, 0, 0])

    def test_issue2_invalidate_epoch_preserves_cancel_pending_across_epochs(self):
        b = BudgetAdapter([10, 1000, 1000, 1, 1], intent_id="i1", epoch=1)
        b.reserve("A", "sA", "OBSERVE", [5, 400, 200, 0, 0])
        b.reserve("B", "sB", "OBSERVE", [5, 400, 200, 0, 0])
        b.mark_in_flight("B")
        b.settle("A", [8, 400, 200, 0, 0], succeeded=True)

        # Epoch transition MUST preserve B (CANCEL_PENDING) across epochs
        b.invalidate_epoch(new_intent_id="i2", new_epoch=2)
        self.assertEqual(len(b.active_reservations), 1)
        self.assertEqual(b.active_reservations[0].reservation_id, "B")
        self.assertEqual(b.active_reservations[0].state, ReservationState.CANCEL_PENDING)

        # B can still be settled after epoch change
        b.settle("B", [3, 200, 100, 0, 0], succeeded=True)
        self.assertEqual(b.settled_total.tolist(), [11, 600, 300, 0, 0])

    def test_issue3_failed_capture_marks_attempted_not_committed(self):
        b = BudgetAdapter([3, 1000, 5000, 1, 1], intent_id="i1", epoch=1)
        b.reserve("cap1", "s1", "CAPTURE", [0, 0, 600, 0, 0])
        b.settle("cap1", [0, 0, 600, 0, 0], succeeded=False, reason="shutter_failed")

        self.assertTrue(b.capture_attempted)
        self.assertFalse(b.final_capture_committed)
        # Capture is never retried in the same round per r11/r12 runner contract
        with self.assertRaises(ValueError):
            b.reserve("cap2", "s2", "CAPTURE", [0, 0, 600, 0, 0])

    def test_issue4_single_device_loop_wires_mark_in_flight(self):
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
            metric_guidance_enabled=True,
        )
        loop = SingleDeviceLoop(
            problem=prob,
            budget=BudgetAdapter([3, 5000, 15000, 2, 2], intent_id="s1"),
            guidance=GuidanceController(gcfg),
            router=ProbabilisticPolicyRouter(),
            session_id="sess",
            plan_id="plan",
            device_id="dev_b",
        )
        step1, proposal = loop.propose_step(policy_name="CGLS")
        plan_ref = loop.current_plan_ref(step1)
        map_ref = MapRef("dev_b", "dev_session", "ar", "map", "anchor")
        target = GuidanceTarget(plan=plan_ref, deadline=_tp(10_000_000_000), action_type="OBSERVE",
                                map_ref=map_ref, T_map_from_target_ar=prob.candidate_poses[proposal.action.j],
                                movement_supported=True)
        sample = GuidanceSample(
            plan=plan_ref, frame_id="f1", timestamp=_tp(1_000_000_000), now=_tp(1_010_000_000),
            camera_session_epoch_id="c1", calibration_epoch_id="cal1", tracking_state="TRACKING", stable=False,
            map_ref=map_ref, T_map_from_current_ar=T_cur, up_map=np.array([0., 1., 0.]),
            metric_valid=True, pose_associated=True, movement_confirmed=True,
        )
        wrong_target = replace(target, T_map_from_target_ar=T_cur)
        feedback, _ = loop.step_guidance(target=wrong_target, sample=sample)
        self.assertEqual(feedback.reason, "guidance_pose_mismatch")
        self.assertEqual(loop.budget.active_reservations[0].state, ReservationState.RESERVED)
        fb, _ = loop.step_guidance(target=target, sample=sample)
        self.assertEqual(fb.state, "GUIDING")
        # Active reservation MUST have transitioned to IN_FLIGHT once guidance execution started
        self.assertEqual(loop.budget.active_reservations[0].state, ReservationState.IN_FLIGHT)
        self.assertTrue(loop.budget.active_reservations[0].started)


if __name__ == "__main__":
    unittest.main()
