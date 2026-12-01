"""G1 TDD failing reproduction tests for F04 (Budget), F05 (Loop), and F07 (Auth Guard)."""

import unittest
import numpy as np

from algorithms.guidance.controller import (
    GuidanceConfig,
    GuidanceController,
    GuidanceSample,
    GuidanceTarget,
    PlanRef,
)
from algorithms.guidance.filtering import FilterConfig, HysteresisConfig
from algorithms.guidance.multi_device_guard import (
    MultiDeviceEnvelope,
    MultiDeviceGuidanceGuard,
)
from algorithms.planning.adapter import ApprovedEdge, PlannerAdapter, VisualObservation
from algorithms.planning.budget_adapter import BudgetAdapter
from algorithms.planning.multi_device import CameraRole
from algorithms.planning.probabilistic import ProbabilisticPolicyRouter
from algorithms.planning.single_device_loop import SingleDeviceLoop
from algorithms.spatial.candidates import generate_adjacent_candidates
from algorithms.spatial.geometry import make_transform


def _tp(ns: int) -> dict:
    return {"ns": str(ns), "domain": "DEVICE_MONOTONIC", "clock_id": "clk0"}


def _gcfg() -> GuidanceConfig:
    return GuidanceConfig(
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


class TestF04BudgetTransactions(unittest.TestCase):
    def test_overspend_with_concurrent_reservation_does_not_go_negative_and_records_halt(self):
        b = BudgetAdapter([2, 1000, 1000, 1, 1], intent_id="i1", epoch=1)
        b.reserve("r1", "s1", "OBSERVE", [1, 400, 200, 0, 0])
        b.reserve("r2", "s2", "OBSERVE", [1, 400, 200, 0, 0])
        # Actual cost of r1 is 800mm (exceeds 1000 - 400 reserved by r2)
        # Must NOT silently produce negative remaining; must record real spend & cancel/halt conflicting reservation
        rem = b.settle("r1", [1, 800, 200, 0, 0], succeeded=True)
        self.assertTrue(np.all(rem >= 0), f"Remaining went negative: {rem.tolist()}")
        self.assertEqual(b.settled_total.tolist(), [1, 800, 200, 0, 0])
        self.assertTrue(b.reconciliation_required)

    def test_failed_settle_preserves_reservation_and_invalid_epoch_preserves_state(self):
        b = BudgetAdapter([2, 1000, 1000, 1, 1], intent_id="i1", epoch=5)
        res = b.reserve("r1", "s1", "OBSERVE", [1, 400, 200, 0, 0])
        # Reservation cost must be immutable
        self.assertIsInstance(res.cost, tuple)
        # Invalid settle cost must NOT lose reservation
        with self.assertRaises(ValueError):
            b.settle("r1", [-1, 0, 0, 0, 0], succeeded=False)
        self.assertEqual(len(b.active_reservations), 1)
        # Invalid epoch regression must NOT wipe reservations
        with self.assertRaises(ValueError):
            b.invalidate_epoch(new_epoch=3)
        self.assertEqual(len(b.active_reservations), 1)

    def test_settled_reservation_id_cannot_be_reused(self):
        b = BudgetAdapter([3, 2000, 2000, 1, 1], intent_id="i1", epoch=1)
        b.reserve("r1", "s1", "OBSERVE", [1, 200, 200, 0, 0])
        b.settle("r1", [1, 200, 200, 0, 0], succeeded=True)
        with self.assertRaises(ValueError):
            b.reserve("r1", "s2", "OBSERVE", [1, 200, 200, 0, 0])


class TestF05SingleDeviceLoopSync(unittest.TestCase):
    def _make_loop(self):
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
        return SingleDeviceLoop(
            problem=prob,
            budget=BudgetAdapter([3, 5000, 15000, 2, 2], intent_id="s1"),
            guidance=GuidanceController(_gcfg()),
            router=ProbabilisticPolicyRouter(),
            session_id="sess",
            plan_id="plan",
            device_id="dev_b",
        )

    def test_actual_cost_syncs_to_planner_state_and_unknown_arrival_blocks_replan(self):
        loop = self._make_loop()
        step1, proposal = loop.propose_step(policy_name="CGLS")
        loop.begin_execution(step1)
        # Actual cost differs from predicted (e.g. 900mm instead of 500mm)
        loop.apply_confirmed_observation(
            step_id=step1,
            frame_id="f1",
            quality_score=0.82,
            features=loop.state.features,
            arrived=True,
            actual_candidate_id=loop.problem.candidate_ids[proposal.action.j],
            actual_cost=[1, 900, 1500, 0, 0],
        )
        # Planner state.B must match authoritative ledger remaining
        self.assertEqual(loop.state.B.tolist(), loop.budget.remaining.tolist())
        self.assertEqual(loop.state.pos, proposal.action.j)

    def test_unknown_arrival_blocks_subsequent_proposal_until_relocalized(self):
        loop = self._make_loop()
        step1, _ = loop.propose_step(policy_name="CGLS")
        loop.begin_execution(step1)
        loop.apply_confirmed_observation(
            step_id=step1,
            frame_id="f1",
            quality_score=None,
            features=None,
            arrived=False,
            actual_cost=[1, 500, 1000, 0, 0],
        )
        with self.assertRaises(RuntimeError):
            loop.propose_step(policy_name="CGLS")


class TestF07AuthorizationLifecycle(unittest.TestCase):
    def test_disconnect_and_role_change_permanently_invalidate_old_plan_until_new_epoch(self):
        ctrl = GuidanceController(_gcfg())
        guard = MultiDeviceGuidanceGuard(ctrl, local_device_id="dev_b")
        plan_v1 = PlanRef("s1", "p1", 1, "st1", "dev_b", 1, 1)
        target_v1 = GuidanceTarget(plan=plan_v1, deadline=_tp(10_000_000_000), action_type="2D_GUIDE", mode="2D")
        sample_v1 = GuidanceSample(
            plan=plan_v1, frame_id="f1", timestamp=_tp(1_000_000_000), now=_tp(1_010_000_000),
            camera_session_epoch_id="c1", calibration_epoch_id="cal1", tracking_state="TRACKING", stable=True,
        )
        # First disconnect -> FAILED
        fb1 = guard.update(
            envelope=MultiDeviceEnvelope("dev_b", "dev_b", CameraRole.FULL_BODY, CameraRole.FULL_BODY, "dev_b", False, False),
            target=target_v1,
            sample=sample_v1,
        )
        self.assertEqual(fb1.state, "FAILED")
        # Reconnect with SAME old plan_v1 -> MUST STILL BE REJECTED/STALE (cannot resume old plan!)
        sample_v1_next = GuidanceSample(
            plan=plan_v1, frame_id="f2", timestamp=_tp(1_050_000_000), now=_tp(1_060_000_000),
            camera_session_epoch_id="c1", calibration_epoch_id="cal1", tracking_state="TRACKING", stable=True,
        )
        fb2 = guard.update(
            envelope=MultiDeviceEnvelope("dev_b", "dev_b", CameraRole.FULL_BODY, CameraRole.FULL_BODY, "dev_b", False, True),
            target=target_v1,
            sample=sample_v1_next,
        )
        self.assertNotEqual(fb2.state, "GUIDING")
        self.assertIn(fb2.state, ("STALE", "REJECTED"))


if __name__ == "__main__":
    unittest.main()
