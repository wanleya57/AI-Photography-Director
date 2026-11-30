"""S05: Offline sequence audit and independent same-frame SE(3) verification."""

import math
from collections import Counter

import numpy as np

from algorithms.spatial.anchor_reader import AnchorSample
from algorithms.spatial.geometry import is_se3, relative_transform


# Numerical comparison tolerances for Android float pose serialization.
# These are not estimates of AR tracking accuracy or guidance tolerances.
DEFAULT_TRANSLATION_ATOL_M = 1e-4
DEFAULT_ROTATION_ATOL_RAD = 1e-4


def relative_pose_errors(sample: AnchorSample) -> tuple[float, float]:
    """Return translation norm (m) and SO(3) geodesic error (rad)."""
    if not sample.relative_pose_available:
        raise ValueError("Relative pose unavailable")
    with np.errstate(over="raise", invalid="raise"):
        expected = relative_transform(
            sample.T_world_from_anchor, sample.T_world_from_camera
        )
        observed = np.asarray(sample.T_anchor_from_camera, dtype=float)
        if not is_se3(observed):
            raise ValueError("Invalid reported anchor-relative SE(3) transform")
        translation_error = math.hypot(*(expected[:3, 3] - observed[:3, 3]))
        delta = expected[:3, :3].T @ observed[:3, :3]
        skew = (
            delta[2, 1] - delta[1, 2],
            delta[0, 2] - delta[2, 0],
            delta[1, 0] - delta[0, 1],
        )
        # atan2 remains well conditioned near zero and pi.
        rotation_error = math.atan2(
            math.hypot(*skew) / 2,
            (float(np.trace(delta)) - 1) / 2,
        )
    if not math.isfinite(translation_error) or not math.isfinite(rotation_error):
        raise ValueError("Non-finite relative pose error")
    return translation_error, rotation_error


def _error_summary(errors: list[float]) -> dict | None:
    if not errors:
        return None
    return {
        "p50": float(np.percentile(errors, 50)),
        "p90": float(np.percentile(errors, 90)),
        "max": max(errors),
    }


def audit_anchor_samples(
    samples: list[AnchorSample],
    translation_atol_m: float = DEFAULT_TRANSLATION_ATOL_M,
    rotation_atol_rad: float = DEFAULT_ROTATION_ATOL_RAD,
) -> dict:
    """Audit a single anchor recording without comparing different clock domains.

    Segment indices refer to positions in the original input list. Gaps,
    unavailable poses, inconsistent poses and order errors break continuity.
    Missing samples counts forward index gaps as observed, even if a later
    out-of-order record fills one. Ratios refer to logged rows, not elapsed time.
    """
    if not samples:
        raise ValueError("Empty anchor sequence")
    if any(sample.identity != samples[0].identity for sample in samples):
        raise ValueError("Mixed AR session, map epoch or anchor; split the log")
    for value in (translation_atol_m, rotation_atol_rad):
        if not math.isfinite(value) or value < 0:
            raise ValueError("Comparison tolerances must be finite and nonnegative")

    counts = Counter()
    tracking_pairs = Counter()
    events = []
    segments = []
    segment = []
    transitions = []
    translation_errors = []
    rotation_errors = []
    highest_index = highest_frame = highest_received = 0
    seen_indices = set()
    seen_frames = set()
    anchor_stopped = camera_stopped = False
    previous_state = None
    available_count = verified_count = 0

    for position, sample in enumerate(samples):
        integrity_reasons = []
        reasons = []
        index = sample.sample_index
        if index > highest_index + 1:
            counts["missing_samples"] += index - highest_index - 1
            integrity_reasons.append("SAMPLE_GAP")
        elif index <= highest_index:
            key = "DUPLICATE_SAMPLE" if index in seen_indices else "SAMPLE_OUT_OF_ORDER"
            integrity_reasons.append(key)
        if sample.ar_frame_ns <= highest_frame:
            key = "DUPLICATE_FRAME" if sample.ar_frame_ns in seen_frames else "FRAME_OUT_OF_ORDER"
            integrity_reasons.append(key)
        if sample.received_ns <= highest_received:
            integrity_reasons.append("RECEIVED_TIME_ERROR")
        if anchor_stopped:
            integrity_reasons.append("AFTER_ANCHOR_STOPPED")
        if camera_stopped and sample.camera_tracking_state != "STOPPED":
            integrity_reasons.append("CAMERA_RESTARTED_AFTER_STOPPED")

        highest_index = max(highest_index, index)
        highest_frame = max(highest_frame, sample.ar_frame_ns)
        highest_received = max(highest_received, sample.received_ns)
        seen_indices.add(index)
        seen_frames.add(sample.ar_frame_ns)
        anchor_stopped |= sample.anchor_tracking_state == "STOPPED"
        camera_stopped |= sample.camera_tracking_state == "STOPPED"
        for reason in integrity_reasons:
            if reason != "SAMPLE_GAP":
                counts[reason.lower()] += 1
        reasons.extend(integrity_reasons)

        state = f"{sample.camera_tracking_state}/{sample.anchor_tracking_state}"
        tracking_pairs[state] += 1
        if state != previous_state:
            transitions.append({
                "sample_index": index, "from": previous_state, "to": state,
            })
            previous_state = state

        translation_error = rotation_error = None
        pose_ok = False
        if sample.relative_pose_available:
            available_count += 1
            try:
                translation_error, rotation_error = relative_pose_errors(sample)
            except (ValueError, FloatingPointError, OverflowError):
                counts["relative_pose_computation_error"] += 1
                reasons.append("RELATIVE_POSE_COMPUTATION_ERROR")
            else:
                translation_errors.append(translation_error)
                rotation_errors.append(rotation_error)
                pose_ok = (
                    translation_error <= translation_atol_m
                    and rotation_error <= rotation_atol_rad
                )
                if not pose_ok:
                    counts["relative_pose_mismatch"] += 1
                    reasons.append("RELATIVE_POSE_MISMATCH")
        else:
            counts["unavailable_pose"] += 1
            reasons.append("RELATIVE_POSE_UNAVAILABLE")

        # A gap invalidates continuity but not the new row's own paired math.
        eligible = pose_ok and not (set(integrity_reasons) - {"SAMPLE_GAP"})
        if reasons:
            if segment:
                segments.append(segment)
                segment = []
            events.append({
                "sample_index": index,
                "position": position,
                "reasons": reasons,
                "translation_error_m": translation_error,
                "rotation_error_rad": rotation_error,
            })
        if eligible:
            verified_count += 1
            segment.append(position)
    if segment:
        segments.append(segment)

    sequence_integrity_ok = not any(
        counts[key] for key in (
            "missing_samples", "duplicate_sample", "sample_out_of_order",
            "duplicate_frame", "frame_out_of_order", "received_time_error",
            "after_anchor_stopped", "camera_restarted_after_stopped",
        )
    )
    total = len(samples)
    return {
        "ar_session_epoch_id": samples[0].ar_session_epoch_id,
        "map_epoch_id": samples[0].map_epoch_id,
        "anchor_id": samples[0].anchor_id,
        "total_samples": total,
        "available_samples": available_count,
        "unavailable_samples": total - available_count,
        "verified_samples": verified_count,
        "relative_pose_checked_samples": len(translation_errors),
        "availability_ratio": available_count / total,
        "verified_ratio": verified_count / total,
        "tracking_pairs": dict(tracking_pairs),
        "tracking_transitions": transitions,
        "anchor_stopped": anchor_stopped,
        "counts": dict(counts),
        "events": events,
        "segments": segments,
        "translation_atol_m": translation_atol_m,
        "rotation_atol_rad": rotation_atol_rad,
        "translation_error_m": _error_summary(translation_errors),
        "rotation_error_rad": _error_summary(rotation_errors),
        "sequence_integrity_ok": sequence_integrity_ok,
        "offline_pass": (
            sequence_integrity_ok and available_count > 0
            and verified_count == available_count
        ),
    }
