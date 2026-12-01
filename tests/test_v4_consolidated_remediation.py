"""V5 Consolidated TDD reproduction tests covering F01/F02/F03/F05/F06/F07/F08/F09/F10."""

from dataclasses import replace
import math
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
from algorithms.guidance.multi_device_guard import (
    MultiDeviceEnvelope,
    MultiDeviceGuidanceGuard,
)
from algorithms.planning.adapter import ApprovedEdge, PlannerAdapter, VisualObservation
from algorithms.planning.budget_adapter import BudgetAdapter, ReservationState
from algorithms.planning.multi_device import CameraRole, DeviceContext, MultiDeviceRolePlanner
from algorithms.planning.probabilistic import CalibrationGate, ProbabilisticPolicyRouter
from algorithms.planning.runtime_config import RuntimePolicySwitch
from algorithms.planning.single_device_loop import CaptureAuthorityReceipt, SingleDeviceLoop
from algorithms.spatial.candidates import (
    CandidateConstraintConfig,
    EvidenceStatus,
    generate_adjacent_candidates,
)
from algorithms.spatial.geometry import make_transform, rotation_x
from experiments.analysis import (
    TrialOutcome,
    compare_paired_policies,
    pareto_frontier,
    summarize_policies,
)
from experiments.planning.ledger_reconciler import (
    ExecutionLogRow,
    ExternalLedgerRow,
    reconcile_with_external_ledger,
)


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


def _make_prod_loop() -> SingleDeviceLoop:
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
        budget=BudgetAdapter([3, 5000, 15000, 2, 2], intent_id="i1"),
        guidance=GuidanceController(_gcfg()),
        router=ProbabilisticPolicyRouter(),
        session_id="sess_1",
        plan_id="plan_1",
        device_id="dev_b",
        production_mode=True,
    )


class TestStage2SafetyLoopAuth(unittest.TestCase):
    def test_f05_r01_r05_production_blocks_unstarted_and_missing_actual_cost(self):
        loop = _make_prod_loop()
        step1, _ = loop.propose_step(policy_name="CGLS")
        # F05-R01: RESERVED (not IN_FLIGHT) cannot be settled in production mode
        with self.assertRaises(RuntimeError):
            loop.apply_confirmed_observation(
                step_id=step1, frame_id="f1", quality_score=None, features=None,
                arrived=True, actual_cost=[1, 500, 1000, 0, 0],
            )
        # F05-R05: even after begin_execution, actual_cost=None is forbidden in production
        loop.begin_execution(step1)
        with self.assertRaises(ValueError):
            loop.apply_confirmed_observation(
                step_id=step1, frame_id="f1", quality_score=0.8, features=loop.state.features,
                arrived=True, actual_cost=None,
            )

    def test_f05_r02_foreign_step_guidance_cannot_mark_active_reservation_in_flight(self):
        loop = _make_prod_loop()
        step1, _ = loop.propose_step(policy_name="CGLS")
        foreign_plan = replace(loop.current_plan_ref(step1), step_id="foreign_step")
        target = GuidanceTarget(plan=foreign_plan, deadline=_tp(10_000_000_000), action_type="2D_GUIDE", mode="2D")
        sample = GuidanceSample(
            plan=foreign_plan, frame_id="f1", timestamp=_tp(1_000_000_000), now=_tp(1_010_000_000),
            camera_session_epoch_id="c1", calibration_epoch_id="cal1", tracking_state="TRACKING", stable=False,
        )
        fb, _ = loop.step_guidance(target=target, sample=sample)
        self.assertEqual(fb.state, "STALE")
        self.assertEqual(loop.budget.active_reservations[0].state, ReservationState.RESERVED)

    def test_f05_r03_r06_late_receipt_requires_relocalization_and_appends_record(self):
        loop = _make_prod_loop()
        step1, _ = loop.propose_step(policy_name="CGLS")
        loop.begin_execution(step1)
        loop.invalidate_and_reset(new_intent_id="i2")
        before_records = len(loop.records)
        loop.settle_late_receipt(step_id=step1, actual_cost=[1, 400, 900, 0, 0], succeeded=False)
        # F05-R06: late settlement appended to execution records
        self.assertEqual(len(loop.records), before_records + 1)
        # F05-R03: physical position must be re-confirmed before proposing new step
        self.assertTrue(loop.relocalization_required)
        with self.assertRaises(RuntimeError):
            loop.propose_step(policy_name="CGLS")
        loop.relocalize(loop.problem.candidate_ids[0])
        with self.assertRaisesRegex(RuntimeError, "Intent changed"):
            loop.propose_step(policy_name="CGLS")

    def test_started_step_with_confirmed_zero_spend_can_cancel(self):
        loop = _make_prod_loop()
        step, _ = loop.propose_step(policy_name="CGLS")
        loop.begin_execution(step)
        plan = loop.current_plan_ref(step)
        target = GuidanceTarget(plan, _tp(2_000), action_type="STOP", mode="2D")
        sample = GuidanceSample(plan, "cancel", _tp(1_000), _tp(1_010), "cam", "cal", cancelled=True)
        feedback, _ = loop.step_guidance(target=target, sample=sample, confirmed_zero_spend=True)
        self.assertEqual(feedback.state, "REJECTED")
        self.assertEqual(loop.budget.active_reservations, ())
        self.assertEqual(loop.budget.settled_total.tolist(), [0, 0, 0, 0, 0])

    def test_unconfirmed_candidate_charges_spend_without_updating_position(self):
        loop = _make_prod_loop()
        before = loop.state
        step, _ = loop.propose_step(policy_name="CGLS")
        loop.begin_execution(step)
        record = loop.apply_confirmed_observation(
            step_id=step, frame_id="frame", quality_score=0.9, features=before.features,
            arrived=True, actual_candidate_id=loop.problem.candidate_ids[before.pos],
            actual_cost=(1, 80, 700, 0, 0),
        )
        self.assertEqual(record.status, "UNKNOWN_ARRIVAL")
        self.assertEqual(loop.state.pos, before.pos)
        self.assertEqual(loop.state.observed, before.observed)
        self.assertEqual(loop.budget.settled_total.tolist(), [1, 80, 700, 0, 0])

    def test_f07_r01_r02_r04_strict_auth_and_no_epoch_bump_before_identity_check(self):
        ctrl = GuidanceController(_gcfg())
        guard = MultiDeviceGuidanceGuard(ctrl, local_device_id="dev_b", strict_production_auth=True)
        plan_hi = PlanRef("s1", "p1", 1, "st1", "dev_other", 99, 99)
        target_hi = GuidanceTarget(plan=plan_hi, deadline=_tp(10_000_000_000), action_type="2D_GUIDE", mode="2D")
        sample_hi = GuidanceSample(
            plan=plan_hi, frame_id="f1", timestamp=_tp(1_000_000_000), now=_tp(1_010_000_000),
            camera_session_epoch_id="c1", calibration_epoch_id="cal1", tracking_state="TRACKING", stable=True,
        )
        # F07-R04: unauthorized actor with epoch=99 MUST NOT advance high-water mark!
        fb_spoof = guard.update(
            envelope=MultiDeviceEnvelope(
                "dev_b", "dev_other", CameraRole.FULL_BODY, CameraRole.FULL_BODY, "dev_b",
                False, True, authority_epoch=99, membership_epoch=99, expires_at_ns=9_000_000_000, now_ns=1_010_000_000,
            ),
            target=target_hi, sample=sample_hi,
        )
        self.assertEqual(fb_spoof.state, "REJECTED")

        # Legitimate epoch=1 on dev_b MUST still succeed after spoofed epoch=99!
        plan_ok = PlanRef("s1", "p1", 2, "st2", "dev_b", 1, 1)
        target_ok = GuidanceTarget(plan=plan_ok, deadline=_tp(10_000_000_000), action_type="2D_GUIDE", mode="2D")
        sample_ok = GuidanceSample(
            plan=plan_ok, frame_id="f2", timestamp=_tp(1_020_000_000), now=_tp(1_030_000_000),
            camera_session_epoch_id="c1", calibration_epoch_id="cal1", tracking_state="TRACKING", stable=True,
        )
        fb_ok = guard.update(
            envelope=MultiDeviceEnvelope(
                "dev_b", "dev_b", CameraRole.FULL_BODY, CameraRole.FULL_BODY, "dev_b",
                False, True, authority_epoch=1, membership_epoch=1, expires_at_ns=9_000_000_000, now_ns=1_030_000_000,
            ),
            target=target_ok, sample=sample_ok,
        )
        self.assertEqual(fb_ok.state, "GUIDING")

        # F07-R01/R02: missing independent epoch/expiry fails closed in strict mode
        plan_missing = PlanRef("s1", "p1", 3, "st3", "dev_b", 1, 1)
        fb_miss = guard.update(
            envelope=MultiDeviceEnvelope("dev_b", "dev_b", CameraRole.FULL_BODY, CameraRole.FULL_BODY, "dev_b"),
            target=GuidanceTarget(plan=plan_missing, deadline=_tp(10_000_000_000), action_type="2D_GUIDE", mode="2D"),
            sample=GuidanceSample(
                plan=plan_missing, frame_id="f3", timestamp=_tp(1_040_000_000), now=_tp(1_050_000_000),
                camera_session_epoch_id="c1", calibration_epoch_id="cal1", tracking_state="TRACKING", stable=True,
            ),
        )
        self.assertEqual(fb_miss.state, "STALE")


class TestStage3GeometryCandidatesRoles(unittest.TestCase):
    def test_f01_r02_pitched_camera_moves_parallel_to_ground_plane(self):
        # Camera pitched down 30 deg: moving forward along ground must keep Y constant!
        T_pitched = make_transform(rotation_x(-math.radians(30.0)), np.array([0.0, 1.5, 2.5]))
        sup = np.array([[-4., 0., -4.], [4., 0., -4.], [4., 0., 4.], [-4., 0., 4.]])
        cands = generate_adjacent_candidates(
            T_map_from_current_ar=T_pitched,
            subject_contact_m=np.zeros(3),
            metric_valid=True,
            tracking_state="TRACKING",
            support_vertices_m=sup,
            plane_normal=np.array([0., 1., 0.]),
            lateral_steps_m=(0.0,),
            depth_steps_m=(0.5,),
        )
        # Target camera height Y must stay 1.5 (parallel to ground), not dive to 1.25!
        self.assertAlmostEqual(float(cands[0].T_map_from_target_ar[1, 3]), 1.5, places=6)

    def test_f02_r03_r04_missing_subject_has_no_quality_score_and_behind_camera_is_invalid(self):
        T_cur = make_transform(np.eye(3), np.array([0.0, 1.5, 2.5]))
        sup = np.array([[-4., 0., -4.], [4., 0., -4.], [4., 0., 4.], [-4., 0., 4.]])
        # F02-R04: without subject_contact_m, quality_evidence_available must be False & score None
        cands_no_subj = generate_adjacent_candidates(
            T_map_from_current_ar=T_cur,
            subject_contact_m=None,
            metric_valid=True,
            tracking_state="TRACKING",
            support_vertices_m=sup,
            plane_normal=np.array([0., 1., 0.]),
            lateral_steps_m=(0.0,),
            depth_steps_m=(0.0,),
        )
        self.assertFalse(cands_no_subj[0].quality_evidence_available)
        self.assertIsNone(cands_no_subj[0].score)

        # F02-R03: subject behind virtual camera (+Z in C_AR) -> projection fails -> INVALID
        cands_behind = generate_adjacent_candidates(
            T_map_from_current_ar=T_cur,
            subject_contact_m=np.array([0.0, 0.0, 5.0]),
            metric_valid=True,
            tracking_state="TRACKING",
            support_vertices_m=sup,
            plane_normal=np.array([0., 1., 0.]),
            lateral_steps_m=(0.0,),
            depth_steps_m=(0.0,),
        )
        self.assertEqual(cands_behind[0].status, EvidenceStatus.INVALID)

    def test_f06_r01_r03_budget_filters_before_ranking_and_map_ref_required_in_strict(self):
        planner = MultiDeviceRolePlanner(require_valid_map_ref=True)
        T_wide = make_transform(np.eye(3), np.array([0.0, 1.5, 3.2]))
        sup = np.array([[-5., 0., -5.], [5., 0., -5.], [5., 0., 5.], [-5., 0., 5.]])
        n = np.array([0., 1., 0.])
        # Missing map_ref in strict mode -> not METRIC_FEASIBLE
        d_no_map = DeviceContext("d0", None, T_wide, np.zeros(3), True, "TRACKING", (0.5, 0.5), 24.0, sup, n)
        est_no_map = planner.evaluate_device_for_role(d_no_map, CameraRole.FULL_BODY)
        self.assertNotEqual(est_no_map.feasibility, "METRIC_FEASIBLE")

        # Valid map_ref + tight distance budget (0mm move allowed -> zero-move candidate still feasible!)
        mref = MapRef("d0", "ds0", "ar0", "m0", "a0")
        d_tight = DeviceContext(
            "d0", mref, T_wide, np.zeros(3), True, "TRACKING", (0.5, 0.5), 24.0, sup, n,
            remaining_budget_5d=(1, 0, 2000, 0, 0),
        )
        est_tight = planner.evaluate_device_for_role(d_tight, CameraRole.FULL_BODY)
        self.assertEqual(est_tight.feasibility, "METRIC_FEASIBLE")


class TestStage4ProbabilisticStatsConfig(unittest.TestCase):
    def test_f08_r02_calibration_gate_rejects_non_bool_strings(self):
        with self.assertRaises(TypeError):
            CalibrationGate(*(["false"] * 5))  # type: ignore[arg-type]

    def test_f09_r02_r03_r04_pareto_dominance_missing_pairs_and_conditional_quality(self):
        # F09-R02: same-cost lower-utility A must be dominated by B
        o_a = TrialOutcome("1", "c1", "A", 0.2, 1.0, True, False)
        o_b = TrialOutcome("1", "c1", "B", 0.9, 1.0, True, False)
        front = pareto_frontier([o_a, o_b])
        self.assertEqual([pt["policy"] for pt in front], ["B"])

        # F09-R04: failed trial with a quality_score must NOT be included in mean_conditional_quality
        o_fail = TrialOutcome("2", "c2", "A", 0.95, 1.0, False, True)
        summ = summarize_policies([o_a, o_fail])
        self.assertAlmostEqual(summ["A"].mean_conditional_quality, 0.2, places=6)

        # F09-R03: expected_pair_ids reports missing pairs explicitly
        res = compare_paired_policies([o_a, o_b], "A", "B", expected_pair_ids=["1", "2"])
        self.assertEqual(res.missing_pair_ids, ("2",))

    def test_f09_r06_ledger_reconciler_detects_missing_expected_steps(self):
        loc = [ExecutionLogRow("r1", "s1", "CGLS", "OBSERVE", "c1", 0.7, (1, 100, 500, 0, 0), (2, 900, 1500, 1, 1), True)]
        ext = [ExternalLedgerRow("r1", "s1", "OBSERVE", (1, 100, 500, 0, 0), False)]
        rep = reconcile_with_external_ledger(loc, ext, expected_step_keys=[("r1", "s1"), ("r1", "s2")])
        self.assertFalse(rep.passed)
        self.assertTrue(any(i.code == "MISSING_EXPECTED_STEP" for i in rep.issues))

    def test_f10_r01_runtime_switch_wires_single_device_loop(self):
        sw = RuntimePolicySwitch(default_policy="DIRECT", max_plan_latency_ms=25.0)
        loop = _make_prod_loop()
        wired = SingleDeviceLoop.from_runtime_switch(
            problem=loop.problem,
            budget=loop.budget,
            guidance_config=_gcfg(),
            switch=sw,
            session_id="s1",
            plan_id="p1",
            device_id="dev_b",
        )
        self.assertEqual(wired.router.max_latency_ms, 25.0)
        self.assertFalse(wired.model.allowed[0, 1])
        _, proposal = wired.propose_step(policy_name="NEI")
        self.assertEqual((proposal.action.kind, proposal.action.j), ("CAPTURE", 0))
        self.assertEqual(proposal.fallback_reason, "CALIBRATION_GATE_CLOSED")


if __name__ == "__main__":
    unittest.main()
