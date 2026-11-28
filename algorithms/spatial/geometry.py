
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


def normalize_quaternion(
    quaternion,
    atol: float = 1e-6,
) -> np.ndarray:
    """Validate and normalize a near-unit xyzw quaternion."""

    q = np.asarray(quaternion, dtype=np.float64)

    if q.shape != (4,):
        raise ValueError("Expected an xyzw quaternion")

    if not np.all(np.isfinite(q)):
        raise ValueError("Quaternion must be finite")

    norm = np.linalg.norm(q)

    if not np.isclose(
        norm,
        1.0,
        atol=atol,
        rtol=0,
    ):
        raise ValueError("Quaternion must have unit norm")

    return q / norm


def quaternion_from_axis_angle(
    axis,
    angle_rad: float,
) -> np.ndarray:
    """Create an xyzw quaternion from axis-angle."""

    axis = np.asarray(axis, dtype=np.float64)

    if axis.shape != (3,):
        raise ValueError("Expected a 3D rotation axis")

    if not np.all(np.isfinite(axis)):
        raise ValueError("Axis must be finite")

    if not np.isfinite(angle_rad):
        raise ValueError("Angle must be finite")

    scale = np.max(np.abs(axis))

    if scale == 0:
        raise ValueError("Rotation axis cannot be zero")

    # Scale first to reduce overflow and underflow risk.
    axis = axis / scale
    axis = axis / np.linalg.norm(axis)

    half_angle = angle_rad / 2.0

    xyz = axis * np.sin(half_angle)
    w = np.cos(half_angle)

    quaternion = np.append(xyz, w)

    return normalize_quaternion(quaternion)


def quaternion_to_rotation(quaternion) -> np.ndarray:
    """Convert an xyzw quaternion to an SO(3) matrix."""

    x, y, z, w = normalize_quaternion(quaternion)

    rotation = np.array([
        [
            1 - 2 * (y*y + z*z),
            2 * (x*y - z*w),
            2 * (x*z + y*w),
        ],
        [
            2 * (x*y + z*w),
            1 - 2 * (x*x + z*z),
            2 * (y*z - x*w),
        ],
        [
            2 * (x*z - y*w),
            2 * (y*z + x*w),
            1 - 2 * (x*x + y*y),
        ],
    ], dtype=np.float64)

    if not is_rotation_matrix(rotation):
        raise ValueError("Quaternion conversion failed")

    return rotation


def make_transform(rotation, translation) -> np.ndarray:
    """Construct a 4x4 SE(3) transformation."""

    rotation = np.asarray(rotation, dtype=np.float64)
    translation = np.asarray(translation, dtype=np.float64)

    if not is_rotation_matrix(rotation):
        raise ValueError("Invalid rotation matrix")

    if translation.shape != (3,):
        raise ValueError("Expected a 3D translation")

    if not np.all(np.isfinite(translation)):
        raise ValueError("Translation must be finite")

    transform = np.eye(4, dtype=np.float64)

    transform[:3, :3] = rotation
    transform[:3, 3] = translation

    return transform


def is_se3(transform, atol: float = 1e-9) -> bool:
    """Check whether a matrix belongs to SE(3)."""

    transform = np.asarray(transform, dtype=np.float64)

    if transform.shape != (4, 4):
        return False

    if not np.all(np.isfinite(transform)):
        return False

    if not is_rotation_matrix(transform[:3, :3], atol):
        return False

    return bool(np.allclose(
        transform[3, :],
        [0, 0, 0, 1],
        atol=atol,
        rtol=0,
    ))


def transform_point(transform, point) -> np.ndarray:
    """Transform a 3D point using SE(3)."""

    transform = np.asarray(transform, dtype=np.float64)
    point = np.asarray(point, dtype=np.float64)

    if not is_se3(transform):
        raise ValueError("Invalid SE(3) transform")

    if point.shape != (3,):
        raise ValueError("Expected a 3D point")

    if not np.all(np.isfinite(point)):
        raise ValueError("Point must be finite")

    homogeneous = np.append(point, 1.0)

    result = transform @ homogeneous

    return result[:3]


def transform_direction(transform, direction) -> np.ndarray:
    """Transform a direction without applying translation."""

    transform = np.asarray(transform, dtype=np.float64)
    direction = np.asarray(direction, dtype=np.float64)

    if not is_se3(transform):
        raise ValueError("Invalid SE(3) transform")

    if direction.shape != (3,):
        raise ValueError("Expected a 3D direction")

    if not np.all(np.isfinite(direction)):
        raise ValueError("Direction must be finite")

    homogeneous = np.append(direction, 0.0)

    result = transform @ homogeneous

    return result[:3]


def inverse_transform(transform) -> np.ndarray:
    """Compute the analytical inverse of an SE(3) transform."""

    transform = np.asarray(transform, dtype=np.float64)

    if not is_se3(transform):
        raise ValueError("Invalid SE(3) transform")

    rotation = transform[:3, :3]
    translation = transform[:3, 3]

    inverse_rotation = rotation.T

    inverse_translation = (
        -inverse_rotation @ translation
    )

    return make_transform(
        inverse_rotation,
        inverse_translation,
    )


def compose_transforms(
    T_target_from_middle,
    T_middle_from_source,
) -> np.ndarray:
    """Compose two SE(3) transforms."""

    left = np.asarray(
        T_target_from_middle,
        dtype=np.float64,
    )

    right = np.asarray(
        T_middle_from_source,
        dtype=np.float64,
    )

    if not is_se3(left) or not is_se3(right):
        raise ValueError("Invalid SE(3) transform")

    result = left @ right

    if not is_se3(result):
        raise ValueError("Invalid composed transform")

    return result


def relative_transform(
    T_world_from_reference,
    T_world_from_source,
) -> np.ndarray:
    """Compute source pose relative to a reference frame."""

    return compose_transforms(
        inverse_transform(T_world_from_reference),
        T_world_from_source,
    )

