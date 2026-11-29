
"""S04.3.2: Structured pose trajectory construction."""

from dataclasses import dataclass

import numpy as np

from algorithms.spatial.pose_reader import PoseSample
from algorithms.spatial.pose_audit import audit_pose_samples


@dataclass
class TrajectorySegment:

    sample_indices: np.ndarray
    timestamps_ns: np.ndarray
    times_s: np.ndarray

    positions_m: np.ndarray
    rotations: np.ndarray


def build_trajectory(
    samples: list[PoseSample],
) -> list[TrajectorySegment]:

    audit = audit_pose_samples(samples)

    if not audit["segments"]:
        return []

    first_index = audit["segments"][0][0]

    first_time_ns = samples[first_index].ar_frame_ns

    segments = []

    for indices in audit["segments"]:

        selected = [
            samples[i]
            for i in indices
        ]

        sample_indices = np.array(
            [s.sample_index for s in selected],
            dtype=np.int64,
        )

        timestamps_ns = np.array(
            [s.ar_frame_ns for s in selected],
            dtype=np.int64,
        )

        times_s = np.array(
            [
                (s.ar_frame_ns - first_time_ns) / 1e9
                for s in selected
            ],
            dtype=np.float64,
        )

        positions = np.stack([
            s.T_world_from_camera[:3, 3]
            for s in selected
        ])

        rotations = np.stack([
            s.T_world_from_camera[:3, :3]
            for s in selected
        ])

        segments.append(
            TrajectorySegment(
                sample_indices=sample_indices,
                timestamps_ns=timestamps_ns,
                times_s=times_s,
                positions_m=positions,
                rotations=rotations,
            )
        )

    return segments
