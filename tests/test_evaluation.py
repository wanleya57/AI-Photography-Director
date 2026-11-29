
"""Tests for spatial trajectory evaluation."""

import numpy as np
import pytest

from scipy.spatial.transform import Rotation

from algorithms.spatial.trajectory import TrajectorySegment

from algorithms.spatial.evaluation import (
    evaluate_static_window,
    evaluate_displacement,
    direction_angle_deg,
    evaluate_initial_drift,
    evaluate_experiment,
)


def make_segment(positions, rotations=None):

    positions = np.asarray(
        positions,
        dtype=np.float64,
    )

    n = len(positions)

    if rotations is None:

        rotations = np.repeat(
            np.eye(3)[None, :, :],
            n,
            axis=0,
        )

    timestamps = (
        np.arange(n, dtype=np.int64)
        * 1_000_000_000
        + 1_000_000_000
    )

    return TrajectorySegment(
        sample_indices=np.arange(1, n + 1),
        timestamps_ns=timestamps,
        times_s=np.arange(n, dtype=np.float64),
        positions_m=positions,
        rotations=rotations,
    )


def test_static_position():

    segment = make_segment([
        [1, 2, 3],
        [1, 2, 3],
        [1, 2, 3],
        [1, 2, 3],
    ])

    result = evaluate_static_window(
        segment, 0, 3
    )

    assert result["sample_count"] == 3

    np.testing.assert_allclose(
        result["mean_position_m"],
        [1, 2, 3],
    )

    assert result["position_rms_mm"] == 0


def test_static_rms():

    segment = make_segment([
        [-0.001, 0, 0],
        [0.001, 0, 0],
        [0, 0, 0],
    ])

    result = evaluate_static_window(
        segment, 0, 2
    )

    assert result["position_rms_mm"] == pytest.approx(
        1.0
    )


def test_displacement():

    result = evaluate_displacement(
        np.array([0, 0, 0]),
        np.array([0.18, 0, 0]),
        0.20,
    )

    assert result["distance_m"] == pytest.approx(
        0.18
    )

    assert result["absolute_error_m"] == pytest.approx(
        0.02
    )

    assert result["relative_error_percent"] == pytest.approx(
        10.0
    )


@pytest.mark.parametrize("reference", [
    0,
    -1,
    float("nan"),
])
def test_invalid_reference(reference):

    with pytest.raises(ValueError):

        evaluate_displacement(
            np.zeros(3),
            np.ones(3),
            reference,
        )


@pytest.mark.parametrize("second,expected", [
    ([1, 0, 0], 0),
    ([0, 1, 0], 90),
    ([-1, 0, 0], 180),
])
def test_direction_angle(second, expected):

    angle = direction_angle_deg(
        np.array([1, 0, 0]),
        np.array(second),
    )

    assert angle == pytest.approx(expected)


def test_zero_direction():

    with pytest.raises(ValueError):

        direction_angle_deg(
            np.zeros(3),
            np.ones(3),
        )


def test_initial_drift():

    segment = make_segment([
        [0, 0, 0],
        [0.003, 0.004, 0],
        [0.003, 0.004, 0],
    ])

    result = evaluate_initial_drift(
        segment,
        duration_s=1,
    )

    assert result["total_drift_mm"] == pytest.approx(
        5.0
    )

    assert result["horizontal_drift_mm"] == pytest.approx(
        3.0
    )


@pytest.mark.parametrize("start,end", [
    (-1, 2),
    (2, 1),
    (0, 100),
    (0, 0.5),
])
def test_invalid_window(start, end):

    segment = make_segment(
        np.zeros((5, 3))
    )

    with pytest.raises(ValueError):

        evaluate_static_window(
            segment, start, end
        )


def test_complete_experiment():

    positions = (
        [[0, 0, 0]] * 3
        + [[0.20, 0, 0]] * 3
        + [[0.20, 0, 0.10]] * 6
    )

    rotations = Rotation.from_euler(
        "z",
        [[0]] * 9 + [[90]] * 3,
        degrees=True,
    ).as_matrix()

    segment = make_segment(
        positions,
        rotations,
    )

    windows = {
        "A": [0, 3],
        "B": [3, 6],
        "C": [6, 9],
        "D": [9, 11],
    }

    reference = {
        "AB_distance_m": 0.20,
        "BC_distance_m": 0.10,
        "rotation_deg": 90,
    }

    result = evaluate_experiment(
        segment,
        windows,
        reference,
    )

    assert result["AB"]["distance_m"] == pytest.approx(
        0.20
    )

    assert result["BC"]["distance_m"] == pytest.approx(
        0.10
    )

    assert result["direction_angle_deg"] == pytest.approx(
        90
    )

    assert result["rotation_deg"] == pytest.approx(
        90
    )

    assert result["rotation_error_deg"] == pytest.approx(
        0, abs=1e-9
    )
