"""B14 / F07: Multi-device guidance authorization lifecycle and cancellation guard.

Fixes F07-R01, F07-R02, F07-R04, F07-R05:
- strict_production_auth=True fails closed when independent authority_epoch,
  membership_epoch, expires_at_ns, or now_ns are missing.
- Validates local/actor/role/subject-action identity BEFORE advancing epoch
  high-water marks so spoofed messages cannot poison epoch state.
- Scopes invalidated plans and epoch high-water marks per session_id.
"""

from dataclasses import dataclass

from algorithms.guidance.controller import (
    GuidanceController,
    GuidanceFeedback,
    GuidanceSample,
    GuidanceTarget,
    PlanRef,
)
from algorithms.planning.multi_device import CameraRole
from contracts.timepoint import INT64_MAX, validate_timepoint


@dataclass(frozen=True)
class MultiDeviceEnvelope:
    local_device_id: str
    actor_device_id: str
    assigned_role: CameraRole
    expected_role: CameraRole
    subject_action_owner_id: str | None
    requires_subject_action: bool = False
    connected: bool = True
    authority_epoch: int | None = None
    membership_epoch: int | None = None
    expires_at_ns: int | None = None
    now_ns: int | None = None
    revoked: bool = False


class MultiDeviceGuidanceGuard:
    """Enforces device ownership, strict production authority, session-isolated epochs, and disconnect stop."""

    def __init__(
        self,
        controller: GuidanceController,
        *,
        local_device_id: str,
        strict_production_auth: bool = False,
    ):
        if not local_device_id:
            raise ValueError("local_device_id must be non-empty")
        self.controller = controller
        self.local_device_id = local_device_id
        self.strict_production_auth = bool(strict_production_auth)
        self._last_role_by_session: dict[str, CameraRole] = {}
        self._invalidated_by_session: dict[str, set[PlanRef]] = {}
        self._max_auth_by_session: dict[str, int] = {}
        self._max_memb_by_session: dict[str, int] = {}

    def _invalidate_plan(self, plan: PlanRef, state: str, reason: str) -> GuidanceFeedback:
        self._invalidated_by_session.setdefault(plan.session_id, set()).add(plan)
        self.controller.reset()
        return GuidanceFeedback(state, reason)

    def reset_session(self, session_id: str) -> None:
        self._last_role_by_session.pop(session_id, None)
        self._invalidated_by_session.pop(session_id, None)
        self._max_auth_by_session.pop(session_id, None)
        self._max_memb_by_session.pop(session_id, None)
        self.controller.reset()

    def update(
        self,
        *,
        envelope: MultiDeviceEnvelope,
        target: GuidanceTarget,
        sample: GuidanceSample,
    ) -> GuidanceFeedback:
        plan = target.plan
        if not plan.valid() or sample.plan != plan:
            return GuidanceFeedback("STALE", "plan_mismatch")
        sid = plan.session_id
        if plan in self._invalidated_by_session.get(sid, set()):
            self.controller.reset()
            return GuidanceFeedback("STALE", "plan_previously_invalidated")

        # F07-R04: Validate device identity, connection, revocation, actor, role, and owner
        # BEFORE checking or updating monotonic epoch high-water marks!
        if envelope.local_device_id != self.local_device_id:
            return self._invalidate_plan(plan, "STALE", "local_device_mismatch")

        if envelope.revoked:
            return self._invalidate_plan(plan, "REJECTED", "authorization_revoked")

        if not envelope.connected:
            return self._invalidate_plan(plan, "FAILED", "disconnected")

        if envelope.actor_device_id != self.local_device_id or plan.device_id != self.local_device_id:
            return self._invalidate_plan(plan, "REJECTED", "unauthorized_actor_device")

        if envelope.assigned_role != envelope.expected_role:
            return self._invalidate_plan(plan, "STALE", "role_mismatch")

        if envelope.requires_subject_action and envelope.subject_action_owner_id != self.local_device_id:
            return self._invalidate_plan(plan, "REJECTED", "subject_action_owner_unauthorized")

        # F07-R01 / F07-R02: Strict production mode fails closed if independent epoch/expiry missing
        if self.strict_production_auth:
            if (
                envelope.authority_epoch is None
                or envelope.membership_epoch is None
                or envelope.expires_at_ns is None
                or envelope.now_ns is None
            ):
                return self._invalidate_plan(plan, "STALE", "missing_independent_authority_fields")

        if envelope.expires_at_ns is not None and envelope.now_ns is not None:
            times = (envelope.expires_at_ns, envelope.now_ns)
            if any(type(x) is not int or not 0 <= x <= INT64_MAX for x in times):
                return self._invalidate_plan(plan, "STALE", "invalid_authority_time")
            try:
                now_ns = validate_timepoint(sample.now)
                if sample.now["domain"] != "DEVICE_MONOTONIC" or sample.now["clock_id"] != target.deadline["clock_id"]:
                    raise ValueError("Authority expiry requires the local clock")
            except (ValueError, KeyError, TypeError):
                return self._invalidate_plan(plan, "STALE", "invalid_authority_time")
            if max(envelope.now_ns, now_ns) >= envelope.expires_at_ns:
                return self._invalidate_plan(plan, "STALE", "authorization_expired")

        auth_epoch = envelope.authority_epoch if envelope.authority_epoch is not None else plan.authority_epoch
        memb_epoch = envelope.membership_epoch if envelope.membership_epoch is not None else plan.membership_epoch
        if (type(auth_epoch) is not int or type(memb_epoch) is not int
                or auth_epoch != plan.authority_epoch or memb_epoch != plan.membership_epoch):
            return self._invalidate_plan(plan, "STALE", "authorization_epoch_mismatch")

        max_auth = self._max_auth_by_session.get(sid, -1)
        max_memb = self._max_memb_by_session.get(sid, -1)
        if auth_epoch < max_auth or memb_epoch < max_memb:
            return self._invalidate_plan(plan, "STALE", "stale_epoch_regression")

        previous_role = self._last_role_by_session.get(sid)
        self._last_role_by_session[sid] = envelope.assigned_role
        self._max_auth_by_session[sid] = max(max_auth, auth_epoch)
        self._max_memb_by_session[sid] = max(max_memb, memb_epoch)
        if previous_role is not None and previous_role != envelope.assigned_role:
            return self._invalidate_plan(plan, "STALE", "role_changed")

        return self.controller.update(target, sample)
