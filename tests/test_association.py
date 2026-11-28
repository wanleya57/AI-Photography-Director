
import pytest

from contracts.association import associate_timepoints
from experiments.demos.spatial.s02_time_sync.demo_time_sync import (
    run_demo,
)


def test_normal_association():
    result = run_demo()["normal"]

    assert result["valid"] is True
    assert result["delta_ns"] == "2000000"
    assert result["uncertainty_ns"] == "1040"


def test_delayed_observation():
    result = run_demo()["delayed"]

    assert result["valid"] is False
    assert result["delta_ns"] == "4000000"
    assert result["reason_code"] == "TIME_TOLERANCE_EXCEEDED"


def test_old_sync_epoch():
    result = run_demo()["old_epoch"]

    assert result["valid"] is False
    assert result["delta_ns"] is None
    assert result["reason_code"] == "CLOCK_UNMAPPED"


def test_unknown_uncertainty():
    result = run_demo()["unknown_uncertainty"]

    assert result["valid"] is False
    assert result["uncertainty_ns"] is None
    assert result["reason_code"] == "UNCERTAINTY_UNKNOWN"


def make_point(ns="1000"):
    return {
        "ns": ns,
        "domain": "DEVICE_MONOTONIC",
        "clock_id": "phone/boot-001",
    }


def test_same_clock():
    result = associate_timepoints(
        make_point("1000"),
        make_point("1100"),
        max_delta_ns=150,
        measurement_uncertainty_ns=50,
        freshness="FRESH",
    )

    assert result["valid"] is True
    assert result["delta_ns"] == "100"
    assert result["uncertainty_ns"] == "50"


@pytest.mark.parametrize("freshness", [
    "STALE",
    "UNKNOWN",
])
def test_unacceptable_freshness(freshness):
    result = associate_timepoints(
        make_point(),
        make_point(),
        max_delta_ns=100,
        measurement_uncertainty_ns=0,
        freshness=freshness,
    )

    assert result["valid"] is False


def test_unmapped_clock():
    source = {
        **make_point(),
        "clock_id": "phone/boot-002",
    }

    result = associate_timepoints(
        make_point(),
        source,
        max_delta_ns=100,
        measurement_uncertainty_ns=0,
        freshness="FRESH",
    )

    assert result["valid"] is False
    assert result["reason_code"] == "CLOCK_UNMAPPED"


def test_invalid_tolerance():
    with pytest.raises(ValueError):
        associate_timepoints(
            make_point(),
            make_point(),
            max_delta_ns=-1,
            measurement_uncertainty_ns=0,
            freshness="FRESH",
        )
