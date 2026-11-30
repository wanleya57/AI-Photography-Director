import math

import numpy as np
import pytest
from scipy.spatial.transform import Rotation

from algorithms.guidance.geometry import local_rotation_error, pose_errors, translation_error
from algorithms.spatial.geometry import make_transform, rotation_x, rotation_y


@pytest.mark.parametrize("pitch", [-1.3, 0., 1.3])
@pytest.mark.parametrize("roll", [-0.7, 0., 0.7])
def test_gravity_heading_ignores_camera_pitch_and_roll(pitch, roll):
    r = rotation_x(pitch) @ Rotation.from_rotvec([0., 0., roll]).as_matrix()
    error = translation_error(r, [1., .7, -2.], [0., 1., 0.])
    assert error.horizontal_m == pytest.approx(math.sqrt(5))
    assert error.height_m == pytest.approx(.7)
    assert error.bearing_rad == pytest.approx(math.atan2(1, 2))


@pytest.mark.parametrize("delta,expected", [([1, 0, 0], math.pi / 2),
    ([-1, 0, 0], -math.pi / 2), ([0, 0, -1], 0), ([0, 0, 1], math.pi)])
def test_cardinal_bearings(delta, expected):
    error = translation_error(np.eye(3), delta, [0, 1, 0])
    assert abs(error.bearing_rad) == pytest.approx(abs(expected))
    if abs(expected) != math.pi:
        assert error.bearing_rad == pytest.approx(expected)


def test_degenerate_gravity_and_heading():
    assert translation_error(np.eye(3), [0, 1, 0], [0, 1, 0]).bearing_rad is None
    assert translation_error(rotation_x(math.pi / 2), [1, 0, 0], [0, 1, 0]).bearing_rad is None
    for up in ([0, 0, 0], [0, float('nan'), 0], None):
        error = translation_error(np.eye(3), [1, 0, 0], up)
        assert error.bearing_rad is None and error.height_m is None and error.horizontal_m is None


def test_rotation_is_local_and_sign_equivalent():
    current = Rotation.from_euler('xyz', [0.4, 0.7, -0.3])
    local = Rotation.from_rotvec([0.2, -0.1, 0.3])
    target = current * local
    for a in (-1, 1):
        for b in (-1, 1):
            np.testing.assert_allclose(local_rotation_error(a * current.as_quat(), b * target.as_quat()),
                                       local.as_rotvec(), atol=1e-12)
    np.testing.assert_allclose(local_rotation_error(current.as_quat(), -current.as_quat()), 0, atol=1e-12)


@pytest.mark.parametrize("degrees", [-181, -179, 179, 180, 181, 359])
def test_shortest_arc(degrees):
    target = Rotation.from_euler('y', degrees, degrees=True)
    vec = local_rotation_error([0, 0, 0, 1], target.as_quat())
    assert np.linalg.norm(vec) <= math.pi
    np.testing.assert_allclose(Rotation.from_rotvec(vec).as_matrix(), target.as_matrix(), atol=1e-12)


def test_map_rigid_change_invariance():
    rng = np.random.default_rng(102711)
    for _ in range(100):
        current = make_transform(Rotation.random(random_state=rng).as_matrix(), rng.normal(size=3))
        target = make_transform(Rotation.random(random_state=rng).as_matrix(), rng.normal(size=3))
        change = make_transform(Rotation.random(random_state=rng).as_matrix(), rng.normal(size=3))
        up = np.array([0., 1., 0.])
        a, ar = pose_errors(current, target, up)
        b, br = pose_errors(change @ current, change @ target, change[:3, :3] @ up)
        np.testing.assert_allclose([a.distance_m, a.horizontal_m, a.height_m, a.bearing_rad],
                                   [b.distance_m, b.horizontal_m, b.height_m, b.bearing_rad], atol=1e-12)
        np.testing.assert_allclose(ar, br, atol=1e-12)


def test_invalid_pose_and_quaternion_rejected():
    with pytest.raises(ValueError):
        pose_errors(np.zeros((4, 4)), np.eye(4), [0, 1, 0])
    with pytest.raises(ValueError):
        local_rotation_error([0, 0, 0, 0], [0, 0, 0, 1])
