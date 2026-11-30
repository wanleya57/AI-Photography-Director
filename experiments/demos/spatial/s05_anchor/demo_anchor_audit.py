"""Read an AnchorLogger recording and print its offline audit as JSON."""

import argparse
import json
import sys

from algorithms.spatial.anchor_audit import (
    DEFAULT_ROTATION_ATOL_RAD,
    DEFAULT_TRANSLATION_ATOL_M,
    audit_anchor_samples,
)
from algorithms.spatial.anchor_reader import read_anchor_log


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", help="JSONL or filtered SpatialAnchor logcat")
    parser.add_argument("--translation-atol-m", type=float, default=DEFAULT_TRANSLATION_ATOL_M)
    parser.add_argument("--rotation-atol-rad", type=float, default=DEFAULT_ROTATION_ATOL_RAD)
    args = parser.parse_args()
    try:
        report = audit_anchor_samples(
            read_anchor_log(args.path),
            translation_atol_m=args.translation_atol_m,
            rotation_atol_rad=args.rotation_atol_rad,
        )
    except (OSError, ValueError) as exc:
        print(f"S05 input error: {exc}", file=sys.stderr)
        return 2
    print(json.dumps(report, indent=2, allow_nan=False))
    return 0 if report["offline_pass"] else 1


if __name__ == "__main__":
    sys.exit(main())
