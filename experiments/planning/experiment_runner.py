"""B15 / F09: Locked experiment policies, ablation toggles, calibration gate, and full trace logger.

Fixes F09 defects:
- Archives complete experiment parameters (jnd, cgls_patience, nei_power, margin,
  calibration_gate, ablation, seed, real_device) in every JSONL record.
- Unifies shared_terminal handling in NEI cold-start fallback.
- Preserves Model.allowed safety boundary independent of local-mask ablation.
"""

from dataclasses import asdict, dataclass, replace
import json
from pathlib import Path
from typing import Callable

import numpy as np

from algorithms.planning.model import Action, Model, State, best_terminal, in_place_only, observe_options
from algorithms.planning.policies import (
    cgls,
    cost_aware_nei,
    direct_capture,
    dvaps,
    normals,
)
from algorithms.planning.probabilistic import CalibrationGate
from algorithms.planning.runner import run as run_reference


@dataclass(frozen=True)
class AblationConfig:
    disable_posterior_update: bool = False
    disable_local_mask: bool = False
    ignore_failure_prob: bool = False
    shared_terminal: bool = False


@dataclass(frozen=True)
class ExperimentConfig:
    policy: str  # "DIRECT", "CGLS", "RANDOM_2D", "NEI", "DVAPS"
    seed: int = 42
    real_device: bool = False
    gate: CalibrationGate = CalibrationGate()
    ablation: AblationConfig = AblationConfig()
    jnd: float = 0.02
    cgls_patience: int = 2
    nei_power: int = 8
    margin: float = 0.001

    def validate(self) -> None:
        p = self.policy.upper()
        if p not in ("DIRECT", "CGLS", "RANDOM_2D", "NEI", "DVAPS"):
            raise ValueError(f"Unsupported experiment policy: {self.policy}")
        if self.real_device and p in ("NEI", "DVAPS") and not self.gate.probabilistic_allowed:
            raise PermissionError(
                f"Uncalibrated probabilistic policy '{p}' is forbidden on real devices"
            )


def _apply_model_ablation(m: Model, ablation: AblationConfig) -> Model:
    # Note: Model.allowed (hard safety boundary) is NEVER relaxed by disable_local_mask
    local = m.allowed.copy() if ablation.disable_local_mask else m.local
    success = np.ones_like(m.success, dtype=float) if ablation.ignore_failure_prob else m.success
    if ablation.disable_local_mask or ablation.ignore_failure_prob:
        return replace(m, local=local, success=success)
    return m


def make_locked_policy(config: ExperimentConfig) -> Callable[[Model, State], Action]:
    config.validate()
    p = config.policy.upper()
    rng = np.random.default_rng(config.seed)

    if p == "DIRECT":
        return lambda m, s: direct_capture(m, s)

    if p == "CGLS":
        return lambda m, s: cgls(
            m,
            s,
            patience=config.cgls_patience,
            shared_terminal=config.ablation.shared_terminal,
        )

    if p == "RANDOM_2D":
        def _random_2d(m: Model, s: State) -> Action:
            in_place = in_place_only(m)
            if not observe_options(in_place, s) or rng.random() < 0.35:
                return best_terminal(in_place, s)[0]
            return Action("OBSERVE", s.pos)
        return _random_2d

    if p == "NEI":
        def _nei(m: Model, s: State) -> Action:
            if not s.observed:
                return cgls(
                    m,
                    s,
                    patience=config.cgls_patience,
                    shared_terminal=config.ablation.shared_terminal,
                )
            z = normals(len(s.mu), power=config.nei_power, seed=config.seed)
            return cost_aware_nei(m, s, z=z, margin=config.margin)
        return _nei

    return lambda m, s: dvaps(m, s, h=2, margin=config.margin)


def run_experiment_trial(
    m: Model,
    s: State,
    oracle,
    config: ExperimentConfig,
    *,
    trial_id: str = "trial_001",
    trace_path: Path | None = None,
) -> dict:
    """Execute a simulated trial and archive its full configuration and trace."""
    config.validate()
    if config.real_device:
        raise ValueError("Real-device trials require the device execution ledger")
    eff_model = _apply_model_ablation(m, config.ablation)
    policy_fn = make_locked_policy(config)
    result = run_reference(
        eff_model,
        s,
        policy_fn,
        oracle,
        jnd=config.jnd,
        update=not config.ablation.disable_posterior_update,
    )
    record = {
        "trial_id": trial_id,
        "policy": config.policy.upper(),
        "seed": config.seed,
        "real_device": config.real_device,
        "jnd": config.jnd,
        "cgls_patience": config.cgls_patience,
        "nei_power": config.nei_power,
        "margin": config.margin,
        "calibration_gate": asdict(config.gate),
        "ablation": asdict(config.ablation),
        "status": result["status"],
        "action": {"kind": result["action"].kind, "j": int(result["action"].j)},
        "quality": result["quality"],
        "net": result["net"],
        "used": [int(x) for x in result["used"]],
        "trace": [
            {"kind": kind, "j": int(j), "ok": bool(ok), "remaining": [int(v) for v in rem]}
            for kind, j, ok, rem in result["trace"]
        ],
    }
    if trace_path is not None:
        trace_path.parent.mkdir(parents=True, exist_ok=True)
        with trace_path.open("a", encoding="utf-8") as f:
            f.write(json.dumps(record, ensure_ascii=False, allow_nan=False) + "\n")
    return record
