"""Small paired synthetic experiment; prints fresh results without writing evidence."""
from functools import partial
import json
import numpy as np

from . import Model, State, direct_capture, cgls, cost_aware_nei, dvaps, run
from .core_math import posterior


def fixture(seed, scene="matched", cost="mid"):
    rng = np.random.default_rng(seed)
    n = 3
    distance = 200 * abs(np.arange(n)[:, None] - np.arange(n)[None, :])
    move = np.zeros((n, n, 5), dtype=int)
    move[:, :, 1] = distance
    move[:, :, 2] = 3 * distance
    obs = np.tile([1, 0, 150, 0, 1], (n, 1))
    cap = np.tile([0, 0, 200, 0, 0], (n, 1))
    allowed = np.ones((n, n), dtype=bool)
    if scene == "blocked":
        allowed[0, 2] = False
    mu = .55 + rng.normal(0, .045, n)
    covariance = .035 * np.exp(-distance**2 / (2 * 350**2)) + .008*np.eye(n)
    tau = np.linspace(.04, .12, n)
    rho = np.full(n, .88)
    if scene == "noisy":
        tau *= 2
        rho[2] = .4
    w = np.array([.008, .00002, .000003, .012, .003]) * (cost != "zero")
    model = Model(move, obs, cap, allowed, tau, rho, w, distance <= 400, np.ones(5)/5)
    truth = rng.multivariate_normal(mu, covariance)
    if scene == "jump":
        truth[-1] += .30
        truth[0] -= .12
    if scene == "flat":
        truth[:] = .55
    features = np.repeat(mu[:, None], 5, axis=1) + rng.normal(0, .04, (n, 5))
    last = np.full(n, np.nan)
    last[0] = truth[0] + tau[0]*rng.normal()
    features[0] = last[0]
    mu, covariance = posterior(mu, covariance, tau, 0, last[0])
    state = State(0, [2, 800, 2500, 2, 2], mu, covariance, features, (0,), last, 0, last[0])
    noises = rng.normal(size=(n, 2))
    successes = rng.random((n, 2)) < rho[:, None]

    class Oracle:
        def __init__(self):
            self.features = features.copy()
            self.captures = 0

        def observe(self, j, attempt):
            if not successes[j, attempt]:
                return None, None
            score = truth[j] + tau[j]*noises[j, attempt]
            self.features[j] = score
            return score, self.features.copy()

        def capture(self, j):
            self.captures += 1
            return float(truth[j])

    return model, state, Oracle


def audit(model, state, result):
    """Independent recomputation of the resource ledger, including failed observations."""
    used = np.zeros(5, dtype=int)
    pos = state.pos
    terminal_count = 0
    for kind, j, _, remaining in result["trace"]:
        if terminal_count:
            raise AssertionError("step after terminal")
        if kind in ("OBSERVE", "CAPTURE"):
            assert model.allowed[pos, j]
            used += model.move[pos, j] + (model.obs[j] if kind == "OBSERVE" else model.cap[j])
            pos = j
        if kind != "OBSERVE":
            terminal_count += 1
        assert np.all(used <= state.B)
        np.testing.assert_array_equal(state.B-used, remaining)
    assert terminal_count == 1
    np.testing.assert_array_equal(used, result["used"])


def experiment(seeds=2):
    policies = {
        "direct": direct_capture,
        "cgls": cgls,
        "cgls_shared": partial(cgls, shared_terminal=True),
        "nei": cost_aware_nei,
        "dvaps1": partial(dvaps, h=1),
        "dvaps2": dvaps,
    }
    rows = []
    for scene in ("matched", "blocked", "noisy", "jump", "flat"):
        for cost in ("zero", "mid"):
            for seed in range(seeds):
                model, state, oracle_type = fixture(18000+seed, scene, cost)
                for name, policy in policies.items():
                    oracle = oracle_type()
                    result = run(model, state, policy, oracle)
                    audit(model, state, result)
                    assert oracle.captures == 1
                    rows.append(dict(scene=scene, cost=cost, seed=seed, strategy=name,
                                     quality=result["quality"], net=result["net"],
                                     observations=int(result["used"][0]),
                                     failures=sum(k == "OBSERVE" and not ok for k, _, ok, _ in result["trace"])))
    summary = []
    for cost in ("zero", "mid"):
        direct = [row["net"] for row in rows if row["cost"] == cost and row["strategy"] == "direct"]
        for name in policies:
            group = [row for row in rows if row["cost"] == cost and row["strategy"] == name]
            summary.append(dict(cost=cost, strategy=name, n=len(group),
                                quality=float(np.mean([row["quality"] for row in group])),
                                net=float(np.mean([row["net"] for row in group])),
                                paired_delta=float(np.mean(np.array([row["net"] for row in group])-direct)),
                                observations=float(np.mean([row["observations"] for row in group]))))
    return dict(trajectories=len(rows), failed_observations=sum(r["failures"] for r in rows),
                summary=summary, evidence="synthetic_only")


if __name__ == "__main__":
    print(json.dumps(experiment(), indent=2))
