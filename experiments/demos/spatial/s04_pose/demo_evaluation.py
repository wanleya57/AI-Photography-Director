
"""S04.4: Real experiment evaluation demo."""

import argparse
import json

import numpy as np

from algorithms.spatial.pose_reader import read_pose_log
from algorithms.spatial.trajectory import build_trajectory
from algorithms.spatial.evaluation import evaluate_experiment


def main():

    parser = argparse.ArgumentParser()

    parser.add_argument("pose_path")
    parser.add_argument("metadata_path")

    args = parser.parse_args()

    samples = read_pose_log(args.pose_path)

    segments = build_trajectory(samples)

    if len(segments) != 1:
        raise RuntimeError(
            "This experiment requires one "
            "continuous trajectory"
        )

    with open(
        args.metadata_path,
        encoding="utf-8-sig",
    ) as file:

        metadata = json.load(file)

    result = evaluate_experiment(
        segments[0],
        metadata["analysis_windows_s"],
        metadata["reference"],
    )

    print("S04.4 Spatial Evaluation")
    print("Experiment:", metadata["experiment_id"])
    print("Samples:", len(samples))

    print("\nTranslation evaluation")

    for name in ("AB", "BC"):

        item = result[name]

        print(f"\n{name}:")

        print(
            f"Reference: "
            f"{item['reference_m'] * 100:.3f} cm"
        )

        print(
            f"Estimated: "
            f"{item['distance_m'] * 100:.3f} cm"
        )

        print(
            f"Absolute deviation: "
            f"{item['absolute_error_m'] * 1000:.3f} mm"
        )

        print(
            f"Relative deviation: "
            f"{item['relative_error_percent']:.3f}%"
        )

    print("\nDirection evaluation")

    print(
        f"AB-BC angle: "
        f"{result['direction_angle_deg']:.3f} deg"
    )

    print("\nRotation evaluation")

    print(
        f"Estimated rotation: "
        f"{result['rotation_deg']:.3f} deg"
    )

    print(
        f"Rotation deviation: "
        f"{result['rotation_error_deg']:.3f} deg"
    )

    print("\nStatic stability")

    for name, item in result["static"].items():

        print(
            f"{name}: "
            f"N={item['sample_count']}, "
            f"RMS={item['position_rms_mm']:.3f} mm"
        )

    drift = result["initial_drift"]

    print("\nInitial static drift")

    print(
        f"Elapsed: {drift['elapsed_s']:.3f} s"
    )

    print(
        "XYZ displacement (mm):",
        np.round(drift["displacement_mm"], 3),
    )

    print(
        f"Total drift: "
        f"{drift['total_drift_mm']:.3f} mm"
    )

    print(
        f"Horizontal drift: "
        f"{drift['horizontal_drift_mm']:.3f} mm"
    )

    print("\nEvaluation completed.")

    print(
        "Reference type:",
        metadata["reference"]["type"],
    )


if __name__ == "__main__":
    main()
