"""2027-01-15 MVP 2D standing guidance Python reference & offline trial analyzer.

Offline frame-decision reference for android/.../guidance/Framing2DGuidanceEngine.kt. Strictly decoupled from ARCore, 5D budget ledgers,
probabilistic policies, and multi-device scheduling per B-guidance.md.
"""

from dataclasses import dataclass
from enum import Enum
import math
from typing import Sequence


class CoordinateSpace(str, Enum):
    P_CANONICAL_NORM = "P_CANONICAL_NORM"
    UNKNOWN = "UNKNOWN"


class SubjectCountStatus(str, Enum):
    SINGLE_CONFIRMED = "SINGLE_CONFIRMED"
    NONE = "NONE"
    MULTIPLE = "MULTIPLE"
    UNKNOWN = "UNKNOWN"


class PoseAssessmentStatus(str, Enum):
    SATISFIED = "SATISFIED"
    NEEDS_ADJUSTMENT = "NEEDS_ADJUSTMENT"
    NOT_EVALUATED = "NOT_EVALUATED"


class GuidanceCue(str, Enum):
    MOVE_LEFT_A_BIT = "MOVE_LEFT_A_BIT"
    MOVE_RIGHT_A_BIT = "MOVE_RIGHT_A_BIT"
    HOLD_STILL = "HOLD_STILL"
    ADJUST_POSE = "ADJUST_POSE"
    OBSERVATION_MISSING = "OBSERVATION_MISSING"


class ReadinessState(str, Enum):
    READY = "READY"
    HOLD = "HOLD"
    UNKNOWN = "UNKNOWN"


class _MvpHysteresisGate:
    """Standalone hysteresis gate decoupled from old r12 modules."""

    def __init__(self, enter: float, exit: float):
        if not (math.isfinite(enter) and math.isfinite(exit) and 0.0 < exit < enter):
            raise ValueError("Require 0 < exit < enter")
        self.enter = enter
        self.exit = exit
        self._active = False

    def reset(self):
        self._active = False

    def update(self, value: float) -> bool:
        if not math.isfinite(value):
            self._active = False
            return False
        if not self._active and value >= self.enter:
            self._active = True
        elif self._active and value <= self.exit:
            self._active = False
        return self._active


@dataclass(frozen=True)
class Keypoint2D:
    x: float
    y: float
    visibility: float
    presence: float
    is_valid: bool

    def valid(self, margin: float = 0.0, min_presence: float = 0.0) -> bool:
        return (
            self.is_valid
            and all(math.isfinite(v) for v in (self.x, self.y, self.visibility, self.presence))
            and -margin <= self.x <= 1.0 + margin
            and -margin <= self.y <= 1.0 + margin
            and 0.0 <= self.visibility <= 1.0
            and 0.0 <= self.presence <= 1.0
            and self.presence >= min_presence
        )


@dataclass(frozen=True)
class NormalizedBox:
    left: float
    top: float
    right: float
    bottom: float

    def __post_init__(self):
        vals = (self.left, self.top, self.right, self.bottom)
        if (
            not all(math.isfinite(v) and 0.0 <= v <= 1.0 for v in vals)
            or self.right <= self.left
            or self.bottom <= self.top
        ):
            raise ValueError("Invalid NormalizedBox in P_CANONICAL_NORM")

    @property
    def center_x(self) -> float:
        return 0.5 * (self.left + self.right)

    @property
    def center_y(self) -> float:
        return 0.5 * (self.top + self.bottom)


@dataclass(frozen=True)
class FramingTargetSpec:
    session_id: str
    target_revision: int
    target_box: NormalizedBox
    pose_template_id: str
    pose_template_version: str
    standing_zone_confirmed: bool
    round_id: str = "round_1"
    require_pose_assessment: bool = True

    def valid(self) -> bool:
        return (
            bool(self.session_id.strip())
            and bool(self.round_id.strip())
            and self.target_revision >= 0
            and bool(self.pose_template_id.strip())
            and bool(self.pose_template_version.strip())
        )


@dataclass(frozen=True)
class BodyObservation2D:
    session_id: str
    camera_session_epoch_id: str
    frame_id: str
    timestamp_ns: int
    clock_id: str
    coordinate_space: CoordinateSpace
    orientation_verified: bool
    image_horizontally_mirrored: bool
    subject_status: SubjectCountStatus
    left_shoulder: Keypoint2D | None = None
    right_shoulder: Keypoint2D | None = None
    left_hip: Keypoint2D | None = None
    right_hip: Keypoint2D | None = None
    pose_adjustment_needed: bool = False
    pose_adjustment_hint: str | None = None
    missing_reason: str | None = None
    round_id: str = "round_1"
    pose_status: PoseAssessmentStatus = PoseAssessmentStatus.NOT_EVALUATED
    geometry_revision: int = 0
    # 与 Kotlin BodyObservation2D.personBox 对齐（跨语言一致性由
    # tests/test_cross_language_parity.py 守着）
    person_box: NormalizedBox | None = None


@dataclass(frozen=True)
class GuidanceDecision:
    target_revision: int
    frame_id: str
    cue: GuidanceCue
    readiness: ReadinessState
    ready: bool
    valid_until_ns: int | None
    should_speak: bool
    flush_speech_queue: bool
    abort_countdown: bool
    reason: str
    shoulder_center_x: float | None = None
    raw_horizontal_error_norm: float | None = None
    continuous_stable_ns: int = 0
    pose_hint_detail: str | None = None
    round_id: str = "round_1"
    # 与 Kotlin GuidanceDecision.utteranceId 对齐
    utterance_id: str | None = None


@dataclass(frozen=True)
class Framing2DConfig:
    enter_horizontal_error_norm: float = 0.08
    exit_horizontal_error_norm: float = 0.04
    min_shoulder_visibility: float = 0.50
    min_hip_visibility: float = 0.50
    min_keypoint_presence: float = 0.50
    min_shoulder_span_norm: float = 0.08
    max_shoulder_span_norm: float = 0.70
    min_torso_height_norm: float = 0.06
    max_torso_lateral_drift_norm: float = 0.18
    edge_margin_norm: float = 0.03
    ema_alpha: float = 0.45
    stable_window_ns: int = 450_000_000
    min_stable_frames: int = 3
    max_stable_frame_gap_ns: int = 400_000_000
    max_stable_jitter_norm: float = 0.035
    cue_cooldown_ns: int = 1_200_000_000
    max_frame_age_ns: int = 350_000_000
    max_frame_gap_ns: int = 1_000_000_000
    readiness_ttl_ns: int = 600_000_000
    max_stable_span_change_fraction: float = 0.10


class Framing2DGuidanceEngine:
    """Python behavioral parity implementation of Kotlin Framing2DGuidanceEngine."""

    def __init__(self, config: Framing2DConfig = Framing2DConfig()):
        self.config = config
        self._gate = _MvpHysteresisGate(
            enter=config.enter_horizontal_error_norm,
            exit=config.exit_horizontal_error_norm,
        )
        self._cancelled_rounds: set[tuple[str, str]] = set()
        self.reset()

    def _clear_temporal(self):
        self._gate.reset()
        self._off_center_since_ns: int | None = None
        self._previous_move: GuidanceCue | None = None
        self._filtered_error_x: float | None = None
        self._stable_samples: list[tuple[int, float, float]] = []
        self._last_valid_ts_ns: int | None = None

    def cancel_round(self, session_id: str, round_id: str) -> None:
        if session_id.strip() and round_id.strip():
            self._cancelled_rounds.add((session_id, round_id))

    def reset(self, reason: str = "manual_reset") -> GuidanceDecision:
        rev = getattr(self, "_active_target_revision", None)
        prev_sess = getattr(self, "_active_session_id", None)
        prev_round = getattr(self, "_active_round_id", None)
        if reason == "user_cancelled" and prev_sess and prev_round:
            self._cancelled_rounds.add((prev_sess, prev_round))
        was_ready = getattr(self, "_last_readiness", ReadinessState.UNKNOWN) == ReadinessState.READY
        self._clear_temporal()
        self._active_session_id: str | None = None
        self._active_round_id: str | None = None
        self._active_camera_epoch_id: str | None = None
        self._active_mirror: bool | None = None
        self._active_geometry_revision: int | None = None
        self._active_clock_id: str | None = None
        self._active_target_revision: int | None = None
        self._last_frame_id: str | None = None
        self._last_ts_ns: int | None = None
        self._last_now_ns: int | None = None
        self._last_spoken_cue: GuidanceCue | None = None
        self._last_spoken_now_ns: int | None = None
        self._last_readiness: ReadinessState = ReadinessState.UNKNOWN
        return GuidanceDecision(
            target_revision=rev if rev is not None else -1,
            frame_id="",
            cue=GuidanceCue.OBSERVATION_MISSING,
            readiness=ReadinessState.UNKNOWN,
            ready=False,
            valid_until_ns=None,
            should_speak=False,
            flush_speech_queue=True,
            abort_countdown=was_ready or reason != "manual_reset",
            reason=f"reset:{reason}",
            round_id=prev_round or "round_1",
        )

    def _can_speak(self, cue: GuidanceCue, now_ns: int | None, urgent: bool) -> bool:
        if now_ns is None:
            return False
        if urgent and self._last_spoken_cue != cue:
            return True
        if self._last_spoken_cue is None or self._last_spoken_now_ns is None:
            return True
        return (now_ns - self._last_spoken_now_ns) >= self.config.cue_cooldown_ns

    def _fail_closed(
        self,
        target_rev: int,
        frame_id: str,
        reason: str,
        *,
        cue: GuidanceCue = GuidanceCue.OBSERVATION_MISSING,
        now_ns: int | None = None,
        force_flush: bool = False,
        valid_until_ns: int | None = None,
        round_id: str = "round_1",
    ) -> GuidanceDecision:
        had_active = self._last_readiness != ReadinessState.UNKNOWN
        self._clear_temporal()
        speak = (valid_until_ns is not None and now_ns is not None and now_ns < valid_until_ns
                 and self._can_speak(cue, now_ns, urgent=False))
        if speak and now_ns is not None:
            self._last_spoken_cue = cue
            self._last_spoken_now_ns = now_ns
        self._last_readiness = ReadinessState.UNKNOWN
        return GuidanceDecision(
            target_revision=target_rev,
            frame_id=frame_id,
            cue=cue,
            readiness=ReadinessState.UNKNOWN,
            ready=False,
            valid_until_ns=valid_until_ns,
            should_speak=speak,
            flush_speech_queue=force_flush or had_active,
            abort_countdown=True,
            reason=reason,
            round_id=round_id,
        )

    def update(
        self,
        target: FramingTargetSpec,
        obs: BodyObservation2D,
        now_ns: int,
        now_clock_id: str,
    ) -> GuidanceDecision:
        if not target.valid():
            return self._fail_closed(target.target_revision, obs.frame_id, "invalid_target", round_id=target.round_id)
        if (target.session_id, target.round_id) in self._cancelled_rounds or (obs.session_id, obs.round_id) in self._cancelled_rounds:
            return self._fail_closed(
                target.target_revision,
                obs.frame_id,
                "round_cancelled",
                now_ns=now_ns,
                force_flush=False,
                round_id=target.round_id,
            )
        if obs.round_id != target.round_id:
            return self._fail_closed(
                target.target_revision,
                obs.frame_id,
                "round_mismatch",
                now_ns=now_ns,
                round_id=target.round_id,
            )
        if not target.standing_zone_confirmed:
            return self._fail_closed(target.target_revision, obs.frame_id, "standing_zone_unconfirmed", round_id=target.round_id)
        if not obs.frame_id.strip() or not obs.camera_session_epoch_id.strip() or not obs.clock_id.strip() or not now_clock_id.strip():
            return self._fail_closed(target.target_revision, obs.frame_id, "invalid_frame_or_clock", round_id=target.round_id)
        if obs.clock_id != now_clock_id:
            return self._fail_closed(target.target_revision, obs.frame_id, "clock_domain_mismatch", round_id=target.round_id)
        if obs.session_id != target.session_id:
            return self._fail_closed(target.target_revision, obs.frame_id, "session_mismatch", round_id=target.round_id)

        target_switched = self._active_target_revision is not None and self._active_target_revision != target.target_revision
        session_switched = self._active_session_id is not None and self._active_session_id != target.session_id
        round_switched = self._active_round_id is not None and self._active_round_id != target.round_id
        camera_switched = self._active_camera_epoch_id is not None and self._active_camera_epoch_id != obs.camera_session_epoch_id
        clock_switched = self._active_clock_id is not None and self._active_clock_id != obs.clock_id
        context_switched = target_switched or session_switched or round_switched or camera_switched or clock_switched

        previous_revision = self._active_geometry_revision
        same_epoch = not (camera_switched or session_switched or round_switched)
        if obs.geometry_revision < 0 or (same_epoch and previous_revision is not None and obs.geometry_revision < previous_revision):
            return self._fail_closed(target.target_revision, obs.frame_id, "stale_geometry_revision", round_id=target.round_id)
        geometry_changed = previous_revision is not None and (
            previous_revision != obs.geometry_revision or self._active_mirror != obs.image_horizontally_mirrored
        )
        invalidated = context_switched or geometry_changed
        if geometry_changed and not context_switched:
            self._clear_temporal()
            self._last_spoken_cue = None
            self._last_spoken_now_ns = None
        if context_switched:
            self._clear_temporal()
            self._last_spoken_cue = None
            self._last_spoken_now_ns = None
            self._last_frame_id = None
            self._last_ts_ns = None
            self._last_now_ns = None
            self._last_readiness = ReadinessState.UNKNOWN

        self._active_session_id = target.session_id
        self._active_round_id = target.round_id
        self._active_camera_epoch_id = obs.camera_session_epoch_id
        self._active_mirror = obs.image_horizontally_mirrored
        self._active_geometry_revision = obs.geometry_revision
        self._active_clock_id = obs.clock_id
        self._active_target_revision = target.target_revision

        if self._last_now_ns is not None and now_ns < self._last_now_ns:
            return self._fail_closed(target.target_revision, obs.frame_id, "monotonic_now_regression", now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)
        self._last_now_ns = now_ns

        age_ns = now_ns - obs.timestamp_ns
        if obs.timestamp_ns < 0 or age_ns < 0 or age_ns >= self.config.max_frame_age_ns:
            return self._fail_closed(target.target_revision, obs.frame_id, "frame_expired_or_future", now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)
        if self._last_ts_ns is not None and (obs.timestamp_ns <= self._last_ts_ns or obs.frame_id == self._last_frame_id):
            return self._fail_closed(target.target_revision, obs.frame_id, "duplicate_or_out_of_order_frame", now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)

        long_gap_reset = self._last_valid_ts_ns is not None and (obs.timestamp_ns - self._last_valid_ts_ns) > self.config.max_frame_gap_ns
        if long_gap_reset:
            self._clear_temporal()
        self._last_ts_ns = obs.timestamp_ns
        self._last_frame_id = obs.frame_id

        decision_valid_until = min(2**63 - 1, obs.timestamp_ns + self.config.max_frame_age_ns, now_ns + self.config.readiness_ttl_ns)
        if obs.coordinate_space != CoordinateSpace.P_CANONICAL_NORM:
            return self._fail_closed(target.target_revision, obs.frame_id, "unsupported_coordinate_space", now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)
        if not obs.orientation_verified:
            return self._fail_closed(target.target_revision, obs.frame_id, "orientation_unverified", now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)

        if obs.subject_status == SubjectCountStatus.NONE:
            return self._fail_closed(target.target_revision, obs.frame_id, obs.missing_reason or "subject_missing", valid_until_ns=decision_valid_until, now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)
        if obs.subject_status == SubjectCountStatus.MULTIPLE:
            return self._fail_closed(target.target_revision, obs.frame_id, "multiple_subjects_detected", now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)
        if obs.subject_status == SubjectCountStatus.UNKNOWN:
            return self._fail_closed(target.target_revision, obs.frame_id, "subject_uniqueness_unknown", now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)

        ls, rs = obs.left_shoulder, obs.right_shoulder
        if (
            ls is None or rs is None
            or not ls.valid(min_presence=self.config.min_keypoint_presence)
            or not rs.valid(min_presence=self.config.min_keypoint_presence)
            or ls.visibility < self.config.min_shoulder_visibility
            or rs.visibility < self.config.min_shoulder_visibility
        ):
            return self._fail_closed(target.target_revision, obs.frame_id, "shoulders_unreliable", now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)

        m = self.config.edge_margin_norm
        if ls.x < m or ls.x > 1.0 - m or rs.x < m or rs.x > 1.0 - m:
            return self._fail_closed(target.target_revision, obs.frame_id, "subject_near_frame_edge", now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)

        span = abs(ls.x - rs.x)
        if span < self.config.min_shoulder_span_norm:
            return self._fail_closed(target.target_revision, obs.frame_id, "shoulder_span_too_narrow_turned_or_far", cue=GuidanceCue.ADJUST_POSE, valid_until_ns=decision_valid_until, now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)
        if span > self.config.max_shoulder_span_norm:
            return self._fail_closed(target.target_revision, obs.frame_id, "subject_too_close", now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)

        facing_camera = (rs.x < ls.x) if not obs.image_horizontally_mirrored else (rs.x > ls.x)
        if not facing_camera:
            return self._fail_closed(target.target_revision, obs.frame_id, "subject_not_facing_camera_or_mirror_mismatch", cue=GuidanceCue.ADJUST_POSE, valid_until_ns=decision_valid_until, now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)

        sc_x = 0.5 * (ls.x + rs.x)
        sc_y = 0.5 * (ls.y + rs.y)

        lh, rh = obs.left_hip, obs.right_hip
        if (
            lh is not None and rh is not None
            and lh.valid(min_presence=self.config.min_keypoint_presence)
            and rh.valid(min_presence=self.config.min_keypoint_presence)
            and lh.visibility >= self.config.min_hip_visibility
            and rh.visibility >= self.config.min_hip_visibility
        ):
            hc_x = 0.5 * (lh.x + rh.x)
            hc_y = 0.5 * (lh.y + rh.y)
            if hc_y <= sc_y + self.config.min_torso_height_norm:
                return self._fail_closed(target.target_revision, obs.frame_id, "torso_geometry_inverted", now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)
            if abs(hc_x - sc_x) > self.config.max_torso_lateral_drift_norm:
                return self._fail_closed(target.target_revision, obs.frame_id, "torso_lateral_inconsistency", now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)

        raw_err_x = target.target_box.center_x - sc_x
        self._last_valid_ts_ns = obs.timestamp_ns

        # Raw target-box bounds check (CE②-1 & CE②-2)
        in_box_x = target.target_box.left <= sc_x <= target.target_box.right
        in_box_y = target.target_box.top <= sc_y <= target.target_box.bottom

        if self._filtered_error_x is None or raw_err_x * self._filtered_error_x < 0.0:
            self._off_center_since_ns = None
            self._gate.reset()
            filt_err_x = raw_err_x
        else:
            filt_err_x = self._filtered_error_x + self.config.ema_alpha * (raw_err_x - self._filtered_error_x)
        self._filtered_error_x = filt_err_x

        move_active = self._gate.update(abs(filt_err_x))
        if abs(raw_err_x) <= self.config.exit_horizontal_error_norm and in_box_x:
            self._gate.reset()
            move_active = False

        # Immediate raw-point override: outside box X or raw jump >= enter threshold (CE②-2 & CE②-3)
        if abs(raw_err_x) <= self.config.exit_horizontal_error_norm:
            self._off_center_since_ns = None
        elif self._off_center_since_ns is None:
            self._off_center_since_ns = obs.timestamp_ns
        persistent_offset = self._off_center_since_ns is not None and obs.timestamp_ns - self._off_center_since_ns >= self.config.stable_window_ns
        if not in_box_x or abs(raw_err_x) >= self.config.enter_horizontal_error_norm or persistent_offset:
            move_active = self._gate.update(self.config.enter_horizontal_error_norm)

        if move_active:
            self._stable_samples = []
            dir_err = raw_err_x if (not in_box_x or abs(raw_err_x) >= self.config.enter_horizontal_error_norm) else filt_err_x
            need_img_right = dir_err > 0.0
            if not obs.image_horizontally_mirrored:
                cue = GuidanceCue.MOVE_LEFT_A_BIT if need_img_right else GuidanceCue.MOVE_RIGHT_A_BIT
            else:
                cue = GuidanceCue.MOVE_RIGHT_A_BIT if need_img_right else GuidanceCue.MOVE_LEFT_A_BIT
            reversed_dir = (
                (self._last_spoken_cue == GuidanceCue.MOVE_LEFT_A_BIT and cue == GuidanceCue.MOVE_RIGHT_A_BIT)
                or (self._last_spoken_cue == GuidanceCue.MOVE_RIGHT_A_BIT and cue == GuidanceCue.MOVE_LEFT_A_BIT)
            )
            confirmed_direction = self._last_spoken_cue is None or self._previous_move == cue
            self._previous_move = cue
            speak = confirmed_direction and self._can_speak(cue, now_ns, urgent=False)
            if speak:
                self._last_spoken_cue = cue
                self._last_spoken_now_ns = now_ns
            was_ready = self._last_readiness == ReadinessState.READY
            self._last_readiness = ReadinessState.HOLD
            return GuidanceDecision(
                target_revision=target.target_revision,
                frame_id=obs.frame_id,
                cue=cue,
                readiness=ReadinessState.HOLD,
                ready=False,
                valid_until_ns=decision_valid_until,
                should_speak=speak,
                flush_speech_queue=invalidated or reversed_dir or was_ready,
                abort_countdown=invalidated or was_ready,
                reason="guiding_after_gap_reset" if long_gap_reset else ("outside_target_box_x" if not in_box_x else "horizontal_adjustment_needed"),
                shoulder_center_x=sc_x,
                raw_horizontal_error_norm=raw_err_x,
                continuous_stable_ns=0,
                round_id=target.round_id,
            )

        # Vertical target-box check (CE②-1): shoulder center Y must be inside target box Y
        self._previous_move = None
        if not in_box_y:
            self._stable_samples = []
            speak = self._can_speak(GuidanceCue.ADJUST_POSE, now_ns, urgent=False)
            if speak:
                self._last_spoken_cue = GuidanceCue.ADJUST_POSE
                self._last_spoken_now_ns = now_ns
            was_ready = self._last_readiness == ReadinessState.READY
            self._last_readiness = ReadinessState.HOLD
            return GuidanceDecision(
                target_revision=target.target_revision,
                frame_id=obs.frame_id,
                cue=GuidanceCue.ADJUST_POSE,
                readiness=ReadinessState.HOLD,
                ready=False,
                valid_until_ns=decision_valid_until,
                should_speak=speak,
                flush_speech_queue=invalidated or was_ready,
                abort_countdown=invalidated or was_ready,
                reason="vertical_framing_out_of_box",
                shoulder_center_x=sc_x,
                raw_horizontal_error_norm=raw_err_x,
                continuous_stable_ns=0,
                pose_hint_detail="请调整站位高度进入取景框内",
                round_id=target.round_id,
            )

        if target.require_pose_assessment and obs.pose_status == PoseAssessmentStatus.NOT_EVALUATED and not obs.pose_adjustment_needed:
            return self._fail_closed(target.target_revision, obs.frame_id, "pose_not_evaluated", force_flush=invalidated, round_id=target.round_id)

        if obs.pose_adjustment_needed or obs.pose_status == PoseAssessmentStatus.NEEDS_ADJUSTMENT:
            self._stable_samples = []
            speak = self._can_speak(GuidanceCue.ADJUST_POSE, now_ns, urgent=False)
            if speak:
                self._last_spoken_cue = GuidanceCue.ADJUST_POSE
                self._last_spoken_now_ns = now_ns
            was_ready = self._last_readiness == ReadinessState.READY
            self._last_readiness = ReadinessState.HOLD
            return GuidanceDecision(
                target_revision=target.target_revision,
                frame_id=obs.frame_id,
                cue=GuidanceCue.ADJUST_POSE,
                readiness=ReadinessState.HOLD,
                ready=False,
                valid_until_ns=decision_valid_until,
                should_speak=speak,
                flush_speech_queue=invalidated or was_ready,
                abort_countdown=invalidated or was_ready,
                reason="pose_adjustment_needed",
                shoulder_center_x=sc_x,
                raw_horizontal_error_norm=raw_err_x,
                continuous_stable_ns=0,
                pose_hint_detail=obs.pose_adjustment_hint,
                round_id=target.round_id,
            )

        # Raw horizontal error must be inside exit band to accumulate stability (prevents EMA lag carrying READY)
        if abs(raw_err_x) > self.config.exit_horizontal_error_norm:
            self._stable_samples = []
            was_ready = self._last_readiness == ReadinessState.READY
            self._last_readiness = ReadinessState.HOLD
            return GuidanceDecision(
                target_revision=target.target_revision,
                frame_id=obs.frame_id,
                cue=GuidanceCue.HOLD_STILL,
                readiness=ReadinessState.HOLD,
                ready=False,
                valid_until_ns=decision_valid_until,
                should_speak=False,
                flush_speech_queue=invalidated or was_ready,
                abort_countdown=invalidated or was_ready,
                reason="raw_error_outside_settle_band",
                shoulder_center_x=sc_x,
                raw_horizontal_error_norm=raw_err_x,
                continuous_stable_ns=0,
                round_id=target.round_id,
            )

        # Stability window: enforce (1) max inter-frame gap, (2) peak-to-peak jitter, (3) min sample count, (4) elapsed span
        if self._stable_samples and (obs.timestamp_ns - self._stable_samples[-1][0]) > self.config.max_stable_frame_gap_ns:
            self._stable_samples = []

        if not self._stable_samples:
            self._reference_span = span
        scale_changed = abs(span - self._reference_span) > self._reference_span * self.config.max_stable_span_change_fraction
        self._stable_samples.append((obs.timestamp_ns, sc_x, sc_y))
        # Trim oldest samples only while remaining window still spans >= stable_window_ns and keeps >= min_stable_frames
        while (
            len(self._stable_samples) > self.config.min_stable_frames
            and (obs.timestamp_ns - self._stable_samples[1][0]) >= self.config.stable_window_ns
        ):
            self._stable_samples.pop(0)

        xs = [p[1] for p in self._stable_samples]
        ys = [p[2] for p in self._stable_samples]
        jitter_exceeded = scale_changed or (
            (max(xs) - min(xs)) > self.config.max_stable_jitter_norm
            or (max(ys) - min(ys)) > self.config.max_stable_jitter_norm
        )
        if jitter_exceeded:
            self._reference_span = span
            self._stable_samples = [(obs.timestamp_ns, sc_x, sc_y)]

        stable_dur = obs.timestamp_ns - self._stable_samples[0][0]
        urgent_stop = self._last_spoken_cue in (GuidanceCue.MOVE_LEFT_A_BIT, GuidanceCue.MOVE_RIGHT_A_BIT)
        settled = len(self._stable_samples) >= self.config.min_stable_frames and stable_dur >= self.config.stable_window_ns
        speak_hold = not settled and self._can_speak(GuidanceCue.HOLD_STILL, now_ns, urgent=urgent_stop)
        if speak_hold:
            self._last_spoken_cue = GuidanceCue.HOLD_STILL
            self._last_spoken_now_ns = now_ns

        was_ready = self._last_readiness == ReadinessState.READY
        if not settled:
            self._last_readiness = ReadinessState.HOLD
            return GuidanceDecision(
                target_revision=target.target_revision,
                frame_id=obs.frame_id,
                cue=GuidanceCue.HOLD_STILL,
                readiness=ReadinessState.HOLD,
                ready=False,
                valid_until_ns=decision_valid_until,
                should_speak=speak_hold,
                flush_speech_queue=invalidated or urgent_stop or (was_ready and jitter_exceeded),
                abort_countdown=invalidated or was_ready,
                reason="subject_not_settled" if jitter_exceeded else "stabilizing",
                shoulder_center_x=sc_x,
                raw_horizontal_error_norm=raw_err_x,
                continuous_stable_ns=stable_dur,
                round_id=target.round_id,
            )

        if decision_valid_until <= now_ns:
            return self._fail_closed(target.target_revision, obs.frame_id, "readiness_expired", now_ns=now_ns, force_flush=invalidated, round_id=target.round_id)
        self._last_readiness = ReadinessState.READY
        return GuidanceDecision(
            target_revision=target.target_revision,
            frame_id=obs.frame_id,
            cue=GuidanceCue.HOLD_STILL,
            readiness=ReadinessState.READY,
            ready=True,
            valid_until_ns=decision_valid_until,
            should_speak=speak_hold,
            flush_speech_queue=invalidated or urgent_stop,
            abort_countdown=invalidated,
            reason="ready_for_countdown_or_capture",
            shoulder_center_x=sc_x,
            raw_horizontal_error_norm=raw_err_x,
            continuous_stable_ns=stable_dur,
            round_id=target.round_id,
        )


def analyze_lateral_trial(
    timestamps_ns: Sequence[int],
    decisions: Sequence[GuidanceDecision],
) -> dict:
    """Compute 12/08 gate metrics: reversal count, time-to-first-READY, spoken count, missing count."""
    if len(timestamps_ns) != len(decisions):
        raise ValueError("timestamps_ns and decisions must have equal length")
    if not decisions:
        return {
            "total_frames": 0,
            "spoken_cues": 0,
            "direction_reversals": 0,
            "time_to_first_ready_ms": None,
            "ready_frames": 0,
            "missing_or_invalid_frames": 0,
        }
    t0 = timestamps_ns[0]
    first_ready_ms = None
    reversals = 0
    last_dir = None
    spoken = 0
    ready_frames = 0
    missing_frames = 0
    for ts, dec in zip(timestamps_ns, decisions):
        if dec.should_speak:
            spoken += 1
        if dec.readiness == ReadinessState.READY:
            ready_frames += 1
            if first_ready_ms is None:
                first_ready_ms = (ts - t0) / 1e6
        if dec.readiness == ReadinessState.UNKNOWN:
            missing_frames += 1
        if dec.cue in (GuidanceCue.MOVE_LEFT_A_BIT, GuidanceCue.MOVE_RIGHT_A_BIT):
            if last_dir is not None and last_dir != dec.cue:
                reversals += 1
            last_dir = dec.cue
    return {
        "total_frames": len(decisions),
        "spoken_cues": spoken,
        "direction_reversals": reversals,
        "time_to_first_ready_ms": first_ready_ms,
        "ready_frames": ready_frames,
        "missing_or_invalid_frames": missing_frames,
    }
