
"""S03.2: Incremental rotation integration demo."""

import numpy as np

from algorithms.spatial.geometry import (
    rotation_from_euler_xyz,
    is_rotation_matrix,
)

from experiments.demos.spatial.s02_time_sync.demo_time_sync import (
    run_demo,
)

from experiments.demos.spatial.s03_geometry.demo_coordinate import (
    process_observation,
)


def process_rotation(point_ar, association, angles_deg):

    point_cv = process_observation(
        point_ar,
        association,
    )

    if point_cv is None:
        return None

    angles_rad = np.deg2rad(angles_deg)

    rotation = rotation_from_euler_xyz(*angles_rad)

    if not is_rotation_matrix(rotation):
        raise ValueError("Invalid rotation matrix")

    return rotation @ point_cv


def main():

    np.set_printoptions(
        precision=6,
        suppress=True,
    )

    point_ar = [1.0, 0.5, -3.0]

    angles_deg = [0.0, 90.0, 0.0]

    associations = run_demo()

    print("S03.2 Rotation Demo")
    print("Data source: SYNTHETIC")
    print("Angles (deg):", angles_deg)

    for name, association in associations.items():

        print(f"\nCase: {name}")

        rotated = process_rotation(
            point_ar,
            association,
            angles_deg,
        )

        if rotated is None:
            print("REJECTED")
            print(association["reason_code"])
            continue

        print("Original AR point:", point_ar)
        print("Rotated CV point:", rotated)
        print("Distance:", np.linalg.norm(rotated))
        print("ACCEPTED")


if __name__ == "__main__":
    main()
