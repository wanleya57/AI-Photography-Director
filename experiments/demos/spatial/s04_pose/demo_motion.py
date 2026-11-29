
"""S04.3.3: Real camera motion visualization."""

import argparse

import numpy as np
import matplotlib.pyplot as plt

from algorithms.spatial.pose_reader import read_pose_log
from algorithms.spatial.trajectory import build_trajectory
from algorithms.spatial.motion import analyze_motion


def main():

    parser = argparse.ArgumentParser()
    parser.add_argument("path")
    args = parser.parse_args()

    samples = read_pose_log(args.path)
    segments = build_trajectory(samples)

    if not segments:
        raise RuntimeError("No usable trajectory")

    motions = [
        analyze_motion(segment)
        for segment in segments
    ]

    print("S04.3.3 Camera Motion Analysis")
    print("Total samples:", len(samples))
    print("Continuous segments:", len(segments))

    for i, motion in enumerate(motions, 1):

        print(f"\nSegment {i}")

        print(
            "Velocity shape:",
            motion.velocity_m_s.shape,
        )

        print(
            "Angular speed shape:",
            motion.angular_speed_rad_s.shape,
        )

        if motion.speed_m_s.size:

            print(
                "Median speed (cm/s):",
                np.median(motion.speed_m_s) * 100,
            )

            print(
                "Max speed (cm/s):",
                np.max(motion.speed_m_s) * 100,
            )

            print(
                "Max angular speed (deg/s):",
                np.degrees(
                    np.max(motion.angular_speed_rad_s)
                ),
            )

        print(
            "Final relative rotation (deg):",
            np.degrees(
                motion.relative_rotation_rad[-1]
            ),
        )

    # Figure 1: Translational speed.
    fig, ax = plt.subplots(
        num="Translational Speed",
        figsize=(10, 4),
    )

    for motion in motions:

        ax.plot(
            motion.interval_times_s,
            motion.speed_m_s * 100,
        )

    ax.set_xlabel("Relative time (s)")
    ax.set_ylabel("Speed (cm/s)")
    ax.set_title("Estimated Camera Translational Speed")
    ax.grid(True)
    fig.tight_layout()

    # Figure 2: Angular speed.
    fig, ax = plt.subplots(
        num="Angular Speed",
        figsize=(10, 4),
    )

    for motion in motions:

        ax.plot(
            motion.interval_times_s,
            np.degrees(motion.angular_speed_rad_s),
        )

    ax.set_xlabel("Relative time (s)")
    ax.set_ylabel("Angular speed (deg/s)")
    ax.set_title("Estimated Camera Angular Speed")
    ax.grid(True)
    fig.tight_layout()

    # Figure 3: Relative rotation.
    fig, ax = plt.subplots(
        num="Relative Rotation",
        figsize=(10, 4),
    )

    for i, motion in enumerate(motions, 1):

        ax.plot(
            motion.pose_times_s,
            np.degrees(motion.relative_rotation_rad),
            label=f"Segment {i}",
        )

    ax.set_xlabel("Relative time (s)")
    ax.set_ylabel("Relative rotation (deg)")
    ax.set_title("Rotation Relative to Segment Start")
    ax.grid(True)
    ax.legend()
    fig.tight_layout()

    plt.show()


if __name__ == "__main__":
    main()
