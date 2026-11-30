"""Planning-only public entry point. External owners authorize/execute actions."""
from dataclasses import dataclass
import numpy as np

from .model import Action, Model, State, NONE, SAVED, best_terminal, terminal, observe_options, receipt
from .policies import direct_capture, cgls, cost_aware_nei, dvaps, lookahead, noisy_ei, normals
from .runner import run


@dataclass(frozen=True)
class StrategyFlags:
    h1_passed: bool = False
    h2_passed: bool = False
    probability_calibrated: bool = False
    enable_experiment: bool = False

    def __post_init__(self):
        if not all(type(value) is bool for value in (
                self.h1_passed, self.h2_passed,
                self.probability_calibrated, self.enable_experiment)):
            raise ValueError("strategy flags must be explicit booleans")


def propose(m, s, strategy="direct", *, flags=StrategyFlags()):
    """Gated proposal. Default is current-position capture or saved artifact.

    Explicit research calls to the policies are for offline simulation. The
    adapter must supply fresh approvals and real calibration/acceptance status.
    """
    if strategy not in ("direct", "cgls", "nei", "lobo", "dvaps", "dvaps1"):
        raise ValueError("unknown strategy")
    if len(m.tau) != len(s.mu):
        raise ValueError("model/state candidate mismatch")
    if not flags.h1_passed or not flags.h2_passed:
        # A predicted score must not drive a spatial move with gates closed.
        candidates = np.full(len(s.mu), np.nan)
        if np.isfinite(s.last[s.pos]):
            candidates[s.pos] = s.last[s.pos]
        else:
            # Current capture is a baseline proposal without a quality claim.
            cost = m.move[s.pos, s.pos] + m.cap[s.pos]
            if m.saved is not None:
                return SAVED
            return Action("CAPTURE", s.pos) if m.allowed[s.pos, s.pos] and np.all(cost <= s.B) else NONE
        return best_terminal(m, s, candidates)[0]
    if strategy == "direct" or not flags.enable_experiment:
        return direct_capture(m, s)
    if strategy == "cgls":
        return cgls(m, s)
    if not flags.probability_calibrated:
        return direct_capture(m, s)
    if strategy in ("nei", "lobo"):
        return cost_aware_nei(m, s)
    return dvaps(m, s, h=1 if strategy == "dvaps1" else 2)
