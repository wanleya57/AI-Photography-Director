"""B13 / F06: Two-device role-based candidate generation and AssignmentProposal.

Fixes V4 consolidated review findings:
- F06-R01: Filters SUPPORTED candidates against remaining_budget_5d BEFORE ranking
  and selecting the best candidate (budget-feasible first, then rank).
- F06-R03: Enforces valid MapRef binding when require_valid_map_ref=True.
"""

from dataclasses import dataclass
from enum import Enum
import math
from typing import Sequence

import numpy as np

from algorithms.guidance.controller import MapRef
from algorithms.planning.adapter import ceil_mm, ceil_ms
from algorithms.spatial.candidates import (
    CandidateConstraintConfig,
    EvidenceStatus,
    ViewpointCandidate,
    filter_and_rank_candidates,
    generate_adjacent_candidates,
)


class CameraRole(str, Enum):
    FULL_BODY = "FULL_BODY"
    CLOSE_UP = "CLOSE_UP"


@dataclass(frozen=True)
class RoleCompositionSpec:
    role: CameraRole
    target_framing_norm: tuple[float, float]
    min_distance_m: float
    max_distance_m: float
    required_conditions: tuple[str, ...]


ROLE_SPECS: dict[CameraRole, RoleCompositionSpec] = {
    CameraRole.FULL_BODY: RoleCompositionSpec(
        role=CameraRole.FULL_BODY,
        target_framing_norm=(0.50, 0.50),
        min_distance_m=2.2,
        max_distance_m=6.0,
        required_conditions=("full_body_visible", "ground_contact_visible", "horizon_level"),
    ),
    CameraRole.CLOSE_UP: RoleCompositionSpec(
        role=CameraRole.CLOSE_UP,
        target_framing_norm=(0.50, 0.38),
        min_distance_m=0.8,
        max_distance_m=2.4,
        required_conditions=("face_sharp", "upper_body_framed", "lighting_balanced"),
    ),
}


@dataclass(frozen=True)
class DeviceContext:
    device_id: str
    map_ref: MapRef | None
    T_map_from_current_ar: np.ndarray | None
    subject_contact_m: np.ndarray | None
    metric_valid: bool
    tracking_state: str
    framing_center_norm: tuple[float, float]
    focal_length_mm: float = 26.0
    support_vertices_m: np.ndarray | None = None
    plane_normal: np.ndarray | None = None
    effective_hfov_deg: float | None = None
    remaining_budget_5d: tuple[int, int, int, int, int] | None = None

    @property
    def hfov_deg(self) -> float:
        if self.effective_hfov_deg is not None and math.isfinite(self.effective_hfov_deg):
            return float(self.effective_hfov_deg)
        return float(math.degrees(2.0 * math.atan(18.0 / max(self.focal_length_mm, 1.0))))


@dataclass(frozen=True)
class RoleCandidateBundle:
    device_id: str
    role: CameraRole
    plan_revision: int
    map_ref: MapRef | None
    required_conditions: tuple[str, ...]
    candidates: tuple[ViewpointCandidate, ...]
    invalidated_previous: bool


@dataclass(frozen=True)
class DeviceRoleEstimate:
    device_id: str
    role: CameraRole
    feasibility: str  # "METRIC_FEASIBLE", "2D_ONLY", "INFEASIBLE"
    capability_score: float
    estimated_cost_5d: tuple[int, int, int, int, int]
    best_candidate_id: str | None
    supported_count: int


@dataclass(frozen=True)
class AssignmentProposal:
    feasible: bool
    assignments: dict[str, CameraRole]
    estimates: tuple[DeviceRoleEstimate, ...]
    complementary_score: float
    reason: str


class MultiDeviceRolePlanner:
    """Separates pure candidate/role evaluation from authorized role commitment."""

    def __init__(self, *, require_valid_map_ref: bool = False):
        self.require_valid_map_ref = bool(require_valid_map_ref)
        self._last_role: dict[str, CameraRole] = {}
        self._plan_revision: dict[str, int] = {}

    def _generate_candidates_pure(self, ctx: DeviceContext, role: CameraRole) -> tuple[ViewpointCandidate, ...]:
        spec = ROLE_SPECS[role]
        cfg = CandidateConstraintConfig(
            min_distance_m=spec.min_distance_m,
            max_distance_m=spec.max_distance_m,
            horizontal_fov_deg=min(max(ctx.hfov_deg, 15.0), 140.0),
        )
        metric_valid = ctx.metric_valid and (
            not self.require_valid_map_ref or
            (ctx.map_ref is not None and ctx.map_ref.valid() and ctx.map_ref.device_id == ctx.device_id)
        )
        raw = generate_adjacent_candidates(
            T_map_from_current_ar=ctx.T_map_from_current_ar,
            subject_contact_m=ctx.subject_contact_m,
            metric_valid=metric_valid,
            tracking_state=ctx.tracking_state,
            framing_center_norm=ctx.framing_center_norm,
            target_framing_norm=spec.target_framing_norm,
            support_vertices_m=ctx.support_vertices_m,
            plane_normal=ctx.plane_normal,
            config=cfg,
        )
        return tuple(filter_and_rank_candidates(raw, include_unknown=True))

    def build_role_candidates(self, ctx: DeviceContext, role: CameraRole) -> RoleCandidateBundle:
        spec = ROLE_SPECS[role]
        prev = self._last_role.get(ctx.device_id)
        invalidated = prev is not None and prev != role
        rev = self._plan_revision.get(ctx.device_id, 0) + (1 if invalidated or prev is None else 0)
        self._last_role[ctx.device_id] = role
        self._plan_revision[ctx.device_id] = rev

        candidates = self._generate_candidates_pure(ctx, role)
        return RoleCandidateBundle(
            device_id=ctx.device_id,
            role=role,
            plan_revision=rev,
            map_ref=ctx.map_ref,
            required_conditions=spec.required_conditions,
            candidates=candidates,
            invalidated_previous=invalidated,
        )

    @staticmethod
    def _candidate_cost_5d(cand: ViewpointCandidate) -> tuple[int, int, int, int, int]:
        step_m = math.hypot(cand.offset_right_m, cand.offset_forward_m)
        est_s = 0.6 + step_m / 0.8
        return (1, ceil_mm(step_m), ceil_ms(est_s), 0, 0)

    def evaluate_device_for_role(self, ctx: DeviceContext, role: CameraRole) -> DeviceRoleEstimate:
        """Pure evaluation with MapRef check and budget-first candidate filtering."""
        if self.require_valid_map_ref and (
            ctx.map_ref is None or not ctx.map_ref.valid() or ctx.map_ref.device_id != ctx.device_id
        ):
            return DeviceRoleEstimate(
                device_id=ctx.device_id,
                role=role,
                feasibility="2D_ONLY",
                capability_score=0.0,
                estimated_cost_5d=(1, 0, 1500, 0, 0),
                best_candidate_id=None,
                supported_count=0,
            )

        candidates = self._generate_candidates_pure(ctx, role)
        supported = [c for c in candidates if c.status == EvidenceStatus.SUPPORTED]

        if not supported:
            feasibility = "2D_ONLY" if any(c.mode == "2D" for c in candidates) else "INFEASIBLE"
            return DeviceRoleEstimate(
                device_id=ctx.device_id,
                role=role,
                feasibility=feasibility,
                capability_score=0.0,
                estimated_cost_5d=(1, 0, 1500, 0, 0),
                best_candidate_id=None,
                supported_count=0,
            )

        # F06-R01: Filter by 5D remaining budget BEFORE picking best candidate
        if ctx.remaining_budget_5d is not None:
            affordable = [
                (c, self._candidate_cost_5d(c))
                for c in supported
                if all(self._candidate_cost_5d(c)[i] <= ctx.remaining_budget_5d[i] for i in range(5))
            ]
        else:
            affordable = [(c, self._candidate_cost_5d(c)) for c in supported]

        if not affordable:
            return DeviceRoleEstimate(
                device_id=ctx.device_id,
                role=role,
                feasibility="INFEASIBLE",
                capability_score=0.0,
                estimated_cost_5d=self._candidate_cost_5d(supported[0]),
                best_candidate_id=None,
                supported_count=0,
            )

        best, est_cost = affordable[0]
        hfov = ctx.hfov_deg
        fov_bonus = 0.15 if (
            (role == CameraRole.FULL_BODY and hfov >= 60.0)
            or (role == CameraRole.CLOSE_UP and hfov <= 48.0)
        ) else 0.0
        score = max(0.0, (best.score or 0.0) + fov_bonus)
        return DeviceRoleEstimate(
            device_id=ctx.device_id,
            role=role,
            feasibility="METRIC_FEASIBLE",
            capability_score=float(score),
            estimated_cost_5d=est_cost,
            best_candidate_id=best.candidate_id,
            supported_count=len(affordable),
        )

    def propose_two_device_assignment(self, devices: Sequence[DeviceContext]) -> AssignmentProposal:
        if len(devices) != 2:
            raise ValueError("Two-device assignment requires exactly 2 devices")
        d0, d1 = devices[0], devices[1]
        if d0.device_id == d1.device_id:
            raise ValueError("Device IDs must be distinct")

        e0_full = self.evaluate_device_for_role(d0, CameraRole.FULL_BODY)
        e1_close = self.evaluate_device_for_role(d1, CameraRole.CLOSE_UP)
        a_ok = e0_full.feasibility == "METRIC_FEASIBLE" and e1_close.feasibility == "METRIC_FEASIBLE"
        score_a = e0_full.capability_score + e1_close.capability_score

        e0_close = self.evaluate_device_for_role(d0, CameraRole.CLOSE_UP)
        e1_full = self.evaluate_device_for_role(d1, CameraRole.FULL_BODY)
        b_ok = e0_close.feasibility == "METRIC_FEASIBLE" and e1_full.feasibility == "METRIC_FEASIBLE"
        score_b = e0_close.capability_score + e1_full.capability_score

        if not a_ok and not b_ok:
            return AssignmentProposal(
                feasible=False,
                assignments={},
                estimates=(e0_full, e1_close),
                complementary_score=0.0,
                reason="no_metric_feasible_role_pairing",
            )
        if a_ok and (not b_ok or score_a >= score_b):
            return AssignmentProposal(
                feasible=True,
                assignments={d0.device_id: CameraRole.FULL_BODY, d1.device_id: CameraRole.CLOSE_UP},
                estimates=(e0_full, e1_close),
                complementary_score=float(score_a),
                reason="complementary_max_capability",
            )
        return AssignmentProposal(
            feasible=True,
            assignments={d0.device_id: CameraRole.CLOSE_UP, d1.device_id: CameraRole.FULL_BODY},
            estimates=(e0_close, e1_full),
            complementary_score=float(score_b),
            reason="complementary_max_capability",
        )
