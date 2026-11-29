
"""S04.2: Real ARCore pose integration demo."""

import argparse
from collections import Counter

import numpy as np

from algorithms.spatial.pose_reader import (
    read_pose_log,
)

from algorithms.spatial.geometry import (
    is_se3,
    inverse_transform,
    transform_point,
    transform_direction,
)


def main():

    parser = argparse.ArgumentParser()

    parser.add_argument("path")

    args = parser.parse_args()

    np.set_printoptions(
        precision=6,
        suppress=True,
    )

    samples = read_pose_log(args.path)

    valid_samples = [
        sample
        for sample in samples
        if sample.valid
    ]

    counts = Counter(
        sample.tracking_state
        for sample in samples
    )

    print("S04.2 Real Pose Reader")
    print("Data source: REAL ARCORE")
    print("Recording:", samples[0].recording_id)
    print("Total samples:", len(samples))
    print("Usable pose samples:", len(valid_samples))
    print("Tracking distribution:", dict(counts))

    duration = (
        samples[-1].received_ns
        - samples[0].received_ns
    ) / 1e9

    print(f"Received time span: {duration:.3f} s")

    if not valid_samples:

        print("No usable poses")
        return

    first = valid_samples[0]

    T = first.T_world_from_camera

    assert all(
        is_se3(sample.T_world_from_camera)
        for sample in valid_samples
    )

    print("\nFirst usable sample:")
    print("Sample index:", first.sample_index)
    print("Translation:", first.translation)
    print("Quaternion:", first.quaternion)
    print("Image size:", first.image_size)

    print("\nCamera intrinsics:")
    print(first.intrinsics)

    print("\nT_world_from_camera:")
    print(T)

    print("\nT_camera_from_world:")
    print(inverse_transform(T))

    print("\nCamera origin in world:")
    print(transform_point(T, [0, 0, 0]))

    print("\nCamera forward in world:")
    print(transform_direction(T, [0, 0, -1]))

    for sample in valid_samples:

        T = sample.T_world_from_camera

        np.testing.assert_allclose(
            T @ inverse_transform(T),
            np.eye(4),
            atol=1e-9,
            rtol=0,
        )

    print("\nAll usable SE(3) checks passed")


if __name__ == "__main__":
    main()
