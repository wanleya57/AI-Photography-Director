"""Audit optional PoC-02 plane and anchor evidence without requiring physical truth."""

import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path

import numpy as np

from algorithms.spatial.geometry import make_transform, quaternion_to_rotation, relative_transform
from experiments.demos.spatial.s06_ground_contact.evaluate_poc02 import read_samples


def _transform(pose):
    return make_transform(quaternion_to_rotation(pose['quaternion_xyzw']), pose['translation_m'])


def _rotation_angle(rotation):
    skew = np.array([rotation[2, 1] - rotation[1, 2], rotation[0, 2] - rotation[2, 0],
                     rotation[1, 0] - rotation[0, 1]])
    return float(np.arctan2(np.linalg.norm(skew) / 2, (np.trace(rotation) - 1) / 2))


def _pose_delta(before, after):
    delta = relative_transform(before, after)
    return {'translation_m': float(np.linalg.norm(delta[:3, 3])),
            'rotation_deg': float(np.degrees(_rotation_angle(delta[:3, :3])))}


def common_mode_pose_change(previous_camera, previous_anchor, camera, anchor):
    """Compare two sampled poses under a fixed previous Anchor-relative camera pose."""
    predicted = anchor @ relative_transform(previous_anchor, previous_camera)
    return {'camera_world_delta': _pose_delta(previous_camera, camera),
            'anchor_world_delta': _pose_delta(previous_anchor, anchor),
            'anchor_predicted_camera_delta': _pose_delta(previous_camera, predicted),
            'camera_prediction_residual': _pose_delta(predicted, camera)}


def _anchor_plane_equations(planes, anchor, camera):
    """Reconstruct oriented plane equations from world poses, independently of device-local poses."""
    equations = {}
    verified = 0
    for pid, plane in planes.items():
        recorded = 'equation_anchor' in plane
        if anchor is None or plane.get('tracking') != 'TRACKING' or 'center_world' not in plane:
            if recorded:
                raise ValueError('Anchor plane equation without tracking geometry')
            continue
        local = relative_transform(anchor, _transform(plane['center_world']))
        normal = local[:3, 1]
        offset = -float(normal @ local[:3, 3])
        signed = None if camera is None else float(normal @ camera[:3, 3]) + offset
        equation = {'normal_xyz': normal.tolist(), 'offset_m': offset, 'camera_signed_distance_m': signed}
        if 'center_anchor' in plane:
            device_local = _transform(plane['center_anchor'])
            if (np.linalg.norm(local[:3, 3] - device_local[:3, 3]) > 1e-4 or
                    _rotation_angle(local[:3, :3].T @ device_local[:3, :3]) > 1e-4):
                raise ValueError('Anchor plane center transform mismatch')
        if recorded:
            device = plane['equation_anchor']
            if not isinstance(device, dict) or device.keys() != equation.keys():
                raise ValueError('Malformed anchor plane equation')
            for key, expected in equation.items():
                value = device[key]
                if expected is None:
                    if value is not None:
                        raise ValueError('Anchor plane equation mismatch')
                    continue
                values = value if key == 'normal_xyz' else [value]
                target = expected if key == 'normal_xyz' else [expected]
                if (not isinstance(values, list) or len(values) != len(target) or
                        any(type(v) not in (int, float) for v in values) or
                        not np.allclose(values, target, atol=1e-4, rtol=0)):
                    raise ValueError('Anchor plane equation mismatch')
            verified += 1
        if plane.get('type') == 'HORIZONTAL_UPWARD_FACING' and _plane_root(pid, planes) == pid:
            equations[pid] = equation
    return equations, verified


def _plane_stability(observations):
    first = np.asarray(observations[0]['normal_xyz'])
    offsets = [eq['offset_m'] for eq in observations]
    signed = [eq['camera_signed_distance_m'] for eq in observations if eq['camera_signed_distance_m'] is not None]
    angles = [np.degrees(np.arctan2(np.linalg.norm(np.cross(first, eq['normal_xyz'])),
                                    first @ eq['normal_xyz'])) for eq in observations]
    return {'observations': len(observations), 'offset_min_m': min(offsets), 'offset_max_m': max(offsets),
            'offset_span_m': max(offsets) - min(offsets), 'max_normal_change_from_first_deg': float(max(angles)),
            'camera_signed_distance_span_m': max(signed) - min(signed) if signed else None}


def _plane_root(pid, planes):
    visited = set()
    while pid is not None and pid not in visited and pid in planes:
        visited.add(pid)
        parent = planes[pid].get('subsumed_by')
        if parent is None:
            return pid
        pid = parent
    return None


def reference_plane_policy(row, diagnostic, planes):
    """Replay the fixed reference-plane policy using only same-frame evidence."""
    reference = diagnostic.get('anchor_source_plane_id')
    root = _plane_root(reference, planes)
    state = planes.get(root, {})
    hits = [(hit['index'], _plane_root(hit.get('x_plane_id'), planes))
            for hit in row['hit_candidates'] if hit['reason'] == 'ELIGIBLE']
    roots = sorted({pid for _, pid in hits if pid is not None})
    match = next((index for index, pid in hits if pid is not None and pid == root), None)
    if reference is None:
        status = 'NO_REFERENCE'
    elif not diagnostic.get('anchor_reference_continuity_confirmed', False):
        status = 'REFERENCE_CONTINUITY_LOST'
    elif state.get('tracking') != 'TRACKING' or state.get('type') != 'HORIZONTAL_UPWARD_FACING':
        status = 'REFERENCE_UNAVAILABLE'
    elif any(pid is None or planes[pid].get('tracking') != 'TRACKING' or
             planes[pid].get('type') != 'HORIZONTAL_UPWARD_FACING' for _, pid in hits):
        status = 'UNRESOLVED_CANDIDATE'
    elif match is None:
        status = 'REFERENCE_NOT_IN_HIT'
    elif len(roots) > 1:
        status = 'AMBIGUOUS_REFERENCE_HIT'
    else:
        status = 'REFERENCE_MATCH'
    return {'status': status, 'reference_root_id': root,
            'eligible_root_ids': roots, 'reference_hit_index': match}


def audit(rows):
    sessions = defaultdict(list)
    for row in rows:
        sessions[row['ar_session_epoch_id']].append(row)
    result = {}
    for epoch, samples in sessions.items():
        events = Counter()
        selected = Counter()
        heights = defaultdict(list)
        anchors = set()
        anchor_sources = set()
        errors = []
        translation_errors = []
        rotation_errors = []
        covered = 0
        valid = 0
        anchor_available = 0
        reference_continuous = 0
        policy_counts = Counter()
        policy_verified = 0
        eligible_height_spreads = []
        inventory_height_spreads = []
        plane_observations = defaultdict(list)
        plane_frames = set()
        equations_verified = 0
        pose_pairs = []
        previous_pose_sample = None
        for row in samples:
            d = row.get('x_spatial_diagnostic')
            if d is None:
                previous_pose_sample = None
                if 'x_spatial_diagnostic_error' in row:
                    errors.append({'sample_id': row['sample_id'], 'reason': row['x_spatial_diagnostic_error']})
                continue
            covered += 1
            try:
                if d['version'] != 1 or d['ar_frame_ns'] != row['ar_frame_ns']:
                    raise ValueError('Diagnostic frame mismatch')
                planes = {p['id']: p for p in d['planes']}
                if len(planes) != len(d['planes']):
                    raise ValueError('Duplicate plane identity')
                expected = None
                if d['selection_observed']:
                    index = row['selected_hit_index']
                    expected = None if index is None else row['hit_candidates'][index]['x_plane_id']
                    if expected != d['selected_plane_id']:
                        raise ValueError('Selected plane mismatch')
                    if expected is not None and expected not in planes:
                        raise ValueError('Selected plane missing from inventory')
                distances = {}
                for pid, plane in planes.items():
                    if 'distance_camera_m' in plane:
                        distance = float(plane['distance_camera_m'])
                        if not np.isfinite(distance) or distance < 0:
                            raise ValueError('Invalid plane distance')
                        distances[pid] = distance
                counts = d['event_counts_since_previous_snapshot']
                if any(type(n) is not int or n < 0 for n in counts.values()):
                    raise ValueError('Invalid diagnostic event count')
                anchor_key = (d['map_epoch_id'], d['anchor_id'])
                if (anchor_key[0] is None) != (anchor_key[1] is None):
                    raise ValueError('Incomplete anchor identity')
                if anchors and anchor_key not in anchors:
                    raise ValueError('Anchor identity changed within session')
                source = d.get('anchor_source_plane_id')
                if 'anchor_source_plane_id' in d:
                    if (source is None) != (anchor_key[1] is None):
                        raise ValueError('Incomplete anchor source identity')
                    if source is not None and (not isinstance(source, str) or not source):
                        raise ValueError('Invalid anchor source identity')
                    if anchor_sources and source not in anchor_sources:
                        raise ValueError('Anchor source plane changed within session')
                continuous = d.get('anchor_reference_continuity_confirmed', False)
                if continuous and (d.get('anchor_tracking_interrupted') or d['camera_anchor'] is None):
                    raise ValueError('Invalid anchor reference continuity')
                if not continuous and d.get('anchor_reference_delta') is not None:
                    raise ValueError('Reference delta without confirmed continuity')
                residual = None
                camera = None
                anchor = None
                predicted = None
                policy = None
                eligible_spread = None
                inventory_spread = None
                if 'reference_plane_policy' in d and not (
                        d['selection_observed'] and 'anchor_source_plane_id' in d):
                    raise ValueError('Reference plane policy without selection evidence')
                if d['selection_observed'] and 'anchor_source_plane_id' in d:
                    policy = reference_plane_policy(row, d, planes)
                    if ('reference_plane_policy' in d and
                            json.dumps(d['reference_plane_policy'], sort_keys=True) !=
                            json.dumps(policy, sort_keys=True)):
                        raise ValueError('Reference plane policy mismatch')
                    # Signed world Y of independent upward planes, deduplicated by root.
                    root_heights = {
                        pid: float(plane['center_world']['translation_m'][1])
                        for pid, plane in planes.items()
                        if _plane_root(pid, planes) == pid and
                        plane.get('tracking') == 'TRACKING' and
                        plane.get('type') == 'HORIZONTAL_UPWARD_FACING' and 'center_world' in plane
                    }
                    if not np.isfinite(list(root_heights.values())).all():
                        raise ValueError('Invalid plane world height')
                    if len(root_heights) > 1:
                        inventory_spread = max(root_heights.values()) - min(root_heights.values())
                    eligible_heights = [root_heights[pid] for pid in policy['eligible_root_ids']
                                        if pid in root_heights]
                    if len(eligible_heights) > 1:
                        eligible_spread = max(eligible_heights) - min(eligible_heights)
                if d['camera_anchor'] is not None:
                    if (anchor_key[1] is None or d['anchor_tracking'] != 'TRACKING' or
                            d['camera_tracking'] != 'TRACKING'):
                        raise ValueError('Relative pose without tracking')
                    f = row['processing_frame']
                    camera = _transform({'translation_m': f['camera_translation_world_m'],
                                         'quaternion_xyzw': f['camera_quaternion_world_xyzw']})
                    anchor = _transform(d['anchor_world'])
                    predicted = relative_transform(anchor, camera)
                    actual = _transform(d['camera_anchor'])
                    translation_error = float(np.linalg.norm(predicted[:3, 3] - actual[:3, 3]))
                    rotation = predicted[:3, :3].T @ actual[:3, :3]
                    rotation_error = _rotation_angle(rotation)
                    if not np.isfinite([translation_error, rotation_error]).all():
                        raise ValueError('Non-finite SE(3) residual')
                    residual = (translation_error, rotation_error)
                elif d.get('anchor_tracking') == 'TRACKING' and d.get('anchor_world') is not None:
                    anchor = _transform(d['anchor_world'])
                equations, verified = _anchor_plane_equations(planes, anchor, predicted)
                current_pose_sample = None
                pair = None
                if continuous and camera is not None:
                    ns = int(d['ar_frame_ns'])
                    current_pose_sample = (ns, camera, anchor)
                    if previous_pose_sample is not None and ns > previous_pose_sample[0]:
                        pair = common_mode_pose_change(*previous_pose_sample[1:], camera, anchor)
                        pair['delta_ns'] = ns - previous_pose_sample[0]
                # Only aggregate a record after all of its evidence has been validated.
                valid += 1
                if d['selection_observed']:
                    selected[str(expected)] += 1
                for pid, distance in distances.items():
                    heights[pid].append(distance)
                events.update(counts)
                if anchor_key[1] is not None:
                    anchors.add(anchor_key)
                    if source is not None:
                        anchor_sources.add(source)
                if residual is not None:
                    anchor_available += 1
                    translation_errors.append(residual[0])
                    rotation_errors.append(residual[1])
                reference_continuous += int(continuous)
                equations_verified += verified
                if current_pose_sample is not None and current_pose_sample[0] not in plane_frames:
                    plane_frames.add(current_pose_sample[0])
                    for pid, equation in equations.items():
                        plane_observations[pid].append(equation)
                if pair is not None:
                    pose_pairs.append(pair)
                previous_pose_sample = current_pose_sample
                if policy is not None:
                    policy_counts[policy['status']] += 1
                    policy_verified += int('reference_plane_policy' in d)
                    if eligible_spread is not None:
                        eligible_height_spreads.append(eligible_spread)
                    if inventory_spread is not None:
                        inventory_height_spreads.append(inventory_spread)
            except (ValueError, TypeError, KeyError, IndexError, AttributeError) as exc:
                previous_pose_sample = None
                errors.append({'sample_id': row['sample_id'], 'reason': str(exc)})
        result[epoch] = {
            'total_samples': len(samples), 'diagnostic_samples': covered,
            'valid_diagnostic_samples': valid,
            'anchor_relative_samples': anchor_available,
            'anchor_reference_continuous_samples': reference_continuous,
            'reference_plane_policy_counts': dict(policy_counts),
            'device_policy_verified_samples': policy_verified,
            'max_eligible_plane_height_spread_m': max(eligible_height_spreads, default=None),
            'max_inventory_plane_height_spread_m': max(inventory_height_spreads, default=None),
            'device_anchor_plane_equations_verified': equations_verified,
            'anchor_root_plane_stability': {pid: _plane_stability(observations)
                                            for pid, observations in plane_observations.items()},
            'sampled_pose_change': {'pairs': len(pose_pairs),
                                    'max_delta_ns': max((p['delta_ns'] for p in pose_pairs), default=None),
                                    'maxima': {key: {unit: max(p[key][unit] for p in pose_pairs)
                                                     for unit in ('translation_m', 'rotation_deg')}
                                               for key in ('camera_world_delta', 'anchor_world_delta',
                                                           'anchor_predicted_camera_delta', 'camera_prediction_residual')}
                                    if pose_pairs else {}},
            'anchor_ids': sorted(anchors), 'selected_plane_counts': dict(selected),
            'plane_distance_m': {pid: {'count': len(v), 'min': min(v), 'max': max(v)}
                                 for pid, v in heights.items()},
            'event_counts': dict(events), 'errors': errors,
            'max_relative_translation_residual_m': max(translation_errors, default=None),
            'max_relative_rotation_residual_rad': max(rotation_errors, default=None),
            'metric_calibrated': False,
        }
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('samples', type=Path)
    parser.add_argument('--out', type=Path)
    args = parser.parse_args()
    report = json.dumps(audit(read_samples(args.samples).values()), indent=2, allow_nan=False)
    if args.out:
        args.out.write_text(report + '\n', encoding='utf-8')
    print(report)


if __name__ == '__main__':
    main()
