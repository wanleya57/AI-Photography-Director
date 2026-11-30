"""S05: Parse AnchorLogger's single-anchor paired observations."""

import json
import re
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from algorithms.spatial.geometry import make_transform, quaternion_to_rotation
from contracts.timepoint import INT64_MAX, validate_timepoint


POSE_FIELDS = (
    "T_world_from_camera",
    "T_world_from_anchor",
    "T_anchor_from_camera",
)
IDENTITY_FIELDS = ("ar_session_epoch_id", "map_epoch_id", "anchor_id")
TRACKING_STATES = {"TRACKING", "PAUSED", "STOPPED"}
REQUIRED_FIELDS = {
    *IDENTITY_FIELDS,
    "sample_index",
    "ar_frame_ns",
    "received_ns",
    "camera_tracking_state",
    "anchor_tracking_state",
    "relative_pose_available",
    *POSE_FIELDS,
}
LOGCAT_TAG = re.compile(r"(?:^|[ /])SpatialAnchor(?:\s*\(\s*\d+\s*\))?\s*:\s*(.*)$")
ERROR_MESSAGES = {"SESSION_CHANGED", "FRAME_TIME_REGRESSION"}


@dataclass(frozen=True)
class AnchorSample:
    ar_session_epoch_id: str
    map_epoch_id: str
    anchor_id: str
    sample_index: int
    ar_frame_ns: int
    received_ns: int
    camera_tracking_state: str
    anchor_tracking_state: str
    relative_pose_available: bool
    T_world_from_camera: np.ndarray | None
    T_world_from_anchor: np.ndarray | None
    T_anchor_from_camera: np.ndarray | None

    @property
    def identity(self) -> tuple[str, str, str]:
        return self.ar_session_epoch_id, self.map_epoch_id, self.anchor_id

    @property
    def valid(self) -> bool:
        """Availability reported by the logger, before offline verification."""
        return self.relative_pose_available


def _unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Duplicate JSON key: {key}")
        result[key] = value
    return result


def _reject_constant(value):
    raise ValueError(f"Non-finite JSON constant: {value}")


def _vector(value, size: int, name: str) -> np.ndarray:
    if not isinstance(value, list) or len(value) != size:
        raise ValueError(f"{name} must be an array of {size} numbers")
    if any(type(item) not in (int, float) for item in value):
        raise ValueError(f"{name} must contain JSON numbers")
    try:
        vector = np.asarray(value, dtype=np.float64)
    except (OverflowError, ValueError) as exc:
        raise ValueError(f"{name} contains an invalid number") from exc
    if not np.all(np.isfinite(vector)):
        raise ValueError(f"{name} must contain finite numbers")
    return vector


def _parse_transform(value, name: str) -> np.ndarray:
    if not isinstance(value, dict):
        raise ValueError(f"{name} must be a pose object")
    if not {"translation_m", "quaternion_xyzw"} <= value.keys():
        raise ValueError(f"{name} is missing translation_m or quaternion_xyzw")
    translation = _vector(value["translation_m"], 3, f"{name}.translation_m")
    quaternion = _vector(value["quaternion_xyzw"], 4, f"{name}.quaternion_xyzw")
    try:
        return make_transform(quaternion_to_rotation(quaternion), translation)
    except ValueError as exc:
        raise ValueError(f"{name}: {exc}") from exc


def _timestamp(value, domain: str, epoch: str) -> int:
    # Probe-scoped clock IDs are sufficient for within-domain order checks.
    # The recording does not provide a calibrated mapping between clocks.
    ns = validate_timepoint({
        "ns": value,
        "domain": domain,
        "clock_id": f"anchor-probe:{epoch}:{domain}",
    })
    if ns <= 0:
        raise ValueError(f"{domain} timestamp must be positive")
    return ns


def parse_anchor_row(row: dict) -> AnchorSample:
    """Validate the actual probe schema and convert xyzw poses to SE(3)."""
    if not isinstance(row, dict):
        raise ValueError("Expected a JSON object")
    missing = REQUIRED_FIELDS - row.keys()
    if missing:
        raise ValueError(f"Missing fields: {', '.join(sorted(missing))}")

    for field in IDENTITY_FIELDS:
        value = row[field]
        if not isinstance(value, str) or not value or value != value.strip():
            raise ValueError(f"Invalid {field}")
    index = row["sample_index"]
    if type(index) is not int or not 1 <= index <= INT64_MAX:
        raise ValueError("sample_index must be a positive int64 JSON integer")

    epoch = row["ar_session_epoch_id"]
    frame_ns = _timestamp(row["ar_frame_ns"], "ARCORE_FRAME", epoch)
    received_ns = _timestamp(row["received_ns"], "DEVICE_MONOTONIC", epoch)
    camera_state = row["camera_tracking_state"]
    anchor_state = row["anchor_tracking_state"]
    for state in (camera_state, anchor_state):
        if not isinstance(state, str) or state not in TRACKING_STATES:
            raise ValueError("Invalid tracking state")

    available = row["relative_pose_available"]
    if type(available) is not bool:
        raise ValueError("relative_pose_available must be a JSON boolean")
    if available != (camera_state == anchor_state == "TRACKING"):
        raise ValueError("Availability disagrees with camera/anchor tracking states")
    if available:
        transforms = {name: _parse_transform(row[name], name) for name in POSE_FIELDS}
    else:
        if any(row[name] is not None for name in POSE_FIELDS):
            raise ValueError("Unavailable observation must contain three null poses")
        transforms = dict.fromkeys(POSE_FIELDS)

    return AnchorSample(
        ar_session_epoch_id=epoch,
        map_epoch_id=row["map_epoch_id"],
        anchor_id=row["anchor_id"],
        sample_index=index,
        ar_frame_ns=frame_ns,
        received_ns=received_ns,
        camera_tracking_state=camera_state,
        anchor_tracking_state=anchor_state,
        relative_pose_available=available,
        **transforms,
    )


def _message(line: str) -> str | None:
    """Extract a message from JSONL or filtered SpatialAnchor logcat."""
    if line.startswith("{"):
        return line
    tagged = LOGCAT_TAG.search(line)
    if tagged:
        line = tagged.group(1)
    if line.startswith("--------- beginning of ") or line.startswith("--------- switch to "):
        return None
    return line


def read_anchor_log(path: str | Path) -> list[AnchorSample]:
    """Read one session/map/anchor in file order without repairing malformed rows."""
    samples = []
    created = None
    invalidated = False
    with Path(path).open(encoding="utf-8-sig") as file:
        for line_number, line in enumerate(file, 1):
            line = line.strip()
            if not line:
                continue
            message = _message(line)
            if message is None:
                continue
            try:
                if message in ERROR_MESSAGES:
                    raise ValueError(f"Logger terminated: {message}")
                if message.startswith("ANCHOR_CREATED,"):
                    parts = message.split(",")
                    if len(parts) != 3 or not all(parts[1:]) or created or samples or invalidated:
                        raise ValueError("Invalid or repeated ANCHOR_CREATED marker")
                    created = tuple(parts[1:])
                    continue
                if message == "MAP_INVALIDATED":
                    if invalidated or (samples and samples[-1].anchor_tracking_state != "STOPPED"):
                        raise ValueError("MAP_INVALIDATED without a final STOPPED anchor")
                    invalidated = True
                    continue
                if invalidated:
                    raise ValueError("Observation after MAP_INVALIDATED")
                payload = message.removeprefix("ANCHOR_POSE,")
                row = json.loads(
                    payload,
                    object_pairs_hook=_unique_object,
                    parse_constant=_reject_constant,
                )
                sample = parse_anchor_row(row)
                if created and created != (sample.anchor_id, sample.map_epoch_id):
                    raise ValueError("Observation identity differs from ANCHOR_CREATED")
                if samples and sample.identity != samples[0].identity:
                    raise ValueError("Mixed AR session, map epoch or anchor; split the log")
            except (ValueError, OverflowError) as exc:
                raise ValueError(f"Invalid anchor record at line {line_number}: {exc}") from exc
            samples.append(sample)
    if not samples:
        raise ValueError("No anchor records found")
    return samples
