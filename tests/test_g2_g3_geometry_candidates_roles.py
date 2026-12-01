"""G2 & G3 TDD failing reproduction tests for F02 (Candidates/Adapter) and F06 (Multi-Device Roles)."""

import unittest
import numpy as np

from algorithms.planning.adapter import ApprovedEdge, PlannerAdapter, VisualObservation
from algorithms.planning.multi_device import CameraRole, DeviceContext, MultiDeviceRolePlanner
from algorithms.spatial.candidates import EvidenceStatus, generate_adjacent_candidates
from algorithms.spatial.geometry import make_transform


def _sup(half: float = 4.0) -> np.ndarray:
    return np.array([[-half, 0., -half], [half, 0., -half], [half, 0., half], [-half, 0., half]])


class TestF02CandidatesAndAdapter(unittest.TestCase):
    def test_left_and_right_virtual_viewpoints_produce_distinct_framing_projections(self):
        # Subject at origin, camera at (0, 1.5, 2.5) facing -Z.
        # Moving camera right (+X) shifts subject left in virtual image; moving left (-X) shifts subject right!
        T_cur = make_transform(np.eye(3), np.array([0.0, 1.5, 2.5]))
        subj = np.array([0.0, 0.0, 0.0])
        cands = generate_adjacent_candidates(
            T_map_from_current_ar=T_cur,
            subject_contact_m=subj,
            metric_valid=True,
            tracking_state="TRACKING",
            support_vertices_m=_sup(5.0),
            plane_normal=np.array([0., 1., 0.]),
            lateral_steps_m=(-0.6, 0.0, 0.6),
            depth_steps_m=(0.0,),
        )
        by_r = {c.offset_right_m: c for c in cands}
        # Left and right viewpoints MUST produce distinct projected framing offsets (not identical!)
        self.assertNotAlmostEqual(
            by_r[-0.6].framing_offset_norm[0],
            by_r[0.6].framing_offset_norm[0],
            places=3,
        )

    def test_adapter_rejects_approved_edge_from_unsupported_source(self):
        T_cur = make_transform(np.eye(3), np.array([0.0, 1.5, 2.5]))
        cands = generate_adjacent_candidates(
            T_map_from_current_ar=T_cur,
            subject_contact_m=np.zeros(3),
            metric_valid=True,
            tracking_state="TRACKING",
            support_vertices_m=_sup(2.6),  # current at z=2.5 is inside, z=3.5 is INVALID
            plane_normal=np.array([0., 1., 0.]),
            lateral_steps_m=(0.0,),
            depth_steps_m=(-1.0, 0.0),  # -1.0 moves backward to z=3.5 -> INVALID
        )
        inv_c = [c for c in cands if c.status != EvidenceStatus.SUPPORTED][0]
        cur_c = [c for c in cands if c.status == EvidenceStatus.SUPPORTED][0]
        prob = PlannerAdapter().build(
            candidates=cands,
            current_candidate_id=cur_c.candidate_id,
            remaining_budget=[2, 3000, 5000, 1, 1],
            approved_edges=[ApprovedEdge(inv_c.candidate_id, cur_c.candidate_id, 1.0, 1.0)],
        )
        i_inv = prob.id_to_index[inv_c.candidate_id]
        i_cur = prob.id_to_index[cur_c.candidate_id]
        # Edge originating from an INVALID source MUST NOT be enabled!
        self.assertFalse(prob.model.allowed[i_inv, i_cur])


class TestF06MultiDeviceRoles(unittest.TestCase):
    def test_propose_two_device_assignment_is_pure_without_mutating_state(self):
        planner = MultiDeviceRolePlanner()
        sup = _sup(5.0)
        n = np.array([0., 1., 0.])
        d0 = DeviceContext("d0", None, make_transform(np.eye(3), [0., 1.5, 3.2]), np.zeros(3), True, "TRACKING", (0.5, 0.5), 24.0, sup, n)
        d1 = DeviceContext("d1", None, make_transform(np.eye(3), [0.5, 1.5, 1.6]), np.zeros(3), True, "TRACKING", (0.5, 0.4), 50.0, sup, n)
        prop = planner.propose_two_device_assignment([d0, d1])
        self.assertEqual(prop.assignments["d0"], CameraRole.FULL_BODY)
        # Pure evaluation MUST NOT have mutated internal committed roles!
        self.assertEqual(planner._last_role, {})

    def test_infeasible_devices_do_not_return_positive_capability_or_valid_assignment(self):
        planner = MultiDeviceRolePlanner()
        # Both devices have metric_valid=False and tracking LOST -> cannot get positive metric capability
        d0 = DeviceContext("d0", None, None, None, False, "LOST", (0.5, 0.5), 24.0)
        d1 = DeviceContext("d1", None, None, None, False, "LOST", (0.5, 0.5), 50.0)
        est = planner.evaluate_device_for_role(d0, CameraRole.FULL_BODY)
        self.assertEqual(est.feasibility, "2D_ONLY")
        self.assertEqual(est.capability_score, 0.0)


if __name__ == "__main__":
    unittest.main()
