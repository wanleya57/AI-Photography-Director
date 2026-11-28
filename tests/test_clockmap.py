
import pytest

from contracts.clockmap import (
    map_timepoint,
    validate_clockmap,
)
from contracts.timepoint import INT64_MAX


def make_clockmap(**kwargs):
    result = {
        "source_clock_id": "device-a/boot-001",
        "target_clock_id": "server/boot-001",
        "sync_epoch_id": "sync-001",
        "source_ref_ns": "1000000000",
        "target_ref_ns": "2000000000",
        "rate_ratio": 1.0,
        "offset_uncertainty_ns": "1000",
        "drift_uncertainty_ppm": 20.0,
        "valid_from_ns": "0",
        "valid_to_ns": "2000000000",
        "method": "SYNTHETIC",
        "sample_count": 10,
        "rtt_ns": "200000",
        "status": "VALID",
    }

    result.update(kwargs)

    return result


def make_point(ns="1000000000", **kwargs):
    result = {
        "ns": ns,
        "domain": "DEVICE_MONOTONIC",
        "clock_id": "device-a/boot-001",
    }

    result.update(kwargs)

    return result


def run_mapping(point, clock_map, **kwargs):
    context = {
        "source_domain": "DEVICE_MONOTONIC",
        "target_domain": "SERVER_MONOTONIC",
        "expected_target_clock_id": "server/boot-001",
        "active_sync_epoch_id": "sync-001",
    }

    context.update(kwargs)

    return map_timepoint(point, clock_map, **context)


def test_valid_clockmap():
    validate_clockmap(make_clockmap())


def test_reference_point_mapping():
    result = run_mapping(
        make_point(),
        make_clockmap(),
    )

    assert result["timepoint"]["ns"] == "2000000000"
    assert result["uncertainty_ns"] == "1000"


def test_identity_rate():
    result = run_mapping(
        make_point("1500000000"),
        make_clockmap(),
    )

    assert result["timepoint"]["ns"] == "2500000000"


def test_clock_drift():
    result = run_mapping(
        make_point("2000000000"),
        make_clockmap(rate_ratio=1.00005),
    )

    assert result["timepoint"]["ns"] == "3000050000"


def test_negative_source_delta():
    result = run_mapping(
        make_point("500000000"),
        make_clockmap(),
    )

    assert result["timepoint"]["ns"] == "1500000000"


def test_uncertainty_propagation():
    result = run_mapping(
        make_point("2000000000"),
        make_clockmap(),
    )

    assert result["uncertainty_ns"] == "21000"


@pytest.mark.parametrize("field", [
    "offset_uncertainty_ns",
    "drift_uncertainty_ppm",
])
def test_unknown_uncertainty(field):
    clock_map = make_clockmap(**{field: None})

    result = run_mapping(make_point(), clock_map)

    assert result["uncertainty_ns"] is None


def test_large_timestamp_precision():
    clock_map = make_clockmap(
        target_ref_ns="9007199254740992",
    )

    result = run_mapping(
        make_point("1000000001"),
        clock_map,
    )

    assert result["timepoint"]["ns"] == "9007199254740993"


def test_fractional_nanosecond_rounding():
    clock_map = make_clockmap(
        rate_ratio=1.5,
        offset_uncertainty_ns="0",
        drift_uncertainty_ppm=0,
    )

    result = run_mapping(
        make_point("1000000001"),
        clock_map,
    )

    assert result["timepoint"]["ns"] == "2000000002"
    assert result["uncertainty_ns"] == "1"


@pytest.mark.parametrize("rate", [
    0,
    -1,
    True,
    float("nan"),
    float("inf"),
])
def test_invalid_rate(rate):
    with pytest.raises(ValueError):
        validate_clockmap(make_clockmap(rate_ratio=rate))


@pytest.mark.parametrize("drift", [
    -1,
    float("nan"),
    float("inf"),
])
def test_invalid_drift(drift):
    with pytest.raises(ValueError):
        validate_clockmap(
            make_clockmap(drift_uncertainty_ppm=drift)
        )


def test_invalid_interval():
    clock_map = make_clockmap(
        valid_from_ns="200",
        valid_to_ns="100",
    )

    with pytest.raises(ValueError):
        validate_clockmap(clock_map)


@pytest.mark.parametrize("ns", [
    "999999999",
    "2000000001",
])
def test_outside_validity_interval(ns):
    clock_map = make_clockmap(
        valid_from_ns="1000000000",
    )

    with pytest.raises(ValueError):
        run_mapping(make_point(ns), clock_map)


@pytest.mark.parametrize("ns", [
    "0",
    "2000000000",
])
def test_validity_boundaries(ns):
    result = run_mapping(
        make_point(ns),
        make_clockmap(),
    )

    assert result["timepoint"]["ns"] == str(
        int(ns) + 1000000000
    )


def test_source_clock_mismatch():
    point = make_point(clock_id="device-b/boot-001")

    with pytest.raises(ValueError):
        run_mapping(point, make_clockmap())


def test_source_domain_mismatch():
    point = make_point(domain="ARCORE_FRAME")

    with pytest.raises(ValueError):
        run_mapping(point, make_clockmap())


def test_target_clock_mismatch():
    with pytest.raises(ValueError):
        run_mapping(
            make_point(),
            make_clockmap(),
            expected_target_clock_id="server/boot-002",
        )


def test_sync_epoch_mismatch():
    with pytest.raises(ValueError):
        run_mapping(
            make_point(),
            make_clockmap(),
            active_sync_epoch_id="sync-002",
        )


@pytest.mark.parametrize("status", [
    "EXPIRED",
    "INVALID",
    "UNKNOWN",
])
def test_invalid_status(status):
    with pytest.raises(ValueError):
        run_mapping(
            make_point(),
            make_clockmap(status=status),
        )


@pytest.mark.parametrize("domain", [
    "UTC_LOG",
    "CAMERA_UNKNOWN",
])
def test_unsupported_domain(domain):
    with pytest.raises(ValueError):
        run_mapping(
            make_point(domain=domain),
            make_clockmap(),
            source_domain=domain,
        )


def test_int64_overflow():
    clock_map = make_clockmap(
        target_ref_ns=str(INT64_MAX),
    )

    with pytest.raises(ValueError):
        run_mapping(
            make_point("1000000001"),
            clock_map,
        )


def test_negative_mapped_timestamp():
    clock_map = make_clockmap(target_ref_ns="0")

    with pytest.raises(ValueError):
        run_mapping(
            make_point("999999999"),
            clock_map,
        )


def test_reference_ns_overflow():
    with pytest.raises(ValueError):
        validate_clockmap(
            make_clockmap(
                source_ref_ns=str(INT64_MAX + 1)
            )
        )
