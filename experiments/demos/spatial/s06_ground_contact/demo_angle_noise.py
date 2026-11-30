"""PoC-02 synthetic angular-noise sensitivity, not device calibration."""

import numpy as np


def main():
    rng = np.random.default_rng(20261130)
    height_m = 1.5
    sigma_rad = np.deg2rad(.5)
    count = 10_000
    # Illustrative development thresholds, not a frozen acceptance gate.
    incidence_min, sigma_max_m, multiplier = .05, .2, 3.
    print("angle_deg true_m raw_p50_m raw_p90_m accepted_p90_m coverage reject_rate")
    for degrees in (5., 10., 20., 40.):
        truth = np.deg2rad(degrees)
        measured = truth + rng.normal(0., sigma_rad, count)
        forward = (measured > 0.) & (measured < np.pi / 2)
        sine = np.sin(measured[forward])
        true_distance = height_m / np.tan(truth)
        distance = height_m / np.tan(measured[forward])
        error = np.abs(distance - true_distance)
        # Analytic specialization of the ray-plane Jacobian to a fixed
        # horizontal plane and one uncertain depression angle.
        sigma_x = height_m * sigma_rad / sine**2
        sigma_incidence = np.abs(np.cos(measured[forward])) * sigma_rad
        accepted = ((sine - multiplier * sigma_incidence >= incidence_min)
                    & (sigma_x <= sigma_max_m))
        coverage = np.count_nonzero(accepted) / count
        p50, p90 = np.percentile(error, [50, 90])
        accepted_p90 = f"{np.percentile(error[accepted], 90):.4f}" if np.any(accepted) else "N/A"
        print(f"{degrees:9.0f} {true_distance:6.3f} {p50:9.4f} {p90:9.4f} "
              f"{accepted_p90:>14} {coverage:8.4f} {1 - coverage:11.4f}")


if __name__ == "__main__":
    main()
