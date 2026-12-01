"""Comprehensive offline tests for dev-b modules B06 through B15."""

import json
import math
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
from algorithms.guidance.multi_device_guard import (
    MultiDeviceEnvelope,
    MultiDeviceGuidanceGuard,
)
from algorithms.planning.adapter import (
    ApprovedEdge,
    PlannerAdapter,
    VisualObservation,
    ceil_mm,
    ceil_ms,
)
from algorithms.planning.budget_adapter import BudgetAdapter
from algorithms.planning.multi_device import (
    CameraRole,
    DeviceContext,
    MultiDeviceRolePlanner,
)
from algorithms.planning.probabilistic import (
    CalibrationGate,
    ProbabilisticPolicyRouter,
    replay_episode,
)
from algorithms.planning.single_device_loop import CaptureAuthorityReceipt, SingleDeviceLoop
from algorithms.spatial.candidates import (
    EvidenceStatus,
    filter_and_rank_candidates,
    generate_adjacent_candidates,
)
from algorithms.spatial.geometry import make_transform
from experiments.planning.experiment_runner import (
    AblationConfig,
    ExperimentConfig,
    run_experiment_trial,
)


def _tp(ns: int, clock_id: str = "clk0") -> dict:
    return {"ns": str(ns), "domain": "DEVICE_MONOTONIC", "clock_id": clock_id}


def _guidance_config(metric_enabled: bool = True) -> GuidanceConfig:
    return GuidanceConfig(
        position=HysteresisConfig(enter=0.15, exit=0.05),
        rotation=HysteresisConfig(enter=0.15, exit=0.05),
        position_filter=FilterConfig(min_cutoff_hz=1.5, beta=0.05, derivative_cutoff_hz=1.0),
        rotation_filter=FilterConfig(min_cutoff_hz=1.5, beta=0.05, derivative_cutoff_hz=1.0),
        hold_ns=200_000_000,
        max_gap_ns=500_000_000,
        max_age_ns=500_000_000,
        readiness_ttl_ns=500_000_000,
        metric_guidance_enabled=metric_enabled,
    )


def _support_square(half: float = 3.0) -> np.ndarray:
    return np.array(
        [[-half, 0.0, -half], [half, 0.0, -half], [half, 0.0, half], [-half, 0.0, half]],
        dtype=np.float64,
    )


class _DummyOracle:
    def __init__(self, scores, features, fail_indices=()):
        self.scores = list(scores)
        self.features = np.asarray(features, dtype=float)
        self.fail_indices = set(fail_indices)

    def observe(self, j, attempt):
        if j in self.fail_indices:
            return None, None
        return float(self.scores[j]), self.features.copy()

    def capture(self, j):
        return float(self.scores[j])


class TestB06Candidates(unittest.TestCase):
    def test_2d_fallback_when_metric_unavailable(self):
        cands = generate_adjacent_candidates(
            T_map_from_current_ar=None,
            subject_contact_m=None,
            metric_valid=False,
            tracking_state="LIMITED",
        )
        self.assertEqual(len(cands), 1)
        self.assertEqual(cands[0].mode, "2D")
        self.assertEqual(cands[0].status, EvidenceStatus.UNKNOWN)
        self.assertFalse(cands[0].auto_move_allowed)
        self.assertFalse(cands[0].movement_supported)

    def test_hard_constraints_and_unknown_support(self):
        T_cur = make_transform(np.eye(3), np.array([0.0, 1.5, 2.5]))
        subj = np.array([0.0, 0.0, 0.0])
        # Without support polygon, non-zero moves must be UNKNOWN
        cands_unknown = generate_adjacent_candidates(
            T_map_from_current_ar=T_cur,
            subject_contact_m=subj,
            metric_valid=True,
            tracking_state="TRACKING",
            lateral_steps_m=(0.0, 0.5),
            depth_steps_m=(0.0,),
        )
        by_id = {c.offset_right_m: c for c in cands_unknown}
        self.assertEqual(by_id[0.0].status, EvidenceStatus.SUPPORTED)
        self.assertEqual(by_id[0.5].status, EvidenceStatus.UNKNOWN)
        self.assertFalse(by_id[0.5].auto_move_allowed)

        # With tight support polygon, far move becomes INVALID
        cands_sup = generate_adjacent_candidates(
            T_map_from_current_ar=T_cur,
            subject_contact_m=subj,
            metric_valid=True,
            tracking_state="TRACKING",
            support_vertices_m=_support_square(2.8),
            plane_normal=np.array([0.0, 1.0, 0.0]),
            lateral_steps_m=(0.0, 0.5),
            depth_steps_m=(0.0, -1.0),  # moves to z=3.5 -> outside [-2.8, 2.8]
        )
        ranked = filter_and_rank_candidates(cands_sup)
        self.assertTrue(all(c.status == EvidenceStatus.SUPPORTED for c in ranked))
        self.assertTrue(all(c.hard_constraints_passed for c in ranked))


class TestB07Adapter(unittest.TestCase):
    def test_ceiling_rounding_approved_edges_and_nan_features(self):
        self.assertEqual(ceil_mm(0.1231), 124)
        self.assertEqual(ceil_ms(0.5001), 501)

        T_cur = make_transform(np.eye(3), np.array([0.0, 1.5, 2.5]))
        cands = generate_adjacent_candidates(
            T_map_from_current_ar=T_cur,
            subject_contact_m=np.array([0.0, 0.0, 0.0]),
            metric_valid=True,
            tracking_state="TRACKING",
            support_vertices_m=_support_square(4.0),
            plane_normal=np.array([0.0, 1.0, 0.0]),
            lateral_steps_m=(-0.5, 0.0, 0.5),
            depth_steps_m=(0.0,),
        )
        cur_id = [c.candidate_id for c in cands if c.offset_right_m == 0.0][0]
        right_id = [c.candidate_id for c in cands if c.offset_right_m == 0.5][0]
        left_id = [c.candidate_id for c in cands if c.offset_right_m == -0.5][0]

        adapter = PlannerAdapter()
        prob = adapter.build(
            candidates=cands,
            current_candidate_id=cur_id,
            remaining_budget=[3, 5000, 10000, 2, 2],
            approved_edges=[ApprovedEdge(cur_id, right_id, distance_m=0.5001, duration_s=1.0001)],
            observations={
                cur_id: VisualObservation(cur_id, quality_score=0.62, attributes=(0.7, None, 0.6, 0.8, None), observed=True),
                right_id: VisualObservation(right_id, attributes=(0.9, 0.85, 0.8, 0.85, 0.8)),
            },
        )
        i_cur = prob.id_to_index[cur_id]
        i_right = prob.id_to_index[right_id]
        i_left = prob.id_to_index[left_id]

        # Approved edge enabled with ceiling mm/ms; unapproved left edge disabled
        self.assertTrue(prob.model.allowed[i_cur, i_right])
        self.assertFalse(prob.model.allowed[i_cur, i_left])
        self.assertEqual(int(prob.model.move[i_cur, i_right, 1]), 501)
        self.assertEqual(int(prob.model.move[i_cur, i_right, 2]), 1001)

        # Unknown attributes must remain NaN, never zero-filled
        self.assertTrue(np.isnan(prob.state.features[i_cur, 1]))
        self.assertTrue(np.isnan(prob.state.features[i_cur, 4]))

        action = adapter.propose(prob, strategy="CGLS")
        self.assertEqual(action.kind, "OBSERVE")
        self.assertEqual(action.j, i_right)


class TestB11BudgetAdapter(unittest.TestCase):
    def test_failed_cost_charged_and_single_final_capture(self):
        ledger = BudgetAdapter([3, 3000, 10000, 2, 2], intent_id="portrait_01", epoch=1)
        ledger.reserve("r1", "s1", "OBSERVE", [1, 500, 1500, 0, 0])
        # Failed observation STILL deducts actual spent cost
        rem = ledger.settle("r1", [1, 500, 1500, 0, 0], succeeded=False, reason="obs_failed")
        self.assertEqual(rem.tolist(), [2, 2500, 8500, 2, 2])

        # Reserve and commit formal final capture
        ledger.reserve("r2", "s2", "CAPTURE", [0, 0, 600, 0, 0])
        ledger.settle("r2", [0, 0, 600, 0, 0], succeeded=True)
        self.assertTrue(ledger.final_capture_committed)

        # Second formal capture in the same round MUST be rejected
        with self.assertRaises(ValueError):
            ledger.reserve("r3", "s3", "CAPTURE", [0, 0, 600, 0, 0])

        # Pending reservation cancelled cleanly on epoch invalidation
        ledger.reserve("r4", "s4", "OBSERVE", [1, 300, 1000, 0, 0])
        cancelled = ledger.invalidate_epoch(new_intent_id="portrait_02")
        self.assertEqual(cancelled, 1)
        self.assertEqual(ledger.epoch, 2)
        self.assertEqual(ledger.intent_id, "portrait_02")
        self.assertEqual(ledger.reserved_total.tolist(), [0, 0, 0, 0, 0])


class TestB09AndB15ProbabilisticAndExperiment(unittest.TestCase):
    def _build_problem(self):
        T_cur = make_transform(np.eye(3), np.array([0.0, 1.5, 2.5]))
        cands = generate_adjacent_candidates(
            T_map_from_current_ar=T_cur,
            subject_contact_m=np.array([0.0, 0.0, 0.0]),
            metric_valid=True,
            tracking_state="TRACKING",
            support_vertices_m=_support_square(4.0),
            plane_normal=np.array([0.0, 1.0, 0.0]),
            lateral_steps_m=(-0.5, 0.0, 0.5),
            depth_steps_m=(0.0,),
        )
        ids = [c.candidate_id for c in cands]
        edges = [
            ApprovedEdge(ids[1], ids[0], 0.5, 1.0),
            ApprovedEdge(ids[1], ids[2], 0.5, 1.0),
            ApprovedEdge(ids[0], ids[1], 0.5, 1.0),
            ApprovedEdge(ids[2], ids[1], 0.5, 1.0),
        ]
        obs = {
            ids[0]: VisualObservation(ids[0], attributes=(0.8, 0.8, 0.8, 0.8, 0.8)),
            ids[1]: VisualObservation(ids[1], quality_score=0.55, attributes=(0.55, 0.55, 0.55, 0.55, 0.55), observed=True),
            ids[2]: VisualObservation(ids[2], attributes=(0.9, 0.9, 0.9, 0.9, 0.9)),
        }
        return PlannerAdapter().build(
            candidates=cands,
            current_candidate_id=ids[1],
            remaining_budget=[3, 5000, 15000, 2, 2],
            approved_edges=edges,
            observations=obs,
            prior_means={ids[0]: 0.72, ids[1]: 0.55, ids[2]: 0.85},
        )

    def test_calibration_gate_and_replay(self):
        prob = self._build_problem()
        closed_router = ProbabilisticPolicyRouter(gate=CalibrationGate())
        prop = closed_router.propose(prob.model, prob.state, policy_name="DVAPS")
        self.assertEqual(prop.executed_policy, "CGLS")
        self.assertEqual(prop.fallback_reason, "CALIBRATION_GATE_CLOSED")

        open_gate = CalibrationGate(True, True, True, True, True)
        open_router = ProbabilisticPolicyRouter(gate=open_gate, max_latency_ms=5000.0)
        oracle = _DummyOracle([0.70, 0.55, 0.88], prob.state.features)
        rep = replay_episode(prob.model, prob.state, oracle, router=open_router, policy_name="DVAPS")
        self.assertEqual(rep["status"], "CAPTURED")
        self.assertGreaterEqual(rep["latency_p50_ms"], 0.0)

    def test_b15_locked_policies_and_real_device_gate(self):
        prob = self._build_problem()
        oracle = _DummyOracle([0.70, 0.55, 0.88], prob.state.features)

        # Uncalibrated probabilistic policy on real_device MUST be blocked
        with self.assertRaises(PermissionError):
            run_experiment_trial(
                prob.model,
                prob.state,
                oracle,
                ExperimentConfig(policy="DVAPS", real_device=True, gate=CalibrationGate()),
            )
        with self.assertRaisesRegex(ValueError, "device execution ledger"):
            run_experiment_trial(prob.model, prob.state, oracle, ExperimentConfig(policy="DIRECT", real_device=True))

        with tempfile.TemporaryDirectory() as td:
            trace_file = Path(td) / "trace.jsonl"
            for pol in ("DIRECT", "CGLS", "RANDOM_2D", "NEI", "DVAPS"):
                rec = run_experiment_trial(
                    prob.model,
                    prob.state,
                    oracle,
                    ExperimentConfig(
                        policy=pol,
                        seed=123,
                        real_device=False,
                        ablation=AblationConfig(ignore_failure_prob=(pol == "NEI")),
                    ),
                    trial_id=f"t_{pol}",
                    trace_path=trace_file,
                )
                self.assertIn(rec["status"], ("CAPTURED", "SAVED"))
                if pol == "RANDOM_2D":
                    self.assertEqual(rec["used"][1], 0)
                    self.assertTrue(all(row["j"] == prob.state.pos for row in rec["trace"]))
            lines = trace_file.read_text(encoding="utf-8").strip().splitlines()
            self.assertEqual(len(lines), 5)
            parsed = json.loads(lines[0])
            self.assertEqual(parsed["policy"], "DIRECT")


class TestB10B13B14LoopsAndMultiDevice(unittest.TestCase):
    def test_single_device_loop_dedup_and_capture(self):
        T_cur = make_transform(np.eye(3), np.array([0.0, 1.5, 2.5]))
        cands = generate_adjacent_candidates(
            T_map_from_current_ar=T_cur,
            subject_contact_m=np.array([0.0, 0.0, 0.0]),
            metric_valid=True,
            tracking_state="TRACKING",
            support_vertices_m=_support_square(4.0),
            plane_normal=np.array([0.0, 1.0, 0.0]),
            lateral_steps_m=(0.0, 0.5),
            depth_steps_m=(0.0,),
        )
        cur_id, right_id = cands[0].candidate_id, cands[1].candidate_id
        prob = PlannerAdapter().build(
            candidates=cands,
            current_candidate_id=cur_id,
            remaining_budget=[3, 5000, 15000, 2, 2],
            approved_edges=[ApprovedEdge(cur_id, right_id, 0.5, 1.0)],
            observations={
                cur_id: VisualObservation(cur_id, quality_score=0.5, attributes=(0.5, 0.5, 0.5, 0.5, 0.5), observed=True),
                right_id: VisualObservation(right_id, attributes=(0.9, 0.9, 0.9, 0.9, 0.9)),
            },
        )
        loop = SingleDeviceLoop(
            problem=prob,
            budget=BudgetAdapter([3, 5000, 15000, 2, 2], intent_id="single_01"),
            guidance=GuidanceController(_guidance_config()),
            router=ProbabilisticPolicyRouter(),
            session_id="sess_1",
            plan_id="plan_1",
            device_id="dev_b",
            production_mode=False,
        )
        step1, prop1 = loop.propose_step(policy_name="CGLS")
        self.assertEqual(prop1.action.kind, "OBSERVE")
        rec1 = loop.apply_confirmed_observation(
            step_id=step1,
            frame_id="f_001",
            quality_score=0.88,
            features=prob.state.features,
            arrived=True,
            guidance_latency_ms=4.2,
        )
        self.assertEqual(rec1.status, "OBSERVED")
        # Duplicate receipt MUST fail (never double-count)
        with self.assertRaises(ValueError):
            loop.apply_confirmed_observation(
                step_id=step1, frame_id="f_001", quality_score=0.88, features=prob.state.features
            )

        step2, prop2 = loop.propose_step(policy_name="DIRECT")
        self.assertEqual(prop2.action.kind, "CAPTURE")
        rec2 = loop.finalize_capture(step_id=step2, succeeded=True, guidance_latency_ms=2.1, authority_receipt=CaptureAuthorityReceipt.offline_simulation(plan_id="plan_1", step_id=step2))
        self.assertEqual(rec2.status, "CAPTURED")
        stats = loop.latency_summary()
        self.assertEqual(stats["count"], 2.0)

    def test_b13_two_device_roles_and_invalidation(self):
        planner = MultiDeviceRolePlanner()
        T_wide = make_transform(np.eye(3), np.array([0.0, 1.5, 3.2]))
        T_tele = make_transform(np.eye(3), np.array([0.5, 1.5, 1.6]))
        subj = np.array([0.0, 0.0, 0.0])
        sup = _support_square(5.0)
        n = np.array([0.0, 1.0, 0.0])

        d_wide = DeviceContext("dev_1", None, T_wide, subj, True, "TRACKING", (0.5, 0.5), 24.0, sup, n)
        d_tele = DeviceContext("dev_2", None, T_tele, subj, True, "TRACKING", (0.5, 0.4), 50.0, sup, n)

        proposal = planner.propose_two_device_assignment([d_wide, d_tele])
        self.assertEqual(proposal.assignments["dev_1"], CameraRole.FULL_BODY)
        self.assertEqual(proposal.assignments["dev_2"], CameraRole.CLOSE_UP)

        # Role switch must invalidate previous plan
        b1 = planner.build_role_candidates(d_wide, CameraRole.FULL_BODY)
        b2 = planner.build_role_candidates(d_wide, CameraRole.CLOSE_UP)
        self.assertTrue(b2.invalidated_previous)
        self.assertGreater(b2.plan_revision, b1.plan_revision)

    def test_b14_multi_device_guidance_guard(self):
        ctrl = GuidanceController(_guidance_config(metric_enabled=False))
        guard = MultiDeviceGuidanceGuard(ctrl, local_device_id="dev_b")
        plan = PlanRef("s1", "p1", 1, "st1", "dev_b", 1, 1)
        target = GuidanceTarget(plan=plan, deadline=_tp(10_000_000_000), action_type="2D_GUIDE", mode="2D")
        sample = GuidanceSample(
            plan=plan,
            frame_id="f1",
            timestamp=_tp(1_000_000_000),
            now=_tp(1_010_000_000),
            camera_session_epoch_id="cam1",
            calibration_epoch_id="cal1",
            tracking_state="TRACKING",
            stable=True,
        )

        # Unauthorized subject pose prompt blocked
        fb_unauth = guard.update(
            envelope=MultiDeviceEnvelope(
                local_device_id="dev_b",
                actor_device_id="dev_b",
                assigned_role=CameraRole.FULL_BODY,
                expected_role=CameraRole.FULL_BODY,
                subject_action_owner_id="dev_a",
                requires_subject_action=True,
                connected=True,
            ),
            target=target,
            sample=sample,
        )
        self.assertEqual(fb_unauth.state, "REJECTED")
        self.assertEqual(fb_unauth.reason, "subject_action_owner_unauthorized")

        # Disconnect stops immediately (fresh plan_revision=2)
        plan2 = PlanRef("s1", "p1", 2, "st2", "dev_b", 1, 1)
        target2 = GuidanceTarget(plan=plan2, deadline=_tp(10_000_000_000), action_type="2D_GUIDE", mode="2D")
        sample2 = GuidanceSample(
            plan=plan2, frame_id="f2", timestamp=_tp(1_020_000_000), now=_tp(1_030_000_000),
            camera_session_epoch_id="cam1", calibration_epoch_id="cal1", tracking_state="TRACKING", stable=True,
        )
        fb_disc = guard.update(
            envelope=MultiDeviceEnvelope(
                local_device_id="dev_b",
                actor_device_id="dev_b",
                assigned_role=CameraRole.FULL_BODY,
                expected_role=CameraRole.FULL_BODY,
                subject_action_owner_id="dev_b",
                requires_subject_action=False,
                connected=False,
            ),
            target=target2,
            sample=sample2,
        )
        self.assertEqual(fb_disc.state, "FAILED")
        self.assertEqual(fb_disc.reason, "disconnected")

        # Authorized 2D target succeeds on new plan_revision=3
        plan3 = PlanRef("s1", "p1", 3, "st3", "dev_b", 1, 1)
        target3 = GuidanceTarget(plan=plan3, deadline=_tp(10_000_000_000), action_type="2D_GUIDE", mode="2D")
        sample3 = GuidanceSample(
            plan=plan3, frame_id="f3", timestamp=_tp(1_040_000_000), now=_tp(1_050_000_000),
            camera_session_epoch_id="cam1", calibration_epoch_id="cal1", tracking_state="TRACKING", stable=True,
        )
        fb_ok = guard.update(
            envelope=MultiDeviceEnvelope(
                local_device_id="dev_b",
                actor_device_id="dev_b",
                assigned_role=CameraRole.FULL_BODY,
                expected_role=CameraRole.FULL_BODY,
                subject_action_owner_id="dev_b",
                requires_subject_action=True,
                connected=True,
            ),
            target=target3,
            sample=sample3,
        )
        self.assertEqual(fb_ok.state, "GUIDING")


if __name__ == "__main__":
    unittest.main()
