
"""S04.3.1: Real pose sequence audit demo."""

import argparse

from algorithms.spatial.pose_reader import read_pose_log

from algorithms.spatial.pose_audit import audit_pose_samples


def main():

    parser = argparse.ArgumentParser()

    parser.add_argument("path")

    args = parser.parse_args()

    samples = read_pose_log(args.path)

    result = audit_pose_samples(samples)

    print("S04.3.1 Pose Sequence Audit")

    print("Total samples:", result["total_samples"])
    print("Valid samples:", result["valid_samples"])

    print("\nIntegrity checks:")

    keys = [
        "invalid_pose",
        "missing_samples",
        "duplicate_sample",
        "sample_out_of_order",
        "duplicate_frame",
        "frame_out_of_order",
        "received_time_error",
    ]

    for key in keys:

        print(
            key + ":",
            result["counts"].get(key, 0),
        )

    print(
        "\nContinuous segments:",
        len(result["segments"]),
    )

    for i, segment in enumerate(
        result["segments"], 1
    ):

        first = samples[segment[0]]
        last = samples[segment[-1]]

        print(
            f"Segment {i}: "
            f"{len(segment)} samples, "
            f"index {first.sample_index}"
            f" - {last.sample_index}"
        )

    print("\nDetected events:")

    if not result["events"]:

        print("None")

    else:

        for event in result["events"]:

            print(event)


if __name__ == "__main__":
    main()
