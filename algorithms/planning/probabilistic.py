"""B09 / F08: Probabilistic policy wiring (NEI / DVAPS), calibration gating, and replay.

Fixes F08 defects:
- Total wall-clock latency includes fallback execution time.
- Applies consistent soft latency budget checks across ONE_STEP, NEI, and DVAPS
  (explicitly documented as post-step soft budget fallback, not preemptive RTOS cutoff).
- Supports direct wiring from F10 RuntimePolicySwitch and reports P50/P95/P99 latencies.
"""

from dataclasses import dataclass, replace
import math
import time

import numpy as np

from algorithms.planning.model import Action, Model, State
from algorithms.planning.policies import (
    cgls,
    cost_aware_nei,
    direct_capture,
    dvaps,
    lookahead,
    normals,
)
from algorithms.planning.runner import run as run_reference


@dataclass(frozen=True)
class CalibrationGate:
    h1_passed: bool = False
    h2_passed: bool = False
    noise_calibrated: bool = False
    failure_model_calibrated: bool = False
    experimental_switch_enabled: bool = False

    def __post_init__(self):
        for name in (
            "h1_passed",
            "h2_passed",
            "noise_calibrated",
            "failure_model_calibrated",
            "experimental_switch_enabled",
        ):
            val = getattr(self, name)
            if type(val) is not bool:
                raise TypeError(f"CalibrationGate.{name} must be a strict bool, got {type(val).__name__}")

    @property
    def probabilistic_allowed(self) -> bool:
        return bool(
            self.h1_passed
            and self.h2_passed
            and self.noise_calibrated
            and self.failure_model_calibrated
            and self.experimental_switch_enabled
        )


@dataclass(frozen=True)
class PolicyProposal:
    action: Action
    requested_policy: str
    executed_policy: str
    latency_ms: float
    fallback_reason: str | None = None


class ProbabilisticPolicyRouter:
    """Routes between DirectCapture, CGLS, ONE_STEP, cost-aware NEI, and DVAPS with safety fallbacks."""

    def __init__(
        self,
        *,
        gate: CalibrationGate = CalibrationGate(),
        max_latency_ms: float = 50.0,
        nei_power: int = 8,
        nei_seed: int = 734,
        margin: float = 0.001,
        cgls_patience: int = 2,
        fallback_policy: str = "CGLS",
    ):
        if not math.isfinite(max_latency_ms) or max_latency_ms <= 0:
            raise ValueError("max_latency_ms must be finite and positive")
        if fallback_policy not in ("DIRECT", "CGLS"):
            raise ValueError("Fallback policy must be DIRECT or CGLS")
        self.gate = gate
        self.max_latency_ms = float(max_latency_ms)
        self.nei_power = int(nei_power)
        self.nei_seed = int(nei_seed)
        self.margin = float(margin)
        self.cgls_patience = int(cgls_patience)
        self.fallback_policy = fallback_policy

    @classmethod
    def from_runtime_switch(cls, switch) -> "ProbabilisticPolicyRouter":
        active_policy, _ = switch.resolve_active_policy()
        return cls(
            gate=replace(switch.calibration_gate, experimental_switch_enabled=active_policy in ("NEI", "DVAPS")),
            max_latency_ms=switch.max_plan_latency_ms,
            fallback_policy=switch.fallback_policy.upper(),
        )

    def _fallback(self, m, s, requested, started_at, reason) -> PolicyProposal:
        if self.fallback_policy == "DIRECT":
            action, policy = direct_capture(m, s), "DIRECT_CAPTURE"
        else:
            action, policy = cgls(m, s, patience=self.cgls_patience), "CGLS"
        return PolicyProposal(action, requested, policy, (time.perf_counter() - started_at) * 1000.0, reason)

    def propose(self, m: Model, s: State, *, policy_name: str = "DVAPS") -> PolicyProposal:
        req = policy_name.upper()
        t0 = time.perf_counter()

        if req in ("DIRECT", "DIRECT_CAPTURE"):
            act = direct_capture(m, s)
            return PolicyProposal(act, req, "DIRECT_CAPTURE", (time.perf_counter() - t0) * 1000.0)

        if req == "CGLS":
            act = cgls(m, s, patience=self.cgls_patience)
            return PolicyProposal(act, req, "CGLS", (time.perf_counter() - t0) * 1000.0)

        if req not in ("NEI", "DVAPS", "ONE_STEP"):
            raise ValueError(f"Unknown policy_name: {policy_name}")

        if not self.gate.probabilistic_allowed:
            return self._fallback(m, s, req, t0, "CALIBRATION_GATE_CLOSED")

        if req == "ONE_STEP":
            act = lookahead(m, s, h=1, order=9, margin=self.margin)[0]
        elif req == "NEI":
            if not s.observed:
                return self._fallback(m, s, req, t0, "NO_INCUMBENT_OBSERVATION")
            z = normals(len(s.mu), power=self.nei_power, seed=self.nei_seed)
            act = cost_aware_nei(m, s, z=z, margin=self.margin)
        else:
            act = dvaps(m, s, h=2, margin=self.margin)
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        if elapsed_ms > self.max_latency_ms:
            return self._fallback(m, s, req, t0, "LATENCY_BUDGET_EXCEEDED")
        return PolicyProposal(act, req, req, elapsed_ms)


def replay_episode(
    m: Model,
    s: State,
    oracle,
    *,
    router: ProbabilisticPolicyRouter,
    policy_name: str = "DVAPS",
    jnd: float = 0.02,
    update: bool = True,
) -> dict:
    """Replay a full episode with P50/P95/P99 latency & fallback logging per decision step."""
    proposals: list[PolicyProposal] = []

    def _wrapped(model: Model, state: State) -> Action:
        prop = router.propose(model, state, policy_name=policy_name)
        proposals.append(prop)
        return prop.action

    result = run_reference(m, s, _wrapped, oracle, jnd=jnd, update=update)
    latencies = [p.latency_ms for p in proposals]
    result["proposals"] = proposals
    result["latency_p50_ms"] = float(np.percentile(latencies, 50)) if latencies else 0.0
    result["latency_p95_ms"] = float(np.percentile(latencies, 95)) if latencies else 0.0
    result["latency_p99_ms"] = float(np.percentile(latencies, 99)) if latencies else 0.0
    result["fallback_count"] = sum(1 for p in proposals if p.fallback_reason is not None)
    return result
