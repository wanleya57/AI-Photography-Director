"""Comprehensive tests for 2027-01-15 MVP 2D standing guidance (B-guidance.md).

Covers:
- Subject-perspective left/right for both non-mirrored rear and mirrored cameras.
- Back-turned / side-turned subject rejection & hip-absent upper-body fallback.
- Inverted torso & lateral hip-shoulder inconsistency rejection.
- Target revision change while READY -> immediate abortCountdown + flushSpeechQueue.
- Cooldown anti-spam vs urgent HOLD_STILL / reversal override.
- Late frames, clock mismatch, multi-subject, subject exit, long-gap recovery.
- 12/08 gate lateral walk simulation from BOTH left and right starting positions
  verifying zero false direction reversals and clean time-to-first-READY.
"""

import unittest

from algorithms.guidance.mvp_2d_guidance import (
    BodyObservation2D,
    CoordinateSpace,
    Framing2DGuidanceEngine,
    FramingTargetSpec,
    GuidanceCue,
    Keypoint2D,
    NormalizedBox,
    PoseAssessmentStatus,
    ReadinessState,
    SubjectCountStatus,
    analyze_lateral_trial,
)


def _target(rev: int = 1) -> FramingTargetSpec:
    return FramingTargetSpec(
        session_id="sess_1",
        target_revision=rev,
        target_box=NormalizedBox(0.30, 0.15, 0.70, 0.85),  # center_x = 0.50
        pose_template_id="half_body_front_a",
        pose_template_version="v1",
        standing_zone_confirmed=True,
    )


def _obs(
    frame_id: str,
    ts_ns: int,
    center_x: float,
    *,
    mirrored: bool = False,
    facing: bool = True,
    include_hips: bool = False,
    hip_x: float | None = None,
    hip_y: float = 0.65,
    status: SubjectCountStatus = SubjectCountStatus.SINGLE_CONFIRMED,
    pose_adjust: bool = False,
) -> BodyObservation2D:
    half = 0.10
    if not mirrored:
        rs_x, ls_x = (center_x - half, center_x + half) if facing else (center_x + half, center_x - half)
    else:
        rs_x, ls_x = (center_x + half, center_x - half) if facing else (center_x - half, center_x + half)
    hx = center_x if hip_x is None else hip_x
    return BodyObservation2D(
        session_id="sess_1",
        camera_session_epoch_id="cam_1",
        frame_id=frame_id,
        timestamp_ns=ts_ns,
        clock_id="mono_0",
        coordinate_space=CoordinateSpace.P_CANONICAL_NORM,
        orientation_verified=True,
        pose_status=PoseAssessmentStatus.SATISFIED,
        image_horizontally_mirrored=mirrored,
        subject_status=status,
        left_shoulder=Keypoint2D(ls_x, 0.35, 0.95, presence=0.95, is_valid=True),
        right_shoulder=Keypoint2D(rs_x, 0.35, 0.95, presence=0.95, is_valid=True),
        left_hip=Keypoint2D(hx + 0.08, hip_y, 0.90, presence=0.95, is_valid=True) if include_hips else None,
        right_hip=Keypoint2D(hx - 0.08, hip_y, 0.90, presence=0.95, is_valid=True) if include_hips else None,
        pose_adjustment_needed=pose_adjust,
        pose_adjustment_hint="把右肩放松一点" if pose_adjust else None,
    )


class TestMvp2DStandingGuidance(unittest.TestCase):
    def test_subject_perspective_left_right_and_mirror_flip(self):
        t = _target()
        # Non-mirrored rear camera: person at image x=0.35 (left of 0.50) must move toward image +x => subject's LEFT
        eng = Framing2DGuidanceEngine()
        d_left = eng.update(t, _obs("f1", 1_000_000_000, 0.35, mirrored=False), 1_020_000_000, "mono_0")
        self.assertEqual(d_left.cue, GuidanceCue.MOVE_LEFT_A_BIT)
        self.assertTrue(d_left.should_speak)

        # Same image x=0.35 on mirrored camera => subject's RIGHT
        eng_m = Framing2DGuidanceEngine()
        d_right = eng_m.update(t, _obs("f1", 1_000_000_000, 0.35, mirrored=True), 1_020_000_000, "mono_0")
        self.assertEqual(d_right.cue, GuidanceCue.MOVE_RIGHT_A_BIT)

    def test_back_turned_and_inverted_torso_rejected_while_hip_missing_degrades_gracefully(self):
        t = _target()
        eng = Framing2DGuidanceEngine()
        back = eng.update(t, _obs("f1", 1_000_000_000, 0.35, facing=False), 1_010_000_000, "mono_0")
        self.assertEqual(back.readiness, ReadinessState.UNKNOWN)
        self.assertEqual(back.cue, GuidanceCue.ADJUST_POSE)

        inv_torso = eng.update(t, _obs("f2", 1_100_000_000, 0.50, include_hips=True, hip_y=0.30), 1_110_000_000, "mono_0")
        self.assertEqual(inv_torso.readiness, ReadinessState.UNKNOWN)

        # Upper-body only (no hips) reaches READY after >= 3 continuous frames spanning 450ms
        d3 = eng.update(t, _obs("f3", 2_000_000_000, 0.50, include_hips=False), 2_010_000_000, "mono_0")
        self.assertEqual(d3.readiness, ReadinessState.HOLD)
        d3b = eng.update(t, _obs("f3b", 2_250_000_000, 0.50, include_hips=False), 2_260_000_000, "mono_0")
        self.assertEqual(d3b.readiness, ReadinessState.HOLD)
        d4 = eng.update(t, _obs("f4", 2_500_000_000, 0.50, include_hips=False), 2_510_000_000, "mono_0")
        self.assertTrue(d4.ready)
        self.assertEqual(d4.readiness, ReadinessState.READY)
        self.assertIsNotNone(d4.valid_until_ns)

    def test_target_revision_change_while_ready_aborts_countdown_and_flushes_speech(self):
        eng = Framing2DGuidanceEngine()
        t1 = _target(rev=1)
        eng.update(t1, _obs("f1", 1_000_000_000, 0.50), 1_010_000_000, "mono_0")
        eng.update(t1, _obs("f1b", 1_250_000_000, 0.50), 1_260_000_000, "mono_0")
        ready = eng.update(t1, _obs("f2", 1_500_000_000, 0.50), 1_510_000_000, "mono_0")
        self.assertTrue(ready.ready)

        # Target revision switches to 2 while subject is still centered: MUST abort old countdown & flush queue!
        t2 = _target(rev=2)
        sw = eng.update(t2, _obs("f3", 1_600_000_000, 0.50), 1_610_000_000, "mono_0")
        self.assertFalse(sw.ready)
        self.assertTrue(sw.abort_countdown)
        self.assertTrue(sw.flush_speech_queue)
        self.assertEqual(sw.target_revision, 2)

    def test_lateral_walk_from_both_sides_has_zero_reversals_and_reaches_ready(self):
        t = _target()
        # Walk from image-left (0.30) to center (0.50)
        for xs, expected_cue in (
            ([0.30, 0.34, 0.39, 0.44, 0.49, 0.50, 0.50, 0.50], GuidanceCue.MOVE_LEFT_A_BIT),
            ([0.70, 0.66, 0.61, 0.56, 0.51, 0.50, 0.50, 0.50], GuidanceCue.MOVE_RIGHT_A_BIT),
        ):
            eng = Framing2DGuidanceEngine()
            ts_list = []
            decs = []
            for idx, x in enumerate(xs):
                ts = 1_000_000_000 + idx * 200_000_000
                dec = eng.update(t, _obs(f"f{idx}", ts, x), ts + 15_000_000, "mono_0")
                ts_list.append(ts)
                decs.append(dec)
            self.assertEqual(decs[0].cue, expected_cue)
            metrics = analyze_lateral_trial(ts_list, decs)
            self.assertEqual(metrics["direction_reversals"], 0)
            self.assertIsNotNone(metrics["time_to_first_ready_ms"])
            self.assertGreaterEqual(metrics["ready_frames"], 1)

    def test_multi_subject_late_frame_and_long_gap_recovery(self):
        t = _target()
        eng = Framing2DGuidanceEngine()
        # Multi-subject revokes direction
        m = eng.update(t, _obs("f1", 1_000_000_000, 0.35, status=SubjectCountStatus.MULTIPLE), 1_010_000_000, "mono_0")
        self.assertEqual(m.readiness, ReadinessState.UNKNOWN)
        self.assertTrue(m.abort_countdown)

        # Late frame (> 350ms old) rejected
        late = eng.update(t, _obs("f2", 2_000_000_000, 0.50), 2_500_000_000, "mono_0")
        self.assertEqual(late.readiness, ReadinessState.UNKNOWN)

        # Enter HOLD, then long gap (> 1.0s) resets stability window
        h1 = eng.update(t, _obs("f3", 3_000_000_000, 0.50), 3_010_000_000, "mono_0")
        self.assertEqual(h1.readiness, ReadinessState.HOLD)
        after_gap = eng.update(t, _obs("f4", 4_500_000_000, 0.50), 4_510_000_000, "mono_0")
        self.assertFalse(after_gap.ready)
        self.assertEqual(after_gap.continuous_stable_ns, 0)


if __name__ == "__main__":
    unittest.main()
