import pytest

from alpharsix_research.evaluation.slippage_calibrator import calibrate_from_deals, load_deals, volatility_bucket
from alpharsix_research.evaluation.stress_gate import require_stress_coverage


def test_session_volatility_and_legacy_utc_parity():
    rows = [dict(time='2026-01-02T09:00:00.123456Z', symbol='XAUUSD.s',
                 slippage_pips=slip, volatility_percentile=vol)
            for vol, slip in [(0.1, 1), (1.0, 8), (1.0, 10), (None, 2)]]
    doc = calibrate_from_deals(rows, min_session_samples=2, venue='Demo',
                               broker_symbol='XAUUSD.s', classification='TRAIN')
    assert doc['sessions']['LONDON']['samples'] == 4
    assert doc['first_observed_ms'] % 1000 == 123
    london = doc['volatility_percentile_buckets']['LONDON']
    assert london['LOW']['samples'] == 1 and london['LOW']['source'] == 'SESSION_FALLBACK'
    assert london['HIGH']['normal_pips'] == 9
    assert london['HIGH']['stress_pips'] >= doc['sessions']['LONDON']['stress_pips']
    assert doc['volatility_percentile_buckets']['OVERLAP']['MID']['samples'] == 0
    assert [volatility_bucket(v) for v in (0, 1/3, 2/3, 1)] == ['LOW', 'MID', 'HIGH', 'HIGH']

    evidence = dict(status='PINNED_SCOPE_MATCHED', venue='Demo', broker_symbol='XAUUSD.s',
                    pip_size=0.1, used_sessions=['LONDON'],
                    calibration_sessions={'LONDON': dict(stress_pips=100, source='EMPIRICAL')})
    meta = dict(classification='TRAIN', execution_cost_evidence=evidence,
                training_window={'start_ms': doc['last_observed_ms'] + 1})
    require_stress_coverage(meta, doc)
    evidence['calibration_sessions']['LONDON']['stress_pips'] = 0
    with pytest.raises(ValueError, match='stress envelope'):
        require_stress_coverage(meta, doc)
    with pytest.raises(ValueError, match='predate'):
        require_stress_coverage(dict(meta, training_window={'start_ms': doc['last_observed_ms']}), doc)


@pytest.mark.parametrize('bad', [-0.01, 1.01, float('nan'), True])
def test_fails_on_invalid_volatility(bad):
    with pytest.raises(ValueError):
        volatility_bucket(bad)


def test_holdout_deals_rejected_even_if_filtered(tmp_path, caplog):
    with pytest.raises(PermissionError):
        calibrate_from_deals([dict(symbol='EURUSD', classification='HOLDOUT')],
                             venue='Demo', broker_symbol='XAUUSD.s', classification='TRAIN')
    path = tmp_path / 'deals.json'
    path.write_text('{"classification":"HOLDOUT","deals":[]}')
    with pytest.raises(PermissionError):
        load_deals(path, classification='TRAIN')
    assert caplog.text.count('SLIPPAGE_CLASSIFICATION_DENIED') == 2
