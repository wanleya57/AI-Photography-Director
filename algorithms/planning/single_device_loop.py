"""B10 / B12 / F05 / F10: Single-device observe-plan-guide closed loop with atomic budget sync.

Fixes V4 consolidated review findings:
- F05-R01: In production_mode=True, apply_confirmed_observation() requires the active
  reservation to be IN_FLIGHT (cannot settle unstarted RESERVED) and requires explicit
  boolean `arrived` (not defaulted silently).
- F05-R02: step_guidance() binds target.plan and sample.plan to active PlanRef BEFORE
  any IN_FLIGHT transition; foreign steps return STALE without mutating reservation state.
- F05-R03: settle_late_receipt() sets relocalization_required=True so physical position
  must be re-confirmed via relocalize() before proposing new steps.
- F05-R05: In production_mode=True, actual_cost=None is strictly forbidden on observation,
  capture, and late-receipt settlement (predicted-cost fallback allowed only in offline mode).
- F05-R06: settle_late_receipt() appends a complete StepExecutionRecord with unique event ID.
- F10-R01: Adds SingleDeviceLoop.from_runtime_switch() wiring RuntimePolicySwitch directly.
"""

from dataclasses import dataclass, replace
import math
import time
from typing import Sequence

import numpy as np

from algorithms.guidance.controller import (
    GuidanceConfig,
    GuidanceController,
    GuidanceFeedback,
    GuidanceSample,
    GuidanceTarget,
    PlanRef,
)
from algorithms.planning.adapter import AdaptedProblem
from algorithms.planning.budget_adapter import BudgetAdapter, ReservationState
from algorithms.planning.model import Action, NONE, SAVED, in_place_only, receipt
from algorithms.planning.probabilistic import PolicyProposal, ProbabilisticPolicyRouter
from algorithms.spatial.geometry import is_se3


@dataclass(frozen=True)
class CaptureAuthorityReceipt:
    """Explicitly distinguishes production A/D transaction receipts from offline simulation."""

    receipt_id: str
    source: str  # "PRODUCTION_AD" or "OFFLINE_SIMULATION"
    plan_id: str
    step_id: str

    def __post_init__(self):
        if not self.receipt_id or not self.plan_id or not self.step_id:
            raise ValueError("CaptureAuthorityReceipt requires non-empty receipt_id, plan_id, and step_id")
        if self.source not in ("PRODUCTION_AD", "OFFLINE_SIMULATION"):
            raise ValueError(f"Unsupported receipt source: {self.source}")

    @classmethod
    def production_ad(cls, *, receipt_id: str, plan_id: str, step_id: str) -> "CaptureAuthorityReceipt":
        return cls(receipt_id=receipt_id, source="PRODUCTION_AD", plan_id=plan_id, step_id=step_id)

    @classmethod
    def offline_simulation(cls, *, plan_id: str, step_id: str, receipt_id: str = "sim_receipt") -> "CaptureAuthorityReceipt":
        return cls(receipt_id=receipt_id, source="OFFLINE_SIMULATION", plan_id=plan_id, step_id=step_id)


@dataclass(frozen=True)
class StepExecutionRecord:
    step_id: str
    action: Action
    executed_policy: str
    status: str
    plan_latency_ms: float
    guidance_latency_ms: float
    total_latency_ms: float
    remaining_budget: tuple[int, int, int, int, int]
    reason: str = ""
    event_id: str | None = None


class SingleDeviceLoop:
    """Stateful single-device observe-plan-guide coordinator."""

    def __init__(
        self,
        *,
        problem: AdaptedProblem,
        budget: BudgetAdapter,
        guidance: GuidanceController,
        router: ProbabilisticPolicyRouter,
        session_id: str,
        plan_id: str,
        device_id: str,
        authority_epoch: int = 1,
        membership_epoch: int = 1,
        production_mode: bool = True,
        default_policy_name: str = "CGLS",
        enable_2d_fallback: bool = True,
    ):
        self.problem = problem
        self.model = problem.model
        self.state = problem.state
        self.budget = budget
        self._problem_intent_id = budget.intent_id
        self.guidance = guidance
        self.router = router
        self.session_id = session_id
        self.plan_id = plan_id
        self.device_id = device_id
        self.authority_epoch = authority_epoch
        self.membership_epoch = membership_epoch
        self.production_mode = bool(production_mode)
        self.default_policy_name = default_policy_name
        self.enable_2d_fallback = enable_2d_fallback
        self.plan_revision = 0
        self._step_seq = 0
        self._event_seq = 0
        self._applied_frame_ids: set[str] = set()
        self._settled_late_steps: set[str] = set()
        self._pending_late_reservations: dict[str, tuple[str, Action, str]] = {}  # step_id -> (res_id, action, policy)
        self._active_reservation_id: str | None = None
        self._active_step_id: str | None = None
        self._active_action: Action | None = None
        self._active_proposal: PolicyProposal | None = None
        self._relocalization_required: bool = False
        self._round_terminated: bool = False
        self._records: list[StepExecutionRecord] = []

    @classmethod
    def from_runtime_switch(
        cls,
        *,
        problem: AdaptedProblem,
        budget: BudgetAdapter,
        guidance_config: GuidanceConfig,
        switch,
        session_id: str,
        plan_id: str,
        device_id: str,
        authority_epoch: int = 1,
        membership_epoch: int = 1,
        production_mode: bool = True,
    ) -> "SingleDeviceLoop":
        """F10-R01: Construct loop wired directly to RuntimePolicySwitch."""
        active_pol, _ = switch.resolve_active_policy()
        eff_gcfg = replace(guidance_config, metric_guidance_enabled=switch.enable_metric_3d_guidance)
        if not switch.enable_metric_3d_guidance:
            model = in_place_only(problem.model)
            if not switch.enable_2d_fallback:
                model = replace(model, allowed=np.zeros_like(model.allowed), local=np.zeros_like(model.local))
            problem = replace(problem, model=model)
        router = ProbabilisticPolicyRouter.from_runtime_switch(switch)
        return cls(
            problem=problem,
            budget=budget,
            guidance=GuidanceController(eff_gcfg),
            router=router,
            session_id=session_id,
            plan_id=plan_id,
            device_id=device_id,
            authority_epoch=authority_epoch,
            membership_epoch=membership_epoch,
            production_mode=production_mode,
            default_policy_name=active_pol,
            enable_2d_fallback=switch.enable_2d_fallback,
        )

    @property
    def records(self) -> tuple[StepExecutionRecord, ...]:
        return tuple(self._records)

    @property
    def pending_late_steps(self) -> tuple[str, ...]:
        return tuple(self._pending_late_reservations.keys())

    @property
    def relocalization_required(self) -> bool:
        return self._relocalization_required

    @property
    def round_terminated(self) -> bool:
        return self._round_terminated

    def _next_event_id(self) -> str:
        self._event_seq += 1
        return f"evt_{self.plan_id}_{self._event_seq:04d}"

    def current_plan_ref(self, step_id: str) -> PlanRef:
        return PlanRef(
            session_id=self.session_id,
            plan_id=self.plan_id,
            plan_revision=self.plan_revision,
            step_id=step_id,
            device_id=self.device_id,
            authority_epoch=self.authority_epoch,
            membership_epoch=self.membership_epoch,
        )

    def relocalize(self, confirmed_candidate_id: str) -> None:
        if self._active_step_id is not None or self._pending_late_reservations:
            raise RuntimeError("Settle or invalidate the current step before relocalizing")
        if confirmed_candidate_id not in self.problem.id_to_index:
            raise ValueError(f"Unknown candidate_id for relocalization: {confirmed_candidate_id}")
        idx = self.problem.id_to_index[confirmed_candidate_id]
        self.state = replace(self.state, pos=idx, B=self.budget.remaining)
        self._relocalization_required = False
        self.plan_revision += 1

    def begin_execution(self, step_id: str) -> None:
        """Explicitly transition the active reservation to IN_FLIGHT once execution begins."""
        if self._active_step_id != step_id or self._active_reservation_id is None:
            raise ValueError(f"No matching active reservation for step_id={step_id}")
        res = self.budget.get_reservation(self._active_reservation_id)
        if res is not None and res.state == ReservationState.RESERVED:
            self.budget.mark_in_flight(self._active_reservation_id)

    def propose_step(self, *, policy_name: str | None = None) -> tuple[str, PolicyProposal]:
        eff_policy = policy_name if policy_name is not None else self.default_policy_name
        if self._round_terminated or self.budget.final_capture_committed or self.budget.capture_attempted:
            raise RuntimeError("Round already terminated; cannot propose further steps")
        if self._relocalization_required:
            raise RuntimeError("Relocalization required after unknown arrival or late settlement before proposing")
        if self.budget.reconciliation_required:
            raise RuntimeError("Budget reconciliation required before proposing")
        if self._pending_late_reservations:
            raise RuntimeError("Cannot propose new step while previous started task awaits late receipt")
        if self.budget.intent_id != self._problem_intent_id:
            raise RuntimeError("Intent changed; build a new planning problem from current evidence")
        if self._active_step_id is not None or self._active_reservation_id is not None:
            raise RuntimeError("An active step is still pending settlement or cancellation")

        if not np.array_equal(self.state.B, self.budget.remaining):
            self.state = replace(self.state, B=self.budget.remaining)

        self._step_seq += 1
        self.plan_revision += 1
        step_id = f"step_{self._step_seq:03d}"
        proposal = self.router.propose(self.model, self.state, policy_name=eff_policy)
        if (proposal.action == NONE and proposal.executed_policy == "CGLS"
                and self.enable_2d_fallback and not self.guidance.config.metric_guidance_enabled
                and not np.any(self.model.allowed & ~np.eye(len(self.model.tau), dtype=bool))):
            fallback = self.router.propose(self.model, self.state, policy_name="DIRECT")
            proposal = replace(fallback, requested_policy=proposal.requested_policy,
                               fallback_reason="NO_CGLS_EVIDENCE",
                               latency_ms=proposal.latency_ms + fallback.latency_ms)
        action = proposal.action

        if action == NONE:
            self._round_terminated = True
            self._records.append(
                StepExecutionRecord(
                    step_id=step_id,
                    action=action,
                    executed_policy=proposal.executed_policy,
                    status="NO_ARTIFACT",
                    plan_latency_ms=proposal.latency_ms,
                    guidance_latency_ms=0.0,
                    total_latency_ms=proposal.latency_ms,
                    remaining_budget=tuple(int(x) for x in self.budget.remaining),
                    reason="no_feasible_terminal",
                    event_id=self._next_event_id(),
                )
            )
            return step_id, proposal

        if action == SAVED:
            self._active_step_id = step_id
            self._active_action = action
            self._active_proposal = proposal
            return step_id, proposal

        if action.kind == "OBSERVE":
            cost = self.model.move[self.state.pos, action.j] + self.model.obs[action.j]
        elif action.kind == "CAPTURE":
            cost = self.model.move[self.state.pos, action.j] + self.model.cap[action.j]
        else:
            raise ValueError(f"Unsupported action kind: {action.kind}")

        res_id = f"res_{step_id}"
        self.budget.reserve(res_id, step_id, action.kind, cost)
        self._active_reservation_id = res_id
        self._active_step_id = step_id
        self._active_action = action
        self._active_proposal = proposal
        return step_id, proposal

    def step_guidance(
        self,
        *,
        target: GuidanceTarget,
        sample: GuidanceSample,
        movement_already_spent_cost: Sequence[int] | None = None,
        confirmed_zero_spend: bool = False,
    ) -> tuple[GuidanceFeedback, float]:
        """Run one guidance update; F05-R02 binds target.plan to active PlanRef first."""
        t0 = time.perf_counter()
        if self._active_reservation_id is None or self._active_step_id is None:
            return GuidanceFeedback("STALE", "no_active_guidance_step"), (time.perf_counter() - t0) * 1000.0
        expected_plan = self.current_plan_ref(self._active_step_id)
        if target.plan != expected_plan or sample.plan != expected_plan:
            return GuidanceFeedback("STALE", "foreign_or_stale_step_plan"), (time.perf_counter() - t0) * 1000.0
        if not sample.cancelled and target.action_type != "STOP":
            assert self._active_action is not None
            action = self._active_action
            if target.action_type not in (action.kind, "2D_GUIDE"):
                return GuidanceFeedback("STALE", "guidance_action_mismatch"), (time.perf_counter() - t0) * 1000.0
            if target.mode == "2D" and (not self.enable_2d_fallback or action.j != self.state.pos):
                return GuidanceFeedback("FAILED", "2d_step_unavailable"), (time.perf_counter() - t0) * 1000.0
            if target.mode == "3D":
                approved_pose = self.problem.candidate_poses[action.j]
                if (approved_pose is None or not is_se3(target.T_map_from_target_ar)
                        or not np.allclose(approved_pose, target.T_map_from_target_ar, rtol=0, atol=1e-6)):
                    return GuidanceFeedback("STALE", "guidance_pose_mismatch"), (time.perf_counter() - t0) * 1000.0
        if type(confirmed_zero_spend) is not bool or (confirmed_zero_spend and movement_already_spent_cost is not None):
            raise ValueError("Provide either actual movement spend or an explicit zero-spend receipt")

        feedback = self.guidance.update(target, sample)
        elapsed_ms = (time.perf_counter() - t0) * 1000.0

        if self._active_reservation_id is not None:
            res = self.budget.get_reservation(self._active_reservation_id)
            if feedback.state in ("GUIDING", "REACHED") and res is not None and res.state == ReservationState.RESERVED:
                self.budget.mark_in_flight(self._active_reservation_id)
            elif feedback.state == "REJECTED" and res is not None:
                if movement_already_spent_cost is not None:
                    self.budget.reconcile_unknown_arrival(
                        self._active_reservation_id,
                        movement_already_spent_cost,
                        reason=f"rejected_after_spend:{feedback.reason}",
                    )
                    self.state = replace(self.state, B=self.budget.remaining)
                    self._relocalization_required = True
                    self._record_and_clear("REJECTED", elapsed_ms, feedback.reason)
                elif res.started and confirmed_zero_spend:
                    self.budget.mark_cancel_pending(self._active_reservation_id)
                    self.budget.cancel_reservation(
                        self._active_reservation_id,
                        reason=f"rejected_confirmed_zero_spend:{feedback.reason}",
                        confirmed_zero_spend=True,
                    )
                    self._record_and_clear("REJECTED", elapsed_ms, feedback.reason)
                elif res.started:
                    self.budget.mark_cancel_pending(
                        self._active_reservation_id,
                        reason=f"rejected_unknown_spend_awaiting_receipt:{feedback.reason}",
                    )
                    assert self._active_step_id is not None and self._active_action is not None and self._active_proposal is not None
                    self._pending_late_reservations[self._active_step_id] = (
                        self._active_reservation_id,
                        self._active_action,
                        self._active_proposal.executed_policy,
                    )
                    self._record_and_clear("CANCEL_PENDING", elapsed_ms, "awaiting_actual_spend_receipt")
                else:
                    self.budget.cancel_reservation(self._active_reservation_id, reason=feedback.reason)
                    self._record_and_clear("REJECTED", elapsed_ms, feedback.reason)
        return feedback, elapsed_ms

    def settle_late_receipt(
        self,
        *,
        step_id: str,
        actual_cost: Sequence[int] | None = None,
        succeeded: bool = False,
        confirmed_zero_spend: bool = False,
        reason: str = "late_receipt_settled",
        authority_receipt: CaptureAuthorityReceipt | None = None,
    ) -> np.ndarray:
        """F05-R03/R06: Settle CANCEL_PENDING task, archive record, require relocalization."""
        if step_id in self._settled_late_steps:
            raise ValueError(f"Duplicate late receipt for step_id={step_id}")
        if step_id not in self._pending_late_reservations:
            raise ValueError(f"No pending late reservation for step_id={step_id}")
        res_id, action, pol = self._pending_late_reservations[step_id]

        if type(succeeded) is not bool or type(confirmed_zero_spend) is not bool:
            raise ValueError("Receipt flags must be explicit booleans")
        if confirmed_zero_spend:
            if actual_cost is not None or succeeded:
                raise ValueError("Zero-spend cancellation conflicts with a spend or success receipt")
            rem = self.budget.cancel_reservation(res_id, reason=reason, confirmed_zero_spend=True)
            status = "LATE_ZERO_CANCELLED"
        else:
            if actual_cost is None:
                raise ValueError("actual_cost is required unless confirmed_zero_spend=True")
            if self.production_mode and action.kind == "CAPTURE":
                self._validate_capture_receipt(step_id, authority_receipt)
            rem = self.budget.settle(res_id, actual_cost, succeeded=succeeded, reason=reason)
            status = "LATE_SETTLED"

        self._pending_late_reservations.pop(step_id)
        self._settled_late_steps.add(step_id)
        # Update authoritative budget B ONLY; require physical relocalization before next move
        self.state = replace(self.state, B=rem)
        self._relocalization_required = True
        self._records.append(
            StepExecutionRecord(
                step_id=step_id,
                action=action,
                executed_policy=pol,
                status=status,
                plan_latency_ms=0.0,
                guidance_latency_ms=0.0,
                total_latency_ms=0.0,
                remaining_budget=tuple(int(x) for x in rem),
                reason=reason,
                event_id=self._next_event_id(),
            )
        )
        return rem

    def apply_confirmed_observation(
        self,
        *,
        step_id: str,
        frame_id: str,
        quality_score: float | None,
        features: np.ndarray | None,
        arrived: bool | None = None,
        actual_candidate_id: str | None = None,
        guidance_latency_ms: float = 0.0,
        actual_cost: Sequence[int] | None = None,
        jnd: float = 0.02,
        update_posterior: bool = True,
    ) -> StepExecutionRecord:
        if not isinstance(frame_id, str) or not frame_id.strip() or frame_id in self._applied_frame_ids:
            raise ValueError("Evidence requires a fresh frame ID")
        if not math.isfinite(guidance_latency_ms) or guidance_latency_ms < 0:
            raise ValueError("Invalid guidance latency")
        if self._active_step_id != step_id or self._active_action is None or self._active_action.kind != "OBSERVE":
            raise ValueError("No matching active OBSERVE step")
        res_id = self._active_reservation_id
        assert res_id is not None

        if self.production_mode:
            # F05-R01: Require started IN_FLIGHT execution and explicit boolean arrived
            res = self.budget.get_reservation(res_id)
            if res is None or res.state != ReservationState.IN_FLIGHT:
                raise RuntimeError("Production observation settlement requires an IN_FLIGHT reservation")
            if type(arrived) is not bool:
                raise ValueError("Production mode requires explicit boolean `arrived`")
            # F05-R05: Production mode forbids predicted-cost fallback (actual_cost=None)
            if actual_cost is None:
                raise ValueError("Production mode requires explicit actual_cost; predicted cost fallback is forbidden")
        else:
            if arrived is None:
                arrived = True

        index = self._active_action.j
        expected_candidate = self.problem.candidate_ids[index]
        position_mismatch = (
            (actual_candidate_id is not None and actual_candidate_id != expected_candidate)
            or (self.production_mode and index != self.state.pos and actual_candidate_id is None)
        )
        if arrived is not True or position_mismatch:
            reason = "arrival_candidate_unconfirmed" if arrived is True else "unknown_arrival"
            self.budget.reconcile_unknown_arrival(res_id, actual_cost, reason=reason)
            self.state = replace(self.state, B=self.budget.remaining)
            self._relocalization_required = True
            self._applied_frame_ids.add(frame_id)
            return self._record_and_clear("UNKNOWN_ARRIVAL", guidance_latency_ms, reason)

        if self.production_mode and quality_score is not None:
            incoming = np.asarray(features, dtype=float)
            if incoming.shape != self.state.features.shape:
                raise ValueError("Observation features must match the candidate matrix")
            features = self.state.features.copy()
            features[index] = incoming[index]

        candidate_state = receipt(
            self.model,
            self.state,
            index,
            quality_score,
            features=features,
            jnd=jnd,
            update=update_posterior,
            arrived=True,
        )
        succeeded = quality_score is not None
        authoritative_rem = self.budget.settle(
            res_id, actual_cost, succeeded=succeeded, reason="observed" if succeeded else "obs_failed"
        )
        self.state = replace(candidate_state, B=authoritative_rem)
        self._applied_frame_ids.add(frame_id)
        return self._record_and_clear(
            "OBSERVED" if succeeded else "OBSERVE_FAILED",
            guidance_latency_ms,
            "ok" if succeeded else "observation_failed",
        )

    def finalize_capture(
        self,
        *,
        step_id: str,
        succeeded: bool,
        guidance_latency_ms: float = 0.0,
        actual_cost: Sequence[int] | None = None,
        authority_receipt: CaptureAuthorityReceipt | None = None,
    ) -> StepExecutionRecord:
        if not math.isfinite(guidance_latency_ms) or guidance_latency_ms < 0:
            raise ValueError("Invalid guidance latency")
        if self._active_step_id != step_id or self._active_action is None:
            raise ValueError("No matching active terminal step")
        if self._active_action == SAVED:
            self._round_terminated = True
            return self._record_and_clear("SAVED", guidance_latency_ms, "saved_selected")
        if self._active_action.kind != "CAPTURE":
            raise ValueError("Active step is not CAPTURE")
        if type(succeeded) is not bool:
            raise ValueError("Capture outcome must be an explicit boolean")
        self._validate_capture_receipt(step_id, authority_receipt)
        assert authority_receipt is not None and self._active_reservation_id is not None
        if self.production_mode and actual_cost is None:
            raise ValueError("Production CAPTURE requires explicit actual_cost")

        authoritative_rem = self.budget.settle(
            self._active_reservation_id,
            actual_cost,
            succeeded=succeeded,
            reason=f"captured:{authority_receipt.receipt_id}" if succeeded else f"capture_failed:{authority_receipt.receipt_id}",
        )
        self.state = replace(self.state, B=authoritative_rem)
        self._round_terminated = True
        return self._record_and_clear(
            "CAPTURED" if succeeded else "CAPTURE_FAILED",
            guidance_latency_ms,
            "ok" if succeeded else "capture_failed",
        )

    def _validate_capture_receipt(self, step_id: str, authority_receipt: CaptureAuthorityReceipt | None) -> None:
        if not isinstance(authority_receipt, CaptureAuthorityReceipt):
            raise ValueError("authority_receipt is required; default placeholder receipts are forbidden")
        if authority_receipt.plan_id != self.plan_id or authority_receipt.step_id != step_id:
            raise ValueError("authority_receipt plan_id/step_id mismatch")
        if self.production_mode and authority_receipt.source != "PRODUCTION_AD":
            raise PermissionError("OFFLINE_SIMULATION receipt cannot authorize CAPTURE in production_mode")

    def invalidate_and_reset(self, *, new_intent_id: str | None = None) -> int:
        if self._active_reservation_id is not None and self._active_step_id is not None:
            res = self.budget.get_reservation(self._active_reservation_id)
            if res is not None and res.state in (ReservationState.IN_FLIGHT, ReservationState.CANCEL_PENDING):
                assert self._active_action is not None and self._active_proposal is not None
                self._pending_late_reservations[self._active_step_id] = (
                    self._active_reservation_id,
                    self._active_action,
                    self._active_proposal.executed_policy,
                )
        cancelled = self.budget.invalidate_epoch(new_intent_id=new_intent_id)
        self.guidance.reset()
        self.plan_revision += 1
        if self._active_step_id is not None:
            pending = self._active_step_id in self._pending_late_reservations
            self._record_and_clear("CANCEL_PENDING" if pending else "CANCELLED", 0.0, "epoch_invalidated")
        return cancelled

    def latency_summary(self) -> dict[str, float]:
        totals = [r.total_latency_ms for r in self._records]
        plans = [r.plan_latency_ms for r in self._records]
        guides = [r.guidance_latency_ms for r in self._records]
        return {
            "count": float(len(totals)),
            "plan_p50_ms": float(np.percentile(plans, 50)) if plans else 0.0,
            "plan_p95_ms": float(np.percentile(plans, 95)) if plans else 0.0,
            "guidance_p50_ms": float(np.percentile(guides, 50)) if guides else 0.0,
            "guidance_p95_ms": float(np.percentile(guides, 95)) if guides else 0.0,
            "total_p50_ms": float(np.percentile(totals, 50)) if totals else 0.0,
            "total_p95_ms": float(np.percentile(totals, 95)) if totals else 0.0,
        }

    def _record_and_clear(self, status: str, guidance_latency_ms: float, reason: str) -> StepExecutionRecord:
        assert self._active_step_id is not None
        assert self._active_action is not None
        assert self._active_proposal is not None
        rec = StepExecutionRecord(
            step_id=self._active_step_id,
            action=self._active_action,
            executed_policy=self._active_proposal.executed_policy,
            status=status,
            plan_latency_ms=self._active_proposal.latency_ms,
            guidance_latency_ms=float(guidance_latency_ms),
            total_latency_ms=self._active_proposal.latency_ms + float(guidance_latency_ms),
            remaining_budget=tuple(int(x) for x in self.budget.remaining),
            reason=reason,
            event_id=self._next_event_id(),
        )
        self._records.append(rec)
        self._active_reservation_id = None
        self._active_step_id = None
        self._active_action = None
        self._active_proposal = None
        return rec
