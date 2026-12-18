import math
from random import Random

import pytest

from alpharsix_research.evaluation.deflated_sharpe import deflated_sharpe, sharpe


def test_matches_manual_symmetric_return_reference():
    # For +/-1 in equal numbers, SR=0, sample skew=0, kurtosis=1.
    # N=2 gives standard-normal quantiles 0 and 0.9004525966.
    # Trial sample variance is 0.02, so threshold = sqrt(.02)*gamma*quantile.
    threshold = math.sqrt(.02) * 0.5772156649015329 * 0.9004525966377903
    expected = (1 + math.erf(-threshold * math.sqrt(7 / 2))) / 2
    assert deflated_sharpe([1., -1.] * 4, [-.1, .1], total_attempts=2) == pytest.approx(expected)


def test_full_attempt_count_penalizes_best_of_noise():
    rng = Random(104)
    samples = [[rng.gauss(0, 1) for _ in range(120)] for _ in range(200)]
    estimates = [sharpe(rows) for rows in samples]
    winner = samples[estimates.index(max(estimates))]
    assert 0 <= deflated_sharpe(winner, estimates, total_attempts=1000) < (
        deflated_sharpe(winner, estimates, total_attempts=200)) < .95


def test_undefined_data_and_variance_fail_closed():
    assert sharpe([1, 1, 1]) is None
    assert sharpe([1, float('nan')]) is None
    rows = [1, 2, 3, 4]
    for estimates, n in [([.2], 10), ([.2, .2], 10), ([.2, float('inf')], 10), ([.2, .3], 1)]:
        assert deflated_sharpe(rows, estimates, total_attempts=n) is None
    assert deflated_sharpe(rows, [.1, None, .2], total_attempts=10) == (
        deflated_sharpe(rows, [.1, .2], total_attempts=10))
