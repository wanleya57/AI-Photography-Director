"""B11 / F04: BudgetAdapter for 5D integer resource ledger and fault reconciliation.

Guarantees:
- Reservation.cost is an immutable 5-tuple of Python ints.
- Explicit ReservationState lifecycle: RESERVED, IN_FLIGHT, CANCEL_PENDING,
  SETTLED, CANCELLED, plus `started: bool` tracking whether execution began.
- Started tasks (IN_FLIGHT or started CANCEL_PENDING) CANNOT be deleted by
  cancel_reservation() unless `confirmed_zero_spend=True` is explicitly provided.
- CANCEL_PENDING and IN_FLIGHT records are preserved across invalidate_epoch()
  until settled with real spend or explicitly zero-spend cancelled.
- Separates `capture_attempted` (True on any settled CAPTURE, preventing retry
  per r11/r12 runner contract) from `final_capture_committed` (True ONLY when
  CAPTURE succeeded).
"""

from dataclasses import dataclass, replace
from enum import Enum
from typing import Sequence

import numpy as np

from algorithms.planning.core_math import integer_resource


class ReservationState(str, Enum):
    RESERVED = "RESERVED"
    IN_FLIGHT = "IN_FLIGHT"
    CANCEL_PENDING = "CANCEL_PENDING"
    SETTLED = "SETTLED"
    CANCELLED = "CANCELLED"


@dataclass(frozen=True)
class Reservation:
    reservation_id: str
    step_id: str
    action_kind: str  # "OBSERVE" or "CAPTURE"
    cost: tuple[int, int, int, int, int]
    epoch: int
    intent_id: str
    state: ReservationState = ReservationState.RESERVED
    started: bool = False

    def __post_init__(self):
        c = integer_resource(self.cost, (5,))
        object.__setattr__(self, "cost", tuple(int(x) for x in c))


@dataclass(frozen=True)
class LedgerEntry:
    event_type: str  # "RESERVE", "IN_FLIGHT", "SETTLE", "CANCEL", "CANCEL_PENDING", "RECONCILE_UNKNOWN", "EPOCH_RESET"
    reservation_id: str | None
    step_id: str | None
    action_kind: str | None
    amount: tuple[int, int, int, int, int]
    succeeded: bool | None
    reason: str


class BudgetAdapter:
    """Authoritative-mirror 5D integer resource ledger for a single planning round."""

    def __init__(self, initial_budget: Sequence[int], *, intent_id: str, epoch: int = 0):
        init_arr = integer_resource(initial_budget, (5,))
        self._initial: tuple[int, int, int, int, int] = tuple(int(x) for x in init_arr)
        self._settled = np.zeros(5, dtype=np.int64)
        self._reservations: dict[str, Reservation] = {}
        self._seen_reservation_ids: set[str] = set()
        self._capture_attempted: bool = False
        self._final_capture_committed: bool = False
        self._reconciliation_required: bool = False
        self._intent_id = str(intent_id)
        self._epoch = int(epoch)
        self._entries: list[LedgerEntry] = []

    @property
    def intent_id(self) -> str:
        return self._intent_id

    @property
    def epoch(self) -> int:
        return self._epoch

    @property
    def initial_budget(self) -> np.ndarray:
        return np.array(self._initial, dtype=np.int64)

    @property
    def settled_total(self) -> np.ndarray:
        return self._settled.copy()

    @property
    def reserved_total(self) -> np.ndarray:
        total = np.zeros(5, dtype=np.int64)
        for r in self._reservations.values():
            if r.state in (ReservationState.RESERVED, ReservationState.IN_FLIGHT, ReservationState.CANCEL_PENDING):
                total += np.array(r.cost, dtype=np.int64)
        return total

    @property
    def overspend_deficit(self) -> np.ndarray:
        return np.maximum(0, self._settled - self.initial_budget)

    @property
    def remaining(self) -> np.ndarray:
        return np.maximum(0, self.initial_budget - self._settled - self.reserved_total)

    @property
    def capture_attempted(self) -> bool:
        return self._capture_attempted

    @property
    def final_capture_committed(self) -> bool:
        return self._final_capture_committed

    @property
    def reconciliation_required(self) -> bool:
        return self._reconciliation_required

    @property
    def active_reservations(self) -> tuple[Reservation, ...]:
        return tuple(self._reservations.values())

    @property
    def entries(self) -> tuple[LedgerEntry, ...]:
        return tuple(self._entries)

    def get_reservation(self, reservation_id: str) -> Reservation | None:
        return self._reservations.get(reservation_id)

    def can_afford(self, cost: Sequence[int]) -> bool:
        if self._reconciliation_required:
            return False
        c = integer_resource(cost, (5,))
        return bool(np.all(c <= self.remaining))

    def reserve(
        self,
        reservation_id: str,
        step_id: str,
        action_kind: str,
        cost: Sequence[int],
    ) -> Reservation:
        if self._reconciliation_required:
            raise RuntimeError("Budget reconciliation required before new reservations")
        if not reservation_id or reservation_id in self._seen_reservation_ids:
            raise ValueError(f"Duplicate, reused, or empty reservation_id: {reservation_id}")
        if action_kind not in ("OBSERVE", "CAPTURE"):
            raise ValueError(f"Unsupported action_kind: {action_kind}")
        if action_kind == "CAPTURE":
            if self._final_capture_committed or self._capture_attempted:
                raise ValueError("Final capture already attempted or committed in this round")
            if any(r.action_kind == "CAPTURE" for r in self._reservations.values()):
                raise ValueError("A final capture reservation is already pending")
        c = integer_resource(cost, (5,))
        if np.any(c > self.remaining):
            raise ValueError("Insufficient remaining budget for reservation")
        cost_tuple = tuple(int(x) for x in c)
        res = Reservation(
            reservation_id=reservation_id,
            step_id=step_id,
            action_kind=action_kind,
            cost=cost_tuple,
            epoch=self._epoch,
            intent_id=self._intent_id,
            state=ReservationState.RESERVED,
            started=False,
        )
        self._reservations[reservation_id] = res
        self._seen_reservation_ids.add(reservation_id)
        self._entries.append(
            LedgerEntry("RESERVE", reservation_id, step_id, action_kind, cost_tuple, None, "reserved")
        )
        return res

    def mark_in_flight(self, reservation_id: str) -> Reservation:
        """Transition a RESERVED reservation to IN_FLIGHT once execution starts."""
        if reservation_id not in self._reservations:
            raise ValueError(f"Unknown reservation_id: {reservation_id}")
        res = self._reservations[reservation_id]
        if res.state != ReservationState.RESERVED:
            raise ValueError(f"Cannot mark_in_flight from state {res.state}")
        updated = replace(res, state=ReservationState.IN_FLIGHT, started=True)
        self._reservations[reservation_id] = updated
        self._entries.append(
            LedgerEntry("IN_FLIGHT", reservation_id, res.step_id, res.action_kind, res.cost, None, "execution_started")
        )
        return updated

    def mark_cancel_pending(self, reservation_id: str, *, reason: str = "cancel_pending") -> Reservation:
        """Mark an IN_FLIGHT reservation as CANCEL_PENDING awaiting actual spend or zero-spend receipt."""
        if reservation_id not in self._reservations:
            raise ValueError(f"Unknown reservation_id: {reservation_id}")
        res = self._reservations[reservation_id]
        if res.state == ReservationState.CANCEL_PENDING:
            return res
        if res.state != ReservationState.IN_FLIGHT:
            raise ValueError(f"Cannot mark_cancel_pending from state {res.state}")
        updated = replace(res, state=ReservationState.CANCEL_PENDING)
        self._reservations[reservation_id] = updated
        self._entries.append(
            LedgerEntry("CANCEL_PENDING", reservation_id, res.step_id, res.action_kind, res.cost, False, reason)
        )
        return updated

    def _apply_settlement(
        self,
        reservation_id: str,
        actual_cost: Sequence[int] | None,
        *,
        event_type: str,
        succeeded: bool,
        reason: str,
        track_capture_outcome: bool,
    ) -> np.ndarray:
        if reservation_id not in self._reservations:
            raise ValueError(f"Unknown reservation_id: {reservation_id}")
        res = self._reservations[reservation_id]
        spent = np.array(res.cost, dtype=np.int64) if actual_cost is None else integer_resource(actual_cost, (5,))

        other_reserved = np.zeros(5, dtype=np.int64)
        for rid, other in self._reservations.items():
            if rid != reservation_id:
                other_reserved += np.array(other.cost, dtype=np.int64)

        init_arr = self.initial_budget
        new_settled = self._settled + spent
        conflict_with_other = bool(np.any(new_settled + other_reserved > init_arr))
        exceeded_total = bool(np.any(new_settled > init_arr))

        self._reservations.pop(reservation_id)
        self._settled = new_settled
        if track_capture_outcome and res.action_kind == "CAPTURE":
            self._capture_attempted = True
            if succeeded:
                self._final_capture_committed = True
        self._entries.append(
            LedgerEntry(
                event_type,
                reservation_id,
                res.step_id,
                res.action_kind,
                tuple(int(x) for x in spent),
                bool(succeeded),
                reason,
            )
        )

        if conflict_with_other or exceeded_total:
            self._reconciliation_required = True
            for other_id, other_res in list(self._reservations.items()):
                if other_res.state != ReservationState.CANCEL_PENDING:
                    self._reservations[other_id] = replace(other_res, state=ReservationState.CANCEL_PENDING)
                    self._entries.append(
                        LedgerEntry(
                            "CANCEL_PENDING",
                            other_id,
                            other_res.step_id,
                            other_res.action_kind,
                            other_res.cost,
                            False,
                            "cancel_requested_due_to_sibling_overspend",
                        )
                    )
        return self.remaining

    def settle(
        self,
        reservation_id: str,
        actual_cost: Sequence[int] | None = None,
        *,
        succeeded: bool,
        reason: str = "settled",
    ) -> np.ndarray:
        """Settle a RESERVED, IN_FLIGHT, or CANCEL_PENDING reservation with actual_cost."""
        return self._apply_settlement(
            reservation_id,
            actual_cost,
            event_type="SETTLE",
            succeeded=succeeded,
            reason=reason,
            track_capture_outcome=True,
        )

    def cancel_reservation(
        self,
        reservation_id: str,
        *,
        reason: str = "cancelled",
        confirmed_zero_spend: bool = False,
    ) -> np.ndarray:
        """Release a reservation without charging.

        Started reservations (IN_FLIGHT or CANCEL_PENDING with started=True) CANNOT be
        deleted unless `confirmed_zero_spend=True` confirms zero real spend from execution owner.
        """
        if reservation_id not in self._reservations:
            raise ValueError(f"Unknown reservation_id: {reservation_id}")
        res = self._reservations[reservation_id]
        if res.state == ReservationState.IN_FLIGHT:
            raise RuntimeError("Cannot cancel an IN_FLIGHT reservation without settling or reconciling actual spend")
        if res.state == ReservationState.CANCEL_PENDING and res.started and not confirmed_zero_spend:
            raise RuntimeError(
                "Cannot delete started CANCEL_PENDING reservation without explicit confirmed_zero_spend receipt"
            )
        self._reservations.pop(reservation_id)
        self._entries.append(
            LedgerEntry(
                "CANCEL",
                reservation_id,
                res.step_id,
                res.action_kind,
                res.cost,
                False,
                reason,
            )
        )
        return self.remaining

    def reconcile_unknown_arrival(
        self,
        reservation_id: str,
        actual_spent_cost: Sequence[int] | None = None,
        *,
        reason: str = "unknown_arrival_reconciled",
    ) -> np.ndarray:
        return self._apply_settlement(
            reservation_id,
            actual_spent_cost,
            event_type="RECONCILE_UNKNOWN",
            succeeded=False,
            reason=reason,
            track_capture_outcome=False,
        )

    def clear_reconciliation_flag(self) -> None:
        if np.any(self.overspend_deficit > 0) or len(self._reservations) > 0:
            raise RuntimeError("Cannot clear reconciliation while deficit or pending reservations remain")
        self._reconciliation_required = False

    def invalidate_epoch(self, *, new_intent_id: str | None = None, new_epoch: int | None = None) -> int:
        """Validate new_epoch FIRST; preserve IN_FLIGHT and CANCEL_PENDING across epochs."""
        if new_epoch is not None:
            if isinstance(new_epoch, bool) or not isinstance(new_epoch, int) or new_epoch < self._epoch:
                raise ValueError("Epoch cannot regress")
            target_epoch = new_epoch
        else:
            target_epoch = self._epoch + 1

        affected = 0
        for rid, res in list(self._reservations.items()):
            if res.state == ReservationState.RESERVED:
                affected += 1
                self._reservations.pop(rid)
                self._entries.append(
                    LedgerEntry("EPOCH_RESET", rid, res.step_id, res.action_kind, res.cost, False, "epoch_or_intent_changed")
                )
            elif res.state == ReservationState.IN_FLIGHT:
                affected += 1
                self._reservations[rid] = replace(res, state=ReservationState.CANCEL_PENDING)
                self._entries.append(
                    LedgerEntry(
                        "CANCEL_PENDING", rid, res.step_id, res.action_kind, res.cost, False,
                        "in_flight_preserved_as_cancel_pending_across_epoch",
                    )
                )
            elif res.state == ReservationState.CANCEL_PENDING:
                # Preserve CANCEL_PENDING across epochs until settled or confirmed zero-spend cancelled
                pass
        if new_intent_id is not None:
            self._intent_id = str(new_intent_id)
        self._epoch = target_epoch
        return affected
