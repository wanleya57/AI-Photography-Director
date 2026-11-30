"""CPU reference for the local 06 guidance loop. No camera or shutter API.

The caller adapts 11's published plan, A_MAP pose and associated observations
to these local types, including mapping deadlines to DEVICE_MONOTONIC. Call
update on each sample and on invalidation events; reset on lifecycle teardown.
"""

from dataclasses import dataclass, field
import math

import numpy as np

from algorithms.guidance.filtering import FilterConfig, Hysteresis, HysteresisConfig, OneEuro
from algorithms.guidance.geometry import TranslationError, pose_errors, translation_error
from algorithms.spatial.geometry import is_se3
from contracts.timepoint import delta_ns, validate_timepoint, INT64_MAX


@dataclass(frozen=True)
class MapRef:
    device_id: str
    device_session_id: str
    ar_session_epoch_id: str
    map_epoch_id: str
    anchor_id: str

    def valid(self):
        return all(isinstance(v, str) and bool(v) for v in vars(self).values())


@dataclass(frozen=True)
class PlanRef:
    session_id: str
    plan_id: str
    plan_revision: int
    step_id: str
    device_id: str
    authority_epoch: int
    membership_epoch: int

    def valid(self):
        ids = (self.session_id, self.plan_id, self.step_id, self.device_id)
        epochs = (self.plan_revision, self.authority_epoch, self.membership_epoch)
        return all(isinstance(v, str) and bool(v) for v in ids) and all(
            type(v) is int and v >= 0 for v in epochs)


@dataclass(frozen=True)
class GuidanceConfig:
    position: HysteresisConfig
    rotation: HysteresisConfig
    position_filter: FilterConfig
    rotation_filter: FilterConfig
    hold_ns: int
    max_gap_ns: int
    max_age_ns: int
    readiness_ttl_ns: int
    # Enable only after PoC-02 calibration (or in isolated synthetic tests).
    metric_guidance_enabled: bool = False

    def __post_init__(self):
        times = (self.hold_ns, self.max_gap_ns, self.max_age_ns, self.readiness_ttl_ns)
        if any(type(v) is not int or not 0 < v <= INT64_MAX for v in times):
            raise ValueError("Timing parameters require positive int64 nanoseconds")
        if self.rotation.enter > math.pi:
            raise ValueError("Rotation thresholds must be in radians, at most pi")


@dataclass(frozen=True)
class GuidanceTarget:
    plan: PlanRef
    deadline: dict
    action_type: str = "CAPTURE"
    mode: str = "3D"
    map_ref: MapRef | None = None
    T_map_from_target_ar: np.ndarray | None = None
    movement_supported: bool = False
    requires_confirmation: bool = True
    # Adapter must include every required pose2d/composition/lighting constraint.
    required_conditions: tuple[str, ...] = ()


@dataclass(frozen=True)
class GuidanceSample:
    plan: PlanRef  # current authorized plan/step, independent of target payload
    frame_id: str
    timestamp: dict
    now: dict
    camera_session_epoch_id: str
    calibration_epoch_id: str
    map_ref: MapRef | None = None
    T_map_from_current_ar: np.ndarray | None = None
    up_map: np.ndarray | None = None
    tracking_state: str = "UNKNOWN"
    metric_valid: bool = False
    pose_associated: bool = False
    movement_confirmed: bool = False
    stable: bool = False
    user_authorized: bool = False
    cancelled: bool = False
    # Only current, associated valid evidence may be True; missing is unknown.
    conditions: dict[str, bool] = field(default_factory=dict)


@dataclass(frozen=True)
class CaptureReadiness:
    plan_id: str
    plan_revision: int
    step_id: str
    device_id: str
    authority_epoch: int
    valid_conditions: tuple[str, ...]
    timestamp: dict
    valid_until: dict
    observed_frame_id: str


@dataclass(frozen=True)
class GuidanceFeedback:
    state: str
    reason: str
    translation: TranslationError | None = None  # advisory, never path safety
    rotation_vector_rad: np.ndarray | None = None  # C_AR, never Euler angles
    position_error_m: float | None = None  # raw measurement
    angular_error_rad: float | None = None
    continuous_valid_ns: int = 0
    readiness: CaptureReadiness | None = None


class GuidanceController:
    def __init__(self, config: GuidanceConfig):
        self.config = config
        self._position = OneEuro(config.position_filter)
        self._rotation = OneEuro(config.rotation_filter, rotation=True)
        self._position_gate = Hysteresis(config.position)
        self._rotation_gate = Hysteresis(config.rotation)
        self.reset()

    def _clear(self):
        self._position.reset()
        self._rotation.reset()
        self._position_gate.reset()
        self._rotation_gate.reset()
        self._last_valid_ns = None
        self._hold_start = None

    def reset(self):
        """Start a new controller lifecycle; discard all temporal state."""
        self._clear()
        self._key = None
        self._clock_id = None
        self._last_ns = None
        self._last_now_ns = None
        self._last_frame = None
        self._blocked_plan = None

    def _stop(self, reason, state="FAILED"):
        self._clear()
        return GuidanceFeedback(state, reason)

    def update(self, target: GuidanceTarget, sample: GuidanceSample) -> GuidanceFeedback:
        if not target.plan.valid() or not sample.plan.valid() or sample.plan != target.plan:
            return self._stop("plan_mismatch", "STALE")
        if sample.cancelled or target.action_type == "STOP":
            self._blocked_plan = target.plan
            return self._stop("cancelled", "REJECTED")
        if self._blocked_plan == target.plan:
            return self._stop("replan_required", "STALE")
        if target.action_type not in ("CAPTURE", "OBSERVE", "2D_GUIDE"):
            return self._stop("invalid_action")
        if target.mode not in ("3D", "2D"):
            return self._stop("invalid_mode")
        is_3d = target.mode == "3D"
        # Invalidation events need not carry a new frame or timestamp.
        if is_3d:
            if (target.map_ref is None or not target.map_ref.valid() or
                    target.map_ref.device_id != target.plan.device_id or target.map_ref != sample.map_ref):
                self._blocked_plan = target.plan
                return self._stop("map_epoch_or_anchor_mismatch", "STALE")
            if sample.tracking_state != "TRACKING":
                self._blocked_plan = target.plan
                return self._stop("tracking_lost")
        try:
            if any(t["domain"] != "DEVICE_MONOTONIC" for t in (sample.timestamp, sample.now, target.deadline)):
                raise ValueError("Expected local monotonic clock")
            ns = validate_timepoint(sample.timestamp)
            now_ns = validate_timepoint(sample.now)
            age = delta_ns(sample.now, sample.timestamp)
            remaining = delta_ns(target.deadline, sample.now)
            deadline_ns = now_ns + remaining
        except (ValueError, TypeError, KeyError):
            return self._stop("invalid_clock", "STALE")
        clock = sample.timestamp["clock_id"]
        if self._clock_id is not None and clock != self._clock_id:
            self._clock_id = clock
            self._last_ns = ns
            self._last_now_ns = now_ns
            self._last_frame = sample.frame_id
            self._blocked_plan = target.plan
            return self._stop("clock_changed", "STALE")
        self._clock_id = clock
        if self._last_now_ns is not None and now_ns < self._last_now_ns:
            self._blocked_plan = target.plan
            return self._stop("monotonic_time_regression", "STALE")
        self._last_now_ns = now_ns
        if age < 0 or age >= self.config.max_age_ns or remaining <= 0:
            return self._stop("expired_or_future", "STALE")
        if not isinstance(sample.frame_id, str) or not sample.frame_id:
            return self._stop("invalid_frame", "STALE")
        if any(not isinstance(v, str) or not v for v in
               (sample.camera_session_epoch_id, sample.calibration_epoch_id)):
            return self._stop("invalid_camera_epoch", "STALE")
        if self._last_ns is not None and (ns <= self._last_ns or sample.frame_id == self._last_frame):
            return self._stop("duplicate_or_out_of_order", "STALE")
        self._last_ns, self._last_frame = ns, sample.frame_id

        if is_3d:
            if target.T_map_from_target_ar is None:
                return self._stop("missing_3d_target")
            if (self.config.metric_guidance_enabled is not True or sample.metric_valid is not True
                    or sample.pose_associated is not True):
                return self._stop("metric_unavailable")
            if (target.movement_supported is not True or
                    (target.requires_confirmation and sample.movement_confirmed is not True)):
                return self._stop("movement_not_confirmed_or_supported", "REJECTED")
            if target.action_type == "2D_GUIDE":
                return self._stop("unexpected_3d_target")
        elif target.map_ref is not None or target.T_map_from_target_ar is not None:
            return self._stop("unexpected_3d_target")

        try:
            required = tuple(target.required_conditions)
            if (any(not isinstance(name, str) or not name for name in required)
                    or len(set(required)) != len(required)):
                raise ValueError("Invalid required conditions")
            target_pose = None if not is_3d else np.asarray(target.T_map_from_target_ar, dtype=float)
            if is_3d and not is_se3(target_pose):
                raise ValueError("Invalid target pose")
            key = (target.plan, target.map_ref, target.action_type, target.mode, required,
                   sample.camera_session_epoch_id, sample.calibration_epoch_id,
                   target.movement_supported, target.requires_confirmation, deadline_ns,
                   None if target_pose is None else tuple(target_pose.flat))
        except (ValueError, TypeError):
            return self._stop("invalid_target")
        if self._key is not None and key != self._key:
            self._key = key
            return self._stop("target_changed", "STALE")
        self._key = key
        if self._last_valid_ns is not None and ns - self._last_valid_ns > self.config.max_gap_ns:
            return self._stop("sample_gap", "STALE")
        dt = None if self._last_valid_ns is None else (ns - self._last_valid_ns) / 1e9
        self._last_valid_ns = ns

        translation = rotation = position_error = angular_error = None
        arrived = True
        if is_3d:
            try:
                raw, rotvec = pose_errors(sample.T_map_from_current_ar, target_pose, sample.up_map)
                if raw.height_m is None:
                    return self._stop("invalid_gravity")
                position_error, angular_error = raw.distance_m, float(np.linalg.norm(rotvec))
                filtered_position = self._position.update(raw.displacement_map_m, dt)
                filtered_rotation = self._rotation.update(rotvec, dt)
                position = translation_error(np.asarray(sample.T_map_from_current_ar)[:3, :3],
                                             filtered_position, sample.up_map)
            except (ValueError, TypeError):
                return self._stop("invalid_pose")
            # Raw exit or a direction reversal immediately cancels stale output.
            # Clear filter history on reversal so the next frame starts fresh.
            up = np.asarray(sample.up_map, dtype=float)
            up = up / np.max(np.abs(up))
            up /= np.linalg.norm(up)
            raw_horizontal = raw.displacement_map_m - raw.height_m * up
            filtered_horizontal = filtered_position - position.height_m * up
            if (raw_horizontal @ filtered_horizontal < -1e-16 or
                    raw.height_m * position.height_m < -1e-16 or rotvec @ filtered_rotation < 0):
                return self._stop("direction_reversal")
            pos_active = self._position_gate.update(position.distance_m)
            rot_active = self._rotation_gate.update(float(np.linalg.norm(filtered_rotation)))
            if position_error <= self.config.position.exit:
                self._position_gate.reset()
                pos_active = False
            if angular_error <= self.config.rotation.exit:
                self._rotation_gate.reset()
                rot_active = False
            if pos_active:
                # A previous horizontal/vertical component can linger even
                # when the other component still needs correction.
                if ((raw.horizontal_m <= 1e-8 < position.horizontal_m) or
                        (abs(raw.height_m) <= 1e-8 < abs(position.height_m))):
                    return self._stop("stale_translation_component")
                if raw.horizontal_m > 1e-8 and (raw.bearing_rad is None or position.bearing_rad is None):
                    return self._stop("horizontal_heading_unavailable")
                translation = position
            if rot_active and angular_error < math.pi - 1e-8 and np.linalg.norm(filtered_rotation) < math.pi - 1e-8:
                rotation = filtered_rotation
            arrived = (not pos_active and not rot_active and position_error <= self.config.position.exit
                       and angular_error <= self.config.rotation.exit
                       and position.distance_m <= self.config.position.exit
                       and np.linalg.norm(filtered_rotation) <= self.config.rotation.exit)

        if not isinstance(sample.conditions, dict):
            return self._stop("invalid_conditions")
        conditions_met = all(sample.conditions.get(name) is True for name in required)
        valid = arrived and conditions_met and sample.stable is True
        if target.action_type == "CAPTURE":
            valid = valid and sample.user_authorized is True
        if not valid:
            self._hold_start = None
            return GuidanceFeedback("GUIDING", "conditions_pending", translation, rotation,
                                    position_error, angular_error)
        if self._hold_start is None:
            self._hold_start = ns
        duration = ns - self._hold_start
        if duration < self.config.hold_ns:
            return GuidanceFeedback("GUIDING", "holding", position_error_m=position_error,
                                    angular_error_rad=angular_error, continuous_valid_ns=duration)
        readiness = None
        if target.action_type == "CAPTURE":
            expires = min(deadline_ns, ns + self.config.max_age_ns, ns + self.config.readiness_ttl_ns)
            if expires <= now_ns:
                return self._stop("readiness_expired", "STALE")
            expiry = {"ns": str(expires), "domain": "DEVICE_MONOTONIC", "clock_id": clock}
            plan = target.plan
            valid_conditions = (("position", "rotation") if is_3d else ()) + required + ("stable", "user_authorized")
            readiness = CaptureReadiness(plan.plan_id, plan.plan_revision, plan.step_id, plan.device_id,
                                         plan.authority_epoch, valid_conditions, dict(sample.timestamp),
                                         expiry, sample.frame_id)
        return GuidanceFeedback("REACHED", "conditions_satisfied", position_error_m=position_error,
                                angular_error_rad=angular_error, continuous_valid_ns=duration, readiness=readiness)
