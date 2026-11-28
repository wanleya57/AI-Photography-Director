
"""Spatial geometry reference implementation."""

import numpy as np


def rotation_cv_from_ar() -> np.ndarray:
    """Return the rotation from C_AR to C_CV."""

    return np.diag([1.0, -1.0, -1.0])


def ar_to_cv(point) -> np.ndarray:
    """Convert a 3D point from C_AR to C_CV."""

    point = np.asarray(point, dtype=np.float64)

    if point.shape != (3,):
        raise ValueError("Expected a 3D point")

    if not np.all(np.isfinite(point)):
        raise ValueError("Point must contain finite values")

    rotation = rotation_cv_from_ar()

    return rotation @ point


def cv_to_ar(point) -> np.ndarray:
    """Convert a 3D point from C_CV to C_AR."""

    # The inverse of this rotation equals itself.
    return ar_to_cv(point)
