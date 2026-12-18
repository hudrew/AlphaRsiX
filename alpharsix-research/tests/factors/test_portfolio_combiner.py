from copy import deepcopy

import pytest

from alpharsix_research.factors.portfolio_combiner import combine_portfolio

TRAIN = [f'2026-01-0{i}' for i in range(1, 5)]
VAL = [f'2026-01-0{i}' for i in range(6, 10)]


def _fixture():
    return [dict(factor_id=name, train_by_symbol={'XAUUSD': dict(zip(TRAIN, xs, strict=True))},
                 validation_by_symbol={'XAUUSD': dict(zip(VAL, [2, -1, 3, 0], strict=True))})
            for name, xs in [('a', [1, 1, -1, -1]), ('b', [2, -2, 2, -2]),
                             ('c', [4, -4, -4, 4]), ('clone', [-1, -1, 1, 1])]]


def _run(rows, classification='SYNTHETIC'):
    return combine_portfolio(rows, classification=classification, train_days=TRAIN, validation_days=VAL)


def test_train_weights_bounded_orthogonality_and_validation_metrics():
    rows = _fixture()
    report = _run(rows)
    assert report['weights'] == pytest.approx(dict(a=4/7, b=2/7, c=1/7))
    assert report['disposition'] == 'HUMAN_REVIEW_ONLY'
    assert report['status'] == 'INSUFFICIENT_EVIDENCE'
    assert report['metrics']['max_drawdown'] == pytest.approx(0.0001)
    assert report['metrics']['top5_removed_net_expectancy_bps'] == pytest.approx(1/3)
    assert report['symbol_contribution_bps']['XAUUSD'] == pytest.approx(4)
    changed = deepcopy(rows)
    changed[0]['validation_by_symbol']['XAUUSD'][VAL[0]] = -200
    assert _run(changed)['weights'] == report['weights']
    assert _run(changed)['metrics'] != report['metrics']


def test_missing_validation_is_not_observed_zero():
    rows = _fixture()
    del rows[0]['validation_by_symbol']['XAUUSD'][VAL[-1]]
    with pytest.raises(ValueError, match='Incomplete daily'):
        _run(rows)


def test_embargo_and_holdout_fail_closed(caplog):
    with pytest.raises(ValueError, match='embargo'):
        combine_portfolio(_fixture(), classification='TRAIN', train_days=TRAIN,
                          validation_days=['2026-01-05', *VAL])

    def invalid():
        raise AssertionError('must not consume HOLDOUT')
        yield
    with pytest.raises(PermissionError):
        _run(invalid(), 'HOLDOUT')
    with pytest.raises(PermissionError):
        _run([dict(_fixture()[0], classification='HOLDOUT')], 'TRAIN')
    assert caplog.text.count('PORTFOLIO_CLASSIFICATION_DENIED') == 2


def test_declines_when_less_than_three_independent_factors():
    assert _run(_fixture()[:2])['status'] == 'INSUFFICIENT_ORTHOGONAL_FACTORS'
