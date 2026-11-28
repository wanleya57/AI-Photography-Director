
"""Conservative temporal association reference implementation."""

from contracts.timepoint import (
    INT64_MAX,
    validate_timepoint,
    delta_ns,
)
from contracts.clockmap import map_timepoint


def associate_timepoints(
    reference: dict,
    source: dict,
    *,
    max_delta_ns: int,
    measurement_uncertainty_ns: int | None,
    freshness: str = "UNKNOWN",
    clock_map: dict | None = None,
    source_domain: str | None = None,
    active_sync_epoch_id: str | None = None,
) -> dict:
    """Evaluate whether two observations are temporally compatible."""

    validate_timepoint(reference)
    validate_timepoint(source)

    if (
        type(max_delta_ns) is not int
        or not 0 <= max_delta_ns <= INT64_MAX
    ):
        raise ValueError("Invalid time tolerance")

    if measurement_uncertainty_ns is not None:
        if (
            type(measurement_uncertainty_ns) is not int
            or not 0 <= measurement_uncertainty_ns <= INT64_MAX
        ):
            raise ValueError("Invalid measurement uncertainty")

    if freshness not in {
        "FRESH", "REUSED", "STALE", "UNKNOWN"
    }:
        raise ValueError("Unknown freshness")

    result = {
        "method": "UNAVAILABLE",
        "source_time": dict(source),
        "delta_ns": None,
        "uncertainty_ns": None,
        "freshness": freshness,
        "valid": False,
        "reason_code": None,
    }

    # 1. Reject stale or unknown observations.
    if freshness not in {"FRESH", "REUSED"}:
        result["reason_code"] = "FRESHNESS_UNACCEPTABLE"
        return result

    # 2. Determine whether clocks are directly comparable.
    same_clock = (
        reference["domain"] == source["domain"]
        and reference["clock_id"] == source["clock_id"]
    )

    if same_clock:
        mapped_source = source
        mapping_uncertainty = 0

    else:
        if clock_map is None:
            result["reason_code"] = "CLOCK_UNMAPPED"
            return result

        try:
            mapped = map_timepoint(
                source,
                clock_map,
                source_domain=source_domain,
                target_domain=reference["domain"],
                expected_target_clock_id=reference["clock_id"],
                active_sync_epoch_id=active_sync_epoch_id,
            )
        except ValueError:
            result["reason_code"] = "CLOCK_UNMAPPED"
            return result

        mapped_source = mapped["timepoint"]

        uncertainty = mapped["uncertainty_ns"]

        mapping_uncertainty = (
            int(uncertainty)
            if uncertainty is not None
            else None
        )

    # 3. Calculate the signed timestamp difference.
    try:
        difference = delta_ns(mapped_source, reference)
    except ValueError:
        result["reason_code"] = "CLOCK_UNMAPPED"
        return result

    result["method"] = "APPROXIMATE"
    result["delta_ns"] = str(difference)

    # 4. Unknown uncertainty cannot be treated as zero.
    if (
        mapping_uncertainty is None
        or measurement_uncertainty_ns is None
    ):
        result["reason_code"] = "UNCERTAINTY_UNKNOWN"
        return result

    total_uncertainty = (
        mapping_uncertainty
        + measurement_uncertainty_ns
    )

    if total_uncertainty > INT64_MAX:
        result["reason_code"] = "UNCERTAINTY_OVERFLOW"
        return result

    result["uncertainty_ns"] = str(total_uncertainty)

    # 5. Apply conservative acceptance criteria.
    if abs(difference) + total_uncertainty > max_delta_ns:
        result["reason_code"] = "TIME_TOLERANCE_EXCEEDED"
        return result

    result["valid"] = True

    return result
