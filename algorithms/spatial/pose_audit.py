
"""S04.3.1: Pose sequence integrity audit."""

from collections import Counter

from algorithms.spatial.pose_reader import PoseSample


def audit_pose_samples(
    samples: list[PoseSample],
) -> dict:

    if not samples:
        raise ValueError("Empty pose sequence")

    recording_ids = {
        sample.recording_id
        for sample in samples
    }

    if len(recording_ids) != 1:
        raise ValueError("Mixed recordings")

    counts = Counter()

    events = []
    segments = []
    current_segment = []

    previous = None

    for i, sample in enumerate(samples):

        reasons = []

        # 1. Check whether the current pose is usable.
        if not sample.valid:

            counts["invalid_pose"] += 1
            reasons.append("INVALID_POSE")

        # 2. Check sequence continuity.
        if previous is not None:

            index_delta = (
                sample.sample_index
                - previous.sample_index
            )

            if index_delta > 1:

                counts["missing_samples"] += (
                    index_delta - 1
                )

                reasons.append("SAMPLE_GAP")

            elif index_delta == 0:

                counts["duplicate_sample"] += 1
                reasons.append("DUPLICATE_SAMPLE")

            elif index_delta < 0:

                counts["sample_out_of_order"] += 1
                reasons.append("SAMPLE_OUT_OF_ORDER")

            # 3. Check ARCore frame timestamps.
            if (
                sample.ar_frame_ns > 0
                and previous.ar_frame_ns > 0
            ):

                frame_delta = (
                    sample.ar_frame_ns
                    - previous.ar_frame_ns
                )

                if frame_delta == 0:

                    counts["duplicate_frame"] += 1
                    reasons.append("DUPLICATE_FRAME")

                elif frame_delta < 0:

                    counts["frame_out_of_order"] += 1
                    reasons.append("FRAME_OUT_OF_ORDER")

            # 4. Check local reception time.
            if sample.received_ns <= previous.received_ns:

                counts["received_time_error"] += 1
                reasons.append("RECEIVED_TIME_ERROR")

        # 5. Split the trajectory at discontinuities.
        if reasons:

            events.append({
                "sample_index": sample.sample_index,
                "reasons": reasons,
            })

            if current_segment:

                segments.append(current_segment)
                current_segment = []

        # Skip invalid or duplicate observations.
        excluded_reasons = {
            "DUPLICATE_FRAME",
            "DUPLICATE_SAMPLE",
            "SAMPLE_OUT_OF_ORDER",
            "FRAME_OUT_OF_ORDER",
            "RECEIVED_TIME_ERROR",
        }

        if (
                sample.valid
                and not excluded_reasons.intersection(reasons)
        ):
            current_segment.append(i)

        previous = sample

    if current_segment:
        segments.append(current_segment)

    return {
        "total_samples": len(samples),

        "valid_samples": sum(
            sample.valid
            for sample in samples
        ),

        "counts": dict(counts),
        "events": events,
        "segments": segments,
    }
