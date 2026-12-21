"""Synthetic Camera2 crop/rotation → vision landmarks → framing regression."""

import json
from pathlib import Path
from types import SimpleNamespace

import pytest

from algorithms.guidance.mvp_2d_guidance import (
    BodyObservation2D, CoordinateSpace, Framing2DGuidanceEngine, FramingTargetSpec,
    Keypoint2D, NormalizedBox, PoseAssessmentStatus, SubjectCountStatus,
)
from algorithms.vision.geometry import GeometryUnavailable, ImageGeometryLike, remap_pose
from algorithms.vision.infer import landmarks_to_pose2d
from algorithms.vision.pose_mapper import SourcePose2D


def test_camera2_sample_reaches_ready_only_after_subject_stops_approaching():
    bundle = json.loads((Path(__file__).resolve().parents[1] / "contracts" /
                         "local_frame_bundle.sample.json").read_text(encoding="utf-8"))
    session = bundle["device_session_id"]
    target = FramingTargetSpec(session, 1, NormalizedBox(.3, .15, .7, .85),
                               "half_body_front", "v1", True)
    engine = Framing2DGuidanceEngine()

    def frame(index, width, revision=1):
        image_id = f"image-{index}"
        geometry = ImageGeometryLike.from_contract({
            **bundle["geometry"], "image_id": image_id,
            "mapping_to_canonical": {**bundle["geometry"]["mapping_to_canonical"],
                                     "mapping_revision": revision},
        })
        # With this sample's clockwise rotation, source vertical separation becomes photo width.
        landmarks = [SimpleNamespace(x=.5, y=.5, presence=1., visibility=.95) for _ in range(13)]
        landmarks[11].y -= width / 2
        landmarks[12].y += width / 2
        raw = SourcePose2D.model_validate(landmarks_to_pose2d(landmarks, image_id))
        pose = remap_pose(raw, geometry)
        with pytest.raises(GeometryUnavailable):
            remap_pose(pose, geometry)

        def shoulder(i):
            p = pose.points[i]
            return Keypoint2D(p.u, p.v, p.visibility, p.presence, p.valid)

        assert pose.points[11].u - pose.points[12].u == pytest.approx(width)
        # Both times are synthetic elapsed-realtime values. No HAL clock conversion is assumed.
        time_ns = index * 100_000_000
        observation = BodyObservation2D(
            session_id=session, camera_session_epoch_id=bundle["camera_session_epoch_id"],
            frame_id=f"frame-{index}", timestamp_ns=time_ns, clock_id="test-boot",
            coordinate_space=CoordinateSpace(pose.coord_frame), orientation_verified=True,
            image_horizontally_mirrored=geometry.mirrored,
            subject_status=SubjectCountStatus.SINGLE_CONFIRMED,
            pose_status=PoseAssessmentStatus.SATISFIED,
            geometry_revision=geometry.mapping.mapping_revision,
            left_shoulder=shoulder(11), right_shoulder=shoulder(12),
        )
        return engine.update(target, observation, time_ns + 60_000_000, "test-boot")

    for i in range(36):
        assert not frame(i, .10 + .015 * i).ready
    stable = [frame(i, .625) for i in range(36, 43)]
    assert stable[-1].ready
    changed = frame(43, .625, revision=2)
    assert changed.abort_countdown and not changed.ready
    assert frame(44, .625, revision=1).reason == "stale_geometry_revision"
