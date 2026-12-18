import json

import pytest

from alpharsix_research.factors.evolve import ADX_GRID, run
from alpharsix_research.factors.factor_harness import materialize_wide_tables
from tests.replay.test_research import _write_synthetic_wide_bundle


@pytest.mark.parametrize('classification', ['TRAIN', 'SYNTHETIC'])
def test_offline_budget_invariants_and_ledger(tmp_path, classification):
    source, wide, log = tmp_path / 'source', tmp_path / 'wide', tmp_path / 'ledger.jsonl'
    _write_synthetic_wide_bundle(source, classification=classification)
    materialize_wide_tables(source, wide)
    first = run(wide, log, 3)
    prior = log.read_bytes()
    second = run(wide, log, 2)
    assert log.read_bytes().startswith(prior)
    assert first['disposition'] == 'HUMAN_REVIEW_ONLY'
    assert [t['parameters']['adx_min'] for t in first['trials']] == list(ADX_GRID[:3])
    assert [t['factor_id'] for t in first['trials'][:2]] == [t['factor_id'] for t in second['trials']]
    ledger = [json.loads(line) for line in log.read_text().splitlines()]
    assert [row['trial_index'] for row in ledger] == [1, 2, 3, 4, 5]
    assert all(row['causal_check']['cutpoints_checked'] > 0 for row in ledger)
    assert all(row['verdicts'] == {'XAUUSD': 'INSUFFICIENT_EVIDENCE'} for row in ledger)


def test_refuses_holdout_before_opening_tables(tmp_path):
    wide, log = tmp_path / 'wide', tmp_path / 'ledger.jsonl'
    wide.mkdir()
    (wide / 'wide_meta.json').write_text('{"classification":"HOLDOUT"}')
    with pytest.raises(PermissionError, match='HOLDOUT_ACCESS_FORBIDDEN'):
        run(wide, log, 2)
    assert json.loads(log.read_text())['outcome'] == 'REFUSED'


def test_refuses_invalid_budget_and_corrupt_frozen_input(tmp_path):
    source, wide, log = tmp_path / 'source', tmp_path / 'wide', tmp_path / 'ledger.jsonl'
    _write_synthetic_wide_bundle(source, classification='TRAIN')
    materialize_wide_tables(source, wide)
    with pytest.raises(ValueError, match='budget'):
        run(wide, log, len(ADX_GRID) + 1)
    (wide / 'base_labels.parquet').write_bytes(b'not parquet')
    with pytest.raises(ValueError, match='WIDE_CHECKSUM_MISMATCH'):
        run(wide, log, 1)
    assert not log.exists()


def test_insufficient_causality_is_logged_and_never_evaluated(tmp_path):
    source, wide, log = tmp_path / 'source', tmp_path / 'wide', tmp_path / 'ledger.jsonl'
    _write_synthetic_wide_bundle(source, classification='TRAIN', n_bars=3)
    materialize_wide_tables(source, wide)
    trial, = run(wide, log, 1)['trials']
    assert trial['reject_reason'] == 'INSUFFICIENT_CAUSAL_CUTPOINTS'
    assert trial['outcome'] == 'REJECTED'
    assert 'results' not in trial
    assert json.loads(log.read_text())['causal_check_passed'] is False
