
import numpy as np
import pytest

from algorithms.spatial.geometry import (
    rotation_cv_from_ar,
    ar_to_cv,
    cv_to_ar,
)
from experiments.demos.spatial.s02_time_sync.demo_time_sync import (
    run_demo,
)
from experiments.demos.spatial.s03_geometry.demo_coordinate import (
    process_observation,
)


@pytest.mark.parametrize("point, expected", [
    ([1, 0, 0], [1, 0, 0]),
    ([0, 1, 0], [0, -1, 0]),
    ([0, 0, 1], [0, 0, -1]),
])
def test_coordinate_axes(point, expected):
    np.testing.assert_allclose(
        ar_to_cv(point),
        expected,
    )


def test_rotation_orthogonality():
    rotation = rotation_cv_from_ar()

    np.testing.assert_allclose(
        rotation.T @ rotation,
        np.eye(3),
    )


def test_rotation_determinant():
    rotation = rotation_cv_from_ar()

    assert np.linalg.det(rotation) == pytest.approx(1.0)


def test_round_trip():
    point = np.array([1.0, 0.5, -3.0])

    np.testing.assert_allclose(
        cv_to_ar(ar_to_cv(point)),
        point,
    )


def test_distance_preservation():
    point = np.array([1.0, 0.5, -3.0])

    assert np.linalg.norm(ar_to_cv(point)) == pytest.approx(
        np.linalg.norm(point)
    )


def test_positive_cv_depth():
    point = [0, 0, -3]

    assert ar_to_cv(point)[2] > 0


@pytest.mark.parametrize("point", [
    [1, 2],
    [1, 2, 3, 4],
    [float("nan"), 0, 1],
    [float("inf"), 0, 1],
])
def test_invalid_point(point):
    with pytest.raises(ValueError):
        ar_to_cv(point)


@pytest.mark.parametrize("case", [
    "normal",
    "delayed",
    "old_epoch",
    "unknown_uncertainty",
])
def test_temporal_geometry_integration(case):
    association = run_demo()[case]

    result = process_observation(
        [1, 0.5, -3],
        association,
    )

    if case == "normal":
        np.testing.assert_allclose(
            result,
            [1, -0.5, 3],
        )
    else:
        assert result is None


from algorithms.spatial.geometry import (
    rotation_x,
    rotation_y,
    rotation_z,
    rotation_from_euler_xyz,
    is_rotation_matrix,
)

from experiments.demos.spatial.s03_geometry.demo_rotation import (
    process_rotation,
)


@pytest.mark.parametrize("function, point, expected", [
    (rotation_x, [0, 1, 0], [0, 0, 1]),
    (rotation_y, [0, 0, 1], [1, 0, 0]),
    (rotation_z, [1, 0, 0], [0, 1, 0]),
])
def test_basic_rotation(function, point, expected):

    rotation = function(np.pi / 2)

    np.testing.assert_allclose(
        rotation @ point,
        expected,
        atol=1e-9,
    )


def test_zero_rotation():

    rotation = rotation_from_euler_xyz(0, 0, 0)

    np.testing.assert_allclose(
        rotation,
        np.eye(3),
    )


def test_rotation_composition():

    rotation = rotation_from_euler_xyz(
        0.2, 0.3, 0.4
    )

    point = np.array([1.0, 2.0, 3.0])

    expected = rotation_z(0.4) @ (
        rotation_y(0.3) @ (
            rotation_x(0.2) @ point
        )
    )

    np.testing.assert_allclose(
        rotation @ point,
        expected,
    )


def test_non_commutativity():

    rx = rotation_x(np.pi / 2)
    ry = rotation_y(np.pi / 2)

    assert not np.allclose(
        rx @ ry,
        ry @ rx,
    )


def test_so3_validity():

    rotation = rotation_from_euler_xyz(
        0.2, 0.4, 0.8
    )

    assert is_rotation_matrix(rotation)


def test_reflection_rejected():

    reflection = np.diag([1, 1, -1])

    assert not is_rotation_matrix(reflection)


def test_inverse_rotation():

    rotation = rotation_from_euler_xyz(
        0.5, 0.7, 0.9
    )

    point = np.array([1.0, 2.0, 3.0])

    np.testing.assert_allclose(
        rotation.T @ (rotation @ point),
        point,
    )


@pytest.mark.parametrize("function", [
    rotation_x,
    rotation_y,
    rotation_z,
])
def test_invalid_angle(function):

    with pytest.raises(ValueError):
        function(float("nan"))


@pytest.mark.parametrize("case", [
    "normal",
    "delayed",
    "old_epoch",
    "unknown_uncertainty",
])
def test_rotation_integration(case):

    association = run_demo()[case]

    result = process_rotation(
        [1.0, 0.5, -3.0],
        association,
        [0, 90, 0],
    )

    if case == "normal":

        np.testing.assert_allclose(
            result,
            [3.0, -0.5, -1.0],
            atol=1e-9,
        )

    else:
        assert result is None


from algorithms.spatial.geometry import (
    normalize_quaternion,
    quaternion_from_axis_angle,
    quaternion_to_rotation,
)

from experiments.demos.spatial.s03_geometry.demo_quaternion import (
    process_quaternion,
)


@pytest.mark.parametrize("axis, reference", [
    ([1, 0, 0], rotation_x),
    ([0, 1, 0], rotation_y),
    ([0, 0, 1], rotation_z),
])
def test_quaternion_basic_rotation(axis, reference):

    angle = np.pi / 2

    q = quaternion_from_axis_angle(
        axis,
        angle,
    )

    np.testing.assert_allclose(
        quaternion_to_rotation(q),
        reference(angle),
        atol=1e-9,
        rtol=0,
    )


def test_quaternion_identity():

    q = [0, 0, 0, 1]

    np.testing.assert_allclose(
        quaternion_to_rotation(q),
        np.eye(3),
        atol=1e-9,
    )


def test_quaternion_sign_equivalence():

    q = quaternion_from_axis_angle(
        [1, 2, 3],
        0.7,
    )

    np.testing.assert_allclose(
        quaternion_to_rotation(q),
        quaternion_to_rotation(-q),
        atol=1e-9,
        rtol=0,
    )


@pytest.mark.parametrize("quaternion", [
    [0, 0, 0, 0],
    [0, 0, 0, 2],
    [0, 0, float("nan"), 1],
    [0, 0, float("inf"), 1],
    [0, 0, 1],
])
def test_invalid_quaternion(quaternion):

    with pytest.raises(ValueError):
        quaternion_to_rotation(quaternion)


def test_quaternion_normalization():

    q = normalize_quaternion(
        [0, 0, 0, 1.0000001]
    )

    assert np.linalg.norm(q) == pytest.approx(1.0)


@pytest.mark.parametrize("axis", [
    [0, 0, 0],
    [1, 2],
    [float("nan"), 0, 0],
])
def test_invalid_rotation_axis(axis):

    with pytest.raises(ValueError):
        quaternion_from_axis_angle(axis, 0.5)


def test_arbitrary_axis_rotation():

    q = quaternion_from_axis_angle(
        [1, 1, 1],
        2 * np.pi / 3,
    )

    rotation = quaternion_to_rotation(q)

    assert is_rotation_matrix(rotation)

    np.testing.assert_allclose(
        rotation @ np.array([1, 0, 0]),
        [0, 1, 0],
        atol=1e-9,
        rtol=0,
    )


@pytest.mark.parametrize("case", [
    "normal",
    "delayed",
    "old_epoch",
    "unknown_uncertainty",
])
def test_quaternion_integration(case):

    association = run_demo()[case]

    q = quaternion_from_axis_angle(
        [0, 1, 0],
        np.pi / 2,
    )

    result = process_quaternion(
        [1, 0.5, -3],
        association,
        q,
    )

    if case == "normal":

        np.testing.assert_allclose(
            result,
            [3, -0.5, -1],
            atol=1e-9,
            rtol=0,
        )

    else:
        assert result is None



from algorithms.spatial.geometry import (
    make_transform,
    is_se3,
    transform_point,
    transform_direction,
)

from experiments.demos.spatial.s03_geometry.demo_se3 import (
    process_pose,
)


def test_identity_transform():

    transform = make_transform(
        np.eye(3),
        [0, 0, 0],
    )

    assert is_se3(transform)

    np.testing.assert_allclose(
        transform,
        np.eye(4),
    )


def test_point_and_direction():

    transform = make_transform(
        rotation_y(np.pi / 2),
        [2, 1, 4],
    )

    vector = [1, 0.5, -3]

    np.testing.assert_allclose(
        transform_point(transform, vector),
        [-1, 1.5, 3],
        atol=1e-9,
    )

    np.testing.assert_allclose(
        transform_direction(transform, vector),
        [-3, 0.5, -1],
        atol=1e-9,
    )


def test_invalid_transform_rotation():

    reflection = np.diag([1, 1, -1])

    with pytest.raises(ValueError):
        make_transform(reflection, [0, 0, 0])


@pytest.mark.parametrize("translation", [
    [1, 2],
    [float("nan"), 0, 0],
])
def test_invalid_translation(translation):

    with pytest.raises(ValueError):
        make_transform(np.eye(3), translation)


@pytest.mark.parametrize("transform", [
    np.eye(3),
    np.diag([1, 1, 1, 2]),
    np.diag([2, 1, 1, 1]),
])
def test_invalid_se3(transform):

    assert not is_se3(transform)

    with pytest.raises(ValueError):
        transform_point(transform, [1, 2, 3])


@pytest.mark.parametrize("case", [
    "normal",
    "delayed",
    "old_epoch",
    "unknown_uncertainty",
])
def test_se3_integration(case):

    association = run_demo()[case]

    quaternion = quaternion_from_axis_angle(
        [0, 1, 0],
        np.pi / 2,
    )

    result = process_pose(
        [1, 0.5, -3],
        association,
        quaternion,
        [2, 1, 4],
    )

    if case == "normal":

        np.testing.assert_allclose(
            result,
            [-1, 1.5, 3],
            atol=1e-9,
            rtol=0,
        )

    else:
        assert result is None
from algorithms.spatial.geometry import (
    inverse_transform,
    compose_transforms,
    relative_transform,
)

from experiments.demos.spatial.s03_geometry.demo_relative_pose import (
    process_relative_pose,
)


def test_inverse_transform():

    T = make_transform(
        rotation_y(0.7),
        [1, 2, 3],
    )

    T_inv = inverse_transform(T)

    np.testing.assert_allclose(
        T_inv,
        np.linalg.inv(T),
        atol=1e-9,
    )

    np.testing.assert_allclose(
        T @ T_inv,
        np.eye(4),
        atol=1e-9,
    )


def test_inverse_point_roundtrip():

    T = make_transform(
        rotation_z(0.9),
        [4, 5, 6],
    )

    point = [1, 2, 3]

    recovered = transform_point(
        inverse_transform(T),
        transform_point(T, point),
    )

    np.testing.assert_allclose(
        recovered,
        point,
        atol=1e-9,
    )


def test_transform_composition():

    left = make_transform(
        rotation_z(0.5),
        [1, 2, 3],
    )

    right = make_transform(
        rotation_x(0.7),
        [3, 1, 2],
    )

    point = [2, 4, 1]

    composed = compose_transforms(left, right)

    expected = transform_point(
        left,
        transform_point(right, point),
    )

    np.testing.assert_allclose(
        transform_point(composed, point),
        expected,
        atol=1e-9,
    )


def test_relative_transform():

    T_world_from_map = make_transform(
        rotation_z(np.pi / 2),
        [1, 0, 2],
    )

    T_world_from_camera = make_transform(
        rotation_y(np.pi / 2),
        [2, 1, 4],
    )

    relative = relative_transform(
        T_world_from_map,
        T_world_from_camera,
    )

    np.testing.assert_allclose(
        relative[:3, 3],
        [1, -1, 2],
        atol=1e-9,
    )

    np.testing.assert_allclose(
        T_world_from_map @ relative,
        T_world_from_camera,
        atol=1e-9,
    )


def test_world_correction_invariance():

    anchor = make_transform(
        rotation_z(0.3),
        [1, 2, 3],
    )

    camera = make_transform(
        rotation_y(0.7),
        [4, 5, 6],
    )

    G = make_transform(
        rotation_x(0.8),
        [10, -5, 2],
    )

    before = relative_transform(anchor, camera)

    after = relative_transform(
        G @ anchor,
        G @ camera,
    )

    np.testing.assert_allclose(
        before,
        after,
        atol=1e-9,
    )


@pytest.mark.parametrize("transform", [
    np.eye(3),
    np.diag([1, 1, -1, 1]),
])
def test_invalid_inverse(transform):

    with pytest.raises(ValueError):
        inverse_transform(transform)



@pytest.mark.parametrize("case", [
    "normal",
    "delayed",
    "old_epoch",
    "unknown_uncertainty",
])
def test_relative_pose_integration(case):

    result = process_relative_pose(
        run_demo()[case]
    )

    if case == "normal":

        np.testing.assert_allclose(
            result["point_map"],
            [1.5, 2, 1],
            atol=1e-9,
        )

        np.testing.assert_allclose(
            result["camera_position_map"],
            [1, -1, 2],
            atol=1e-9,
        )

        assert result["correction_error"] < 1e-9

    else:
        assert result is None


