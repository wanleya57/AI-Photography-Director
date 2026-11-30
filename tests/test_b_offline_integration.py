"""Synthetic B-module integration; the test acts as the external plan owner.

The clock map, candidate approvals, visual evidence and calibration flags
are constructed here. They do not establish real-device calibration.
"""

from dataclasses import replace
import json

import numpy as np
import pytest

from algorithms.guidance import (
    FilterConfig, GuidanceConfig, GuidanceController, GuidanceSample,
    GuidanceTarget, HysteresisConfig, MapRef, PlanRef,
)
from algorithms.planning import Action, Model, State, StrategyFlags, propose
from algorithms.spatial.anchor_audit import audit_anchor_samples
from algorithms.spatial.anchor_reader import read_anchor_log
from algorithms.spatial.ground_contact import (
    AssociatedPose, GroundContactConfig, GroundPlane, ImageRef, MapIdentity,
    PersonObservation, RectifiedImage, estimate_ground_contact,
)
from contracts.clockmap import map_timepoint
from contracts.timepoint import delta_ns


MS = 1_000_000
MAP = MapRef("phone", "device-session", "ar-session", "map-1", "anchor-1")
PLAN = PlanRef("session", "plan", 1, "step", MAP.device_id, 1, 1)
CLOCK = {
    "source_clock_id": "synthetic-ar", "target_clock_id": "synthetic-boot",
    "sync_epoch_id": "synthetic-sync", "source_ref_ns": str(1000 * MS),
    "target_ref_ns": str(9000 * MS), "rate_ratio": 1,
    "offset_uncertainty_ns": "0", "drift_uncertainty_ppm": 0,
    "valid_from_ns": str(1000 * MS), "valid_to_ns": str(3000 * MS),
    "method": "synthetic-exact", "sample_count": 2, "status": "VALID",
}


def stamp(ns):
    return {"ns": str(ns), "domain": "DEVICE_MONOTONIC", "clock_id": "synthetic-boot"}


def logger_row(index, x, *, tracking=True):
    def pose(position):
        return {"translation_m": [position, 0., 0.], "quaternion_xyzw": [0., 0., 0., 1.]}

    frame = (1000 + 100 * (index - 1)) * MS
    return {
        "ar_session_epoch_id": MAP.ar_session_epoch_id, "map_epoch_id": MAP.map_epoch_id,
        "anchor_id": MAP.anchor_id, "sample_index": index, "ar_frame_ns": str(frame),
        "received_ns": str(frame + 8020 * MS),
        "camera_tracking_state": "TRACKING" if tracking else "PAUSED",
        "anchor_tracking_state": "TRACKING", "relative_pose_available": tracking,
        "T_world_from_camera": pose(10. + x) if tracking else None,
        "T_world_from_anchor": pose(10.) if tracking else None,
        "T_anchor_from_camera": pose(x) if tracking else None,
    }


def read_fixture(tmp_path, positions, *, pause_last=False):
    path = tmp_path / "anchor.jsonl"
    rows = [logger_row(i, x, tracking=not (pause_last and i == len(positions)))
            for i, x in enumerate(positions, 1)]
    path.write_text("\n".join(json.dumps(row) for row in rows), encoding="utf-8")
    return read_anchor_log(path)


def planning_fixture(constraint):
    # Test-side adapter for a fixed candidate set and explicit approval.
    allowed = np.eye(2, dtype=bool)
    allowed[0, 1] = constraint == "SUPPORTED"
    move = np.zeros((2, 2, 5), dtype=int)
    move[0, 1] = [0, 600, 500, 0, 0]
    move[1, 0] = move[0, 1]
    model = Model(move, np.tile([1, 0, 100, 0, 0], (2, 1)),
                  np.tile([0, 0, 100, 0, 0], (2, 1)), allowed,
                  np.ones(2) * .1, np.ones(2), np.zeros(5), allowed, np.ones(5) / 5)
    state = State(0, [0, 600, 1000, 0, 0], [.3, .8], np.eye(2) * .01,
                  np.full((2, 5), np.nan), (), [np.nan, np.nan])
    return model, state


def guidance_config(metric):
    return GuidanceConfig(HysteresisConfig(.2, .1), HysteresisConfig(.2, .1),
                          FilterConfig(20., 0., 1.), FilterConfig(20., 0., 1.),
                          200 * MS, 150 * MS, 100 * MS, 80 * MS, metric)


def guidance_sample(anchor, *, plan=PLAN, map_ref=MAP):
    mapped = map_timepoint(
        {"ns": str(anchor.ar_frame_ns), "domain": "ARCORE_FRAME", "clock_id": "synthetic-ar"},
        CLOCK, source_domain="ARCORE_FRAME", target_domain="DEVICE_MONOTONIC",
        expected_target_clock_id="synthetic-boot", active_sync_epoch_id="synthetic-sync",
    )
    assert mapped["uncertainty_ns"] == "0"
    assert anchor.identity == (MAP.ar_session_epoch_id, MAP.map_epoch_id, MAP.anchor_id)
    return GuidanceSample(
        plan, f"frame-{anchor.sample_index}", mapped["timepoint"], stamp(anchor.received_ns),
        "camera-1", "calibration-1", map_ref=map_ref,
        T_map_from_current_ar=anchor.T_anchor_from_camera, up_map=np.array([0., 1., 0.]),
        tracking_state=anchor.camera_tracking_state, metric_valid=anchor.valid,
        pose_associated=anchor.valid, movement_confirmed=True, stable=True,
        user_authorized=True, conditions={"composition": True},
    )


def test_audited_pose_to_proposal_to_readiness(tmp_path):
    anchors = read_fixture(tmp_path, [0., .6, .6, .6, .6, .6])
    report = audit_anchor_samples(anchors)
    assert report["offline_pass"] and report["verified_samples"] == len(anchors)
    model, state = planning_fixture("SUPPORTED")
    assert propose(model, state) == Action("CAPTURE", 0)
    # Synthetic opt-in only; the production defaults remain disabled.
    proposal = propose(model, state, flags=StrategyFlags(h1_passed=True, h2_passed=True))
    assert proposal == Action("CAPTURE", 1)
    np.testing.assert_array_equal(model.move[0, proposal.j] + model.cap[proposal.j], [0, 600, 600, 0, 0])
    target = GuidanceTarget(PLAN, stamp(11000 * MS), map_ref=MAP,
                            T_map_from_target_ar=anchors[1].T_anchor_from_camera,
                            movement_supported=True, required_conditions=("composition",))
    controller = GuidanceController(guidance_config(True))
    first = controller.update(target, guidance_sample(anchors[0]))
    assert first.translation.bearing_rad == pytest.approx(np.pi / 2)
    assert first.position_error_m == pytest.approx(.6)
    assert first.readiness is None
    feedback = [controller.update(target, guidance_sample(anchor)) for anchor in anchors[1:]]
    assert feedback[0].readiness is None
    ready = feedback[-1].readiness
    assert ready is not None and ready.observed_frame_id == "frame-6"
    assert ready.plan_id == PLAN.plan_id and ready.plan_revision == PLAN.plan_revision
    assert 0 < delta_ns(ready.valid_until, stamp(anchors[-1].received_ns)) <= 80 * MS


@pytest.mark.parametrize("constraint", ["UNKNOWN", "INVALID"])
def test_unapproved_geometry_cannot_be_selected(constraint):
    model, state = planning_fixture(constraint)
    flags = StrategyFlags(h1_passed=True, h2_passed=True)
    assert propose(model, state, flags=flags) == Action("CAPTURE", 0)


def test_tracking_loss_requires_new_plan_and_allows_2d_fallback(tmp_path):
    anchors = read_fixture(tmp_path, [0., .6], pause_last=True)
    report = audit_anchor_samples(anchors)
    assert report["offline_pass"] and report["availability_ratio"] == .5
    target = GuidanceTarget(PLAN, stamp(11000 * MS), map_ref=MAP,
                            T_map_from_target_ar=anchors[0].T_anchor_from_camera,
                            movement_supported=True)
    controller = GuidanceController(guidance_config(True))
    controller.update(target, guidance_sample(anchors[0]))
    loss = controller.update(target, guidance_sample(anchors[1]))
    assert loss.reason == "tracking_lost" and loss.readiness is None and loss.translation is None
    recovered = guidance_sample(anchors[0])
    assert controller.update(target, recovered).reason == "replan_required"
    # 09 (simulated by this fixture) publishes a new revision for 2D-only capture.
    new_plan = replace(PLAN, plan_revision=2)
    fallback = GuidanceTarget(new_plan, stamp(11000 * MS), mode="2D",
                              required_conditions=("composition",))
    more = read_fixture(tmp_path, [0., 0., 0., 0., 0.])
    for anchor in more[2:]:
        sample = replace(guidance_sample(anchor, plan=new_plan, map_ref=None),
                         tracking_state="PAUSED", metric_valid=False, pose_associated=False,
                         T_map_from_current_ar=None)
        feedback = controller.update(fallback, sample)
    # First 2D sample after plan change is suppressed, so one more valid frame is needed.
    assert feedback.readiness is None
    later = replace(sample, frame_id="frame-6", timestamp=stamp(9500 * MS), now=stamp(9520 * MS))
    ready = controller.update(fallback, later).readiness
    assert ready is not None and "position" not in ready.valid_conditions


def test_ground_contact_from_anchor_pose_preserves_planning_gate(tmp_path):
    anchor = read_fixture(tmp_path, [0.])[0]
    assert audit_anchor_samples([anchor])["offline_pass"]
    map_ref = MapIdentity(MAP.device_session_id, *anchor.identity)
    image_ref = ImageRef(MAP.device_session_id, "camera-1", "calibration-1", "frame-1", "image-1", "rectified")
    image = RectifiedImage(image_ref, 640, 480,
                           np.array([[500., 0., 320.], [0., 500., 240.], [0., 0., 1.]]), True)
    mapped = guidance_sample(anchor).timestamp
    pose = AssociatedPose(image_ref, map_ref, mapped, 0, anchor.T_anchor_from_camera, "TRACKING", True, True)
    obs = PersonObservation(image_ref, mapped, 0, np.array([320., 390.]), True, True)
    plane = GroundPlane(map_ref, mapped, 0, np.array([0., 1., 0.]), 1.5,
                        np.array([[-10., -1.5, -10.], [10., -1.5, -10.],
                                  [10., -1.5, 0.], [-10., -1.5, 0.]]), True, "TRACKING")
    config = GroundContactConfig(100 * MS, 10 * MS, 200 * MS, .05, .2, 3., True)
    kwargs = dict(image=image, observation=obs, pose=pose, plane=plane, current_map=map_ref,
                  now=stamp(anchor.received_ns), config=config, joint_covariance=np.eye(10) * 1e-8)
    valid = estimate_ground_contact(**kwargs)
    assert valid.metric_valid
    np.testing.assert_allclose(valid.ground_contact_m, [0., -1.5, -5.])
    unknown = estimate_ground_contact(**{**kwargs, "plane": replace(plane, ground_confirmed=False)})
    assert not unknown.metric_valid and unknown.bearing_cv is not None

    # Only a test-side approval owner can publish the candidate constraint.
    # Contact availability is necessary in this synthetic example, never
    # sufficient to establish movement support or authorize execution.
    flags = StrategyFlags(h1_passed=True, h2_passed=True)
    for estimate, approved, expected in ((unknown, True, 0), (valid, False, 0), (valid, True, 1)):
        constraint = "SUPPORTED" if estimate.metric_valid and approved else "UNKNOWN"
        model, state = planning_fixture(constraint)
        assert propose(model, state, flags=flags) == Action("CAPTURE", expected)
        assert propose(model, state) == Action("CAPTURE", 0)
