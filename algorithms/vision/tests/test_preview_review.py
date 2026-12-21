"""生成预览质量评审测试：评分卡、双人一致性、门禁对接。"""

from __future__ import annotations

import pytest

from algorithms.vision.cloud_preview import (
    STAGE_KEYS,
    PreviewRequest,
    PreviewResult,
)
from algorithms.vision.preview_review import (
    BLOCKING,
    CRITERIA,
    FAIL,
    PASS,
    UNSURE,
    ImageReview,
    ReviewError,
    agreement,
    load_review_sheet,
    resolve,
    review,
    summarize_failure_classes,
    to_gate_input,
    write_review_sheet,
)

BOX = (0.22, 0.05, 0.78, 0.98)


def req(request_id: str = "req-1", template: str = "half_body_front_relaxed") -> PreviewRequest:
    return PreviewRequest(
        request_id=request_id,
        session_id="s1",
        request_revision=1,
        appearance_asset_id="a1",
        scene_asset_id="s-1",
        camera_revision="c1",
        target_box=BOX,
        pose_template_id=template,
        pose_template_version="v1",
        control_image_asset_id="ctrl-1",
    )


def result(request_id: str = "req-1") -> PreviewResult:
    r = req(request_id)
    return PreviewResult(
        request_id=request_id,
        request_revision=1,
        status="SUCCEEDED",
        input_versions=r.input_versions,
        model_id="m",
        weights_version="w",
        output_asset_id="out",
        output_expires_in_s=600,
        stage_ms={k: 1000 for k in STAGE_KEYS},
    )


# --- 评分卡合法性 ----------------------------------------------------------

def test_review_requires_all_criteria():
    with pytest.raises(ReviewError):
        ImageReview("req-1", "t", "r1", {"identity": PASS})


def test_review_rejects_unknown_criterion():
    verdicts = {key: PASS for key in CRITERIA}
    verdicts["vibes"] = PASS
    with pytest.raises(ReviewError):
        ImageReview("req-1", "t", "r1", verdicts)


def test_review_rejects_bad_value():
    with pytest.raises(ReviewError):
        review("req-1", "t", "r1", identity="MAYBE")


def test_helper_builds_all_pass_and_overrides():
    item = review("req-1", "t", "r1", note="ok", background=FAIL)
    assert item.verdicts["background"] == FAIL
    assert item.verdicts["identity"] == PASS
    assert item.failures() == ["background"]


# --- 可用性判定 -----------------------------------------------------------

def test_usable_when_all_blocking_pass():
    assert review("req-1", "t", "r1").usable() is True


@pytest.mark.parametrize("key", BLOCKING)
def test_blocking_failure_makes_unusable(key):
    item = review("req-1", "t", "r1", **{key: FAIL})
    assert item.usable() is False
    assert key in item.failures()


def test_non_blocking_failure_keeps_usable_but_is_recorded():
    item = review("req-1", "t", "r1", lighting=FAIL)
    assert item.usable() is True
    assert "LIGHTING_MISMATCH" in item.failure_classes()


def test_unsure_blocking_item_is_not_usable():
    item = review("req-1", "t", "r1", pose=UNSURE)
    assert item.usable() is False


# --- 双人一致性 -----------------------------------------------------------

def test_agreement_detects_disagreement():
    a = review("req-1", "t", "r1")
    b = review("req-1", "t", "r2", pose=FAIL)
    report = agreement(a, b)
    assert report["differ"] == ["pose"]
    assert report["agreement_rate"] == pytest.approx(6 / 7, abs=1e-3)


def test_agreement_flags_both_unsure():
    a = review("req-1", "t", "r1", lighting=UNSURE)
    b = review("req-1", "t", "r2", lighting=UNSURE)
    assert agreement(a, b)["both_unsure"] == ["lighting"]


def test_agreement_rejects_mixed_ids():
    with pytest.raises(ReviewError):
        agreement(review("req-1", "t", "r1"), review("req-2", "t", "r2"))


# --- 多人决议 -------------------------------------------------------------

def test_single_fail_vetoes_even_if_others_pass():
    reviews = [review("req-1", "t", "r1"), review("req-1", "t", "r2", limbs=FAIL)]
    resolved = resolve(reviews)
    assert resolved["status"] == "UNUSABLE"
    assert "limbs" in resolved["blocking_fail"]


def test_unsure_without_fail_needs_second_look():
    reviews = [review("req-1", "t", "r1"), review("req-1", "t", "r2", identity=UNSURE)]
    resolved = resolve(reviews)
    assert resolved["status"] == "NEEDS_SECOND_LOOK"
    assert resolved["usable"] is False


def test_all_pass_is_usable():
    resolved = resolve([review("req-1", "t", "r1"), review("req-1", "t", "r2")])
    assert resolved["status"] == "USABLE"


def test_resolve_requires_records():
    with pytest.raises(ReviewError):
        resolve([])


# --- 门禁对接 -------------------------------------------------------------

def test_gate_input_aligns_reviews_with_results():
    results = [result("req-1"), result("req-2")]
    reviews = [
        review("req-1", "half_body_front_relaxed", "r1"),
        review("req-2", "half_body_front_relaxed", "r1", identity=FAIL),
    ]
    report, per_image = to_gate_input(reviews, results)
    assert report.metrics["attempts"] == 2
    assert report.metrics["usable"] == 1
    assert len(per_image) == 2


def test_gate_input_raises_when_nothing_matches():
    with pytest.raises(ReviewError):
        to_gate_input([review("other", "t", "r1")], [result("req-1")])


def test_failure_class_summary():
    results = [result("a"), result("b"), result("c")]
    reviews = [
        review("a", "t", "r1", identity=FAIL),
        review("b", "t", "r1", identity=FAIL, limbs=FAIL),
        review("c", "t", "r1"),
    ]
    _report, per_image = to_gate_input(reviews, results)
    summary = summarize_failure_classes(per_image)
    assert summary["IDENTITY_DRIFT"] == 2
    assert summary["LIMB_ARTIFACT"] == 1


# --- 评分卡 CSV -----------------------------------------------------------

def test_sheet_roundtrip(tmp_path):
    path = write_review_sheet(tmp_path / "sheet.csv", ["req-1", "req-2"],
                              ["half_body_front_relaxed", "half_body_slight_turn"])
    rows = path.read_text(encoding="utf-8-sig").splitlines()
    assert len(rows) == 3
    assert "identity" in rows[0]

    # 填写一行后能读回
    text = path.read_text(encoding="utf-8-sig").replace(
        "req-1,half_body_front_relaxed,,",
        "req-1,half_body_front_relaxed,r1,PASS,PASS,PASS,PASS,PASS,PASS,PASS,", 1)
    path.write_text(text, encoding="utf-8-sig")
    loaded = load_review_sheet(path)
    assert len(loaded) == 1
    assert loaded[0].usable() is True


def test_sheet_without_reviewer_is_skipped(tmp_path):
    path = write_review_sheet(tmp_path / "sheet.csv", ["req-1"], ["t"])
    assert load_review_sheet(path) == []
