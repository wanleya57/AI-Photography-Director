"""Gaussian arithmetic for the finite r11 planning contract."""
import numpy as np
from scipy.special import ndtr


def integer_resource(value, shape):
    """Validate integer [observations, mm, ms, subject actions, cloud calls]."""
    value = np.asarray(value)
    if (value.shape != shape or value.dtype.kind not in "iu"
            or np.any(value < 0) or np.any(value > 10**12)):
        raise ValueError("invalid nonnegative integer resource")
    return value.astype(np.int64)


def belief(mu, covariance, tau):
    mu, covariance, tau = (np.asarray(x, dtype=float) for x in (mu, covariance, tau))
    n = mu.size
    if (n == 0 or mu.shape != (n,) or covariance.shape != (n, n)
            or tau.shape != (n,) or not all(np.isfinite(x).all() for x in (mu, covariance, tau))
            or np.any(tau < 0)
            or not np.allclose(covariance, covariance.T, atol=1e-12, rtol=0)
            or np.linalg.eigvalsh(covariance).min() < -1e-12):
        raise ValueError("invalid Gaussian belief")
    return mu, covariance, tau


def slope(covariance, tau, j):
    variance = covariance[j, j] + tau[j] ** 2
    if variance < 0 or not np.isfinite(variance):
        raise ValueError("invalid predictive variance")
    if variance == 0:
        if np.any(np.abs(covariance[:, j]) > 1e-12):
            raise ValueError("inconsistent zero variance")
        return np.zeros(len(covariance))
    return covariance[:, j] / np.sqrt(variance)


def posterior(mu, covariance, tau, j, observation):
    mu, covariance, tau = belief(mu, covariance, tau)
    if not 0 <= j < len(mu) or not np.isfinite(observation):
        raise ValueError("invalid observation")
    variance = covariance[j, j] + tau[j] ** 2
    b = slope(covariance, tau, j)
    if variance == 0:
        if abs(observation - mu[j]) > 1e-12:
            raise ValueError("impossible deterministic observation")
        return mu.copy(), covariance.copy()
    updated = covariance - np.outer(b, b)
    return mu + b * ((observation - mu[j]) / np.sqrt(variance)), (updated + updated.T) / 2


def phi(z):
    return np.exp(-0.5 * z * z) / np.sqrt(2 * np.pi)


def envelope(intercepts, slopes):
    """Exact normal expectation of the maximum of finitely many affine lines."""
    a, b = np.asarray(intercepts, float), np.asarray(slopes, float)
    if a.ndim != 1 or a.size == 0 or a.shape != b.shape or not np.isfinite([a, b]).all():
        raise ValueError("invalid affine set")
    hull = []
    for i in np.lexsort((a, b)):
        ai, bi = float(a[i]), float(b[i])
        if hull and bi == hull[-1][1]:
            hull.pop()
        while hull:
            aj, bj, lo = hull[-1]
            intersection = (aj - ai) / (bi - bj)
            if intersection > lo:
                break
            hull.pop()
        hull.append((ai, bi, intersection if hull else -np.inf))
    total = 0.0
    for k, (ai, bi, lo) in enumerate(hull):
        hi = hull[k + 1][2] if k + 1 < len(hull) else np.inf
        probability = ndtr(-lo) - ndtr(-hi) if lo > 0 else ndtr(hi) - ndtr(lo)
        total += ai * probability + bi * (phi(lo) - phi(hi))
    return float(total)
