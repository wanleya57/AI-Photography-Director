"""TDD reproduction & regression tests for every B-side P0/P1 counterexample in the GPT Red-Team Audit."""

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
)
from experiments.pilot_2d_report import BlindPairRecord, summarize_pilot_pairs


def _target(rev: int = 1, box: NormalizedBox | None = None, round_id: str = "round_1") -> FramingTargetSpec:
    return FramingTargetSpec(
        session_id="sess_1",
        target_revision=rev,
        target_box=box or NormalizedBox(0.30, 0.15, 0.70, 0.85),
        pose_template_id="half_body_front_a",
        pose_template_version="v1",
        standing_zone_confirmed=True,
        round_id=round_id,
    )


def _obs(
    frame_id: str,
    ts_ns: int,
    cx: float,
    cy: float = 0.35,
    *,
    vis: float = 0.95,
    presence: float = 1.0,
    kp_valid: bool = True,
    status: SubjectCountStatus = SubjectCountStatus.SINGLE_CONFIRMED,
    round_id: str = "round_1",
) -> BodyObservation2D:
    return BodyObservation2D(
        session_id="sess_1",
        camera_session_epoch_id="cam_1",
        frame_id=frame_id,
        timestamp_ns=ts_ns,
        clock_id="mono_0",
        coordinate_space=CoordinateSpace.P_CANONICAL_NORM,
        orientation_verified=True,
        pose_status=PoseAssessmentStatus.SATISFIED,
        image_horizontally_mirrored=False,
        subject_status=status,
        left_shoulder=Keypoint2D(cx + 0.10, cy, vis, presence=presence, is_valid=kp_valid),
        right_shoulder=Keypoint2D(cx - 0.10, cy, vis, presence=presence, is_valid=kp_valid),
        round_id=round_id,
    )


class TestGptRedTeamCounterexamples(unittest.TestCase):
    def test_continuous_ready_does_not_abort_countdown(self):
        eng = Framing2DGuidanceEngine()
        decisions = []
        for i in range(24):
            ts = i * 167_000_000
            decisions.append(eng.update(_target(), _obs(str(i), ts, 0.5), ts + 120_000_000, "mono_0"))
        self.assertTrue(all(d.ready and not d.abort_countdown for d in decisions[3:]))

    def test_unassessed_pose_and_persistent_small_offset(self):
        from dataclasses import replace
        target = _target()
        eng = Framing2DGuidanceEngine()
        for i in range(10):
            ts = i * 100_000_000
            obs = replace(_obs(str(i), ts, 0.5), pose_status=PoseAssessmentStatus.NOT_EVALUATED)
            decision = eng.update(target, obs, ts, "mono_0")
            self.assertFalse(decision.ready)
        self.assertEqual(decision.reason, "pose_not_evaluated")
        eng = Framing2DGuidanceEngine()
        decisions = []
        for i in range(10):
            ts = i * 100_000_000
            decisions.append(eng.update(target, _obs(str(i), ts, 0.44), ts, "mono_0"))
        self.assertTrue(any(d.cue == GuidanceCue.MOVE_LEFT_A_BIT and d.should_speak for d in decisions))

    def test_reversals_revoke_old_audio_without_spamming_opposite_cues(self):
        engine = Framing2DGuidanceEngine()
        decisions = []
        for i in range(21):
            ts = i * 100_000_000
            decisions.append(engine.update(_target(), _obs(str(i), ts, 0.3 if i % 2 == 0 else 0.7), ts, "mono_0"))
        self.assertTrue(decisions[1].flush_speech_queue)
        self.assertEqual(sum(d.should_speak for d in decisions), 1)

    def test_ce2a_shoulder_y_outside_target_box_cannot_be_ready(self):
        # GPT CE②-1: target y=[0.15, 0.85], shoulder y=0.98 -> MUST NOT be READY
        eng = Framing2DGuidanceEngine()
        t = _target()
        decs = [
            eng.update(t, _obs(f"f{i}", (i + 1) * 100_000_000, 0.50, cy=0.98), (i + 1) * 100_000_000 + 10_000_000, "mono_0")
            for i in range(6)
        ]
        self.assertFalse(any(d.ready for d in decs), "Shoulder Y=0.98 outside [0.15,0.85] must never be READY")

    def test_ce2b_narrow_target_box_outside_x_cannot_be_ready(self):
        # GPT CE②-2: target x=[0.49, 0.51], shoulder x=0.53 -> MUST NOT be READY
        eng = Framing2DGuidanceEngine()
        t = _target(box=NormalizedBox(0.49, 0.15, 0.51, 0.85))
        decs = [
            eng.update(t, _obs(f"f{i}", (i + 1) * 100_000_000, 0.53), (i + 1) * 100_000_000 + 10_000_000, "mono_0")
            for i in range(6)
        ]
        self.assertFalse(any(d.ready for d in decs), "Shoulder X=0.53 outside narrow box [0.49,0.51] must never be READY")

    def test_ce2c_sudden_jump_after_ready_revokes_ready_immediately(self):
        # GPT CE②-3: stable at x=0.50 -> sudden jump to x=0.40 -> that frame MUST NOT be READY
        eng = Framing2DGuidanceEngine()
        t = _target()
        for i in range(6):
            ts = (i + 1) * 100_000_000
            eng.update(t, _obs(f"f{i}", ts, 0.50), ts + 10_000_000, "mono_0")
        jump = eng.update(t, _obs("f_jump", 700_000_000, 0.40), 710_000_000, "mono_0")
        self.assertFalse(jump.ready, "Sudden jump from 0.50 to 0.40 must revoke READY immediately")
        self.assertTrue(jump.abort_countdown)

    def test_ce2d_oscillating_inside_box_cannot_be_ready(self):
        # GPT CE②-4: alternating 0.465 and 0.535 every 100ms for 6 frames -> MUST NOT be READY
        eng = Framing2DGuidanceEngine()
        t = _target()
        xs = [0.465, 0.535, 0.465, 0.535, 0.465, 0.535]
        decs = [
            eng.update(t, _obs(f"f{i}", (i + 1) * 100_000_000, x), (i + 1) * 100_000_000 + 10_000_000, "mono_0")
            for i, x in enumerate(xs)
        ]
        self.assertFalse(any(d.ready for d in decs), "Oscillating 0.465/0.535 must not be considered settled READY")

    def test_ce3_600ms_gap_rejected_while_3fps_and_6fps_stationary_reach_ready(self):
        # GPT CE③-1: only t=100ms and t=700ms (600ms unobserved gap) -> MUST NOT be READY
        eng_gap = Framing2DGuidanceEngine()
        t = _target()
        d1 = eng_gap.update(t, _obs("f1", 100_000_000, 0.50), 110_000_000, "mono_0")
        d2 = eng_gap.update(t, _obs("f2", 700_000_000, 0.50), 710_000_000, "mono_0")
        self.assertFalse(d1.ready)
        self.assertFalse(d2.ready, "Two frames separated by 600ms gap must not satisfy stability window")

        # GPT CE③-2: 3 FPS (every 333ms) + 120ms inference latency -> stationary user MUST reach READY at 666ms!
        eng_3fps = Framing2DGuidanceEngine()
        ready_3fps = []
        for i in range(12):
            ts = i * 333_000_000
            dec = eng_3fps.update(t, _obs(f"s3_{i}", ts, 0.50), ts + 120_000_000, "mono_0")
            if dec.ready:
                ready_3fps.append(ts // 1_000_000)
        self.assertTrue(len(ready_3fps) > 0, "3 FPS + 120ms stationary user must not be locked out of READY")
        self.assertEqual(ready_3fps[0], 666)

        # GPT CE③-3: 6 FPS (every 167ms) + 120ms inference latency -> first READY at 501ms
        eng_6fps = Framing2DGuidanceEngine()
        ready_6fps = []
        for i in range(23):
            ts = i * 167_000_000
            dec = eng_6fps.update(t, _obs(f"s6_{i}", ts, 0.50), ts + 120_000_000, "mono_0")
            if dec.ready:
                self.assertFalse(dec.should_speak)
                ready_6fps.append(ts // 1_000_000)
        self.assertEqual(ready_6fps[0], 501)

    def test_ce4_cancel_blocks_stale_callback_and_ten_nones_do_not_spam_flush(self):
        # GPT CE④-1: consecutive NONE frames after valid cue must flush AT MOST ONCE (not 10 times!)
        eng = Framing2DGuidanceEngine()
        t = _target()
        d0 = eng.update(t, _obs("f0", 100_000_000, 0.35), 110_000_000, "mono_0")
        self.assertIsNotNone(d0.valid_until_ns, "Directional cue must carry valid_until_ns expiry")
        flushes = 0
        for i in range(10):
            ts = (i + 2) * 100_000_000
            d = eng.update(t, _obs(f"n{i}", ts, 0.35, status=SubjectCountStatus.NONE), ts + 10_000_000, "mono_0")
            if d.flush_speech_queue:
                flushes += 1
        self.assertLessEqual(flushes, 1, f"10 consecutive NONEs caused {flushes} flushes (truncating speech)")

        # GPT CE④-2: after reset("user_cancelled"), queued callback for same round MUST NOT speak
        eng2 = Framing2DGuidanceEngine()
        eng2.update(t, _obs("f1", 100_000_000, 0.35), 110_000_000, "mono_0")
        eng2.reset("user_cancelled")
        late_after_cancel = eng2.update(t, _obs("f2", 150_000_000, 0.35), 160_000_000, "mono_0")
        self.assertFalse(late_after_cancel.should_speak, "Queued callback after USER_CANCELLED must not speak")
        self.assertEqual(late_after_cancel.reason, "round_cancelled")

    def test_confidence_flicker_049_051_does_not_spam_speech_or_flushes(self):
        # GPT cueCooldown audit: 21 frames flickering vis=0.49/0.51 every 100ms
        eng = Framing2DGuidanceEngine()
        t = _target()
        speaks = 0
        flushes = 0
        for i in range(21):
            ts = (i + 1) * 100_000_000
            vis = 0.51 if i % 2 == 0 else 0.49
            dec = eng.update(t, _obs(f"fl_{i}", ts, 0.50, vis=vis), ts + 10_000_000, "mono_0")
            if dec.should_speak:
                speaks += 1
            if dec.flush_speech_queue:
                flushes += 1
            self.assertFalse(dec.ready)
        # Over 2.0s with 1.2s cooldown, non-urgent speech must be strictly bounded (<= 2 speaks, not 21!)
        self.assertLessEqual(speaks, 2, f"Confidence flicker caused {speaks} speech requests in 2s")
        self.assertLessEqual(flushes, 10)

    def test_parity_rev1_move_to_rev2_multiple_flushes_and_exact_age_boundary_rejected(self):
        eng = Framing2DGuidanceEngine()
        t1 = _target(rev=1)
        t2 = _target(rev=2)
        eng.update(t1, _obs("f1", 100_000_000, 0.35), 110_000_000, "mono_0")
        d2 = eng.update(t2, _obs("f2", 200_000_000, 0.35, status=SubjectCountStatus.MULTIPLE), 210_000_000, "mono_0")
        self.assertTrue(d2.flush_speech_queue, "rev1 move -> rev2 first frame MULTIPLE must flush speech")

        # Exact age == max_frame_age_ns (350ms) must be rejected
        eng2 = Framing2DGuidanceEngine()
        boundary = eng2.update(t1, _obs("fb", 1_000_000_000, 0.50), 1_350_000_000, "mono_0")
        self.assertEqual(boundary.readiness, ReadinessState.UNKNOWN)

        # Invalid/low-presence keypoint must be rejected even with high visibility
        bad_kp = eng2.update(t1, _obs("fk", 2_000_000_000, 0.50, vis=0.95, kp_valid=False), 2_010_000_000, "mono_0")
        self.assertEqual(bad_kp.readiness, ReadinessState.UNKNOWN)

    def test_p1_pilot_single_vote_cannot_win_when_three_judges_frozen_and_duplicate_judge_rejected(self):
        # GPT P1: 1 GUIDED vote when 3 judges are required MUST be pending_review, NOT wins_guided=1
        rec = [BlindPairRecord("p1", "u1", "s1", "ON_DEVICE", True, True, ("GUIDED",), judge_ids=("j1",))]
        summary = summarize_pilot_pairs(rec, evidence_mode="ON_DEVICE", required_judges_per_pair=3)
        self.assertEqual(summary["wins_guided"], 0)
        self.assertEqual(summary["pending_review_pairs"], 1)

        with self.assertRaises(ValueError):
            BlindPairRecord("p2", "u1", "s1", "ON_DEVICE", True, True, ("GUIDED", "GUIDED"), judge_ids=("j1", "j1"))

    def test_geometry_revision_and_mirror_change_flush_stale_speech_and_countdown(self):
        from dataclasses import replace

        # Case 1: READY countdown invalidated by geometry_revision bump must flush countdown audio
        eng = Framing2DGuidanceEngine()
        t = _target()
        for i in range(6):
            ts = (i + 1) * 100_000_000
            dec = eng.update(t, _obs(f"g{i}", ts, 0.50), ts + 10_000_000, "mono_0")
        self.assertTrue(dec.ready)
        rev_bumped = eng.update(
            t,
            replace(_obs("g_rev", 700_000_000, 0.50), geometry_revision=1),
            710_000_000,
            "mono_0",
        )
        self.assertFalse(rev_bumped.ready)
        self.assertTrue(rev_bumped.abort_countdown)
        self.assertTrue(
            rev_bumped.flush_speech_queue,
            "geometry_revision change while READY must flush stale countdown audio",
        )

        # Case 2: active directional cue flushed when image_horizontally_mirrored flips
        eng2 = Framing2DGuidanceEngine()
        d1 = eng2.update(t, _obs("m0", 100_000_000, 0.35), 110_000_000, "mono_0")
        self.assertEqual(d1.cue, GuidanceCue.MOVE_LEFT_A_BIT)
        self.assertTrue(d1.should_speak)
        obs_flipped = BodyObservation2D(
            session_id="sess_1",
            camera_session_epoch_id="cam_1",
            frame_id="m1",
            timestamp_ns=200_000_000,
            clock_id="mono_0",
            coordinate_space=CoordinateSpace.P_CANONICAL_NORM,
            orientation_verified=True,
            pose_status=PoseAssessmentStatus.SATISFIED,
            image_horizontally_mirrored=True,
            subject_status=SubjectCountStatus.SINGLE_CONFIRMED,
            left_shoulder=Keypoint2D(0.35 - 0.10, 0.35, 0.95, presence=1.0, is_valid=True),
            right_shoulder=Keypoint2D(0.35 + 0.10, 0.35, 0.95, presence=1.0, is_valid=True),
            round_id="round_1",
        )
        d2 = eng2.update(t, obs_flipped, 210_000_000, "mono_0")
        self.assertEqual(d2.cue, GuidanceCue.MOVE_RIGHT_A_BIT)
        self.assertTrue(
            d2.flush_speech_queue,
            "mirror flip after active directional cue must flush stale opposite speech",
        )


if __name__ == "__main__":
    unittest.main()
