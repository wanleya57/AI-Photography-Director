
"""TimePoint validation and same-clock arithmetic."""

import json
from pathlib import Path

from jsonschema import Draft202012Validator, ValidationError


INT64_MAX = (1 << 63) - 1

SCHEMA_PATH = (
    Path(__file__).resolve().parent
    / "schemas"
    / "timepoint.schema.json"
)

with SCHEMA_PATH.open("r", encoding="utf-8-sig") as f:
    TIMEPOINT_SCHEMA = json.load(f)

Draft202012Validator.check_schema(TIMEPOINT_SCHEMA)

VALIDATOR = Draft202012Validator(TIMEPOINT_SCHEMA)


def validate_timepoint(value: dict) -> int:
    """Validate a TimePoint and return its integer nanoseconds."""

    try:
        VALIDATOR.validate(value)
    except ValidationError as exc:
        raise ValueError(
            f"Invalid TimePoint: {exc.message}"
        ) from exc

    ns = int(value["ns"])

    if not 0 <= ns <= INT64_MAX:
        raise ValueError(
            "TimePoint ns is outside non-negative int64 range"
        )

    return ns


def delta_ns(end: dict, start: dict) -> int:
    """Return end - start for comparable non-UTC clocks."""

    end_ns = validate_timepoint(end)
    start_ns = validate_timepoint(start)

    if end["domain"] != start["domain"]:
        raise ValueError("Clock domain mismatch")

    if end["clock_id"] != start["clock_id"]:
        raise ValueError("Clock ID mismatch")

    if end["domain"] == "UTC_LOG":
        raise ValueError(
            "UTC_LOG is not allowed for time difference calculation"
        )

    return end_ns - start_ns
