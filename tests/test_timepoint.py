
import pytest

from contracts.timepoint import (
    INT64_MAX,
    delta_ns,
    validate_timepoint,
)


def make_timepoint(
    ns="1000000000",
    domain="DEVICE_MONOTONIC",
    clock_id="device-a/boot-001",
):
    return {
        "ns": ns,
        "domain": domain,
        "clock_id": clock_id,
    }


@pytest.mark.parametrize("ns", [
    "0",
    "123456789",
    "9007199254740993",
    str(INT64_MAX),
])
def test_valid_ns(ns):
    point = make_timepoint(ns=ns)

    assert validate_timepoint(point) == int(ns)


@pytest.mark.parametrize("ns", [
    -1,
    123,
    1.5,
    True,
    None,
    "",
    "-1",
    "+1",
    "001",
    "1.5",
    "123\n",
    " 123",
    "１２３",
    str(INT64_MAX + 1),
])
def test_invalid_ns(ns):
    point = make_timepoint(ns=ns)

    with pytest.raises(ValueError):
        validate_timepoint(point)


@pytest.mark.parametrize("field", [
    "ns",
    "domain",
    "clock_id",
])
def test_missing_required_field(field):
    point = make_timepoint()
    del point[field]

    with pytest.raises(ValueError):
        validate_timepoint(point)


def test_unknown_domain():
    point = make_timepoint(domain="UNKNOWN_CLOCK")

    with pytest.raises(ValueError):
        validate_timepoint(point)


def test_empty_clock_id():
    point = make_timepoint(clock_id="")

    with pytest.raises(ValueError):
        validate_timepoint(point)


def test_extension_field():
    point = make_timepoint()
    point["future_extension"] = "example"

    assert validate_timepoint(point) == 1000000000


def test_same_clock_delta():
    start = make_timepoint(ns="1000000000")
    end = make_timepoint(ns="1005000000")

    assert delta_ns(end, start) == 5000000


def test_negative_delta():
    start = make_timepoint(ns="200")
    end = make_timepoint(ns="100")

    assert delta_ns(end, start) == -100


def test_zero_delta():
    point = make_timepoint()

    assert delta_ns(point, point) == 0


def test_large_timestamp_precision():
    start = make_timepoint(ns="9007199254740992")
    end = make_timepoint(ns="9007199254740993")

    assert delta_ns(end, start) == 1


def test_different_clock_ids():
    start = make_timepoint(clock_id="device-a/boot-001")
    end = make_timepoint(clock_id="device-a/boot-002")

    with pytest.raises(ValueError):
        delta_ns(end, start)


def test_different_clock_domains():
    start = make_timepoint(domain="DEVICE_MONOTONIC")
    end = make_timepoint(domain="ARCORE_FRAME")

    with pytest.raises(ValueError):
        delta_ns(end, start)


def test_utc_log_rejected():
    start = make_timepoint(domain="UTC_LOG")
    end = make_timepoint(domain="UTC_LOG")

    with pytest.raises(ValueError):
        delta_ns(end, start)
