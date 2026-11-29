
"""S04.3.3: Camera motion analysis."""

from dataclasses import dataclass

import numpy as np
from scipy.spatial.transform import Rotation

from algorithms.spatial.trajectory import (
    TrajectorySegment,
)


@dataclass
class MotionSegment:

    interval_times_s: np.ndarray
    dt_s: np.ndarray

    velocity_m_s: np.ndarray
    speed_m_s: np.ndarray

    rotation_step_rad: np.ndarray
    angular_speed_rad_s: np.ndarray

    pose_times_s: np.ndarray
    relative_rotation_rad: np.ndarray


def analyze_motion(
    segment: TrajectorySegment,
) -> MotionSegment:

    positions = segment.positions_m
    rotations = segment.rotations
    timestamps = segment.timestamps_ns

    n = len(positions)

    if n == 0:
        raise ValueError("Empty trajectory segment")

    # 1. Integer timestamp differences.
    dt_s = np.array([
        (int(timestamps[i]) - int(timestamps[i - 1]))
        / 1e9
        for i in range(1, n)
    ], dtype=np.float64)

    if np.any(dt_s <= 0):
        raise ValueError(
            "Non-increasing timestamps"
        )

    # 2. Translational velocity.
    displacement = np.diff(
        positions,
        axis=0,
    )

    velocity = (
        displacement / dt_s[:, None]
    )

    speed = np.linalg.norm(
        velocity,
        axis=1,
    )

    # 3. Relative rotation between poses.
    rotation_objects = Rotation.from_matrix(
        rotations
    )

    if n > 1:

        delta_rotation = (
            rotation_objects[:-1].inv()
            * rotation_objects[1:]
        )

        rotation_step = delta_rotation.magnitude()

        angular_speed = rotation_step / dt_s

    else:

        rotation_step = np.empty(0)
        angular_speed = np.empty(0)

    # 4. Rotation relative to the first pose
    #    of this continuous segment.
    relative_rotation = (
        rotation_objects[0].inv()
        * rotation_objects
    ).magnitude()

    # 5. Assign interval quantities to midpoints.
    times = segment.times_s

    interval_times = (
        times[:-1] + dt_s / 2
    )

    return MotionSegment(
        interval_times_s=interval_times,
        dt_s=dt_s,
        velocity_m_s=velocity,
        speed_m_s=speed,
        rotation_step_rad=rotation_step,
        angular_speed_rad_s=angular_speed,
        pose_times_s=times.copy(),
        relative_rotation_rad=relative_rotation,
    )
