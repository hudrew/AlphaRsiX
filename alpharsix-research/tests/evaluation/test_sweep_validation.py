"""Synthetic-only acceptance for the single-family development OOS CLI."""
import json
import os
from pathlib import Path

import pytest

from alpharsix_research.io_utils import read_json_utf8, sha256_file, write_json_utf8
from alpharsix_research.factors.strategy_miner import materialize_micro_tables
from alpharsix_research.evaluation.sweep_validation import (_digest, _execution_assumptions, _execution_counts, _filtered, _folds,
                              _index, _paired_comparison, _paired_days, _read_input, _window,
                              FrozenRule, main, run, structural_reference)
from tests.factors.test_strategy_miner import _build_fixture_micro_dir

BASE = 1_736_150_400_000
DAY = 86_400_000


def _case(tmp_path):
    java = _build_fixture_micro_dir(tmp_path, classification='SYNTHETIC', n_rows=96)
    spec = tmp_path / 'folds.json'
    folds = [
        dict(train_start_ms=BASE, train_end_ms=BASE + 9 * DAY,
             test_start_ms=BASE + 9 * DAY, test_end_ms=BASE + 14 * DAY),
        dict(train_start_ms=BASE, train_end_ms=BASE + 14 * DAY,
             test_start_ms=BASE + 14 * DAY, test_end_ms=BASE + 23 * DAY),
    ]
    write_json_utf8(spec, dict(schema=1, folds=folds))
    return java, spec, folds


def test_cli_records_freezes_and_refuses_to_claim_ea_or_blind_evidence(tmp_path):
    java, spec, folds = _case(tmp_path)
    pq_dir, out = tmp_path / 'pq', tmp_path / 'output'
    materialize_micro_tables(java, pq_dir)
    assert main([str(pq_dir), str(spec), str(out)]) == 0
    report = read_json_utf8(out / 'report.json')
    assert report['status'] == 'INSUFFICIENT_EVIDENCE'
    assert report['family'] == 'sweep_reversal'
    assert report['scope'] == 'DEVELOPMENT_OOS_ONLY'
    assert report['existing_ea_oos'] is None
    assert report['structural_reference_is_existing_ea'] is False
    assert report['candidate_oos']['normal_bps']['trades'] > 0
    assert 'INDEPENDENT_HOLDOUT_NOT_READ' in report['blocking_reasons']
    ledger = [json.loads(line) for line in (out / 'fold_ledger.jsonl').read_text(encoding='utf-8').splitlines()]
    assert len(ledger) == 2
    for i, entry in enumerate(ledger):
        assert report['development_folds'][i]['freeze_sha256'] == entry['freeze_sha256']
        assert entry.pop('freeze_sha256') == _digest(entry)
        assert len(entry['train_trials']) == 2
        assert entry['frozen_rule']['min_imb_10s'] == .25
        assert entry['fold'] == folds[i]
    assert report['candidate_signal_coverage'] == pytest.approx(2 / 3)
    assert report['quote_reversal_reference_oos']['stress_bps']['trades'] > 0
    comparison = report['paired_development_comparison']['structural_reference']
    assert comparison['cost_scenarios']['stress_bps']['daily_delta_bps'] > 0
    assert comparison['cost_scenarios']['stress_bps']['daily_delta_ci95_bps'] is None
    with pytest.raises(FileExistsError):
        run(pq_dir, spec, out)


def test_future_labels_cannot_change_earlier_selection(tmp_path):
    java, spec, folds = _case(tmp_path)
    pq_a, pq_b = tmp_path / 'pq_a', tmp_path / 'pq_b'
    materialize_micro_tables(java, pq_a)
    base = run(pq_a, spec, tmp_path / 'out_a')
    labels_path = java / 'micro_labels.jsonl'
    labels = [json.loads(line) for line in labels_path.read_text(encoding='utf-8').splitlines()]
    for label in labels:
        if label['entry_ms'] >= folds[0]['test_start_ms']:
            for key in ('zero_bps', 'normal_bps', 'stress_bps'):
                label[key] = -99.0
    labels_path.write_text('\n'.join(json.dumps(l) for l in labels) + '\n', encoding='utf-8')
    manifest = java / 'micro_manifest.json'
    meta = read_json_utf8(manifest)
    meta['files']['micro_labels.jsonl'] = sha256_file(labels_path)
    write_json_utf8(manifest, meta)
    materialize_micro_tables(java, pq_b)
    after = run(pq_b, spec, tmp_path / 'out_b')
    def first_ledger(out):
        return json.loads((out / 'fold_ledger.jsonl').read_text(encoding='utf-8').splitlines()[0])
    a, b = (first_ledger(tmp_path / f'out_{k}') for k in ('a', 'b'))
    assert a['train_trials'] == b['train_trials'] and a['frozen_rule'] == b['frozen_rule']
    assert base['development_folds'][0]['candidate_oos'] != after['development_folds'][0]['candidate_oos']


def test_window_purges_late_availability_even_if_execution_already_exited():
    rows = [dict(row_id='r', signal_available_ms=10, max_input_available_ms=10, decision_seq=1, instrument_id='XAUUSD')]
    good = dict(instrument_id='XAUUSD', row_id='r', direction=1, horizon='S180',
                filled=True, status='OK', entry_ms=11, exit_ms=15, label_available_ms=19,
                zero_bps=3., normal_bps=2., stress_bps=1., mfe_atr=1., mae_atr=-.1)
    late = dict(good, horizon='SCALP_ASYM', label_available_ms=20)
    view, index, purged = _window(rows, _index(rows, [good, late]), 10, 20)
    assert view == rows
    assert list(index) == [('r', 'S180', 1)]
    assert purged == 1


def test_rejects_overlap_reordered_signals_and_failed_holdout_access(tmp_path):
    java, spec, folds = _case(tmp_path)
    folds[1]['test_start_ms'] = folds[0]['test_end_ms'] - 1
    folds[1]['train_end_ms'] = folds[1]['test_start_ms']
    with pytest.raises(ValueError, match='Overlapping'):
        _folds(dict(schema=1, folds=folds))
    pq_dir = tmp_path / 'pq'
    materialize_micro_tables(java, pq_dir)
    meta = pq_dir / 'micro_meta.json'
    original = read_json_utf8(meta)
    write_json_utf8(meta, dict(original, classification='HOLDOUT'))
    with pytest.raises(PermissionError):
        run(pq_dir, spec, tmp_path / 'out')
    write_json_utf8(meta, dict(original, sweep_event_semantics=None))
    with pytest.raises(ValueError, match='Re-export'):
        run(pq_dir, spec, tmp_path / 'old_scope')
    rows = [dict(row_id=str(i), signal_available_ms=i, max_input_available_ms=i, decision_seq=i,
                 instrument_id='XAUUSD') for i in (2, 1)]
    with pytest.raises(ValueError, match='out-of-order'):
        _index(rows, [])


def test_existing_ea_requires_frozen_dataset_cost_contract_and_exact_windows(tmp_path):
    java, spec, folds = _case(tmp_path)
    pq_dir = tmp_path / 'pq'
    materialize_micro_tables(java, pq_dir)
    out = run(pq_dir, spec, tmp_path / 'reference_out')
    baseline = tmp_path / 'baseline.json'
    data = dict(schema=1, kind='FROZEN_EA_COMPARABLE_REPLAY', instrument_id='XAUUSD',
                dataset_sha256=out['dataset_sha256'], cost_evidence_sha256=_digest(out['execution_cost_evidence']),
                coverage=[[f['test_start_ms'], f['test_end_ms']] for f in folds], pnl_unit='RETURN_BPS',
                trades=[dict(entry_ms=folds[0]['test_start_ms'], exit_ms=folds[0]['test_start_ms']+1,
                             normal_bps=2., stress_bps=1.)])
    write_json_utf8(baseline, data)
    with pytest.raises(ValueError, match='frozen file'):
        run(pq_dir, spec, tmp_path / 'reject1', baseline, '0'*64)
    result = run(pq_dir, spec, tmp_path / 'out', baseline, sha256_file(baseline))
    assert result['existing_ea_oos']['stress_bps']['trades'] == 1
    assert result['existing_ea_comparability'] == 'DECLARED_BY_FROZEN_INPUT_ONLY'
    data['pnl_unit'] = 'USD'
    write_json_utf8(baseline, data)
    with pytest.raises(ValueError, match='comparability'):
        run(pq_dir, spec, tmp_path / 'reject2', baseline, sha256_file(baseline))


def test_execution_reporting_and_calibration_freeze():
    signals = {rid: 1 for rid in ('trade', 'blocked', 'late', 'missing', 'gap')}
    filled = {'status': 'OK', 'filled': True}
    available = {(rid, 'SCALP_ASYM', 1): filled for rid in ('trade', 'blocked')}
    index = dict(available)
    index['late', 'SCALP_ASYM', 1] = filled
    index['gap', 'SCALP_ASYM', 1] = {'status': 'EXCLUDED', 'reason_code': 'MISSING_DELAYED_EXIT'}
    assert _execution_counts(signals, index, available, [{'row_id': 'trade'}]) == {
        'TRADE': 1, 'POSITION_BUSY': 1, 'LABEL_AFTER_FOLD': 1, 'MISSING_LABEL': 1, 'MISSING_DELAYED_EXIT': 1,
    }
    folds = _folds({'schema': 1, 'folds': [
        dict(train_start_ms=100, train_end_ms=200, test_start_ms=200, test_end_ms=300),
        dict(train_start_ms=100, train_end_ms=300, test_start_ms=300, test_end_ms=400),
    ]})
    costs = dict(status='PROVIDED_UNVERIFIED', scalp_exit_delay_ms=250, first_observed_ms=60,
                 last_observed_ms=99, slippage_samples=40, pip_size=0.1, venue='test-broker', broker_symbol='XAUUSD.s')
    meta = dict(classification='TRAIN', execution_cost_evidence=costs)
    assert _execution_assumptions(meta, folds, 250) == costs
    with pytest.raises(ValueError, match='predate'):
        _execution_assumptions(dict(meta, execution_cost_evidence=dict(costs, last_observed_ms=100)), folds, 250)


def test_paired_inference_preserves_zero_trade_days_and_block_threshold():
    dates = [f'day-{i:02d}' for i in range(50)]
    trades = [dict(day=day, zero_bps=3, normal_bps=2, stress_bps=1) for day in dates[::5]]
    paired = _paired_days(dates, trades, [])
    result = _paired_comparison(paired, 10, 1729, 100)
    assert result['active_blocks'] == 10 and result['trading_days'] == 50
    assert result['cost_scenarios']['stress_bps']['daily_delta_ci95_bps'] == pytest.approx([.2, .2])


@pytest.mark.skipif(not os.getenv('ALPHA_MICRO_EXPORT'), reason='requires a Java-generated micro export')
def test_java_reclaim_export_round_trips_into_python(tmp_path):
    root = tmp_path / 'pq'
    materialize_micro_tables(Path(os.environ['ALPHA_MICRO_EXPORT']), root)
    meta, _, rows, labels = _read_input(root)
    delay = meta['plan']['delayMs']
    index = _index(rows, labels, delay)
    base = structural_reference(rows)
    assert meta['classification'] == 'SYNTHETIC'
    assert base
    signals = _filtered(rows, FrozenRule())
    assert signals.items() <= base.items()
    assert any((label := index.get((rid, 'SCALP_ASYM', direction))) and label['status'] == 'OK'
               for rid, direction in base.items())
