
"""S04.3.2: Real ARCore trajectory visualization."""

import argparse

import numpy as np
import matplotlib.pyplot as plt

from algorithms.spatial.pose_reader import read_pose_log
from algorithms.spatial.trajectory import build_trajectory


def plot_trajectory_3d(segments, origin):

    fig = plt.figure(
        "3D Camera Trajectory",
        figsize=(9, 7),
    )

    ax = fig.add_subplot(
        111,
        projection="3d",
    )

    all_positions = []

    for i, segment in enumerate(segments):

        p = (
            segment.positions_m - origin
        ) * 100

        all_positions.append(p)

        ax.plot(
            p[:, 0],
            p[:, 2],
            p[:, 1],
            label=f"Segment {i + 1}",
        )

        # Display approximately 12 camera frames
        # per continuous segment.
        step = max(1, len(p) // 12)

        indices = sorted(
            set(range(0, len(p), step))
            | {len(p) - 1}
        )

        for j in indices:

            position = p[j]
            rotation = segment.rotations[j]

            for k, color in enumerate(
                ["r", "g", "b"]
            ):

                direction = rotation[:, k]

                ax.quiver(
                    position[0],
                    position[2],
                    position[1],
                    direction[0],
                    direction[2],
                    direction[1],
                    length=2.0,
                    color=color,
                    normalize=True,
                )

    points = np.concatenate(
        all_positions,
        axis=0,
    )

    center = (
        points.min(axis=0)
        + points.max(axis=0)
    ) / 2

    radius = max(
        np.ptp(points, axis=0).max() / 2,
        1.0,
    ) + 3.0

    ax.set_xlim(
        center[0] - radius,
        center[0] + radius,
    )

    ax.set_ylim(
        center[2] - radius,
        center[2] + radius,
    )

    ax.set_zlim(
        center[1] - radius,
        center[1] + radius,
    )

    ax.set_box_aspect([1, 1, 1])

    ax.set_xlabel("World X (cm)")
    ax.set_ylabel("World Z (cm)")
    ax.set_zlabel("World Y (cm)")

    ax.set_title("ARCore 3D Camera Trajectory")

    ax.legend()

    fig.tight_layout()


def plot_trajectory_xz(segments, origin):

    fig, ax = plt.subplots(
        num="XZ Top View",
        figsize=(8, 7),
    )

    for i, segment in enumerate(segments):

        p = (
            segment.positions_m - origin
        ) * 100

        ax.plot(
            p[:, 0],
            p[:, 2],
            label=f"Segment {i + 1}",
        )

        ax.scatter(
            p[0, 0],
            p[0, 2],
            marker="o",
            color="green",
        )

        ax.scatter(
            p[-1, 0],
            p[-1, 2],
            marker="x",
            color="red",
        )

    ax.set_xlabel("World X (cm)")
    ax.set_ylabel("World Z (cm)")

    ax.set_title("ARCore XZ Top View")

    ax.set_aspect("equal")
    ax.grid(True)
    ax.legend()

    fig.tight_layout()


def plot_position_time(segments, origin):

    fig, ax = plt.subplots(
        num="Position vs Time",
        figsize=(10, 5),
    )

    for i, segment in enumerate(segments):

        p = (
            segment.positions_m - origin
        ) * 100

        t = segment.times_s

        for k, (axis, color) in enumerate(
            zip(
                ["X", "Y", "Z"],
                ["r", "g", "b"],
            )
        ):

            ax.plot(
                t,
                p[:, k],
                color=color,
                label=axis if i == 0 else None,
            )

    ax.set_xlabel("Relative time (s)")
    ax.set_ylabel("Relative position (cm)")

    ax.set_title("ARCore Position Components")

    ax.grid(True)
    ax.legend()

    fig.tight_layout()


def main():

    parser = argparse.ArgumentParser()

    parser.add_argument("path")

    args = parser.parse_args()

    samples = read_pose_log(args.path)

    segments = build_trajectory(samples)

    if not segments:
        raise RuntimeError("No usable trajectory")

    origin = segments[0].positions_m[0].copy()

    print("S04.3.2 Trajectory Visualization")

    print("Total samples:", len(samples))
    print("Continuous segments:", len(segments))

    for i, segment in enumerate(segments, 1):

        print(f"\nSegment {i}")

        print(
            "Positions shape:",
            segment.positions_m.shape,
        )

        print(
            "Rotations shape:",
            segment.rotations.shape,
        )

        print(
            "Times shape:",
            segment.times_s.shape,
        )

    print("\nOpening visualization windows...")

    plot_trajectory_3d(segments, origin)
    plot_trajectory_xz(segments, origin)
    plot_position_time(segments, origin)

    plt.show()


if __name__ == "__main__":
    main()
