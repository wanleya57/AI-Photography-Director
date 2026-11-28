
"""S02: Synthetic temporal association integration demo."""

import json

from contracts.association import associate_timepoints


def run_demo():
    image_time = {
        "ns": "2000000000",
        "domain": "DEVICE_MONOTONIC",
        "clock_id": "phone/boot-001",
    }

    pose_time = {
        "ns": "1002000000",
        "domain": "ARCORE_FRAME",
        "clock_id": "arcore/session-001",
    }

    clock_map = {
        "source_clock_id": "arcore/session-001",
        "target_clock_id": "phone/boot-001",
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
        "status": "VALID",
    }

    context = {
        "max_delta_ns": 3000000,
        "measurement_uncertainty_ns": 0,
        "freshness": "FRESH",
        "source_domain": "ARCORE_FRAME",
        "active_sync_epoch_id": "sync-001",
    }

    # Case 1: Valid temporal association.
    normal = associate_timepoints(
        image_time,
        pose_time,
        clock_map=clock_map,
        **context,
    )

    # Case 2: Excessive temporal difference.
    delayed_pose = {
        **pose_time,
        "ns": "1004000000",
    }

    delayed = associate_timepoints(
        image_time,
        delayed_pose,
        clock_map=clock_map,
        **context,
    )

    # Case 3: An outdated synchronization epoch.
    old_context = {
        **context,
        "active_sync_epoch_id": "sync-002",
    }

    old_epoch = associate_timepoints(
        image_time,
        pose_time,
        clock_map=clock_map,
        **old_context,
    )

    # Case 4: Unknown mapping uncertainty.
    unknown_map = {
        **clock_map,
        "offset_uncertainty_ns": None,
    }

    unknown = associate_timepoints(
        image_time,
        pose_time,
        clock_map=unknown_map,
        **context,
    )

    return {
        "normal": normal,
        "delayed": delayed,
        "old_epoch": old_epoch,
        "unknown_uncertainty": unknown,
    }


if __name__ == "__main__":
    print("S02 Temporal Association Demo")
    print("Data source: SYNTHETIC")
    print("=" * 50)

    for name, result in run_demo().items():
        print(f"\nCase: {name}")
        print(json.dumps(result, indent=4))
