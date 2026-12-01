"""B06 / F01-R02 / F02: Adjacent camera/composition candidate generation and H1 evidence gating.

Fixes V4 consolidated review findings:
- F01-R02: Projects camera forward/right axes onto the trusted ground plane (never
  translates along pitched/rolled camera axes); rejects vertical-degenerate views.
- F02-R01: Computes virtual projection and framing score from the FINAL output pose
  `T_target` (never from an intermediate un-rotated `T_translated`).
- F02-R02 & F02-R04: Explicitly separates `geometry_feasible`, `quality_evidence_available`,
  and `framing_evidence_source` (`BODY_EVIDENCE_C`, `FOOT_CONTACT_PROXY`, `NONE`);
  missing subject evidence yields `quality_evidence_available=False` and `score=None`.
- F02-R03: Virtual projection failure (subject behind camera) marks candidate INVALID
  instead of reusing current-frame framing error.
- F02-R05: Supports optional calibrated pinhole intrinsics K + image_size + camera_epoch_id.
"""

from dataclasses import dataclass
from enum import Enum
import math

import numpy as np

from algorithms.spatial.geometry import (
    inverse_transform,
    is_se3,
    make_transform,
    rotation_cv_from_ar,
    rotation_y,
    transform_point,
)
from algorithms.spatial.ground_contact import _support_margins


class EvidenceStatus(str, Enum):
    SUPPORTED = "SUPPORTED"
    UNKNOWN = "UNKNOWN"
    INVALID = "INVALID"


@dataclass(frozen=True)
class CandidateConstraintConfig:
    min_distance_m: float = 0.8
    max_distance_m: float = 6.0
    max_step_m: float = 2.0
    max_yaw_rad: float = math.pi / 3.0
    require_metric_for_3d: bool = True
    horizontal_fov_deg: float = 65.0
    vertical_fov_deg: float = 50.0
    yaw_gain: float = 0.5  # damped yaw toward subject; final T_target is always used for projection
    camera_intrinsics_K: np.ndarray | None = None
    image_size_wh: tuple[int, int] | None = None
    camera_epoch_id: str | None = None

    def __post_init__(self):
        if not (0 < self.min_distance_m < self.max_distance_m < math.inf):
            raise ValueError("Invalid distance bounds")
        if not (math.isfinite(self.max_step_m) and self.max_step_m > 0):
            raise ValueError("Invalid max_step_m")
        if not (math.isfinite(self.max_yaw_rad) and 0 < self.max_yaw_rad <= math.pi):
            raise ValueError("Invalid max_yaw_rad")
        if not (10.0 <= self.horizontal_fov_deg <= 150.0 and 10.0 <= self.vertical_fov_deg <= 150.0):
            raise ValueError("Invalid FOV bounds")
        if not (0.0 <= self.yaw_gain <= 1.0):
            raise ValueError("yaw_gain must be in [0, 1]")
        if (self.camera_intrinsics_K is None) != (self.image_size_wh is None):
            raise ValueError("Explicit intrinsics require both K and image size")
        if self.camera_intrinsics_K is not None:
            K = np.array(self.camera_intrinsics_K, dtype=float, copy=True)
            if (K.shape != (3, 3) or not np.isfinite(K).all() or K[0, 0] <= 0 or K[1, 1] <= 0
                    or not np.array_equal(K[2], [0, 0, 1])):
                raise ValueError("Invalid pinhole intrinsics")
            if len(self.image_size_wh) != 2 or any(type(x) is not int or x <= 0 for x in self.image_size_wh):
                raise ValueError("Image size must contain positive integer width and height")
            K.setflags(write=False)
            object.__setattr__(self, "camera_intrinsics_K", K)


@dataclass(frozen=True)
class ViewpointCandidate:
    candidate_id: str
    mode: str  # "3D" or "2D"
    status: EvidenceStatus
    reason: str
    T_map_from_target_ar: np.ndarray | None
    offset_right_m: float
    offset_forward_m: float
    offset_up_m: float
    yaw_delta_rad: float
    framing_offset_norm: tuple[float, float]
    estimated_distance_m: float | None
    movement_supported: bool
    auto_move_allowed: bool
    hard_constraints_passed: bool
    path_clearance_verified: bool = False
    geometry_feasible: bool = False
    quality_evidence_available: bool = False
    framing_evidence_source: str = "NONE"  # "BODY_EVIDENCE_C", "FOOT_CONTACT_PROXY", "NONE"
    score: float | None = None


def _point_in_support_2d(
    point_map: np.ndarray,
    support_vertices_m: np.ndarray | None,
    plane_normal: np.ndarray | None,
) -> bool | None:
    if support_vertices_m is None or plane_normal is None:
        return None
    verts = np.asarray(support_vertices_m, dtype=np.float64)
    n = np.asarray(plane_normal, dtype=np.float64)
    if verts.ndim != 2 or verts.shape[1] != 3 or len(verts) < 3 or n.shape != (3,):
        return None
    n_norm = np.linalg.norm(n)
    if not np.isfinite(n_norm) or n_norm <= 1e-9:
        return None
    n = n / n_norm
    # Edge margins are tangent to the plane, so they also apply to a camera above it.
    try:
        return _support_margins(verts, n, -float(verts[0] @ n), point_map, np.zeros((3, 3)), 0.)
    except ValueError:
        return None


def _project_point_to_norm_uv(
    T_map_from_cam_ar: np.ndarray,
    point_map_m: np.ndarray,
    config: CandidateConstraintConfig,
) -> tuple[float, float] | None:
    """Project a 3D map point into normalized [0,1]x[0,1] image coords of virtual C_CV camera."""
    T_cam_from_map = inverse_transform(T_map_from_cam_ar)
    p_ar = transform_point(T_cam_from_map, point_map_m)
    p_cv = rotation_cv_from_ar() @ p_ar
    if p_cv[2] <= 1e-6:
        return None
    if config.camera_intrinsics_K is not None:
        w, h = config.image_size_wh
        uv = config.camera_intrinsics_K @ (p_cv / p_cv[2])
        return (float(uv[0] / w), float(uv[1] / h)) if np.isfinite(uv).all() else None
    fx = 0.5 / math.tan(math.radians(config.horizontal_fov_deg) / 2.0)
    fy = 0.5 / math.tan(math.radians(config.vertical_fov_deg) / 2.0)
    u = 0.5 + fx * (p_cv[0] / p_cv[2])
    v = 0.5 + fy * (p_cv[1] / p_cv[2])
    return (float(u), float(v))


def generate_adjacent_candidates(
    *,
    T_map_from_current_ar: np.ndarray | None,
    subject_contact_m: np.ndarray | None,
    metric_valid: bool,
    tracking_state: str,
    framing_center_norm: tuple[float, float] = (0.5, 0.5),
    target_framing_norm: tuple[float, float] = (0.5, 0.45),
    support_vertices_m: np.ndarray | None = None,
    plane_normal: np.ndarray | None = None,
    lateral_steps_m: tuple[float, ...] = (-0.6, 0.0, 0.6),
    depth_steps_m: tuple[float, ...] = (-0.5, 0.0, 0.5),
    config: CandidateConstraintConfig = CandidateConstraintConfig(),
    subject_body_center_m: np.ndarray | None = None,
) -> list[ViewpointCandidate]:
    """Generate a bounded set of adjacent viewpoint/composition candidates."""
    dx_cur = float(target_framing_norm[0] - framing_center_norm[0])
    dy_cur = float(target_framing_norm[1] - framing_center_norm[1])

    has_valid_3d = (
        metric_valid is True
        and tracking_state == "TRACKING"
        and T_map_from_current_ar is not None
        and is_se3(T_map_from_current_ar)
    )

    if not has_valid_3d:
        status = EvidenceStatus.UNKNOWN if config.require_metric_for_3d else EvidenceStatus.SUPPORTED
        return [
            ViewpointCandidate(
                candidate_id="cand_2d_current",
                mode="2D",
                status=status,
                reason="METRIC_UNAVAILABLE_2D_FALLBACK",
                T_map_from_target_ar=None,
                offset_right_m=0.0,
                offset_forward_m=0.0,
                offset_up_m=0.0,
                yaw_delta_rad=0.0,
                framing_offset_norm=(dx_cur, dy_cur),
                estimated_distance_m=None,
                movement_supported=False,
                auto_move_allowed=False,
                hard_constraints_passed=True,
                path_clearance_verified=False,
                geometry_feasible=False,
                quality_evidence_available=False,
                framing_evidence_source="NONE",
                score=None,
            )
        ]

    T_cur = np.asarray(T_map_from_current_ar, dtype=np.float64)
    R_cur = T_cur[:3, :3]
    p_cur = T_cur[:3, 3]

    # F01-R02: Project camera forward axis onto the trusted ground plane normal
    up = np.array([0.0, 1.0, 0.0], dtype=np.float64)
    if plane_normal is not None:
        pn = np.asarray(plane_normal, dtype=np.float64)
        if pn.shape == (3,) and np.all(np.isfinite(pn)) and np.linalg.norm(pn) > 1e-9:
            up = pn / np.linalg.norm(pn)

    raw_fwd = -R_cur[:, 2]
    fwd_ground = raw_fwd - float(raw_fwd @ up) * up
    fwd_norm = float(np.linalg.norm(fwd_ground))
    if fwd_norm <= 1e-6:
        return [
            ViewpointCandidate(
                candidate_id="cand_degenerate_vertical",
                mode="3D",
                status=EvidenceStatus.INVALID,
                reason="VERTICAL_CAMERA_DEGENERATE",
                T_map_from_target_ar=None,
                offset_right_m=0.0,
                offset_forward_m=0.0,
                offset_up_m=0.0,
                yaw_delta_rad=0.0,
                framing_offset_norm=(dx_cur, dy_cur),
                estimated_distance_m=None,
                movement_supported=False,
                auto_move_allowed=False,
                hard_constraints_passed=False,
                path_clearance_verified=False,
                geometry_feasible=False,
                quality_evidence_available=False,
                framing_evidence_source="NONE",
                score=None,
            )
        ]
    forward_ground = fwd_ground / fwd_norm
    right_ground = np.cross(forward_ground, up)
    right_ground /= np.linalg.norm(right_ground)

    # F02-R02: Prefer C's body framing center; fall back to foot contact proxy only with explicit tag
    subj_contact: np.ndarray | None = None
    if subject_contact_m is not None:
        arr = np.asarray(subject_contact_m, dtype=np.float64)
        if arr.shape == (3,) and np.all(np.isfinite(arr)):
            subj_contact = arr

    framing_point_3d: np.ndarray | None = None
    framing_source = "NONE"
    if subject_body_center_m is not None:
        b_arr = np.asarray(subject_body_center_m, dtype=np.float64)
        if b_arr.shape == (3,) and np.all(np.isfinite(b_arr)):
            framing_point_3d = b_arr
            framing_source = "BODY_EVIDENCE_C"
    if framing_point_3d is None and subj_contact is not None:
        framing_point_3d = subj_contact
        framing_source = "FOOT_CONTACT_PROXY"

    candidates: list[ViewpointCandidate] = []
    idx = 0
    for d_right in lateral_steps_m:
        for d_fwd in depth_steps_m:
            cid = f"cand_{idx:02d}_r{d_right:+.2f}_f{d_fwd:+.2f}"
            idx += 1
            step_m = math.hypot(d_right, d_fwd)
            delta_map = d_right * right_ground + d_fwd * forward_ground
            p_target = p_cur + delta_map

            yaw = 0.0
            dist_to_subject: float | None = None
            if framing_point_3d is not None:
                dist_to_subject = float(np.linalg.norm(framing_point_3d - p_target))
                to_subj_local = R_cur.T @ (framing_point_3d - p_target)
                if -to_subj_local[2] > 1e-6:
                    raw_yaw = float(math.atan2(-to_subj_local[0], -to_subj_local[2]))
                    yaw = config.yaw_gain * raw_yaw

            R_target = R_cur @ rotation_y(yaw)
            T_target = make_transform(R_target, p_target)

            # F02-R01 & F02-R03: Project using the EXACT FINAL output pose T_target
            projection_failed = False
            framing_offset = (dx_cur, dy_cur)
            if framing_point_3d is not None:
                proj_uv = _project_point_to_norm_uv(T_target, framing_point_3d, config)
                if proj_uv is None:
                    projection_failed = True
                else:
                    framing_offset = (
                        float(target_framing_norm[0] - proj_uv[0]),
                        float(target_framing_norm[1] - proj_uv[1]),
                    )

            in_support = _point_in_support_2d(p_target, support_vertices_m, plane_normal)
            if projection_failed:
                status, reason, passed = EvidenceStatus.INVALID, "PROJECTION_FAILED", False
            elif step_m > config.max_step_m + 1e-9:
                status, reason, passed = EvidenceStatus.INVALID, "EXCEEDS_MAX_STEP", False
            elif abs(yaw) > config.max_yaw_rad + 1e-9:
                status, reason, passed = EvidenceStatus.INVALID, "EXCEEDS_MAX_YAW", False
            elif dist_to_subject is not None and not (config.min_distance_m <= dist_to_subject <= config.max_distance_m):
                status, reason, passed = EvidenceStatus.INVALID, "DISTANCE_OUT_OF_RANGE", False
            elif step_m > 1e-9 and in_support is False:
                status, reason, passed = EvidenceStatus.INVALID, "OUTSIDE_TRUSTED_SUPPORT", False
            elif step_m > 1e-9 and in_support is None:
                status, reason, passed = EvidenceStatus.UNKNOWN, "SUPPORT_EVIDENCE_UNKNOWN", False
            else:
                status, reason, passed = EvidenceStatus.SUPPORTED, "SUPPORTED_EVIDENCE", True

            is_zero_move = step_m <= 1e-9
            geometry_feasible = (status == EvidenceStatus.SUPPORTED and passed)
            quality_evidence_available = (framing_point_3d is not None and not projection_failed)
            movement_supported = geometry_feasible
            auto_move_allowed = geometry_feasible and is_zero_move

            # F02-R04: Do NOT assign a quality prediction score when subject evidence is missing!
            score: float | None = None
            if geometry_feasible and quality_evidence_available:
                framing_penalty = math.hypot(framing_offset[0], framing_offset[1])
                move_penalty = 0.25 * step_m + 0.1 * abs(yaw)
                score = float(1.0 - framing_penalty - move_penalty)

            candidates.append(
                ViewpointCandidate(
                    candidate_id=cid,
                    mode="3D",
                    status=status,
                    reason=reason,
                    T_map_from_target_ar=T_target,
                    offset_right_m=float(d_right),
                    offset_forward_m=float(d_fwd),
                    offset_up_m=0.0,
                    yaw_delta_rad=float(yaw),
                    framing_offset_norm=framing_offset,
                    estimated_distance_m=dist_to_subject,
                    movement_supported=movement_supported,
                    auto_move_allowed=auto_move_allowed,
                    hard_constraints_passed=passed,
                    path_clearance_verified=False,
                    geometry_feasible=geometry_feasible,
                    quality_evidence_available=quality_evidence_available,
                    framing_evidence_source=framing_source,
                    score=score,
                )
            )

    return candidates


def filter_and_rank_candidates(
    candidates: list[ViewpointCandidate],
    *,
    include_unknown: bool = False,
) -> list[ViewpointCandidate]:
    supported = [
        c for c in candidates
        if c.status == EvidenceStatus.SUPPORTED and c.hard_constraints_passed
    ]
    supported.sort(key=lambda c: (-(c.score if c.score is not None else -math.inf), c.candidate_id))
    if not include_unknown:
        return supported
    unknown = [c for c in candidates if c.status == EvidenceStatus.UNKNOWN]
    return supported + unknown
