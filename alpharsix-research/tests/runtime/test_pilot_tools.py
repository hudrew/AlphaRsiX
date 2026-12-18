from pathlib import Path

import pyarrow as pa
import pyarrow.parquet as pq
import pytest

from alpharsix_research.io_utils import read_json_utf8, write_json_utf8
from alpharsix_research.runtime.pilot_tools import calibration, synthetic_folds
from alpharsix_research.evaluation.sweep_validation import _folds


def test_synthetic_fold_plan_uses_held_windows_and_rejects_train(tmp_path):
    meta = tmp_path / 'micro_meta.json'
    plan = tmp_path / 'folds.json'
    write_json_utf8(meta, {'classification': 'SYNTHETIC'})
    pq.write_table(pa.table({'signal_available_ms': [100, 550, 999]}), tmp_path / 'micro_features.parquet')
    synthetic_folds(tmp_path, plan)
    frozen = _folds(read_json_utf8(plan))
    assert frozen[0].train_start_ms == 100
    assert frozen[0].test_end_ms == frozen[1].test_start_ms
    assert frozen[1].test_end_ms == 1000
    write_json_utf8(meta, {'classification': 'TRAIN'})
    with pytest.raises(ValueError, match='Only synthetic'):
        synthetic_folds(tmp_path, plan)


def test_calibration_tracks_groups_and_never_claims_unverified_reconciliation(tmp_path):
    replay, report = tmp_path / 'replay', tmp_path / 'report'
    replay.mkdir()
    report.mkdir()
    write_json_utf8(replay / 'manifest.json', dict(classification='TRAIN', plan_file='pilot-plan.yaml',
        config={'pilot-plan.yaml': 'a'*64, 'instruments.yaml': 'b'*64}, sources={}))
    write_json_utf8(tmp_path / 'power_report.json', {'horizons': [
        dict(horizon_days=60, min_symbol_power=.75, family_false_positive_rate=.05)]})
    pq.write_table(pa.table(dict(sample_id=['one','two','three'],
                                 instrument_id=['XAUUSD','XAUUSD','EURUSD'])), report / 'features.parquet')
    pq.write_table(pa.table(dict(sample_id=['one','two','three'], day=[1,1,2],
                                 group=['B','C','D'])), report / 'groups.parquet')
    for verified in (False, True):
        write_json_utf8(report / 'summary.json',
                        dict(classification='TRAIN', verified=verified, symbols=['XAUUSD','EURUSD']))
        if not verified:
            with pytest.raises(ValueError, match='reconciled'):
                calibration(tmp_path)
        else:
            calibration(tmp_path)
    text = (tmp_path / 'preregistration_calibration.md').read_text()
    assert 'TRAIN_DEVELOPMENT_ONLY' in text
    assert '| XAUUSD | UNAVAILABLE | UNAVAILABLE | 2 | 1 | 1 | 0 | 50.0% | 1 |' in text
    assert '| 60 | 75.0% | 5.0% |' in text
