"""B07 / F02: PlannerAdapter bridging SpatialSceneSnapshot & VisualObservation to r11 Model/State.

Fixes F02 defects:
- Enforces BOTH source and destination candidate SUPPORTED + hard_constraints_passed
  for every movement edge (never enables edges originating from INVALID/UNKNOWN nodes).
- Distinguishes in-place 2D fallback (self-loop at current_candidate_id) from 3D movement edges.
- Keeps unknown visual attributes strictly NaN (never zero-filled).
"""

from dataclasses import dataclass
import math
from numbers import Integral
from typing import Sequence

import numpy as np

from algorithms.planning.model import Action, Model, State
from algorithms.planning.policies import cgls, direct_capture
from algorithms.spatial.candidates import EvidenceStatus, ViewpointCandidate
from algorithms.spatial.geometry import is_se3


@dataclass(frozen=True)
class VisualObservation:
    """Five-attribute visual observation per candidate; None means unknown (never 0)."""

    candidate_id: str
    quality_score: float | None = None
    attributes: tuple[float | None, float | None, float | None, float | None, float | None] = (
        None, None, None, None, None,
    )
    observed: bool = False

    def feature_row(self) -> np.ndarray:
        if len(self.attributes) != 5:
            raise ValueError("VisualObservation requires exactly 5 attributes")
        row = np.full(5, np.nan, dtype=np.float64)
        for idx, value in enumerate(self.attributes):
            if value is not None:
                val = float(value)
                if not math.isfinite(val):
                    raise ValueError("Visual attribute must be finite or None")
                row[idx] = val
        return row


@dataclass(frozen=True)
class ApprovedEdge:
    src_id: str
    dst_id: str
    distance_m: float
    duration_s: float
    subject_actions: int = 0
    cloud_calls: int = 0
    is_local: bool = True

    def __post_init__(self):
        if not (math.isfinite(self.distance_m) and self.distance_m >= 0):
            raise ValueError("distance_m must be finite and nonnegative")
        if not (math.isfinite(self.duration_s) and self.duration_s >= 0):
            raise ValueError("duration_s must be finite and nonnegative")
        if any(isinstance(x, bool) or not isinstance(x, Integral) or x < 0
               for x in (self.subject_actions, self.cloud_calls)):
            raise ValueError("Discrete edge costs must be nonnegative integers")
        if self.src_id == self.dst_id and self.distance_m != 0:
            raise ValueError("An in-place edge must have zero movement distance")
        if type(self.is_local) is not bool:
            raise ValueError("is_local must be a boolean")


@dataclass(frozen=True)
class PlannerAdapterConfig:
    cost_weights: tuple[float, float, float, float, float] = (0.02, 1e-5, 1e-6, 0.03, 0.01)
    feature_weights: tuple[float, float, float, float, float] = (0.30, 0.25, 0.20, 0.15, 0.10)
    obs_time_s: float = 1.0
    cap_time_s: float = 0.6
    obs_cloud_calls: int = 0
    cap_cloud_calls: int = 0
    default_prior_mean: float = 0.5
    default_prior_var: float = 0.04
    default_obs_noise_tau: float = 0.05
    default_success_prob: float = 0.9
    spatial_length_scale_m: float = 1.5
    cgls_patience: int = 2
    quality_target: float | None = None


@dataclass(frozen=True)
class AdaptedProblem:
    candidate_ids: tuple[str, ...]
    id_to_index: dict[str, int]
    model: Model
    state: State
    candidate_poses: tuple[np.ndarray | None, ...]


def ceil_mm(distance_m: float) -> int:
    if not math.isfinite(distance_m) or distance_m < 0:
        raise ValueError("distance_m must be finite and nonnegative")
    return math.ceil(distance_m * 1000.0)


def ceil_ms(duration_s: float) -> int:
    if not math.isfinite(duration_s) or duration_s < 0:
        raise ValueError("duration_s must be finite and nonnegative")
    return math.ceil(duration_s * 1000.0)


class PlannerAdapter:
    """Converts spatial candidates, visual observations, and budgets to r11 Model/State."""

    def __init__(self, config: PlannerAdapterConfig = PlannerAdapterConfig()):
        self.config = config

    def build(
        self,
        *,
        candidates: Sequence[ViewpointCandidate],
        current_candidate_id: str,
        remaining_budget: Sequence[int],
        approved_edges: Sequence[ApprovedEdge],
        observations: dict[str, VisualObservation] | None = None,
        prior_means: dict[str, float] | None = None,
        obs_noise_tau: dict[str, float] | None = None,
        success_probs: dict[str, float] | None = None,
        saved_quality: float | None = None,
        stale_count: int = 0,
    ) -> AdaptedProblem:
        if not candidates:
            raise ValueError("At least one candidate is required")

        cand_ids = tuple(c.candidate_id for c in candidates)
        if len(set(cand_ids)) != len(cand_ids):
            raise ValueError("Duplicate candidate IDs")
        id_to_idx = {cid: i for i, cid in enumerate(cand_ids)}
        if current_candidate_id not in id_to_idx:
            raise ValueError("current_candidate_id not in candidates")

        n = len(candidates)
        move = np.zeros((n, n, 5), dtype=np.int64)
        allowed = np.zeros((n, n), dtype=bool)
        local = np.zeros((n, n), dtype=bool)

        pos_idx = id_to_idx[current_candidate_id]
        # In-place self-loop at current position (supports 2D fallback); other nodes only if SUPPORTED & hard-valid
        for i, cand in enumerate(candidates):
            if i == pos_idx or (cand.status == EvidenceStatus.SUPPORTED and cand.hard_constraints_passed):
                allowed[i, i] = True
                local[i, i] = True

        # Movement edges require BOTH src and dst to be SUPPORTED and pass hard constraints
        cand_map = {c.candidate_id: c for c in candidates}
        edge_ids = set()
        for edge in approved_edges:
            if edge.src_id not in id_to_idx or edge.dst_id not in id_to_idx:
                raise ValueError("Approved edge references an unknown candidate")
            pair = (edge.src_id, edge.dst_id)
            if pair in edge_ids:
                raise ValueError("Duplicate approved edge")
            edge_ids.add(pair)
            src_cand = cand_map[edge.src_id]
            dst_cand = cand_map[edge.dst_id]
            if pair != (current_candidate_id, current_candidate_id):
                src_ok = src_cand.status == EvidenceStatus.SUPPORTED and src_cand.hard_constraints_passed
                dst_ok = dst_cand.status == EvidenceStatus.SUPPORTED and dst_cand.hard_constraints_passed
                if not (src_ok and dst_ok):
                    continue
                if edge.src_id != edge.dst_id and (src_cand.mode != "3D" or dst_cand.mode != "3D"):
                    continue
            i, j = id_to_idx[edge.src_id], id_to_idx[edge.dst_id]
            allowed[i, j] = True
            local[i, j] = bool(edge.is_local)
            move[i, j] = np.array(
                [0, ceil_mm(edge.distance_m), ceil_ms(edge.duration_s), edge.subject_actions, edge.cloud_calls],
                dtype=np.int64,
            )

        obs_cost = np.zeros((n, 5), dtype=np.int64)
        cap_cost = np.zeros((n, 5), dtype=np.int64)
        obs_ms = ceil_ms(self.config.obs_time_s)
        cap_ms = ceil_ms(self.config.cap_time_s)
        for i in range(n):
            obs_cost[i] = [1, 0, obs_ms, 0, self.config.obs_cloud_calls]
            cap_cost[i] = [0, 0, cap_ms, 0, self.config.cap_cloud_calls]

        tau = np.array(
            [float((obs_noise_tau or {}).get(cid, self.config.default_obs_noise_tau)) for cid in cand_ids],
            dtype=np.float64,
        )
        success = np.array(
            [float((success_probs or {}).get(cid, self.config.default_success_prob)) for cid in cand_ids],
            dtype=np.float64,
        )
        w = np.asarray(self.config.cost_weights, dtype=np.float64)
        fw = np.asarray(self.config.feature_weights, dtype=np.float64)
        fw = fw / fw.sum()

        model = Model(
            move=move,
            obs=obs_cost,
            cap=cap_cost,
            allowed=allowed,
            tau=tau,
            success=success,
            w=w,
            local=local,
            feature_weights=fw,
            saved=saved_quality,
        )

        # Prior Gaussian belief (uncalibrated spatial RBF kernel; must be calibrated before NEI/DVAPS)
        mu = np.array(
            [float((prior_means or {}).get(cid, self.config.default_prior_mean)) for cid in cand_ids],
            dtype=np.float64,
        )
        S = np.eye(n, dtype=np.float64) * self.config.default_prior_var
        ls = self.config.spatial_length_scale_m
        poses = []
        for candidate in candidates:
            pose = candidate.T_map_from_target_ar
            if pose is not None:
                if not is_se3(pose):
                    raise ValueError(f"Invalid pose for candidate {candidate.candidate_id}")
                pose = np.array(pose, dtype=np.float64, copy=True)
                pose.setflags(write=False)
            poses.append(pose)
        for i in range(n):
            Ti = poses[i]
            if Ti is None:
                continue
            for j in range(i + 1, n):
                Tj = poses[j]
                if Tj is None:
                    continue
                d = float(np.linalg.norm(Ti[:3, 3] - Tj[:3, 3]))
                cov = self.config.default_prior_var * math.exp(-0.5 * (d / ls) ** 2)
                S[i, j] = cov
                S[j, i] = cov

        features = np.full((n, 5), np.nan, dtype=np.float64)
        last = np.full(n, np.nan, dtype=np.float64)
        observed_indices: list[int] = []
        obs_map = observations or {}
        for i, cid in enumerate(cand_ids):
            vo = obs_map.get(cid)
            if vo is None:
                continue
            features[i] = vo.feature_row()
            if vo.observed and vo.quality_score is not None:
                if not math.isfinite(vo.quality_score):
                    raise ValueError("Observed quality_score must be finite")
                last[i] = float(vo.quality_score)
                observed_indices.append(i)

        best = float(np.nanmax(last)) if observed_indices else -np.inf
        state = State(
            pos=pos_idx,
            B=remaining_budget,
            mu=mu,
            S=S,
            features=features,
            observed=tuple(sorted(observed_indices)),
            last=last,
            stale=stale_count,
            best=best,
        )
        return AdaptedProblem(cand_ids, id_to_idx, model, state, tuple(poses))

    def propose(self, problem: AdaptedProblem, *, strategy: str = "CGLS") -> Action:
        key = strategy.upper()
        if key in ("DIRECT", "DIRECT_CAPTURE"):
            return direct_capture(problem.model, problem.state)
        if key == "CGLS":
            return cgls(
                problem.model,
                problem.state,
                patience=self.config.cgls_patience,
                quality_target=self.config.quality_target,
            )
        raise ValueError(f"Unsupported default adapter strategy: {strategy}")
