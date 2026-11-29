
"""S04.4: Spatial trajectory evaluation."""

import numpy as np
from scipy.spatial.transform import Rotation

from algorithms.spatial.trajectory import TrajectorySegment


def evaluate_static_window(
    segment: TrajectorySegment,
    start_s: float,
    end_s: float,
) -> dict:

    if not (
        np.isfinite(start_s)
        and np.isfinite(end_s)
        and 0 <= start_s < end_s
    ):
        raise ValueError("Invalid analysis window")

    times = segment.times_s

    if start_s < times[0] or end_s > times[-1]:
        raise ValueError("Window outside trajectory")

    mask = (
        (times >= start_s)
        & (times < end_s)
    )

    positions = segment.positions_m[mask]
    rotations = segment.rotations[mask]

    if len(positions) < 2:
        raise ValueError(
            "Insufficient samples in static window"
        )

    mean_position = positions.mean(axis=0)

    residuals = positions - mean_position

    rms_m = np.sqrt(
        np.mean(
            np.sum(residuals ** 2, axis=1)
        )
    )

    mean_rotation = Rotation.from_matrix(
        rotations
    ).mean()

    return {
        "sample_count": len(positions),
        "mean_position_m": mean_position,
        "mean_rotation": mean_rotation,
        "position_rms_mm": float(rms_m * 1000),
    }


def evaluate_displacement(
    first_position,
    second_position,
    reference_m: float,
) -> dict:

    if not (
        np.isfinite(reference_m)
        and reference_m > 0
    ):
        raise ValueError("Invalid reference distance")

    displacement = (
        second_position - first_position
    )

    distance_m = float(
        np.linalg.norm(displacement)
    )

    absolute_error = abs(
        distance_m - reference_m
    )

    return {
        "displacement_m": displacement,
        "distance_m": distance_m,
        "reference_m": reference_m,
        "absolute_error_m": absolute_error,
        "relative_error_percent": (
            absolute_error / reference_m * 100
        ),
    }


def direction_angle_deg(
    first_vector,
    second_vector,
) -> float:

    first_norm = np.linalg.norm(first_vector)
    second_norm = np.linalg.norm(second_vector)

    if first_norm <= 1e-12 or second_norm <= 1e-12:
        raise ValueError(
            "Direction undefined for zero displacement"
        )

    cosine = np.dot(
        first_vector,
        second_vector,
    ) / (first_norm * second_norm)

    cosine = np.clip(cosine, -1.0, 1.0)

    return float(
        np.degrees(np.arccos(cosine))
    )


def evaluate_initial_drift(
    segment: TrajectorySegment,
    duration_s: float = 10.0,
) -> dict:

    times = segment.times_s

    target_time = times[0] + duration_s

    if (
        not np.isfinite(duration_s)
        or duration_s <= 0
        or target_time > times[-1]
    ):
        raise ValueError("Invalid drift duration")

    index = int(
        np.argmin(
            np.abs(times - target_time)
        )
    )

    displacement = (
        segment.positions_m[index]
        - segment.positions_m[0]
    )

    return {
        "elapsed_s": float(
            times[index] - times[0]
        ),
        "displacement_mm": displacement * 1000,
        "total_drift_mm": float(
            np.linalg.norm(displacement) * 1000
        ),
        "horizontal_drift_mm": float(
            np.linalg.norm(displacement[[0, 2]])
            * 1000
        ),
    }


def evaluate_experiment(
    segment: TrajectorySegment,
    windows: dict,
    reference: dict,
) -> dict:

    static = {}

    for name in ("A", "B", "C", "D"):

        start, end = windows[name]

        static[name] = evaluate_static_window(
            segment,
            start,
            end,
        )

    A = static["A"]["mean_position_m"]
    B = static["B"]["mean_position_m"]
    C = static["C"]["mean_position_m"]

    ab = evaluate_displacement(
        A,
        B,
        reference["AB_distance_m"],
    )

    bc = evaluate_displacement(
        B,
        C,
        reference["BC_distance_m"],
    )

    direction_angle = direction_angle_deg(
        ab["displacement_m"],
        bc["displacement_m"],
    )

    rotation_c = static["C"]["mean_rotation"]
    rotation_d = static["D"]["mean_rotation"]

    rotation_deg = float(
        np.degrees(
            (rotation_c.inv() * rotation_d)
            .magnitude()
        )
    )

    rotation_error_deg = abs(
        rotation_deg - reference["rotation_deg"]
    )

    drift = evaluate_initial_drift(segment)

    return {
        "static": static,
        "AB": ab,
        "BC": bc,
        "direction_angle_deg": direction_angle,
        "rotation_deg": rotation_deg,
        "rotation_error_deg": rotation_error_deg,
        "initial_drift": drift,
    }
