"""Finite static candidate model from r11; inputs are supplied by external owners."""
from dataclasses import dataclass, replace
import numpy as np

from .core_math import belief, integer_resource, posterior


@dataclass(frozen=True)
class Model:
    move: np.ndarray
    obs: np.ndarray
    cap: np.ndarray
    allowed: np.ndarray
    tau: np.ndarray
    success: np.ndarray
    w: np.ndarray
    local: np.ndarray
    feature_weights: np.ndarray
    saved: float | None = None

    def __post_init__(self):
        n = np.size(self.tau)
        for name, shape in (("move", (n, n, 5)), ("obs", (n, 5)), ("cap", (n, 5))):
            object.__setattr__(self, name, integer_resource(getattr(self, name), shape))
        if np.any(self.obs[:, 0] < 1) or np.any(self.cap[:, 0]) or np.any(self.move[:, :, 0]):
            raise ValueError("observation count")
        for name in ("allowed", "local"):
            value = np.asarray(getattr(self, name))
            if value.shape != (n, n) or value.dtype.kind != "b":
                raise ValueError("explicit boolean mask required")
            object.__setattr__(self, name, value.copy())
        for name, shape in (("tau", (n,)), ("success", (n,)), ("w", (5,)),
                            ("feature_weights", (5,))):
            value = np.asarray(getattr(self, name), float)
            if value.shape != shape or not np.isfinite(value).all() or np.any(value < 0):
                raise ValueError("invalid model values")
            object.__setattr__(self, name, value.copy())
        if (n == 0 or np.any(self.success > 1) or not np.isclose(self.feature_weights.sum(), 1)
                or (self.saved is not None and not np.isfinite(self.saved))):
            raise ValueError("invalid model values")
        for name in ("move", "obs", "cap", "allowed", "local", "tau", "success", "w", "feature_weights"):
            getattr(self, name).setflags(write=False)


@dataclass(frozen=True)
class State:
    pos: int
    B: np.ndarray
    mu: np.ndarray
    S: np.ndarray
    features: np.ndarray
    observed: tuple
    last: np.ndarray
    stale: int = 0
    best: float = -np.inf

    def __post_init__(self):
        n = np.size(self.mu)
        mu, covariance, _ = belief(self.mu, self.S, np.zeros(n))
        object.__setattr__(self, "B", integer_resource(self.B, (5,)))
        object.__setattr__(self, "mu", mu.copy())
        object.__setattr__(self, "S", covariance.copy())
        for name, shape in (("features", (n, 5)), ("last", (n,))):
            value = np.asarray(getattr(self, name), float)
            if value.shape != shape or np.isinf(value).any():
                raise ValueError("invalid evidence")
            object.__setattr__(self, name, value.copy())
        indices = tuple(self.observed)
        if (isinstance(self.pos, bool) or not isinstance(self.pos, (int, np.integer)) or not 0 <= self.pos < n
                or any(isinstance(j, bool) or not isinstance(j, (int, np.integer)) or not 0 <= j < n for j in indices)
                or len(set(indices)) != len(indices)
                or set(indices) != set(np.flatnonzero(np.isfinite(self.last)))
                or isinstance(self.stale, bool) or not isinstance(self.stale, (int, np.integer)) or self.stale < 0
                or (indices and (not np.isfinite(self.best) or self.best < np.nanmax(self.last)))
                or (not indices and self.best != -np.inf)):
            raise ValueError("inconsistent observation history or position")
        object.__setattr__(self, "observed", tuple(sorted(indices)))
        for name in ("B", "mu", "S", "features", "last"):
            getattr(self, name).setflags(write=False)


@dataclass(frozen=True)
class Action:
    kind: str
    j: int = -1


NONE = Action("NO_ARTIFACT")
SAVED = Action("SAVED")


def validate_pair(m, s):
    if len(m.tau) != len(s.mu):
        raise ValueError("model/state candidate mismatch")


def in_place_only(m: Model) -> Model:
    mask = np.eye(len(m.tau), dtype=bool) & (m.move[:, :, 1] == 0)
    return replace(m, allowed=m.allowed & mask, local=m.local & mask)


def terminal(m, s, mu=None):
    """Return feasible terminals and net values; SAVED wins ties, then index."""
    values = s.mu if mu is None else np.asarray(mu, float)
    actions, scores = [], []
    if m.saved is not None:
        actions.append(SAVED)
        scores.append(m.saved)
    for j in range(len(s.mu)):
        cost = m.move[s.pos, j] + m.cap[j]
        if m.allowed[s.pos, j] and np.all(cost <= s.B) and np.isfinite(values[j]):
            actions.append(Action("CAPTURE", j))
            scores.append(float(values[j] - m.w @ cost))
    return actions, np.asarray(scores)


def best_terminal(m, s, mu=None):
    actions, scores = terminal(m, s, mu)
    if not actions:
        return NONE, -np.inf
    i = int(np.argmax(scores))
    return actions[i], float(scores[i])


def observe_options(m, s):
    """Every observation requires an immediately available terminal before/after."""
    if best_terminal(m, s)[0] == NONE:
        return []
    result = []
    for j in range(len(s.mu)):
        cost = m.move[s.pos, j] + m.obs[j]
        if m.allowed[s.pos, j] and np.all(cost <= s.B):
            next_state = replace(s, pos=j, B=s.B - cost)
            if best_terminal(m, next_state)[0] != NONE:
                result.append((j, cost, next_state))
    return result


def receipt(m, s, j, y, features=None, jnd=0.02, update=True, *, arrived=True):
    """Apply a confirmed arrival only. None denotes observation failure at j."""
    validate_pair(m, s)
    if arrived is not True:
        raise ValueError("unknown arrival: stop and reconcile with execution owner")
    if not np.isfinite(jnd) or jnd < 0:
        raise ValueError("invalid JND")
    options = {candidate: state for candidate, _, state in observe_options(m, s)}
    if isinstance(j, bool) or not isinstance(j, (int, np.integer)) or j not in options:
        raise ValueError("unapproved observation")
    next_state = options[j]
    if y is None:
        return next_state
    if not np.isfinite(y):
        raise ValueError("nonfinite observation")
    f = np.asarray(features, float)
    if f.shape != s.features.shape or np.isinf(f).any():
        raise ValueError("invalid features")
    mu, covariance = posterior(s.mu, s.S, m.tau, j, y) if update else (s.mu, s.S)
    last = s.last.copy()
    last[j] = y
    return replace(next_state, mu=mu, S=covariance, features=f, last=last,
                   observed=tuple(sorted(set(s.observed + (j,)))),
                   stale=0 if y > s.best + jnd else s.stale + 1,
                   best=max(s.best, y))
