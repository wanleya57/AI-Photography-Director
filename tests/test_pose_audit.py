
"""Tests for pose sequence integrity auditing."""

import pytest

from algorithms.spatial.pose_reader import parse_pose_row
from algorithms.spatial.pose_audit import audit_pose_samples


def make_sample(
    index,
    frame_ns=None,
    received_ns=None,
    tracking_state="TRACKING",
    recording_id="test-recording",
):

    if frame_ns is None:
        frame_ns = index * 100_000_000

    if received_ns is None:
        received_ns = index * 100_000_000 + 50_000_000

    row = [
        recording_id,
        str(index),
        str(frame_ns),
        "",
        str(received_ns),
        tracking_state,
        "NONE",
        "1", "2", "3",
        "0", "0", "0", "1",
        "440", "440", "320", "240",
        "640", "480",
    ]

    if tracking_state != "TRACKING":
        row[6] = "INSUFFICIENT_LIGHT"
        row[7:] = [""] * 13

    return parse_pose_row(row)


def test_normal_sequence():

    samples = [
        make_sample(i)
        for i in range(1, 6)
    ]

    result = audit_pose_samples(samples)

    assert result["total_samples"] == 5
    assert result["valid_samples"] == 5
    assert result["events"] == []
    assert result["segments"] == [[0, 1, 2, 3, 4]]


def test_missing_samples():

    samples = [
        make_sample(1),
        make_sample(2),
        make_sample(5),
        make_sample(6),
    ]

    result = audit_pose_samples(samples)

    assert result["counts"]["missing_samples"] == 2

    assert result["segments"] == [
        [0, 1],
        [2, 3],
    ]


def test_invalid_pose():

    samples = [
        make_sample(1),
        make_sample(2, tracking_state="PAUSED"),
        make_sample(3),
    ]

    result = audit_pose_samples(samples)

    assert result["counts"]["invalid_pose"] == 1
    assert result["valid_samples"] == 2
    assert result["segments"] == [[0], [2]]


def test_duplicate_sample():

    samples = [
        make_sample(1),
        make_sample(
            1,
            frame_ns=200_000_000,
            received_ns=250_000_000,
        ),
    ]

    result = audit_pose_samples(samples)

    assert result["counts"]["duplicate_sample"] == 1
    assert result["segments"] == [[0]]


def test_duplicate_frame():

    samples = [
        make_sample(1),
        make_sample(2, frame_ns=100_000_000),
    ]

    result = audit_pose_samples(samples)

    assert result["counts"]["duplicate_frame"] == 1
    assert result["segments"] == [[0]]


def test_sample_out_of_order():

    samples = [
        make_sample(2),
        make_sample(
            1,
            frame_ns=300_000_000,
            received_ns=350_000_000,
        ),
    ]

    result = audit_pose_samples(samples)

    assert result["counts"]["sample_out_of_order"] == 1
    assert result["segments"] == [[0]]


def test_frame_out_of_order():

    samples = [
        make_sample(1),
        make_sample(2, frame_ns=50_000_000),
    ]

    result = audit_pose_samples(samples)

    assert result["counts"]["frame_out_of_order"] == 1
    assert result["segments"] == [[0]]


def test_received_time_error():

    samples = [
        make_sample(1),
        make_sample(2, received_ns=100_000_000),
    ]

    result = audit_pose_samples(samples)

    assert result["counts"]["received_time_error"] == 1
    assert result["segments"] == [[0]]


def test_empty_sequence():

    with pytest.raises(ValueError):
        audit_pose_samples([])


def test_mixed_recordings():

    samples = [
        make_sample(1, recording_id="recording-a"),
        make_sample(2, recording_id="recording-b"),
    ]

    with pytest.raises(ValueError):
        audit_pose_samples(samples)
