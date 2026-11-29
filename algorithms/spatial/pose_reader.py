
"""S04.2: Real ARCore pose log parsing."""

import csv
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from contracts.timepoint import validate_timepoint

from algorithms.spatial.geometry import (
    quaternion_to_rotation,
    make_transform,
)


CSV_COLUMNS = (
    "recording_id",
    "sample_index",
    "ar_frame_ns",
    "android_camera_ns",
    "received_ns",
    "tracking_state",
    "tracking_failure",
    "tx", "ty", "tz",
    "qx", "qy", "qz", "qw",
    "fx", "fy", "cx", "cy",
    "width", "height",
)


@dataclass
class PoseSample:

    recording_id: str
    sample_index: int

    ar_frame_ns: int
    android_camera_ns: int | None
    received_ns: int

    tracking_state: str
    tracking_failure: str

    translation: np.ndarray | None
    quaternion: np.ndarray | None

    intrinsics: np.ndarray | None
    image_size: tuple[int, int] | None

    T_world_from_camera: np.ndarray | None

    @property
    def valid(self) -> bool:

        return self.T_world_from_camera is not None


def parse_timestamp(
    value: str,
    domain: str,
    recording_id: str,
) -> int:

    # Recording-scoped identifiers for offline validation.
    # These are not calibrated production clock IDs.
    return validate_timepoint({
        "ns": value,
        "domain": domain,
        "clock_id": f"probe:{recording_id}:{domain}",
    })


def parse_pose_row(fields: list[str]) -> PoseSample:

    if len(fields) != len(CSV_COLUMNS):
        raise ValueError("Expected 20 pose fields")

    recording_id = fields[0]

    if not recording_id:
        raise ValueError("Missing recording ID")

    sample_index = int(fields[1])

    if sample_index <= 0:
        raise ValueError("Invalid sample index")

    ar_frame_ns = parse_timestamp(
        fields[2],
        "ARCORE_FRAME",
        recording_id,
    )

    android_camera_ns = None

    if fields[3]:

        android_camera_ns = parse_timestamp(
            fields[3],
            "CAMERA_UNKNOWN",
            recording_id,
        )

    received_ns = parse_timestamp(
        fields[4],
        "DEVICE_MONOTONIC",
        recording_id,
    )

    tracking_state = fields[5]
    tracking_failure = fields[6]

    if tracking_state not in {
        "TRACKING", "PAUSED", "STOPPED"
    }:
        raise ValueError("Invalid tracking state")

    translation = None
    quaternion = None
    intrinsics = None
    image_size = None
    transform = None

    usable = (
        tracking_state == "TRACKING"
        and ar_frame_ns > 0
    )

    if usable:

        values = np.asarray(
            fields[7:18],
            dtype=np.float64,
        )

        if not np.all(np.isfinite(values)):
            raise ValueError("Non-finite pose data")

        translation = values[:3].copy()
        quaternion = values[3:7].copy()

        fx, fy, cx, cy = values[7:11]

        width = int(fields[18])
        height = int(fields[19])

        if fx <= 0 or fy <= 0:
            raise ValueError("Invalid focal length")

        if width <= 0 or height <= 0:
            raise ValueError("Invalid image size")

        intrinsics = np.array([
            [fx, 0, cx],
            [0, fy, cy],
            [0, 0, 1],
        ], dtype=np.float64)

        image_size = (width, height)

        rotation = quaternion_to_rotation(
            quaternion
        )

        transform = make_transform(
            rotation,
            translation,
        )

    elif any(fields[7:]):

        raise ValueError(
            "Unusable observation contains pose data"
        )

    return PoseSample(
        recording_id=recording_id,
        sample_index=sample_index,
        ar_frame_ns=ar_frame_ns,
        android_camera_ns=android_camera_ns,
        received_ns=received_ns,
        tracking_state=tracking_state,
        tracking_failure=tracking_failure,
        translation=translation,
        quaternion=quaternion,
        intrinsics=intrinsics,
        image_size=image_size,
        T_world_from_camera=transform,
    )


def read_pose_log(path: str | Path) -> list[PoseSample]:

    samples = []
    csv_mode = False

    with open(path, encoding="utf-8-sig") as file:

        for line_number, line in enumerate(file, 1):

            line = line.strip()

            if not line:
                continue

            if tuple(line.split(",")) == CSV_COLUMNS:

                csv_mode = True
                continue

            if line.startswith("POSE,"):

                line = line.removeprefix("POSE,")

            elif not csv_mode:

                # Ignore Logcat banners, terminal
                # commands and Markdown fences.
                continue

            try:

                fields = next(csv.reader([line]))

                sample = parse_pose_row(fields)

            except Exception as exc:

                raise ValueError(
                    f"Invalid pose at line "
                    f"{line_number}: {exc}"
                ) from exc

            samples.append(sample)

    if not samples:
        raise ValueError("No pose records found")

    recording_ids = {
        sample.recording_id
        for sample in samples
    }

    if len(recording_ids) != 1:

        raise ValueError(
            "Multiple recordings: split by recording_id"
        )

    return samples
