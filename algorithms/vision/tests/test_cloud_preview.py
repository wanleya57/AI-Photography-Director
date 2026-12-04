"""云端预览契约与验收门禁测试。"""

from __future__ import annotations

import pytest

from algorithms.vision.cloud_preview import (
    STAGE_KEYS,
    ContractError,
    GateThresholds,
    PreviewRequest,
    PreviewResult,
    evaluate_preview_gate,
    is_displayable,
    latest_by_revision,
    percentile,
    result_matches_request,
    timing_summary,
)

BOX = (0.22, 0.05, 0.78, 0.98)


def request(rev: int = 1, request_id: str = "req-1-r1", template: str = "half_body_front_relaxed") -> PreviewRequest:
    return PreviewRequest(
        request_id=request_id,
        session_id="sess-1",
        request_revision=rev,
        appearance_asset_id="asset-face-1",
        scene_asset_id="asset-scene-1",
        camera_revision="cam-v1",
        target_box=BOX,
        pose_template_id=template,
        pose_template_version="v1",
        control_image_asset_id="asset-ctrl-1",
    )


def success(req: PreviewRequest | None = None, stages=None, **kw) -> PreviewResult:
    req = req or request()
    stage_ms = stages or {k: 1000 for k in STAGE_KEYS}
    return PreviewResult(
        request_id=req.request_id,
        request_revision=req.request_revision,
        status="SUCCEEDED",
        input_versions=req.input_versions,
        model_id="sdxl-base-1.0",
        weights_version="w-20261201",
        output_asset_id="asset-out-1",
        output_expires_in_s=900,
        stage_ms=stage_ms,
        **kw,
    )


# --- 请求校验 --------------------------------------------------------------

def test_valid_request_passes():
    request().validate()


@pytest.mark.parametrize("field", ["request_id", "session_id", "appearance_asset_id",
                                   "scene_asset_id", "camera_revision",
                                   "pose_template_id", "control_image_asset_id"])
def test_missing_required_strings_are_rejected(field):
    req = request()
    broken = PreviewRequest(**{**req.__dict__, field: "  "})
    with pytest.raises(ContractError):
        broken.validate()


def test_revision_must_be_positive():
    with pytest.raises(ContractError):
        PreviewRequest(**{**request().__dict__, "request_revision": 0}).validate()


def test_target_box_must_be_sane():
    with pytest.raises(ContractError):
        PreviewRequest(**{**request().__dict__, "target_box": (0.5, 0.2, 0.4, 0.9)}).validate()
    with pytest.raises(ContractError):
        PreviewRequest(**{**request().__dict__, "target_box": (0.5, 0.5, 0.501, 0.501)}).validate()


def test_input_versions_fingerprint_includes_template():
    versions = request(template="half_body_slight_turn").input_versions
    assert versions["pose_template_id"] == "half_body_slight_turn"
    assert versions["pose_template_version"] == "v1"


# --- 结果校验 --------------------------------------------------------------

def test_success_requires_output_and_model_versions():
    result = success()
    result.validate()
    with pytest.raises(ContractError):
        PreviewResult(**{**result.__dict__, "output_asset_id": None}).validate()
    with pytest.raises(ContractError):
        PreviewResult(**{**result.__dict__, "weights_version": ""}).validate()


def test_success_requires_positive_expiry():
    with pytest.raises(ContractError):
        PreviewResult(**{**success().__dict__, "output_expires_in_s": 0}).validate()


def test_failure_requires_class_and_no_output():
    failed = PreviewResult(
        request_id="req-1-r1", request_revision=1, status="FAILED",
        input_versions=request().input_versions, failure_class="IDENTITY_DRIFT",
    )
    failed.validate()
    with pytest.raises(ContractError):
        PreviewResult(**{**failed.__dict__, "failure_class": None}).validate()
    with pytest.raises(ContractError):
        PreviewResult(**{**failed.__dict__, "failure_class": "NOT_A_CLASS"}).validate()
    with pytest.raises(ContractError):
        PreviewResult(**{**failed.__dict__, "output_asset_id": "asset-out-1"}).validate()


def test_unknown_timing_stage_is_rejected():
    with pytest.raises(ContractError):
        PreviewResult(**{**success().__dict__, "stage_ms": {"gpu_ms": 1}}).validate()


# --- 过期与改选 ------------------------------------------------------------

def test_matching_result_is_displayable():
    req = request()
    ok, reason = is_displayable(success(req), req)
    assert ok and reason == "OK"


def test_stale_template_result_is_not_displayable():
    """用户换姿势后，旧模板的结果不得展示。"""
    old = success(request(template="half_body_front_relaxed"))
    current = request(rev=2, request_id="req-1-r2", template="half_body_slight_turn")
    ok, reason = is_displayable(old, current)
    assert not ok
    assert reason in ("STALE_INPUT_VERSIONS", "SUPERSEDED")


def test_revision_mismatch_is_stale():
    old = success(request(rev=1))
    assert not result_matches_request(old, request(rev=2, request_id="req-1-r2"))


def test_superseded_pending_request_blocks_display():
    req = request()
    ok, reason = is_displayable(success(req), req, pending_request_id="req-1-r9")
    assert not ok and reason == "SUPERSEDED"


def test_no_current_request_blocks_display():
    ok, reason = is_displayable(success(), None)
    assert not ok and reason == "NO_CURRENT_REQUEST"


def test_latest_by_revision_drops_out_of_order_results():
    results = [
        success(request(rev=1, request_id="req-1-r1")),
        success(request(rev=3, request_id="req-1-r3")),
        success(request(rev=2, request_id="req-1-r2")),
    ]
    latest = latest_by_revision(results)
    assert len(latest) == 1
    only = next(iter(latest.values()))
    assert only.request_revision == 3


# --- 门禁 ------------------------------------------------------------------

def test_percentile_matches_expected_values():
    assert percentile([1, 2, 3, 4], 50) == 3  # 线性插值 2.5，四舍五入取 3
    assert percentile([1, 2, 3, 4], 95) == 4
    assert percentile([7], 95) == 7
    with pytest.raises(ValueError):
        percentile([], 50)


def test_gate_passes_on_good_batch():
    results = [success() for _ in range(12)]
    report = evaluate_preview_gate(results, [True] * 12)
    assert report.passed, report.reasons
    assert report.metrics["usable_ratio"] == 1.0
    assert report.metrics["warm_p50_ms"] == 5000


def test_gate_fails_when_usable_below_target():
    results = [success() for _ in range(12)]
    flags = [True] * 9 + [False] * 3
    report = evaluate_preview_gate(results, flags)
    assert not report.passed
    assert any("USABLE_BELOW_TARGET" in r for r in report.reasons)


def test_gate_counts_failures_in_denominator():
    """10/12 恰好达到"至少 10 张可用"的目标，允许通过；但失败必须计入分母与分类。"""
    results = [success() for _ in range(10)] + [
        PreviewResult("req-x", 1, "TIMEOUT", request().input_versions, failure_class="OTHER")
        for _ in range(2)
    ]
    report = evaluate_preview_gate(results, [True] * 10 + [False] * 2)
    assert report.metrics["attempts"] == 12
    assert report.metrics["usable"] == 10
    assert report.passed, report.reasons
    assert report.metrics["failures_by_class"]["OTHER"] == 2


def test_gate_fails_at_nine_of_twelve():
    results = [success() for _ in range(12)]
    flags = [True] * 9 + [False] * 3
    report = evaluate_preview_gate(results, flags)
    assert not report.passed
    assert any("USABLE_BELOW_TARGET" in r for r in report.reasons)


def test_gate_fails_on_slow_p95():
    slow = {k: 3000 for k in STAGE_KEYS}  # 15s 端到端
    results = [success(stages=slow) for _ in range(12)]
    report = evaluate_preview_gate(results, [True] * 12)
    assert not report.passed
    assert any("WARM_P95_TOO_HIGH" in r or "WARM_P50_TOO_HIGH" in r for r in report.reasons)


def test_gate_requires_complete_warm_samples():
    partial = {k: 100 for k in STAGE_KEYS if k != "display_ms"}
    results = [success(stages=partial) for _ in range(12)]
    report = evaluate_preview_gate(results, [True] * 12)
    assert not report.passed
    assert any("NO_COMPLETE_WARM_SAMPLES" in r for r in report.reasons)


def test_gate_rejects_misaligned_flags():
    with pytest.raises(ContractError):
        evaluate_preview_gate([success()], [True, False])


def test_thresholds_are_configurable():
    results = [success(stages={k: 100 for k in STAGE_KEYS}) for _ in range(4)]
    report = evaluate_preview_gate(
        results, [True] * 4, GateThresholds(min_usable=4, batch_size=4)
    )
    assert report.passed, report.reasons


def test_timing_summary_breaks_down_stages():
    results = [success(stages={k: 1000 for k in STAGE_KEYS}) for _ in range(3)]
    summary = timing_summary(results)
    assert set(summary) == set(STAGE_KEYS)
    assert summary["upload_ms"]["p50"] == 1000
