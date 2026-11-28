
"""Affine clock mapping and uncertainty propagation."""

import json
import math
from fractions import Fraction
from pathlib import Path

from jsonschema import Draft202012Validator, ValidationError

from contracts.timepoint import INT64_MAX, validate_timepoint


SCHEMA_PATH = (
    Path(__file__).resolve().parent
    / "schemas"
    / "clockmap.schema.json"
)

with SCHEMA_PATH.open("r", encoding="utf-8-sig") as f:
    CLOCKMAP_SCHEMA = json.load(f)

Draft202012Validator.check_schema(CLOCKMAP_SCHEMA)

VALIDATOR = Draft202012Validator(CLOCKMAP_SCHEMA)


def to_fraction(value):
    """Convert a finite JSON number to a rational number."""

    if type(value) is int:
        return Fraction(value)

    if type(value) is float and math.isfinite(value):
        return Fraction(str(value))

    raise ValueError("Expected a finite number")


def validate_clockmap(value: dict) -> None:
    """Validate structure and numerical constraints."""

    try:
        VALIDATOR.validate(value)
    except ValidationError as exc:
        raise ValueError(
            f"Invalid ClockMap: {exc.message}"
        ) from exc

    ns_fields = (
        "source_ref_ns",
        "target_ref_ns",
        "valid_from_ns",
        "valid_to_ns",
        "offset_uncertainty_ns",
        "rtt_ns",
    )

    for field in ns_fields:
        ns = value.get(field)

        if ns is not None:
            if not 0 <= int(ns) <= INT64_MAX:
                raise ValueError(
                    f"{field} outside int64 range"
                )

    rate = to_fraction(value["rate_ratio"])

    if rate <= 0:
        raise ValueError("rate_ratio must be positive")

    drift = value.get("drift_uncertainty_ppm")

    if drift is not None:
        if to_fraction(drift) < 0:
            raise ValueError(
                "Drift uncertainty must be non-negative"
            )

    valid_from = int(value["valid_from_ns"])
    valid_to = int(value["valid_to_ns"])

    if valid_from > valid_to:
        raise ValueError("Invalid validity interval")


def map_timepoint(
    point: dict,
    clock_map: dict,
    *,
    source_domain: str,
    target_domain: str,
    expected_target_clock_id: str,
    active_sync_epoch_id: str,
) -> dict:
    """Map a TimePoint using a trusted reference ClockMap."""

    source_ns = validate_timepoint(point)
    validate_clockmap(clock_map)

    # Reject unsupported or inactive mappings.
    if clock_map["status"] != "VALID":
        raise ValueError("ClockMap is not valid")

    if clock_map["sync_epoch_id"] != active_sync_epoch_id:
        raise ValueError("Sync epoch mismatch")

    # Check clock identity and trusted domain metadata.
    if point["clock_id"] != clock_map["source_clock_id"]:
        raise ValueError("Source clock ID mismatch")

    if point["domain"] != source_domain:
        raise ValueError("Source clock domain mismatch")

    if clock_map["target_clock_id"] != expected_target_clock_id:
        raise ValueError("Target clock ID mismatch")

    # Conservative restrictions for the reference implementation.
    unsupported_domains = {"UTC_LOG", "CAMERA_UNKNOWN"}

    if (
        source_domain in unsupported_domains
        or target_domain in unsupported_domains
    ):
        raise ValueError("Unsupported clock domain")

    # Check validity in source-clock coordinates.
    valid_from = int(clock_map["valid_from_ns"])
    valid_to = int(clock_map["valid_to_ns"])

    if not valid_from <= source_ns <= valid_to:
        raise ValueError("ClockMap validity interval exceeded")

    # Compute the integer difference before multiplication.
    source_ref = int(clock_map["source_ref_ns"])
    target_ref = int(clock_map["target_ref_ns"])

    delta = source_ns - source_ref
    rate = to_fraction(clock_map["rate_ratio"])

    # Rational arithmetic avoids large-float precision loss.
    exact_target = Fraction(target_ref) + rate * delta
    target_ns = round(exact_target)

    mapped_point = {
        "ns": str(target_ns),
        "domain": target_domain,
        "clock_id": expected_target_clock_id,
    }

    validate_timepoint(mapped_point)

    # Unknown uncertainty must remain unknown.
    offset = clock_map.get("offset_uncertainty_ns")
    drift = clock_map.get("drift_uncertainty_ppm")

    uncertainty_ns = None

    if offset is not None and drift is not None:
        rounding_error = abs(exact_target - target_ns)

        uncertainty = (
            Fraction(int(offset))
            + abs(delta) * to_fraction(drift) / 1_000_000
            + rounding_error
        )

        upper_bound = math.ceil(uncertainty)

        if upper_bound > INT64_MAX:
            raise ValueError("Uncertainty exceeds int64 range")

        uncertainty_ns = str(upper_bound)

    return {
        "timepoint": mapped_point,
        "uncertainty_ns": uncertainty_ns,
    }
