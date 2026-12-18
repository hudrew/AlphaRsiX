"""Route A permutation precision at the real score / shortlist / validation boundary."""
from itertools import product
from random import Random

import pytest

from alpharsix_research.factors.evolution_judge import HORIZONS, PermutationPlan, _paired_p, score
from alpharsix_research.factors.evolution_protocol import ProposalPacket
from alpharsix_research.factors.evolution_runner import Trial, _select, _validate_winners
from alpharsix_research.factors.formula_dsl import compile_formula

DAY_MS = 86_400_000


def test_exact_counts_inclusive_ties_and_ignores_zero_and_partial_blocks():
    blocks = [0.5, -0.5, 0.25, -0.25, 0.75]
    expected = sum(sum(s*b for s, b in zip(signs, blocks)) >= sum(blocks)
                   for signs in product((-1, 1), repeat=len(blocks))) / 2**len(blocks)
    daily = [v for b in blocks + [0.] for v in (b, 0., 0., 0., 0.)] + [100.]
    assert _paired_p(daily, [0.] * len(daily), PermutationPlan(1_000)) == (expected, 1/32)
    # Only four informative blocks: a fifth all-zero block cannot stand in for evidence.
    assert _paired_p(daily[5:], [0.] * (len(daily)-5), PermutationPlan(1_000)) == (None, None)


@pytest.mark.parametrize('trials', [204, 205, 1_000])
def test_exact_resolution_uses_information_not_number_of_draws(trials):
    def result(blocks):
        return _paired_p([1.] * (5 * blocks), [0.] * (5 * blocks), PermutationPlan(trials))
    p, floor = result(15)
    assert p == floor == 2**-15 and trials * p <= .05
    p, floor = result(14)
    assert p == floor == 2**-14
    assert (trials * p <= .05) == (trials < 1000)


def test_monte_carlo_has_budgeted_resolution_retains_plus_one_and_does_not_pass_noise():
    plan = PermutationPlan(1_000)
    positive = [1.] * 150
    assert plan.draws == 199_999
    assert _paired_p(positive, [0.] * 150, plan) == (1/200_000, 1/200_000)
    # Balanced blocks: the inclusive upper tail is not a significant improvement.
    rng = Random(812)
    blocks = [rng.choice((-1., 1.)) for _ in range(32)]
    daily = [v for b in blocks for v in (b, 0., 0., 0., 0.)]
    result = _paired_p(daily, [0.] * len(daily), plan)
    assert result == _paired_p(daily, [0.] * len(daily), plan)
    assert result[0] > .05 / 1000


def test_mc_cap_cannot_create_a_pass_when_resolution_is_insufficient():
    p, floor = _paired_p([1.] * 150, [0.] * 150, PermutationPlan(100_000))
    assert p is None and floor * 100_000 > .05


def _view(start, blocks):
    days = list(range(start, start + 5 * blocks))
    rows, index = [], {}
    for day in days:
        for symbol in ('EURUSD', 'XAUUSD'):
            rid = f'{symbol}-{day}'
            rows.append(dict(row_id=rid, instrument_id=symbol, warmup_ready=True,
                             execution_halt=False, session_code='LONDON', test_signal=1.,
                             signal_available_ms=day*DAY_MS, decision_seq=day,
                             m5_direction=-1., micro_delta_mid_30s_atr=-1.))
            for h, d in product(HORIZONS, (-1, 1)):
                stress = 3. + (day % 7) * .08 if d == 1 else -.5
                index[rid, h, d] = dict(status='OK', filled=True, entry_ms=day*DAY_MS,
                                        exit_ms=day*DAY_MS+60_000, exit_reason='TIME',
                                        zero_bps=stress+.2, normal_bps=stress+.1,
                                        stress_bps=stress, mfe_atr=1., mae_atr=.5)
    return rows, index, days


@pytest.mark.parametrize('blocks,raw_p', [(15, 2**-15), (30, 1/200_000)])
def test_real_fit_and_forward_statistics_can_clear_1000_trials_but_not_release_synthetic(blocks, raw_p):
    plan = PermutationPlan(1_000)
    packet = ProposalPacket('test', 1, None, 'momentum', 'Repricing persists.',
                            'sign(test_signal)', {'threshold': .05}, 'BOTH')
    formula = compile_formula(packet.dsl_formula, {'test_signal'})
    fit, daily, values = score(_view(20_000, blocks), formula, 'BOTH', .05, plan=plan)
    assert {m['raw_p'] for m in fit.values()} == {raw_p}
    trial = Trial(packet, formula, 'factor', fit, daily, values, 'id', [])
    # Inputs are deliberately strong fixtures; the real DSR and Bonferroni gates still run.
    comparison_sharpes = [-.1, 0., .1, .05]
    shortlisted = _select([trial], comparison_sharpes, 1_000)
    assert len(shortlisted) == 1
    forward = _view(20_200, blocks)
    winners, receipts = _validate_winners(shortlisted, forward, comparison_sharpes, 1_000, 'TRAIN', plan=plan)
    assert len(winners) == 1 and receipts[0]['corrected_p'] == raw_p * 1000 <= .05
    assert _validate_winners(shortlisted, forward, comparison_sharpes, 1_000, 'SYNTHETIC', plan=plan)[0] == []
