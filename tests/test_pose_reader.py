
"""Unit tests for the ARCore pose reader."""

import numpy as np
import pytest

from algorithms.spatial.pose_reader import (
    CSV_COLUMNS,
    parse_pose_row,
    read_pose_log,
)

from algorithms.spatial.geometry import is_se3


def make_row():
    """Construct a valid synthetic pose record."""

    return [
        "test-recording",
        "1",
        "1000000000",
        "980000000",
        "1050000000",
        "TRACKING",
        "NONE",
        "1", "2", "3",
        "0", "0", "0", "1",
        "440", "440", "320", "240",
        "640", "480",
    ]


def test_valid_pose():

    sample = parse_pose_row(make_row())

    assert sample.valid
    assert is_se3(sample.T_world_from_camera)

    np.testing.assert_allclose(
        sample.translation,
        [1, 2, 3],
    )

    np.testing.assert_allclose(
        sample.T_world_from_camera,
        [
            [1, 0, 0, 1],
            [0, 1, 0, 2],
            [0, 0, 1, 3],
            [0, 0, 0, 1],
        ],
    )


def test_intrinsics():

    sample = parse_pose_row(make_row())

    np.testing.assert_allclose(
        sample.intrinsics,
        [
            [440, 0, 320],
            [0, 440, 240],
            [0, 0, 1],
        ],
    )

    assert sample.image_size == (640, 480)


def test_paused_pose():

    row = make_row()

    row[5] = "PAUSED"
    row[6] = "INSUFFICIENT_LIGHT"
    row[7:] = [""] * 13

    sample = parse_pose_row(row)

    assert not sample.valid
    assert sample.translation is None
    assert sample.quaternion is None
    assert sample.T_world_from_camera is None
    assert sample.tracking_failure == (
        "INSUFFICIENT_LIGHT"
    )


@pytest.mark.parametrize("index,value", [
    (7, "nan"),
    (13, "2"),
    (14, "-440"),
    (18, "0"),
    (2, "-1"),
])
def test_invalid_fields(index, value):

    row = make_row()

    row[index] = value

    with pytest.raises(ValueError):
        parse_pose_row(row)


def test_invalid_field_count():

    with pytest.raises(ValueError):
        parse_pose_row(make_row()[:-1])


def test_read_raw_log(tmp_path):

    path = tmp_path / "pose_log_raw.txt"

    path.write_text(
        "--------- beginning of main\n"
        + "POSE,"
        + ",".join(make_row())
        + "\n",
        encoding="utf-8",
    )

    samples = read_pose_log(path)

    assert len(samples) == 1
    assert samples[0].valid


def test_read_csv(tmp_path):

    path = tmp_path / "pose_log.csv"

    path.write_text(
        ",".join(CSV_COLUMNS)
        + "\n"
        + ",".join(make_row())
        + "\n",
        encoding="utf-8-sig",
    )

    samples = read_pose_log(path)

    assert len(samples) == 1


def test_multiple_recordings(tmp_path):

    path = tmp_path / "mixed.txt"

    first = make_row()
    second = make_row()

    second[0] = "another-recording"

    path.write_text(
        "POSE," + ",".join(first)
        + "\nPOSE," + ",".join(second),
        encoding="utf-8",
    )

    with pytest.raises(ValueError):
        read_pose_log(path)
