import numpy as np
import pytest
from dataclasses import replace
from scipy.special import ndtr
from scipy.integrate import quad

from algorithms.planning import (
    Model, State, Action, NONE, SAVED, StrategyFlags, best_terminal, direct_capture,
    cgls, cost_aware_nei, dvaps, lookahead, noisy_ei, normals, observe_options, receipt, propose, run,
)
from algorithms.planning.core_math import envelope, phi, posterior
from algorithms.planning.demo import fixture, audit, experiment


def simple():
    move = np.zeros((2, 2, 5), dtype=int)
    obs = np.tile([1, 0, 1, 0, 0], (2, 1))
    cap = np.tile([0, 0, 1, 0, 0], (2, 1))
    m = Model(move, obs, cap, np.ones((2, 2), bool), np.zeros(2),
              np.ones(2), np.zeros(5), np.ones((2, 2), bool), np.ones(5)/5)
    s = State(0, [2, 0, 3, 0, 0], [.5, .5], .04*np.eye(2),
              np.full((2, 5), .5), (), [np.nan, np.nan])
    return m, s


def test_known_one_step():
    m, s = simple()
    a, v, scores = lookahead(m, s, 1, margin=0)
    assert a == Action("OBSERVE", 0)
    assert v == pytest.approx(.5+.2/np.sqrt(2*np.pi))
    assert scores[0] == pytest.approx(scores[1])
    assert direct_capture(m, s) == Action("CAPTURE", 0)
    assert dvaps(replace(m, w=[.1, 0, 0, 0, 0]), s, h=1) == direct_capture(m, s)
    assert dvaps(replace(m, success=[0, 0]), s, h=1) == direct_capture(m, s)


def test_posterior_and_degenerate():
    mu, cov = posterior([0, 0], [[1, .5], [.5, 1]], [1, 1], 0, 2)
    np.testing.assert_allclose(mu, [1, .5])
    np.testing.assert_allclose(cov, [[.5, .25], [.25, .875]])
    with pytest.raises(ValueError):
        posterior([0], [[0]], [0], 0, 1)
    with pytest.raises(ValueError):
        posterior([0, 0], [[1, 2], [2, 1]], [0, 0], 0, 1)


def test_envelope_independent_integral():
    rng = np.random.default_rng(142)
    for _ in range(30):
        a, b = rng.normal(size=(2, 4))
        cuts = sorted((a[i]-a[j])/(b[j]-b[i]) for i in range(4) for j in range(i)
                      if abs((a[i]-a[j])/(b[j]-b[i])) < 10)
        expected = quad(lambda z: max(a+b*z)*phi(z), -10, 10, points=cuts, epsabs=1e-10)[0]
        assert envelope(a, b) == pytest.approx(expected, abs=1e-9)
    assert envelope([1, 2], [0, 0]) == 2


def test_nei_analytic_correlated_and_unknown_incumbent():
    rng = np.random.default_rng(73)
    z = normals(2, seed=123)
    for _ in range(30):
        a = rng.normal(size=(2, 2))*.15
        cov = a@a.T
        mu = rng.uniform(.3, .7, 2)
        diff = mu[1]-mu[0]
        sd = np.sqrt(cov[0, 0]+cov[1, 1]-2*cov[0, 1])
        expected = diff*ndtr(diff/sd)+sd*phi(diff/sd)
        out = noisy_ei(mu, cov, (0,), z)
        assert out[0] == 0
        assert out[1] == pytest.approx(expected, abs=.003)
    m, s = simple()
    assert cost_aware_nei(m, s) == direct_capture(m, s)
    assert noisy_ei([.5, .5], np.ones((2, 2))*.04, (0,), z)[1] == pytest.approx(0)


@pytest.mark.parametrize("dim", range(5))
def test_each_budget_dimension(dim):
    m, s = simple()
    obs = m.obs.copy()
    obs[:, dim] = s.B[dim]+1
    assert not observe_options(replace(m, obs=obs), s)


def test_reserve_and_unapproved_edges():
    m, s = simple()
    s = replace(s, B=[1, 0, 1, 0, 0])
    assert best_terminal(m, s)[0] == Action("CAPTURE", 0)
    assert not observe_options(m, s)
    m = replace(m, allowed=np.zeros((2, 2), bool))
    assert direct_capture(m, s) == NONE
    assert not observe_options(m, s)
    assert direct_capture(replace(m, saved=.7), s) == SAVED


def test_receipt_failure_and_success():
    m, s = simple()
    failed = receipt(m, s, 1, None)
    assert failed.pos == 1 and failed.B[0] == 1
    np.testing.assert_array_equal(failed.mu, s.mu)
    np.testing.assert_array_equal(failed.S, s.S)
    assert failed.observed == s.observed and failed.stale == s.stale
    with pytest.raises(ValueError):
        receipt(m, s, 1, None, arrived=False)
    success = receipt(m, s, 1, .65, s.features)
    assert success.observed == (1,) and success.best == .65 and success.stale == 0
    lower = receipt(m, success, 0, .4, s.features)
    assert lower.stale == 1 and lower.best == .65


def test_cgls_ties_unknown_and_stopping():
    m, s, _ = fixture(21)
    m = replace(m, w=np.zeros(5))
    f = np.repeat(np.array([.2, .7, .7])[:, None], 5, axis=1)
    s = replace(s, features=f)
    assert cgls(m, s) == Action("OBSERVE", 1)
    f[1, 2] = np.nan
    assert cgls(m, replace(s, features=f)) == Action("OBSERVE", 2)
    assert cgls(m, replace(s, stale=2)).kind == "CAPTURE"
    assert cgls(replace(m, saved=.8), s, quality_target=.7) == SAVED
    m0, s0 = simple()
    assert cgls(m0, replace(s0, features=np.full((2, 5), np.nan))) == NONE


def test_flags_default_and_opt_in():
    m, s = simple()
    assert propose(m, s, "dvaps") == Action("CAPTURE", 0)
    flags = StrategyFlags(True, True, True, False)
    assert propose(m, s, "dvaps", flags=flags) == direct_capture(m, s)
    assert propose(m, s, "dvaps", flags=replace(flags, enable_experiment=True, probability_calibrated=False)) == direct_capture(m, s)
    assert propose(m, s, "dvaps", flags=replace(flags, enable_experiment=True)).kind == "OBSERVE"


def test_two_step_independent_quadrature():
    from algorithms.planning.core_math import slope
    m, s, _ = fixture(47)
    _, _, scores = lookahead(m, s, 2, order=33, margin=0)
    for j, cost, nxt in observe_options(m, s):
        b = slope(s.S, m.tau, j)
        cov = s.S-np.outer(b, b)
        def integrand(z):
            hypothetical = replace(nxt, mu=s.mu+b*z, S=cov)
            return lookahead(m, hypothetical, 1, margin=0)[1]*phi(z)
        expected = (m.success[j]*quad(integrand, -9, 9, epsabs=2e-7)[0]
                    +(1-m.success[j])*lookahead(m, nxt, 1, margin=0)[1]-m.w@cost)
        assert scores[j] == pytest.approx(expected, abs=.003)


def test_dvaps_disagreement_fallback(monkeypatch):
    import algorithms.planning.policies as policies
    m, s = simple()
    def stub(m, s, h, order, margin):
        return Action("CAPTURE", 0 if h == 1 else order % 2), .5, {0: .5 if order == 9 else .51}
    monkeypatch.setattr(policies, "lookahead", stub)
    assert policies.dvaps(m, s) == Action("CAPTURE", 0)


def test_run_failure_accounting_and_single_terminal():
    m, s = simple()
    class Oracle:
        captures = 0
        def observe(self, j, attempt):
            return None, None
        def capture(self, j):
            self.captures += 1
            return None
    oracle = Oracle()
    policy = lambda m, s: Action("OBSERVE", 1) if observe_options(m, s) else direct_capture(m, s)
    result = run(m, s, policy, oracle)
    assert oracle.captures == 1 and result["quality"] is None and result["net"] is None
    assert result["used"][0] == 2
    audit(m, s, result)
    with pytest.raises(ValueError):
        run(m, s, lambda m, s: Action("OBSERVE", 99), oracle)


def test_paired_offline_reproduction():
    result = experiment(seeds=1)
    assert result["trajectories"] == 60
    assert len(result["summary"]) == 12


def test_invalid_resources_and_masks():
    m, s = simple()
    with pytest.raises(ValueError):
        replace(s, B=[1, 2, -3, 0, 0])
    with pytest.raises(ValueError):
        replace(m, allowed=np.ones((2, 2), dtype=int))
    with pytest.raises(ValueError):
        replace(m, success=[np.nan, 1])
    with pytest.raises(ValueError):
        replace(m, cap=np.tile([1, 0, 1, 0, 0], (2, 1)))

def test_no_artifact_saved_no_shutter_and_flags_type():
    m, s = simple()
    blocked = replace(m, allowed=np.zeros((2, 2), bool))
    class NoCall:
        def observe(self, *args):
            raise AssertionError("unexpected observation")
        def capture(self, *args):
            raise AssertionError("unexpected shutter")
    result = run(blocked, s, direct_capture, NoCall())
    assert result["status"] == "NO_ARTIFACT"
    result = run(replace(blocked, saved=.7), s, direct_capture, NoCall())
    assert result["status"] == "SAVED" and result["quality"] == .7
    assert not np.any(result["used"])
    with pytest.raises(ValueError):
        StrategyFlags(h1_passed="false")


def test_nei_multiple_incumbents():
    mu = np.array([.4, .5, .65])
    sd = np.array([.1, .2, .15])
    expected = quad(lambda t: ndtr((t-mu[0])/sd[0])*ndtr((t-mu[1])/sd[1])
                    *ndtr((mu[2]-t)/sd[2]), -5, 5, epsabs=1e-11)[0]
    actual = noisy_ei(mu, np.diag(sd**2), (0, 1), normals(3, power=15, seed=42))
    np.testing.assert_allclose(actual, [0, 0, expected], atol=.001)


def test_default_gate_forbids_predicted_move():
    m, s = simple()
    s = replace(s, mu=[.1, .9])
    assert direct_capture(m, s) == Action("CAPTURE", 1)
    assert propose(m, s) == Action("CAPTURE", 0)
    assert propose(m, s, "nei", flags=StrategyFlags(enable_experiment=True)) == Action("CAPTURE", 0)


def test_candidate_indices_reject_booleans_and_floats():
    m, s = simple()
    with pytest.raises(ValueError):
        replace(s, pos=True)
    with pytest.raises(ValueError):
        replace(s, stale=False)
    with pytest.raises(ValueError):
        replace(s, observed=(True,), last=[np.nan, .5], best=.5)
    for index in (True, 1.0):
        with pytest.raises(ValueError):
            receipt(m, s, index, None)
    assert receipt(m, s, np.int64(1), None).pos == 1
