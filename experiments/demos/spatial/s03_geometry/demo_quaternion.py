
"""S03.3: Quaternion rotation integration demo."""

import numpy as np

from algorithms.spatial.geometry import (
    quaternion_from_axis_angle,
    quaternion_to_rotation,
)

from experiments.demos.spatial.s02_time_sync.demo_time_sync import (
    run_demo,
)

from experiments.demos.spatial.s03_geometry.demo_coordinate import (
    process_observation,
)

from experiments.demos.spatial.s03_geometry.demo_rotation import (
    process_rotation,
)


def process_quaternion(
    point_ar,
    association,
    quaternion,
):
    point_cv = process_observation(
        point_ar,
        association,
    )

    if point_cv is None:
        return None

    rotation = quaternion_to_rotation(quaternion)

    return rotation @ point_cv


def main():
    np.set_printoptions(
        precision=6,
        suppress=True,
    )

    point_ar = [1.0, 0.5, -3.0]

    quaternion = quaternion_from_axis_angle(
        [0, 1, 0],
        np.pi / 2,
    )

    print("S03.3 Quaternion Demo")
    print("Data source: SYNTHETIC")
    print("Quaternion (xyzw):", quaternion)
    print("Norm:", np.linalg.norm(quaternion))
    print("Rotation matrix:")
    print(quaternion_to_rotation(quaternion))

    for name, association in run_demo().items():

        print(f"\nCase: {name}")

        result_q = process_quaternion(
            point_ar,
            association,
            quaternion,
        )

        if result_q is None:
            print("REJECTED")
            print(association["reason_code"])
            continue

        result_euler = process_rotation(
            point_ar,
            association,
            [0, 90, 0],
        )

        error = np.linalg.norm(
            result_q - result_euler
        )

        print("Quaternion result:", result_q)
        print("Euler result:", result_euler)
        print("Difference:", error)

        np.testing.assert_allclose(
            result_q,
            result_euler,
            atol=1e-9,
            rtol=0,
        )

        print("ACCEPTED")


if __name__ == "__main__":
    main()
