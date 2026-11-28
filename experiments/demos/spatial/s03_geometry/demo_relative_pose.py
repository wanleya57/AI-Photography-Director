
"""S03.5: Relative pose and world correction demo."""

import numpy as np

from algorithms.spatial.geometry import (
    rotation_x,
    rotation_z,
    quaternion_from_axis_angle,
    quaternion_to_rotation,
    make_transform,
    inverse_transform,
    compose_transforms,
    relative_transform,
    transform_point,
)

from experiments.demos.spatial.s02_time_sync.demo_time_sync import (
    run_demo,
)

from experiments.demos.spatial.s03_geometry.demo_se3 import (
    process_pose,
)


def process_relative_pose(association):

    point_ar = [1.0, 0.5, -3.0]

    quaternion = quaternion_from_axis_angle(
        [0, 1, 0],
        np.pi / 2,
    )

    translation = [2.0, 1.0, 4.0]

    # Reuse the previous S03.4 pipeline.
    point_world = process_pose(
        point_ar,
        association,
        quaternion,
        translation,
    )

    if point_world is None:
        return None

    T_world_from_camera = make_transform(
        quaternion_to_rotation(quaternion),
        translation,
    )

    # Synthetic anchor pose.
    T_world_from_map = make_transform(
        rotation_z(np.pi / 2),
        [1.0, 0.0, 2.0],
    )

    # Compute camera pose relative to the anchor.
    T_map_from_camera = relative_transform(
        T_world_from_map,
        T_world_from_camera,
    )

    # Transform the same point through two paths.
    point_map_direct = transform_point(
        T_map_from_camera,
        point_ar,
    )

    point_map_via_world = transform_point(
        inverse_transform(T_world_from_map),
        point_world,
    )

    np.testing.assert_allclose(
        point_map_direct,
        point_map_via_world,
        atol=1e-9,
        rtol=0,
    )

    # Apply a common synthetic world correction.
    G = make_transform(
        rotation_x(0.4),
        [5.0, -2.0, 3.0],
    )

    corrected_camera = compose_transforms(
        G,
        T_world_from_camera,
    )

    corrected_map = compose_transforms(
        G,
        T_world_from_map,
    )

    corrected_relative = relative_transform(
        corrected_map,
        corrected_camera,
    )

    error = np.linalg.norm(
        corrected_relative - T_map_from_camera
    )

    np.testing.assert_allclose(
        corrected_relative,
        T_map_from_camera,
        atol=1e-9,
        rtol=0,
    )

    return {
        "point_world": point_world,
        "point_map": point_map_direct,
        "camera_position_map": T_map_from_camera[:3, 3],
        "relative_pose": T_map_from_camera,
        "correction_error": error,
    }


def main():

    np.set_printoptions(
        precision=6,
        suppress=True,
    )

    print("S03.5 Relative Pose Demo")
    print("Data source: SYNTHETIC")

    for name, association in run_demo().items():

        print(f"\nCase: {name}")

        result = process_relative_pose(association)

        if result is None:
            print("REJECTED")
            print(association["reason_code"])
            continue

        for key, value in result.items():
            print(f"{key}:")
            print(value)

        print("ACCEPTED")


if __name__ == "__main__":
    main()
