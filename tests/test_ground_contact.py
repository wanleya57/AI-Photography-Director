from dataclasses import replace

import numpy as np
import pytest

from algorithms.spatial.geometry import make_transform, rotation_y
from algorithms.spatial.ground_contact import (
    AssociatedPose, GroundContactConfig, GroundPlane, ImageRef, MapIdentity,
    PersonObservation, RectifiedImage, estimate_ground_contact,
    intersection_and_jacobian, pixel_ray_cv,
)


def stamp(ms, clock="boot"):
    return {"ns": str(ms * 1_000_000), "domain": "DEVICE_MONOTONIC", "clock_id": clock}


@pytest.fixture
def scene():
    image_ref = ImageRef("device-session", "camera-session", "calibration", "f1", "i1", "rectified")
    map_ref = MapIdentity("device-session", "ar-session", "map", "anchor")
    image = RectifiedImage(image_ref, 640, 480,
                           np.array([[500., 0., 320.], [0., 500., 240.], [0., 0., 1.]]), True)
    obs = PersonObservation(image_ref, stamp(1000), 0, np.array([320., 390.]), True, True,
                            np.array([320., 240.]))
    pose = AssociatedPose(image_ref, map_ref, stamp(1000), 0,
                          make_transform(np.eye(3), [0., 1.5, 0.]), "TRACKING", True, True)
    plane = GroundPlane(map_ref, stamp(980), 0, np.array([0., 1., 0.]), 0.,
                        np.array([[-10., 0., -10.], [10., 0., -10.],
                                  [10., 0., 0.], [-10., 0., 0.]]), True, "TRACKING")
    config = GroundContactConfig(100_000_000, 10_000_000, 200_000_000, .05, .2, 3., True)
    return dict(image=image, observation=obs, pose=pose, plane=plane, current_map=map_ref,
                now=stamp(1020), config=config, joint_covariance=np.eye(10) * 1e-8)


def test_projection_and_distance(scene):
    result = estimate_ground_contact(**scene)
    assert result.metric_valid and result.reason == "VALID"
    np.testing.assert_allclose(result.ground_contact_m, [0., 0., -5.], atol=1e-12)
    np.testing.assert_allclose(result.bearing_cv, [0., 0., 1.])
    assert result.distance_m == pytest.approx(np.hypot(1.5, 5.))
    assert result.map_ref == scene["current_map"] and result.source_image == scene["image"].ref
    assert np.linalg.eigvalsh(result.covariance_m2)[0] >= -1e-12


def test_transformed_map_and_normal_sign(scene):
    pose, plane = scene["pose"], scene["plane"]
    rotation = rotation_y(.4)
    shift = np.array([2., 3., 1.])
    T = make_transform(rotation, shift)
    scene["pose"] = replace(pose, T_map_from_camera_ar=T @ pose.T_map_from_camera_ar)
    normal = -rotation @ plane.normal
    scene["plane"] = replace(plane, normal=normal, offset_m=-normal @ shift,
                             support_vertices_m=(plane.support_vertices_m @ rotation.T + shift)[::-1])
    result = estimate_ground_contact(**scene)
    assert result.metric_valid
    np.testing.assert_allclose(result.ground_contact_m, rotation @ [0., 0., -5.] + shift, atol=1e-12)


@pytest.mark.parametrize("key,field,value,reason", [
    ("image", "rectification_valid", False, "IMAGE_GEOMETRY_UNAVAILABLE"),
    ("image", "width", 0, "IMAGE_GEOMETRY_UNAVAILABLE"),
    ("observation", "timestamp", stamp(800), "OBSERVATION_TIME_INVALID"),
    ("observation", "time_uncertainty_ns", None, "OBSERVATION_TIME_INVALID"),
    ("observation", "ground_visible", False, "GROUND_CONTACT_UNCONFIRMED"),
    ("observation", "ground_contact_confirmed", False, "GROUND_CONTACT_UNCONFIRMED"),
    ("observation", "ground_pixel", [320., 480.], "CONTACT_PIXEL_INVALID"),
    ("observation", "ground_pixel", [320., 240.], "RAY_NEAR_PARALLEL"),
    ("observation", "ground_pixel", [320., 100.], "INTERSECTION_INVALID"),
    ("config", "calibrated", False, "METRIC_UNCALIBRATED"),
    ("pose", "tracking_state", "PAUSED", "POSE_UNAVAILABLE"),
    ("pose", "metric_scale_valid", False, "POSE_UNAVAILABLE"),
    ("pose", "association_valid", False, "POSE_UNAVAILABLE"),
    ("pose", "timestamp", stamp(1000, "other"), "POSE_TIME_INVALID"),
    ("pose", "time_uncertainty_ns", 11_000_000, "POSE_TIME_INVALID"),
    ("plane", "ground_confirmed", False, "GROUND_PLANE_UNAVAILABLE"),
    ("plane", "tracking_state", "STOPPED", "GROUND_PLANE_UNAVAILABLE"),
    ("plane", "timestamp", stamp(700), "PLANE_TIME_INVALID"),
    ("plane", "timestamp", stamp(1001), "PLANE_TIME_INVALID"),
    ("plane", "time_uncertainty_ns", None, "PLANE_TIME_INVALID"),
    ("plane", "normal", [0., 2., 0.], "GROUND_PLANE_INVALID"),
    ("plane", "support_vertices_m", [[0, 0, 0]] * 3, "PLANE_SUPPORT_INVALID"),
])
def test_reject_unknown_evidence(scene, key, field, value, reason):
    scene[key] = replace(scene[key], **{field: value})
    result = estimate_ground_contact(**scene)
    assert result.reason == reason
    assert not result.metric_valid and result.ground_contact_m is None
    assert result.distance_m is None and result.covariance_m2 is None and result.map_ref is None
    if reason not in {"IMAGE_GEOMETRY_UNAVAILABLE", "OBSERVATION_TIME_INVALID"}:
        np.testing.assert_allclose(result.bearing_cv, [0., 0., 1.])


def test_image_and_map_epochs(scene):
    for field in ("image_id", "calibration_epoch_id", "camera_session_epoch_id", "frame_id", "pixel_space"):
        changed = replace(scene["observation"], ref=replace(scene["image"].ref, **{field: "other"}))
        assert estimate_ground_contact(**{**scene, "observation": changed}).bearing_cv is None
    for field in ("device_session_id", "ar_session_epoch_id", "map_epoch_id", "anchor_id"):
        changed = replace(scene["plane"], map_ref=replace(scene["current_map"], **{field: "other"}))
        assert estimate_ground_contact(**{**scene, "plane": changed}).reason == "GROUND_PLANE_UNAVAILABLE"


def test_covariance_gates(scene):
    for covariance, reason in [(None, "UNCERTAINTY_UNKNOWN"), (np.eye(10) * -1., "UNCERTAINTY_INVALID"),
                               (np.eye(10), "INTERSECTION_UNCERTAIN")]:
        assert estimate_ground_contact(**{**scene, "joint_covariance": covariance}).reason == reason
    covariance = np.zeros((10, 10))
    covariance[0, 0] = .3**2
    assert estimate_ground_contact(**{**scene, "joint_covariance": covariance}).reason == "POSITION_UNCERTAIN"


def test_support_boundary_and_uncertainty(scene):
    plane = scene["plane"]
    # The point is 1 cm from an edge, and its 3-sigma ellipse crosses it.
    vertices = plane.support_vertices_m.copy()
    vertices[0:2, 2] = -5.01
    covariance = np.zeros((10, 10))
    covariance[2, 2] = .01**2
    scene["plane"] = replace(plane, support_vertices_m=vertices)
    assert estimate_ground_contact(**{**scene, "joint_covariance": covariance}).reason == "OUTSIDE_TRUSTED_SUPPORT"
    vertices[0:2, 2] = -4.9
    assert estimate_ground_contact(**scene).reason == "OUTSIDE_TRUSTED_SUPPORT"
    scene["plane"] = replace(plane, support_vertices_m=plane.support_vertices_m[[0, 2, 1, 3]])
    assert estimate_ground_contact(**scene).reason == "PLANE_SUPPORT_INVALID"


def test_analytic_jacobian_against_independent_finite_difference():
    C = np.array([.2, 1.5, .4])
    r = np.array([.1, -.3, -1.]); r /= np.linalg.norm(r)
    n = np.array([.1, 1., .2]); n /= np.linalg.norm(n)
    p = np.r_[C, r, n, -.1]
    _, _, J = intersection_and_jacobian(C, r, n, p[-1])

    def solve(v):
        C, r, n, offset = v[:3], v[3:6], v[6:9], v[9]
        return C - r * ((n @ C + offset) / (n @ r))

    eps = 1e-6
    numeric = np.column_stack([(solve(p + eps * e) - solve(p - eps * e)) / (2 * eps)
                               for e in np.eye(10)])
    np.testing.assert_allclose(J, numeric, rtol=1e-7, atol=1e-8)
    # Include correlation between origin x and ray x, then compare empirical covariance.
    rng = np.random.default_rng(123)
    A = np.eye(10) * 1e-4
    A[3, 0] = 4e-5
    perturbations = rng.normal(size=(40_000, 10)) @ A.T
    samples = np.array([solve(p + perturbation) for perturbation in perturbations])
    predicted = J @ A @ A.T @ J.T
    np.testing.assert_allclose(np.diag(np.cov(samples, rowvar=False)), np.diag(predicted), rtol=.04)


def test_cropped_scaled_intrinsics_preserve_ray(scene):
    K = scene["image"].K
    pixel = np.array([320., 390.])
    H = np.array([[.5, 0., -20.], [0., .75, -15.], [0., 0., 1.]])
    np.testing.assert_allclose(pixel_ray_cv(pixel, K), pixel_ray_cv((H @ np.r_[pixel, 1.])[:2], H @ K))
