
"""S03.4: SE(3) spatial transformation integration demo."""

import numpy as np

from algorithms.spatial.geometry import (
    rotation_cv_from_ar,
    quaternion_from_axis_angle,
    quaternion_to_rotation,
    make_transform,
    transform_point,
    transform_direction,
)

from experiments.demos.spatial.s02_time_sync.demo_time_sync import (
    run_demo,
)

from experiments.demos.spatial.s03_geometry.demo_coordinate import (
    process_observation,
)


def process_pose(
    point_ar,
    association,
    quaternion,
    translation,
):
    # Reuse temporal gating and coordinate conversion.
    point_cv = process_observation(
        point_ar,
        association,
    )

    if point_cv is None:
        return None

    # Camera-to-world rotation in the AR convention.
    R_world_from_ar = quaternion_to_rotation(quaternion)

    # Convert the source frame from C_CV to C_AR.
    R_ar_from_cv = rotation_cv_from_ar().T

    R_world_from_cv = (
        R_world_from_ar @ R_ar_from_cv
    )

    T_world_from_cv = make_transform(
        R_world_from_cv,
        translation,
    )

    point_world = transform_point(
        T_world_from_cv,
        point_cv,
    )

    # Independent coordinate path for comparison.
    T_world_from_ar = make_transform(
        R_world_from_ar,
        translation,
    )

    direct_world = transform_point(
        T_world_from_ar,
        point_ar,
    )

    np.testing.assert_allclose(
        point_world,
        direct_world,
        atol=1e-9,
        rtol=0,
    )

    return point_world


def main():
    np.set_printoptions(
        precision=6,
        suppress=True,
    )

    point_ar = [1.0, 0.5, -3.0]
    translation = [2.0, 1.0, 4.0]

    quaternion = quaternion_from_axis_angle(
        [0, 1, 0],
        np.pi / 2,
    )

    rotation = quaternion_to_rotation(quaternion)

    T_world_from_ar = make_transform(
        rotation,
        translation,
    )

    print("S03.4 SE(3) Demo")
    print("Data source: SYNTHETIC")
    print("Quaternion:", quaternion)
    print("Translation:", translation)

    print("\nT_world_from_ar:")
    print(T_world_from_ar)

    print("\nCamera origin in world:")
    print(transform_point(
        T_world_from_ar, [0, 0, 0]
    ))

    print("\nCamera forward direction in world:")
    print(transform_direction(
        T_world_from_ar, [0, 0, -1]
    ))

    for name, association in run_demo().items():

        print(f"\nCase: {name}")

        result = process_pose(
            point_ar,
            association,
            quaternion,
            translation,
        )

        if result is None:
            print("REJECTED")
            print(association["reason_code"])
            continue

        print("AR point:", point_ar)
        print("World point:", result)
        print("ACCEPTED")


if __name__ == "__main__":
    main()
