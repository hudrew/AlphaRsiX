"""Synthetic-only acceptance for the single-family development OOS CLI."""
import json

import pytest

from io_utils import read_json_utf8, sha256_file, write_json_utf8
from strategy_miner import materialize_micro_tables
from sweep_validation import _digest, _folds, _index, _window, main, run
from test_strategy_miner import _build_fixture_micro_dir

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
        assert entry['frozen_rule']['min_reclaim'] == .60
        assert entry['fold'] == folds[i]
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
    write_json_utf8(meta, dict(read_json_utf8(meta), classification='HOLDOUT'))
    with pytest.raises(PermissionError):
        run(pq_dir, spec, tmp_path / 'out')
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
