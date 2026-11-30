"""r11 selection policies. They never access an observation or capture provider."""
from dataclasses import replace
from functools import lru_cache
import numpy as np
from numpy.polynomial.hermite import hermgauss
from scipy.special import ndtri
from scipy.stats import qmc

from .core_math import belief, envelope, slope
from .model import Action, NONE, SAVED, best_terminal, observe_options, terminal, validate_pair


def direct_capture(m, s):
    validate_pair(m, s)
    return best_terminal(m, s)[0]


def cgls(m, s, patience=2, shared_terminal=False, quality_target=None):
    validate_pair(m, s)
    if not isinstance(patience, int) or patience < 1:
        raise ValueError("invalid patience")
    if quality_target is not None and not np.isfinite(quality_target):
        raise ValueError("invalid quality target")
    if quality_target is not None and m.saved is not None and m.saved >= quality_target:
        return SAVED
    rule = s.features @ m.feature_weights
    estimates = None if shared_terminal else np.where(np.isfinite(s.last), s.last, rule)
    base, _ = best_terminal(m, s, estimates)
    if base == NONE or s.stale >= patience:
        return base
    scores = []
    for j, cost, next_state in observe_options(m, s):
        if (j != s.pos and m.local[s.pos, j] and np.isfinite(rule[j])
                and best_terminal(m, next_state, estimates)[0] != NONE):
            scores.append((float(rule[j] - m.w @ cost), -j))
    return Action("OBSERVE", -max(scores)[1]) if scores else base


def normals(n, power=10, seed=734):
    return ndtri(np.clip(qmc.Sobol(n, scramble=True, seed=seed).random_base2(power), 1e-15, 1-1e-15))


def noisy_ei(mu, covariance, observed, z, xi=0.0):
    mu, covariance, _ = belief(mu, covariance, np.zeros(np.size(mu)))
    if not observed or any(not isinstance(j, (int, np.integer)) or not 0 <= j < len(mu) for j in observed):
        raise ValueError("invalid incumbent")
    z = np.asarray(z, float)
    if (z.ndim != 2 or z.shape[1] != len(mu) or not len(z)
            or not np.isfinite(z).all() or not np.isfinite(xi) or xi < 0):
        raise ValueError("invalid samples or xi")
    e, u = np.linalg.eigh((covariance + covariance.T) / 2)
    f = mu + z @ (u * np.sqrt(np.maximum(e, 0))).T
    return np.maximum(f - f[:, list(observed)].max(axis=1)[:, None] - xi, 0).mean(axis=0)


def _margin(value):
    if not np.isfinite(value) or value < 0:
        raise ValueError("invalid margin")


def cost_aware_nei(m, s, z=None, margin=0.001, xi=0.0):
    validate_pair(m, s)
    _margin(margin)
    base, _ = best_terminal(m, s)
    if base == NONE or not s.observed:
        return base
    if z is None:
        z = normals(len(s.mu))
    acq = noisy_ei(s.mu, s.S, s.observed, z, xi)
    scores = [(float(m.success[j] * acq[j] - m.w @ cost), -j)
              for j, cost, _ in observe_options(m, s)
              if j not in s.observed and m.success[j] > 0]
    if not scores:
        return base
    value, negative_j = max(scores)
    return Action("OBSERVE", -negative_j) if value > margin else base


def one_values(m, s):
    base, value = best_terminal(m, s)
    scores = {}
    if base == NONE:
        return base, value, scores
    for j, cost, next_state in observe_options(m, s):
        actions, a = terminal(m, next_state)
        b = slope(s.S, m.tau, j)
        slopes = np.array([0 if action == SAVED else b[action.j] for action in actions])
        rho = m.success[j]
        scores[j] = float(rho * envelope(a, slopes) + (1-rho) * max(a) - m.w @ cost)
    return base, value, scores


@lru_cache(maxsize=4)
def gh(order):
    x, w = hermgauss(order)
    return np.sqrt(2) * x, w / np.sqrt(np.pi)


def lookahead(m, s, h=2, order=9, margin=0.001):
    """Finite horizon value, with exact one-step leaf and GH outer integral."""
    validate_pair(m, s)
    _margin(margin)
    if h not in (0, 1, 2):
        raise ValueError("only horizons 0, 1, 2 are supported")
    if h == 0:
        action, value = best_terminal(m, s)
        return action, value, {}
    base, value, scores = one_values(m, s)
    if base == NONE:
        return base, value, {}
    if h == 2 and s.B[0] > 1:
        nodes, weights = gh(order)
        scores = {}
        for j, cost, next_state in observe_options(m, s):
            rho = m.success[j]
            b = slope(s.S, m.tau, j)
            cov = s.S - np.outer(b, b)
            cov = (cov + cov.T) / 2
            fail = lookahead(m, next_state, 1, order, 0)[1] if rho < 1 else 0.0
            success = 0.0
            if rho > 0:
                for x, w in zip(nodes, weights):
                    hypothetical = replace(next_state, mu=s.mu + b*x, S=cov)
                    success += w * lookahead(m, hypothetical, 1, order, 0)[1]
            scores[j] = float(rho * success + (1-rho)*fail - m.w @ cost)
    if not scores:
        return base, value, scores
    best, negative_j = max((v, -j) for j, v in scores.items())
    if best > value + margin + 1e-10:
        return Action("OBSERVE", -negative_j), best, scores
    return base, value, scores


def dvaps(m, s, h=2, margin=0.001):
    """V2.2: 9/17 GH consistency check, otherwise exact one-step fallback."""
    first, value, scores = lookahead(m, s, h, 9, margin)
    if h == 2 and s.B[0] > 1:
        second, value2, scores2 = lookahead(m, s, h, 17, margin)
        if (first != second or abs(value-value2) > 0.002
                or any(abs(scores[j]-scores2[j]) > 0.002 for j in scores)):
            return lookahead(m, s, 1, 9, margin)[0]
        return second
    return first
