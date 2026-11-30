"""r12 §06.4 geometry in A_MAP and camera-local C_AR (metres/radians)."""

from dataclasses import dataclass

import numpy as np
from scipy.spatial.transform import Rotation

from algorithms.spatial.geometry import (
    is_rotation_matrix, is_se3, normalize_quaternion, rotation_cv_from_ar,
)


@dataclass(frozen=True)
class TranslationError:
    displacement_map_m: np.ndarray
    distance_m: float
    horizontal_m: float | None
    height_m: float | None
    bearing_rad: float | None


def translation_error(rotation_map_from_ar, displacement_map_m, up_map,
                      *, epsilon=1e-8) -> TranslationError:
    """Positive bearing means right; positive height means up.

    A degenerate gravity/heading or zero horizontal displacement has no bearing.
    The epsilon is numerical only, not a calibrated arrival tolerance.
    """
    rotation = np.asarray(rotation_map_from_ar, dtype=float)
    delta = np.asarray(displacement_map_m, dtype=float)
    up = np.asarray(up_map, dtype=float)
    if not is_rotation_matrix(rotation) or delta.shape != (3,) or not np.all(np.isfinite(delta)):
        raise ValueError("Invalid camera rotation or displacement")
    if not np.isfinite(epsilon) or not 0 < epsilon < 1:
        raise ValueError("Invalid numerical epsilon")
    distance = float(np.linalg.norm(delta))
    if not np.isfinite(distance):
        raise ValueError("Displacement norm is not finite")
    if up.shape != (3,) or not np.all(np.isfinite(up)):
        return TranslationError(delta.copy(), distance, None, None, None)
    scale = np.max(np.abs(up))
    if scale <= epsilon:
        return TranslationError(delta.copy(), distance, None, None, None)
    up = up / scale
    up /= np.linalg.norm(up)
    height = float(up @ delta)
    horizontal = delta - height * up
    horizontal_m = float(np.linalg.norm(horizontal))
    forward = (rotation @ rotation_cv_from_ar())[:, 2]
    forward -= (forward @ up) * up
    forward_norm = np.linalg.norm(forward)
    bearing = None
    if horizontal_m > epsilon and forward_norm > epsilon:
        forward /= forward_norm
        right = np.cross(forward, up)
        bearing = float(np.arctan2(right @ horizontal, forward @ horizontal))
    return TranslationError(delta.copy(), distance, horizontal_m, height, bearing)


def local_rotation_error(q_current_xyzw, q_target_xyzw) -> np.ndarray:
    """Log(q_current^-1 * q_target), in the current camera's local axes.

    Hamilton xyzw, shortest arc in [0, pi]; q and -q are equivalent.
    At exactly pi the sign of the axis is intrinsically ambiguous.
    """
    current = Rotation.from_quat(normalize_quaternion(q_current_xyzw))
    target = Rotation.from_quat(normalize_quaternion(q_target_xyzw))
    return (current.inv() * target).as_rotvec()


def pose_errors(T_map_from_current_ar, T_map_from_target_ar, up_map):
    """Return map translation and current-C_AR rotation vector from SE(3)."""
    current = np.asarray(T_map_from_current_ar, dtype=float)
    target = np.asarray(T_map_from_target_ar, dtype=float)
    if not is_se3(current) or not is_se3(target):
        raise ValueError("Expected valid camera-to-map SE(3) transforms")
    rotation = current[:3, :3]
    translation = translation_error(rotation, target[:3, 3] - current[:3, 3], up_map)
    rotvec = local_rotation_error(Rotation.from_matrix(rotation).as_quat(),
                                  Rotation.from_matrix(target[:3, :3]).as_quat())
    return translation, rotvec
