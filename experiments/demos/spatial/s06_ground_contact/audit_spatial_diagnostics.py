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
        errors = []
        translation_errors = []
        rotation_errors = []
        covered = 0
        valid = 0
        anchor_available = 0
        reference_continuous = 0
        for row in samples:
            d = row.get('x_spatial_diagnostic')
            if d is None:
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
                continuous = d.get('anchor_reference_continuity_confirmed', False)
                if continuous and (d.get('anchor_tracking_interrupted') or d['camera_anchor'] is None):
                    raise ValueError('Invalid anchor reference continuity')
                if not continuous and d.get('anchor_reference_delta') is not None:
                    raise ValueError('Reference delta without confirmed continuity')
                residual = None
                if d['camera_anchor'] is not None:
                    if (anchor_key[1] is None or d['anchor_tracking'] != 'TRACKING' or
                            d['camera_tracking'] != 'TRACKING'):
                        raise ValueError('Relative pose without tracking')
                    f = row['processing_frame']
                    camera = _transform({'translation_m': f['camera_translation_world_m'],
                                         'quaternion_xyzw': f['camera_quaternion_world_xyzw']})
                    predicted = relative_transform(_transform(d['anchor_world']), camera)
                    actual = _transform(d['camera_anchor'])
                    translation_error = float(np.linalg.norm(predicted[:3, 3] - actual[:3, 3]))
                    rotation = predicted[:3, :3].T @ actual[:3, :3]
                    skew = np.array([rotation[2, 1] - rotation[1, 2], rotation[0, 2] - rotation[2, 0],
                                     rotation[1, 0] - rotation[0, 1]])
                    rotation_error = float(np.arctan2(np.linalg.norm(skew) / 2, (np.trace(rotation) - 1) / 2))
                    if not np.isfinite([translation_error, rotation_error]).all():
                        raise ValueError('Non-finite SE(3) residual')
                    residual = (translation_error, rotation_error)
                # Only aggregate a record after all of its evidence has been validated.
                valid += 1
                if d['selection_observed']:
                    selected[str(expected)] += 1
                for pid, distance in distances.items():
                    heights[pid].append(distance)
                events.update(counts)
                if anchor_key[1] is not None:
                    anchors.add(anchor_key)
                if residual is not None:
                    anchor_available += 1
                    translation_errors.append(residual[0])
                    rotation_errors.append(residual[1])
                reference_continuous += int(continuous)
            except (ValueError, TypeError, KeyError, IndexError, AttributeError) as exc:
                errors.append({'sample_id': row['sample_id'], 'reason': str(exc)})
        result[epoch] = {
            'total_samples': len(samples), 'diagnostic_samples': covered,
            'valid_diagnostic_samples': valid,
            'anchor_relative_samples': anchor_available,
            'anchor_reference_continuous_samples': reference_continuous,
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
