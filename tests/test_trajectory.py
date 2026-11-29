
"""Tests for structured trajectory construction."""

import numpy as np

from algorithms.spatial.pose_reader import parse_pose_row
from algorithms.spatial.trajectory import build_trajectory


def make_sample(
    index,
    position=(0, 0, 0),
    quaternion=(0, 0, 0, 1),
    frame_ns=None,
    tracking_state="TRACKING",
):

    if frame_ns is None:
        frame_ns = index * 100_000_000

    row = [
        "test-recording",
        str(index),
        str(frame_ns),
        "",
        str(index * 100_000_000 + 50_000_000),
        tracking_state,
        "NONE",
        *map(str, position),
        *map(str, quaternion),
        "440", "440", "320", "240",
        "640", "480",
    ]

    if tracking_state != "TRACKING":
        row[6] = "INSUFFICIENT_LIGHT"
        row[7:] = [""] * 13

    return parse_pose_row(row)


def test_trajectory_shapes():

    samples = [
        make_sample(i)
        for i in range(1, 6)
    ]

    segments = build_trajectory(samples)

    assert len(segments) == 1

    segment = segments[0]

    assert segment.positions_m.shape == (5, 3)
    assert segment.rotations.shape == (5, 3, 3)
    assert segment.times_s.shape == (5,)
    assert segment.timestamps_ns.shape == (5,)
    assert segment.sample_indices.shape == (5,)


def test_position_and_rotation_extraction():

    half = np.sqrt(0.5)

    samples = [
        make_sample(
            1,
            position=(1, 2, 3),
            quaternion=(0, 0, half, half),
        )
    ]

    segment = build_trajectory(samples)[0]

    np.testing.assert_allclose(
        segment.positions_m[0],
        [1, 2, 3],
    )

    np.testing.assert_allclose(
        segment.rotations[0],
        [
            [0, -1, 0],
            [1,  0, 0],
            [0,  0, 1],
        ],
        atol=1e-9,
    )


def test_relative_time_precision():

    base = 1_700_000_000_000_000_000

    samples = [
        make_sample(1, frame_ns=base),
        make_sample(2, frame_ns=base + 1),
    ]

    segment = build_trajectory(samples)[0]

    np.testing.assert_array_equal(
        segment.timestamps_ns,
        [base, base + 1],
    )

    np.testing.assert_allclose(
        segment.times_s,
        [0.0, 1e-9],
        atol=1e-18,
        rtol=0,
    )


def test_gap_preserves_segments():

    samples = [
        make_sample(1),
        make_sample(2),
        make_sample(5),
        make_sample(6),
    ]

    segments = build_trajectory(samples)

    assert len(segments) == 2

    np.testing.assert_array_equal(
        segments[0].sample_indices,
        [1, 2],
    )

    np.testing.assert_array_equal(
        segments[1].sample_indices,
        [5, 6],
    )

    np.testing.assert_allclose(
        segments[1].times_s,
        [0.4, 0.5],
    )


def test_invalid_pose_is_excluded():

    samples = [
        make_sample(1),
        make_sample(2, tracking_state="PAUSED"),
        make_sample(3),
    ]

    segments = build_trajectory(samples)

    assert len(segments) == 2

    assert segments[0].sample_indices.tolist() == [1]
    assert segments[1].sample_indices.tolist() == [3]


def test_all_invalid_poses():

    samples = [
        make_sample(1, tracking_state="PAUSED"),
        make_sample(2, tracking_state="PAUSED"),
    ]

    assert build_trajectory(samples) == []
