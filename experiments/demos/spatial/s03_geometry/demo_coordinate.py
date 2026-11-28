
"""S03.1: Coordinate conversion with temporal gating."""

import numpy as np

from algorithms.spatial.geometry import (
    ar_to_cv,
    cv_to_ar,
)
from experiments.demos.spatial.s02_time_sync.demo_time_sync import (
    run_demo,
)


def process_observation(point_ar, association):
    """Transform only temporally accepted observations."""

    if not association["valid"]:
        return None

    return ar_to_cv(point_ar)


def main():
    associations = run_demo()

    # Synthetic point in the AR camera frame.
    point_ar = np.array([1.0, 0.5, -3.0])

    print("S03.1 Coordinate Conversion Demo")
    print("Data source: SYNTHETIC")
    print("=" * 50)

    for name, association in associations.items():

        print(f"\nCase: {name}")

        point_cv = process_observation(
            point_ar,
            association,
        )

        if point_cv is None:
            print("REJECTED")
            print(association["reason_code"])
            continue

        print("AR point:", point_ar)
        print("CV point:", point_cv)
        print("Round trip:", cv_to_ar(point_cv))
        print("Distance:", np.linalg.norm(point_cv))
        print("ACCEPTED")


if __name__ == "__main__":
    main()
