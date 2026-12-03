"""Tests for pilot.md blind-vote report, 12/08 CSV parser, and shared JSON contract samples."""

import json
from pathlib import Path
import unittest

from algorithms.guidance.mvp_2d_guidance import (
    BodyObservation2D,
    CoordinateSpace,
    Framing2DGuidanceEngine,
    FramingTargetSpec,
    Keypoint2D,
    NormalizedBox,
    SubjectCountStatus,
)
from experiments.pilot_2d_report import (
    BlindPairRecord,
    aggregate_pair_votes,
    summarize_pilot_pairs,
    summarize_trial_csv,
)


class TestMvpPilotAndContractSamples(unittest.TestCase):
    def test_blind_vote_majority_and_mode_separation(self):
        self.assertEqual(aggregate_pair_votes(["GUIDED", "GUIDED", "BASELINE"]), "WIN_GUIDED")
        self.assertEqual(aggregate_pair_votes(["GUIDED", "BASELINE", "TIE"]), "TIE")
        self.assertEqual(aggregate_pair_votes(["BASELINE", "BASELINE", "TIE"]), "LOSS_GUIDED")

        records = [
            BlindPairRecord("p1", "u1", "s1", "ON_DEVICE", True, True, ("GUIDED", "GUIDED", "TIE")),
            BlindPairRecord("p2", "u2", "s1", "ON_DEVICE", True, False, (), failure_reason="baseline_shutter_fail"),
            BlindPairRecord("p3", "u1", "s2", "HUMAN_OPERATOR", True, True, ("BASELINE", "BASELINE", "BASELINE")),
        ]
        summary = summarize_pilot_pairs(records, evidence_mode="ON_DEVICE", expected_pair_ids=["p1", "p2", "p9"])
        self.assertEqual(summary["total_attempted_pairs"], 2)
        self.assertEqual(summary["complete_pairs"], 1)
        self.assertEqual(summary["incomplete_pairs"], 1)
        self.assertEqual(summary["wins_guided"], 1)
        self.assertEqual(summary["losses_guided"], 0)
        self.assertEqual(summary["missing_expected_pair_ids"], ["p9"])

    def test_unregistered_pairs_never_vote_in_the_frozen_study(self):
        record = BlindPairRecord("calibration", "p", "s", "ON_DEVICE", True, True, ("GUIDED",)*3)
        summary = summarize_pilot_pairs([record], expected_pair_ids=["formal"])
        self.assertEqual(summary["wins_guided"], 0)
        self.assertEqual(summary["unexpected_pair_ids"], ["calibration"])
        self.assertEqual(summary["planned_completion_rate"], 0)
        self.assertIsNone(summary["completion_rate"])

    def test_trial_csv_parser_counts_reversals_and_ready_time(self):
        csv_data = (
            "frame_id,timestamp_ns,now_ns,target_revision,cue,readiness,should_speak,"
            "flush_speech_queue,shoulder_center_x,raw_horizontal_error_norm,reason\n"
            "f1,1000000000,1010000000,1,MOVE_LEFT_A_BIT,HOLD,true,false,0.35,0.15,horizontal_adjustment_needed\n"
            "f2,1500000000,1510000000,1,HOLD_STILL,READY,true,true,0.50,0.0,ready_for_countdown_or_capture\n"
        )
        m = summarize_trial_csv(csv_data)
        self.assertEqual(m["total_frames"], 2)
        self.assertEqual(m["spoken_cues"], 2)
        self.assertIsNone(m["actually_started_cues"])
        starts = "round_id,frame_id,utterance_id,started_at_ns\nr1,f1,u1,1015000000\n"
        self.assertIsNone(summarize_trial_csv(csv_data, utterance_starts_csv=starts)["actually_started_cues"])
        logged = ("round_id,frame_id,utterance_id,timestamp_ns,now_ns,cue,readiness,should_speak\n"
                  "r1,f1,u1,1000000000,1010000000,HOLD_STILL,HOLD,true\n")
        events = starts + "r1,f1,u1,1016000000\nold,f1,u1,1017000000\nr1,f1,u2,1018000000\n"
        report = summarize_trial_csv(logged, utterance_starts_csv=events)
        self.assertEqual((report["actually_started_cues"], report["duplicate_starts"], report["unmatched_starts"]), (1, 1, 2))
        self.assertEqual(m["direction_reversals"], 0)
        self.assertAlmostEqual(m["time_to_first_ready_ms"], 500.0, places=6)

    def test_shared_json_contract_samples_match_engine_exactly(self):
        sample_path = (
            Path(__file__).resolve().parents[1]
            / "experiments"
            / "demos"
            / "guidance"
            / "mvp_2d_contract_samples.json"
        )
        data = json.loads(sample_path.read_text(encoding="utf-8"))
        td = data["target"]
        tb = td["target_box"]
        target = FramingTargetSpec(
            session_id=td["session_id"],
            target_revision=td["target_revision"],
            target_box=NormalizedBox(tb["left"], tb["top"], tb["right"], tb["bottom"]),
            pose_template_id=td["pose_template_id"],
            pose_template_version=td["pose_template_version"],
            standing_zone_confirmed=td["standing_zone_confirmed"],
        )

        for case in data["cases"]:
            eng = Framing2DGuidanceEngine()
            od = case["observation"]
            ls = od["left_shoulder"]
            rs = od["right_shoulder"]
            obs = BodyObservation2D(
                session_id=od["session_id"],
                camera_session_epoch_id=od["camera_session_epoch_id"],
                frame_id=od["frame_id"],
                timestamp_ns=od["timestamp_ns"],
                clock_id=od["clock_id"],
                coordinate_space=CoordinateSpace(od["coordinate_space"]),
                orientation_verified=od["orientation_verified"],
                image_horizontally_mirrored=od["image_horizontally_mirrored"],
                subject_status=SubjectCountStatus(od["subject_status"]),
                left_shoulder=Keypoint2D(ls["x"], ls["y"], ls["visibility"], ls["presence"], ls["valid"]) if ls else None,
                right_shoulder=Keypoint2D(rs["x"], rs["y"], rs["visibility"], rs["presence"], rs["valid"]) if rs else None,
            )
            dec = eng.update(target, obs, case["now_ns"], case["now_clock_id"])
            exp = case["expected"]
            self.assertEqual(dec.cue.value, exp["cue"], case["name"])
            self.assertEqual(dec.readiness.value, exp["readiness"], case["name"])
            self.assertEqual(dec.ready, exp["ready"], case["name"])
            self.assertEqual(dec.abort_countdown, exp["abort_countdown"], case["name"])


if __name__ == "__main__":
    unittest.main()
