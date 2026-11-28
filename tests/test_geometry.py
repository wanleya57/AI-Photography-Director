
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
