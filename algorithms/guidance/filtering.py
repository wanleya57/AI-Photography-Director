"""Time-aware One Euro filters and error hysteresis for the local controller."""

from dataclasses import dataclass
import math

import numpy as np
from scipy.spatial.transform import Rotation


@dataclass(frozen=True)
class FilterConfig:
    min_cutoff_hz: float
    beta: float
    derivative_cutoff_hz: float

    def __post_init__(self):
        if (not all(math.isfinite(v) for v in (self.min_cutoff_hz, self.beta, self.derivative_cutoff_hz))
                or self.min_cutoff_hz <= 0 or self.beta < 0 or self.derivative_cutoff_hz <= 0):
            raise ValueError("Invalid One Euro parameters")


def _alpha(cutoff, dt):
    return 1.0 / (1.0 + 1.0 / (2.0 * math.pi * cutoff * dt))


class OneEuro:
    """One Euro for vectors or SO(3) rotation vectors (geodesic interpolation).

    Separate instances must be used for different physical units. The caller
    supplies positive elapsed seconds from consecutive valid samples.
    """

    def __init__(self, config: FilterConfig, *, rotation=False):
        self.config = config
        self.rotation = rotation
        self.reset()

    def reset(self):
        self._raw = None
        self._value = None
        self._derivative = np.zeros(3)

    def update(self, value, dt_s=None):
        value = np.asarray(value, dtype=float)
        if value.shape != (3,) or not np.all(np.isfinite(value)):
            raise ValueError("Expected a finite three-vector")
        if dt_s is not None and (not math.isfinite(dt_s) or dt_s <= 0):
            raise ValueError("dt must be finite and positive")
        if self._raw is None:
            self._raw = value.copy()
            self._value = value.copy()
            return value.copy()
        if dt_s is None:
            raise ValueError("Subsequent samples require dt")
        if self.rotation:
            raw = Rotation.from_rotvec(value)
            previous = Rotation.from_rotvec(self._raw)
            derivative = (raw * previous.inv()).as_rotvec() / dt_s
        else:
            derivative = (value - self._raw) / dt_s
        alpha_d = _alpha(self.config.derivative_cutoff_hz, dt_s)
        self._derivative += alpha_d * (derivative - self._derivative)
        cutoff = self.config.min_cutoff_hz + self.config.beta * np.linalg.norm(self._derivative)
        alpha = _alpha(cutoff, dt_s)
        if self.rotation:
            filtered = Rotation.from_rotvec(self._value)
            delta = (raw * filtered.inv()).as_rotvec()
            self._value = (Rotation.from_rotvec(alpha * delta) * filtered).as_rotvec()
        else:
            self._value += alpha * (value - self._value)
        self._raw = value.copy()
        return self._value.copy()


@dataclass(frozen=True)
class HysteresisConfig:
    enter: float
    exit: float

    def __post_init__(self):
        if not (math.isfinite(self.enter) and math.isfinite(self.exit) and 0 < self.exit < self.enter):
            raise ValueError("Hysteresis requires enter > exit > 0")


class Hysteresis:
    def __init__(self, config: HysteresisConfig):
        self.config = config
        self.reset()

    def reset(self):
        self.active = False

    def update(self, error):
        if not math.isfinite(error) or error < 0:
            raise ValueError("Invalid error magnitude")
        if error >= self.config.enter:
            self.active = True
        elif error <= self.config.exit:
            self.active = False
        return self.active
