"""Offline reference loop. No production hardware or transaction authority."""
import numpy as np

from .model import NONE, SAVED, observe_options, receipt, terminal, validate_pair


def run(m, s, policy, oracle, *, jnd=0.02, update=True):
    """Run on a simulated oracle; return explicit outcome and resource ledger.

    observe(j, attempt) -> (score or None, feature matrix or None).
    A None score means a failed observation with known arrival. Capture may
    return None for explicit terminal failure and is never retried.
    """
    validate_pair(m, s)
    initial = s.B.copy()
    attempts = np.zeros(len(s.mu), int)
    trace = []
    for _ in range(int(initial[0]) + 1):
        action = policy(m, s)
        if action.kind == "OBSERVE":
            if action.j not in {j for j, _, _ in observe_options(m, s)}:
                raise ValueError("illegal observation")
            y, features = oracle.observe(action.j, int(attempts[action.j]))
            attempts[action.j] += 1
            s = receipt(m, s, action.j, y, features, jnd, update)
            trace.append((action.kind, action.j, y is not None, s.B.tolist()))
            continue
        if action == NONE:
            trace.append((action.kind, action.j, False, s.B.tolist()))
            return dict(action=action, status="NO_ARTIFACT", quality=None, net=None,
                        used=initial-s.B, trace=trace)
        if action not in terminal(m, s)[0]:
            raise ValueError("illegal terminal")
        cost = np.zeros(5, dtype=int) if action == SAVED else m.move[s.pos, action.j]+m.cap[action.j]
        quality = m.saved if action == SAVED else oracle.capture(action.j)
        used = initial-s.B+cost
        if quality is not None and not np.isfinite(quality):
            raise ValueError("invalid capture receipt")
        trace.append((action.kind, action.j, quality is not None, (initial-used).tolist()))
        status = "SAVED" if action == SAVED else "CAPTURE_FAILED" if quality is None else "CAPTURED"
        return dict(action=action, status=status, quality=quality,
                    net=None if quality is None else float(quality-m.w@used),
                    used=used, trace=trace)
    raise AssertionError("observation budget failed to terminate")
