
"""Tests for translational and rotational motion analysis."""

import numpy as np
import pytest

from scipy.spatial.transform import Rotation

from algorithms.spatial.trajectory import TrajectorySegment
from algorithms.spatial.motion import analyze_motion


def make_segment(
    positions,
    timestamps_ns,
    rotations=None,
):

    positions = np.asarray(
        positions,
        dtype=np.float64,
    )

    timestamps_ns = np.asarray(
        timestamps_ns,
        dtype=np.int64,
    )

    n = len(positions)

    if rotations is None:

        rotations = np.repeat(
            np.eye(3)[None, :, :],
            n,
            axis=0,
        )

    times_s = np.array([
        (int(t) - int(timestamps_ns[0])) / 1e9
        for t in timestamps_ns
    ])

    return TrajectorySegment(
        sample_indices=np.arange(1, n + 1),
        timestamps_ns=timestamps_ns,
        times_s=times_s,
        positions_m=positions,
        rotations=rotations,
    )


def test_stationary_motion():

    segment = make_segment(
        positions=[
            [1, 2, 3],
            [1, 2, 3],
            [1, 2, 3],
        ],
        timestamps_ns=[
            100_000_000,
            200_000_000,
            300_000_000,
        ],
    )

    result = analyze_motion(segment)

    np.testing.assert_allclose(
        result.velocity_m_s,
        0,
    )

    np.testing.assert_allclose(
        result.speed_m_s,
        0,
    )

    np.testing.assert_allclose(
        result.angular_speed_rad_s,
        0,
    )

    np.testing.assert_allclose(
        result.relative_rotation_rad,
        0,
    )


def test_constant_translation():

    segment = make_segment(
        positions=[
            [0, 0, 0],
            [0.1, 0, 0],
            [0.2, 0, 0],
        ],
        timestamps_ns=[
            100_000_000,
            200_000_000,
            300_000_000,
        ],
    )

    result = analyze_motion(segment)

    np.testing.assert_allclose(
        result.velocity_m_s,
        [[1, 0, 0], [1, 0, 0]],
    )

    np.testing.assert_allclose(
        result.speed_m_s,
        [1, 1],
    )


def test_three_dimensional_speed():

    segment = make_segment(
        positions=[
            [0, 0, 0],
            [3, 4, 0],
        ],
        timestamps_ns=[
            100_000_000,
            1_100_000_000,
        ],
    )

    result = analyze_motion(segment)

    np.testing.assert_allclose(
        result.speed_m_s,
        [5],
    )


def test_constant_rotation():
    rotations = Rotation.from_euler(
        "z",
        [[0], [30], [60], [90]],
        degrees=True,
    ).as_matrix()

    segment = make_segment(
        positions=np.zeros((4, 3)),
        timestamps_ns=[
            100_000_000,
            1_100_000_000,
            2_100_000_000,
            3_100_000_000,
        ],
        rotations=rotations,
    )

    result = analyze_motion(segment)

    np.testing.assert_allclose(
        np.degrees(result.angular_speed_rad_s),
        [30, 30, 30],
        atol=1e-9,
    )

    np.testing.assert_allclose(
        np.degrees(result.relative_rotation_rad),
        [0, 30, 60, 90],
        atol=1e-9,
    )


def test_unequal_sampling_intervals():

    segment = make_segment(
        positions=[
            [0, 0, 0],
            [0.1, 0, 0],
            [0.3, 0, 0],
        ],
        timestamps_ns=[
            100_000_000,
            200_000_000,
            400_000_000,
        ],
    )

    result = analyze_motion(segment)

    np.testing.assert_allclose(
        result.dt_s,
        [0.1, 0.2],
    )

    np.testing.assert_allclose(
        result.speed_m_s,
        [1, 1],
    )

    np.testing.assert_allclose(
        result.interval_times_s,
        [0.05, 0.2],
    )


def test_single_pose():

    segment = make_segment(
        positions=[[0, 0, 0]],
        timestamps_ns=[100_000_000],
    )

    result = analyze_motion(segment)

    assert result.velocity_m_s.shape == (0, 3)
    assert result.speed_m_s.shape == (0,)
    assert result.angular_speed_rad_s.shape == (0,)

    np.testing.assert_allclose(
        result.relative_rotation_rad,
        [0],
    )


@pytest.mark.parametrize("timestamps", [
    [100_000_000, 100_000_000],
    [200_000_000, 100_000_000],
])
def test_invalid_time_intervals(timestamps):

    segment = make_segment(
        positions=[
            [0, 0, 0],
            [1, 0, 0],
        ],
        timestamps_ns=timestamps,
    )

    with pytest.raises(ValueError):
        analyze_motion(segment)


def test_large_timestamp_precision():

    base = 1_700_000_000_000_000_000

    segment = make_segment(
        positions=[
            [0, 0, 0],
            [1e-9, 0, 0],
        ],
        timestamps_ns=[
            base,
            base + 1,
        ],
    )

    result = analyze_motion(segment)

    np.testing.assert_allclose(
        result.dt_s,
        [1e-9],
        atol=1e-18,
        rtol=0,
    )

    np.testing.assert_allclose(
        result.speed_m_s,
        [1],
    )


def test_shortest_rotation_angle():
    rotations = Rotation.from_euler(
        "z",
        [[0], [270]],
        degrees=True,
    ).as_matrix()

    segment = make_segment(
        positions=np.zeros((2, 3)),
        timestamps_ns=[
            100_000_000,
            1_100_000_000,
        ],
        rotations=rotations,
    )

    result = analyze_motion(segment)

    np.testing.assert_allclose(
        np.degrees(result.rotation_step_rad),
        [90],
        atol=1e-9,
    )
