from dataclasses import replace
import math

import numpy as np
import pytest
from scipy.spatial.transform import Rotation

from algorithms.guidance import (FilterConfig, GuidanceConfig, GuidanceController, GuidanceSample,
                                 GuidanceTarget, HysteresisConfig, MapRef, PlanRef)
from algorithms.guidance.filtering import Hysteresis, OneEuro
from algorithms.spatial.geometry import make_transform, rotation_y


BASE = 9_000_000_000_000_000
MS = 1_000_000
PLAN = PlanRef('session', 'plan', 1, 'step', 'device', 1, 1)
MAP = MapRef('device', 'device-session', 'ar-1', 'map-1', 'anchor')


def stamp(ms, clock='boot'):
    return {'ns': str(BASE + ms * MS), 'domain': 'DEVICE_MONOTONIC', 'clock_id': clock}


def config(**kwargs):
    # Arbitrary synthetic thresholds, not PoC-02 calibration.
    c = GuidanceConfig(HysteresisConfig(.2, .1), HysteresisConfig(.2, .1),
                       FilterConfig(1., 0., 1.), FilterConfig(1., 0., 1.),
                       200 * MS, 150 * MS, 100 * MS, 80 * MS, True)
    return replace(c, **kwargs)


def target(**kwargs):
    t = GuidanceTarget(PLAN, stamp(2000), map_ref=MAP, T_map_from_target_ar=np.eye(4),
                       movement_supported=True, required_conditions=('pose', 'composition', 'light'))
    return replace(t, **kwargs)


def sample(ms, *, position=(0, 0, 0), rotation=None, **kwargs):
    s = GuidanceSample(PLAN, f'f{ms}', stamp(ms), stamp(ms), 'cam-1', 'cal-1',
                       map_ref=MAP, T_map_from_current_ar=make_transform(
                           np.eye(3) if rotation is None else rotation, position),
                       up_map=np.array([0., 1., 0.]), tracking_state='TRACKING',
                       metric_valid=True, pose_associated=True, movement_confirmed=True,
                       stable=True, user_authorized=True,
                       conditions={'pose': True, 'composition': True, 'light': True})
    return replace(s, **kwargs)


def assert_stopped(feedback, reason):
    assert feedback.reason == reason
    assert feedback.translation is None and feedback.rotation_vector_rad is None
    assert feedback.readiness is None and feedback.continuous_valid_ns == 0


def test_one_euro_real_dt_and_derivative_lowpass():
    f = OneEuro(FilterConfig(1., 0., 2.))
    f.update([0, 0, 0])
    dt = .03
    a = 1 / (1 + 1 / (2 * math.pi * dt))
    np.testing.assert_allclose(f.update([1, 0, 0], dt), [a, 0, 0])
    dt = .19
    a2 = 1 / (1 + 1 / (2 * math.pi * dt))
    np.testing.assert_allclose(f.update([1, 0, 0], dt), [a + a2 * (1-a), 0, 0])
    fast = OneEuro(FilterConfig(1., .5, 2.))
    fast.update([0, 0, 0])
    dt = .03
    derivative = (1 / dt) / (1 + 1 / (4 * math.pi * dt))
    cutoff = 1 + .5 * derivative
    expected = 1 / (1 + 1 / (2 * math.pi * cutoff * dt))
    assert fast.update([1, 0, 0], dt)[0] == pytest.approx(expected)
    with pytest.raises(ValueError):
        f.update([1, 0, 0], 0)
    f.reset()
    np.testing.assert_array_equal(f.update([3, 2, 1]), [3, 2, 1])


def test_so3_filter_wrap_does_not_average_through_zero():
    f = OneEuro(FilterConfig(1, .1, 1), rotation=True)
    f.update([0, math.radians(179), 0])
    result = f.update([0, math.radians(-179), 0], .1)
    assert np.linalg.norm(result) > math.radians(178)


def test_hysteresis_boundaries_and_jitter():
    h = Hysteresis(HysteresisConfig(.2, .1))
    assert [h.update(v) for v in [.15, .2, .19, .11, .1, .15, .2]] == [False, True, True, True, False, False, True]
    with pytest.raises(ValueError):
        HysteresisConfig(.1, .1)


def test_advisory_translation_rotation_separate():
    controller = GuidanceController(config())
    f = controller.update(target(), sample(0, position=(-1, -.5, 0), rotation=rotation_y(.4)))
    assert f.translation.bearing_rad > 0 and f.translation.height_m == pytest.approx(.5)
    np.testing.assert_allclose(f.rotation_vector_rad, [0, -.4, 0], atol=1e-12)
    assert f.readiness is None


def test_ready_uses_continuous_time_and_contract_fields():
    c = GuidanceController(config())
    t = target()
    assert c.update(t, sample(0)).continuous_valid_ns == 0
    assert c.update(t, sample(70)).continuous_valid_ns == 70 * MS
    assert c.update(t, sample(199)).readiness is None
    f = c.update(t, sample(200))
    assert f.state == 'REACHED' and f.continuous_valid_ns == 200 * MS
    r = f.readiness
    assert (r.plan_id, r.plan_revision, r.step_id, r.device_id, r.authority_epoch) == ('plan', 1, 'step', 'device', 1)
    assert r.timestamp == stamp(200) and r.valid_until == stamp(280) and r.observed_frame_id == 'f200'
    assert set(r.valid_conditions) == {'position', 'rotation', 'pose', 'composition', 'light', 'stable', 'user_authorized'}


@pytest.mark.parametrize('changes', [{'stable': False}, {'user_authorized': False}, {'conditions': {'pose': True}},
    {'conditions': {'pose': False, 'composition': True, 'light': True}}])
def test_missing_condition_resets_continuous_hold(changes):
    c, t = GuidanceController(config()), target()
    c.update(t, sample(0))
    c.update(t, sample(100))
    assert c.update(t, sample(150, **changes)).continuous_valid_ns == 0
    assert c.update(t, sample(200)).continuous_valid_ns == 0
    assert c.update(t, sample(300)).readiness is None
    assert c.update(t, sample(400)).readiness is not None


@pytest.mark.parametrize('changes,reason', [({'tracking_state': 'PAUSED'}, 'tracking_lost'),
    ({'map_ref': replace(MAP, map_epoch_id='map-2')}, 'map_epoch_or_anchor_mismatch'),
    ({'map_ref': replace(MAP, anchor_id='other')}, 'map_epoch_or_anchor_mismatch'),
    ({'map_ref': replace(MAP, ar_session_epoch_id='ar-2')}, 'map_epoch_or_anchor_mismatch'),
    ({'map_ref': replace(MAP, device_session_id='other')}, 'map_epoch_or_anchor_mismatch'),
    ({'cancelled': True}, 'cancelled')])
def test_hard_invalidation_requires_replan(changes, reason):
    c, t = GuidanceController(config()), target()
    c.update(t, sample(0, position=(-1, 0, 0)))
    assert_stopped(c.update(t, sample(50, **changes)), reason)
    assert_stopped(c.update(t, sample(100)), 'replan_required')
    new = replace(PLAN, plan_revision=2)
    assert_stopped(c.update(target(plan=new), sample(150, plan=new)), 'target_changed')
    f = c.update(target(plan=new), sample(200, plan=new, position=(1, 0, 0)))
    assert f.translation.bearing_rad == pytest.approx(-math.pi / 2)


def test_invalidation_event_with_duplicate_frame_still_requires_replan():
    c, t = GuidanceController(config()), target()
    c.update(t, sample(0, position=(-1, 0, 0)))
    assert_stopped(c.update(t, sample(0, tracking_state='PAUSED')), 'tracking_lost')
    assert_stopped(c.update(t, sample(50)), 'replan_required')


@pytest.mark.parametrize('changes,reason', [({'metric_valid': False}, 'metric_unavailable'),
    ({'pose_associated': False}, 'metric_unavailable'), ({'up_map': None}, 'invalid_gravity'),
    ({'T_map_from_current_ar': np.zeros((4,4))}, 'invalid_pose'),
    ({'movement_confirmed': False}, 'movement_not_confirmed_or_supported'),
    ({'plan': replace(PLAN, authority_epoch=2)}, 'plan_mismatch')])
def test_invalid_sample_clears_filter_and_hold(changes, reason):
    c, t = GuidanceController(config()), target()
    c.update(t, sample(0, position=(-1, 0, 0)))
    assert_stopped(c.update(t, sample(50, **changes)), reason)
    f = c.update(t, sample(100, position=(1, 0, 0)))
    assert f.translation.bearing_rad == pytest.approx(-math.pi/2)
    assert f.continuous_valid_ns == 0


@pytest.mark.parametrize('changes', [{'camera_session_epoch_id': 'cam-2'}, {'calibration_epoch_id': 'cal-2'}])
def test_camera_and_calibration_epoch_change(changes):
    c, t = GuidanceController(config()), target()
    c.update(t, sample(0))
    c.update(t, sample(100))
    assert_stopped(c.update(t, sample(150, **changes)), 'target_changed')
    assert c.update(t, sample(200, **changes)).continuous_valid_ns == 0


def test_changed_target_pose_clears_filter_and_suppresses_first_frame():
    c, t = GuidanceController(config()), target()
    c.update(t, sample(0, position=(-1, 0, 0)))
    new = replace(t, T_map_from_target_ar=make_transform(np.eye(3), [-2, 0, 0]))
    assert_stopped(c.update(new, sample(50, position=(-1, 0, 0))), 'target_changed')
    assert c.update(new, sample(100, position=(-1, 0, 0))).translation.bearing_rad == pytest.approx(-math.pi/2)


def test_gap_duplicate_stale_future_and_clock():
    c, t = GuidanceController(config()), target()
    c.update(t, sample(0))
    assert_stopped(c.update(t, sample(151)), 'sample_gap')
    assert c.update(t, sample(180)).continuous_valid_ns == 0
    assert_stopped(c.update(t, sample(180)), 'duplicate_or_out_of_order')
    assert_stopped(c.update(t, sample(170, now=stamp(190))), 'duplicate_or_out_of_order')
    assert_stopped(c.update(t, sample(200, now=stamp(300))), 'expired_or_future')
    assert_stopped(c.update(t, sample(301, now=stamp(300))), 'expired_or_future')
    assert_stopped(c.update(t, sample(400, now=stamp(400, 'other'))), 'invalid_clock')
    assert_stopped(c.update(t, sample(2000)), 'expired_or_future')


def test_clock_restart_requires_replan():
    c, t = GuidanceController(config()), target()
    c.update(t, sample(0))
    assert_stopped(c.update(replace(t, deadline=stamp(2000, 'new')),
                            sample(50, timestamp=stamp(50, 'new'), now=stamp(50, 'new'))), 'clock_changed')


def test_now_regression_invalidates_current_plan():
    c, t = GuidanceController(config()), target()
    c.update(t, sample(0, now=stamp(90)))
    assert_stopped(c.update(t, sample(50, now=stamp(60))), 'monotonic_time_regression')
    assert_stopped(c.update(t, sample(100)), 'replan_required')


def test_expired_frame_still_establishes_monotonic_now():
    c, t = GuidanceController(config()), target()
    assert_stopped(c.update(t, sample(0, now=stamp(100))), 'expired_or_future')
    assert_stopped(c.update(t, sample(50, now=stamp(70))), 'monotonic_time_regression')


def test_no_old_reverse_or_near_pi_instruction():
    c, t = GuidanceController(config()), target()
    c.update(t, sample(0, position=(-1, 0, 0)))
    assert_stopped(c.update(t, sample(10, position=(1, 0, 0))), 'direction_reversal')
    assert c.update(t, sample(20, position=(1, 0, 0))).translation.bearing_rad < 0
    c.reset()
    f = c.update(t, sample(0, rotation=rotation_y(math.pi)))
    assert f.angular_error_rad == pytest.approx(math.pi) and f.rotation_vector_rad is None and f.readiness is None
    c.reset()
    c.update(t, sample(0, rotation=rotation_y(math.radians(179))))
    assert_stopped(c.update(t, sample(10, rotation=rotation_y(math.radians(-179)))), 'direction_reversal')


def test_unsupported_or_uncalibrated_geometry_and_vertical_heading():
    assert_stopped(GuidanceController(config(metric_guidance_enabled=False)).update(target(), sample(0)), 'metric_unavailable')
    assert_stopped(GuidanceController(config()).update(target(movement_supported=False), sample(0)), 'movement_not_confirmed_or_supported')
    vertical = Rotation.from_euler('x', 90, degrees=True).as_matrix()
    assert_stopped(GuidanceController(config()).update(target(), sample(0, position=(1, 0, 0), rotation=vertical)), 'horizontal_heading_unavailable')


def test_2d_capture_independent_of_tracking_and_observe_no_shutter_readiness():
    c = GuidanceController(config(metric_guidance_enabled=False))
    t = target(mode='2D', map_ref=None, T_map_from_target_ar=None)
    for ms in (0, 100, 200):
        f = c.update(t, sample(ms, tracking_state='PAUSED', metric_valid=False, map_ref=None))
    assert f.readiness is not None and f.translation is None and f.rotation_vector_rad is None
    assert 'position' not in f.readiness.valid_conditions
    c.reset()
    t = replace(t, action_type='OBSERVE')
    for ms in (0, 100, 200):
        f = c.update(t, sample(ms, user_authorized=False))
    assert f.state == 'REACHED' and f.readiness is None


def test_raw_arrival_does_not_allow_lagging_readiness_or_stale_movement():
    c, t = GuidanceController(config()), target()
    c.update(t, sample(0, position=(-1, 0, 0)))
    f = c.update(t, sample(100))
    assert f.translation is None and f.readiness is None and f.reason == 'conditions_pending'


@pytest.mark.parametrize('previous,current', [((-1, -1, 0), (0, -1, 0)),
                                             ((-1, -1, 0), (-1, 0, 0))])
def test_no_stale_translation_component(previous, current):
    c, t = GuidanceController(config()), target()
    c.update(t, sample(0, position=previous))
    assert_stopped(c.update(t, sample(50, position=current)), 'stale_translation_component')
    f = c.update(t, sample(100, position=current))
    assert f.translation is not None
    if current[0] == 0:
        assert f.translation.bearing_rad is None
    else:
        assert f.translation.height_m == 0


def test_readiness_expiry_uses_source_timestamp():
    c, t = GuidanceController(config()), target(deadline=stamp(250))
    c.update(t, sample(0))
    c.update(t, sample(100))
    f = c.update(t, sample(200, now=stamp(220)))
    assert f.readiness.valid_until == stamp(250)
    c.reset()
    t = target()
    c.update(t, sample(0))
    c.update(t, sample(100))
    assert_stopped(c.update(t, sample(200, now=stamp(280))), 'readiness_expired')
