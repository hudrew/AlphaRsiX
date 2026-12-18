import pytest

from alpharsix_research.factors.cross_symbol_context import enrich_context
from alpharsix_research.research_contracts import causal_perturbation_check


def _row(symbol, stamp, mid, vol=0.5, halt=False, seq=1):
    return dict(instrument_id=symbol, row_id=f'{symbol}:{stamp}:{seq}', signal_available_ms=stamp,
                max_input_available_ms=stamp, decision_seq=seq, warmup_ready=True,
                mid=mid, micro_vol_pct=vol, execution_halt=halt)


def _run(rows, **kwargs):
    options = dict(classification='SYNTHETIC', target_symbol='XAUUSD',
                   peer_symbols=['EURUSD', 'USDJPY'], max_age_ms=2, lookback_ms=10)
    return enrich_context(rows, **(options | kwargs))


def test_asof_equal_ties_stale_and_cross_symbol_units():
    first = [_row('XAUUSD', 10, 100.), _row('EURUSD', 10, 1.),
             _row('USDJPY', 10, 150.)]
    target = _row('XAUUSD', 20, 101., 0.9)
    rows = first + [target, _row('EURUSD', 20, 1.01, 0.4),
                    _row('EURUSD', 20, 1.02, 0.5, seq=2),
                    _row('USDJPY', 20, 148.5, 0.7),
                    _row('USDJPY', 21, 999., 0.99, True)]
    result = _run(reversed(rows))[target['row_id']]
    assert result['usd_sync_align'] == 1
    assert result['rel_vol_pct_diff'] == pytest.approx(0.3)
    assert result['xau_vs_fx_ret_spread'] == pytest.approx(50)
    assert result['peer_halt_active'] is False

    later = _row('XAUUSD', 23, 102.)
    assert _run(rows + [later])[later['row_id']]['peer_halt_active'] is True
    rows[-1]['execution_halt'] = False
    assert _run(rows + [later])[later['row_id']]['peer_halt_active'] is None
    assert _run(rows + [_row('XAUUSD', 24, 102.)])['XAUUSD:24:1']['rel_vol_pct_diff'] is None


def test_multisymbol_future_perturbation_detects_leaky_peer_control():
    rows = [_row(symbol, t, mid + t / 1000.)
            for t in range(10, 110, 10)
            for symbol, mid in [('XAUUSD', 2000.), ('EURUSD', 1.), ('USDJPY', 150.)]]
    instruments = {r['row_id']: r['instrument_id'] for r in rows}
    # The existing checker groups by instrument. A synchronized panel is one check
    # unit; restore true source IDs only inside the callback using immutable row_id.
    panel = [dict(r, instrument_id='PANEL') for r in rows]

    def asof(frame):
        return _run([dict(r, instrument_id=instruments[r['row_id']]) for r in frame])

    def leaky(frame):
        future = max((r for r in frame if instruments[r['row_id']] == 'EURUSD'),
                     key=lambda r: r['signal_available_ms'])
        return {r['row_id']: future['mid'] for r in frame if instruments[r['row_id']] == 'XAUUSD'}

    passed = causal_perturbation_check(asof, panel, require_cutpoints=True)
    assert passed['passed'] and passed['cutpoints_checked'] == 3
    assert causal_perturbation_check(leaky, panel, require_cutpoints=True)['reason'] == 'FUTURE_LEAKAGE_DETECTED'


def test_deny_holdout_before_consuming_rows_and_future_stamps(caplog):
    def rows():
        raise AssertionError('must not touch HOLDOUT observations')
        yield

    with pytest.raises(PermissionError):
        _run(rows(), classification='HOLDOUT')
    assert 'CROSS_SYMBOL_CLASSIFICATION_DENIED' in caplog.text
    with pytest.raises(PermissionError):
        _run([dict(_row('EURUSD', 10, 1.), classification='HOLDOUT')])
    with pytest.raises(ValueError, match='INPUT_TIME'):
        _run([dict(_row('EURUSD', 10, 1.), max_input_available_ms=11)])
