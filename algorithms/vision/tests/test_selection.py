"""技术选片测试：规则顺序、眼部证据降级、误判率门禁。"""

from __future__ import annotations

import pytest

from algorithms.vision.selection import (
    EYE_CLOSED,
    EYE_OPEN,
    EYE_UNKNOWN,
    FaceEvidence,
    FrameEvidence,
    all_eyes_closed,
    auto_retake_allowed,
    eye_evidence_report,
    face_evidence,
    rank_frames,
    recommend,
)


def frame(fid: str, *, composition=True, eye=EYE_OPEN, reason=None, blur=0.01,
          clip_high=0.0, clip_low=0.0) -> FrameEvidence:
    return FrameEvidence(
        frame_id=fid,
        composition_ok=composition,
        face=FaceEvidence(eye_state=eye, reason=reason),
        blur_laplacian_var=blur,
        clip_high=clip_high,
        clip_low=clip_low,
    )


# --- 眼部证据降级 -----------------------------------------------------------

def test_face_too_small_is_unknown_not_open():
    ev = face_evidence(face_width_ratio=0.02, profile_offset_ratio=0.0,
                       occluded=False, eye_closed_detected=False, confidence=0.9)
    assert ev.eye_state == EYE_UNKNOWN
    assert ev.reason == "FACE_TOO_SMALL"


def test_profile_face_is_unknown():
    ev = face_evidence(face_width_ratio=0.2, profile_offset_ratio=0.8,
                       occluded=False, eye_closed_detected=False, confidence=0.9)
    assert ev.eye_state == EYE_UNKNOWN
    assert ev.reason == "PROFILE_FACE"


def test_occluded_face_is_unknown():
    ev = face_evidence(face_width_ratio=0.2, profile_offset_ratio=0.0,
                       occluded=True, eye_closed_detected=None, confidence=0.9)
    assert ev.eye_state == EYE_UNKNOWN
    assert ev.reason == "OCCLUDED"


def test_missing_face_is_unknown():
    ev = face_evidence(face_width_ratio=None, profile_offset_ratio=None,
                       occluded=False, eye_closed_detected=None)
    assert ev.eye_state == EYE_UNKNOWN
    assert ev.reason == "NO_FACE"


def test_low_confidence_is_unknown():
    ev = face_evidence(face_width_ratio=0.2, profile_offset_ratio=0.0,
                       occluded=False, eye_closed_detected=False, confidence=0.2)
    assert ev.eye_state == EYE_UNKNOWN
    assert ev.reason == "LOW_CONFIDENCE"


def test_good_face_with_eyes_open_is_open():
    ev = face_evidence(face_width_ratio=0.2, profile_offset_ratio=0.0,
                       occluded=False, eye_closed_detected=False, confidence=0.9)
    assert ev.eye_state == EYE_OPEN


def test_unknown_requires_reason():
    with pytest.raises(ValueError):
        FaceEvidence(eye_state=EYE_UNKNOWN, reason=None)


# --- 排序规则 --------------------------------------------------------------

def test_composition_ok_beats_sharper_but_off_target():
    frames = [
        frame("sharp-off", composition=False, blur=0.9),
        frame("soft-on", composition=True, blur=0.1),
    ]
    ranked = rank_frames(frames)
    assert ranked[0].frame_id == "soft-on"
    assert "COMPOSITION_OK" in ranked[0].reasons


def test_closed_eyes_rank_below_unknown_and_open():
    frames = [
        frame("closed", eye=EYE_CLOSED),
        frame("unknown", eye=EYE_UNKNOWN, reason="FACE_TOO_SMALL"),
        frame("open", eye=EYE_OPEN),
    ]
    order = [s.frame_id for s in rank_frames(frames)]
    assert order == ["open", "unknown", "closed"]


def test_sharpness_breaks_ties_within_same_eye_state():
    frames = [frame("a", blur=0.010), frame("b", blur=0.050)]
    assert [s.frame_id for s in rank_frames(frames)] == ["b", "a"]


def test_clipping_breaks_ties_when_sharpness_equal():
    frames = [frame("clipped", blur=0.02, clip_high=0.3), frame("clean", blur=0.02, clip_high=0.0)]
    assert [s.frame_id for s in rank_frames(frames)] == ["clean", "clipped"]


def test_ranking_is_deterministic_for_identical_evidence():
    frames = [frame("z", blur=0.02), frame("a", blur=0.02)]
    assert [s.frame_id for s in rank_frames(frames)] == ["a", "z"]


def test_recommend_returns_none_for_empty():
    assert recommend([]) is None


def test_reasons_explain_unknown_eye_evidence():
    ranked = rank_frames([frame("x", eye=EYE_UNKNOWN, reason="OCCLUDED")])
    assert any("EYE_EVIDENCE_UNKNOWN:OCCLUDED" in r for r in ranked[0].reasons)


def test_no_model_score_is_used_as_tiebreaker():
    """排序键里不能出现 aesthetic/模型分这类字段。"""
    ranked = rank_frames([frame("x", blur=0.02)])
    assert not any("AESTHETIC" in r.upper() or "SCORE" in r.upper() for r in ranked[0].reasons)


# --- 整组闭眼 --------------------------------------------------------------

def test_all_eyes_closed_only_when_all_are_explicitly_closed():
    assert all_eyes_closed([frame("a", eye=EYE_CLOSED), frame("b", eye=EYE_CLOSED)]) is True
    assert all_eyes_closed([frame("a", eye=EYE_CLOSED), frame("b", eye=EYE_UNKNOWN, reason="NO_FACE")]) is False
    assert all_eyes_closed([]) is False


# --- 眼闭误判门禁 ----------------------------------------------------------

def test_confusion_metrics():
    judgements = [(True, True)] * 8 + [(True, False)] * 2 + [(False, False)] * 30 + [(False, True)] * 1
    report = eye_evidence_report(judgements)
    assert report.true_closed == 8
    assert report.false_closed == 2
    assert report.false_positive_rate == pytest.approx(2 / 32)


def test_auto_retake_blocked_without_enough_samples():
    report = eye_evidence_report([(True, True)] * 5)
    allowed, reason = auto_retake_allowed(report)
    assert not allowed
    assert reason.startswith("NOT_ENOUGH_SAMPLES")


def test_auto_retake_blocked_when_false_positive_rate_high():
    judgements = [(True, True)] * 20 + [(True, False)] * 15 + [(False, False)] * 15
    report = eye_evidence_report(judgements)
    allowed, reason = auto_retake_allowed(report)
    assert not allowed
    assert "FALSE_POSITIVE_RATE_TOO_HIGH" in reason


def test_auto_retake_allowed_when_measured_good():
    judgements = [(True, True)] * 20 + [(True, False)] * 1 + [(False, False)] * 40
    report = eye_evidence_report(judgements)
    allowed, reason = auto_retake_allowed(report)
    assert allowed, reason
    assert reason.startswith("OK")


def test_auto_retake_blocked_without_open_eye_samples():
    report = eye_evidence_report([(True, True)] * 40)
    allowed, reason = auto_retake_allowed(report)
    assert not allowed
    assert reason == "NO_OPEN_EYE_SAMPLES"
