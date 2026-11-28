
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


def rotation_x(angle_rad: float) -> np.ndarray:
    """Active rotation around the fixed X axis."""

    if not np.isfinite(angle_rad):
        raise ValueError("Angle must be finite")

    c = np.cos(angle_rad)
    s = np.sin(angle_rad)

    return np.array([
        [1.0, 0.0, 0.0],
        [0.0, c, -s],
        [0.0, s, c],
    ], dtype=np.float64)


def rotation_y(angle_rad: float) -> np.ndarray:
    """Active rotation around the fixed Y axis."""

    if not np.isfinite(angle_rad):
        raise ValueError("Angle must be finite")

    c = np.cos(angle_rad)
    s = np.sin(angle_rad)

    return np.array([
        [c, 0.0, s],
        [0.0, 1.0, 0.0],
        [-s, 0.0, c],
    ], dtype=np.float64)


def rotation_z(angle_rad: float) -> np.ndarray:
    """Active rotation around the fixed Z axis."""

    if not np.isfinite(angle_rad):
        raise ValueError("Angle must be finite")

    c = np.cos(angle_rad)
    s = np.sin(angle_rad)

    return np.array([
        [c, -s, 0.0],
        [s, c, 0.0],
        [0.0, 0.0, 1.0],
    ], dtype=np.float64)


def rotation_from_euler_xyz(
    x_rad: float,
    y_rad: float,
    z_rad: float,
) -> np.ndarray:
    """Apply active rotations about fixed X, Y, Z axes."""

    return (
        rotation_z(z_rad)
        @ rotation_y(y_rad)
        @ rotation_x(x_rad)
    )


def is_rotation_matrix(
    rotation,
    atol: float = 1e-9,
) -> bool:
    """Check whether a matrix belongs to SO(3)."""

    rotation = np.asarray(rotation, dtype=np.float64)

    if rotation.shape != (3, 3):
        return False

    if not np.all(np.isfinite(rotation)):
        return False

    orthogonal = np.allclose(
        rotation.T @ rotation,
        np.eye(3),
        atol=atol,
        rtol=0,
    )

    proper = np.isclose(
        np.linalg.det(rotation),
        1.0,
        atol=atol,
        rtol=0,
    )

    return bool(orthogonal and proper)
