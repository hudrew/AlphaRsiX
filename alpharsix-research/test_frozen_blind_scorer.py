"""Tests use only generated fixtures, including a mock privileged metadata path."""
from dataclasses import asdict, replace
import hashlib
from inspect import getsource
import json
from pathlib import Path
from uuid import uuid4

import pyarrow as pa
import pyarrow.parquet as pq
import pytest

import frozen_blind_scorer as scorer
import sweep_validation as sweep
from io_utils import read_json_utf8, sha256_file, write_json_utf8
from strategy_miner import materialize_micro_tables, proto_sweep_reversal
from test_sweep_validation import _case, BASE, DAY


def _checksum(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _repin(root, grant):
    check = {name: _checksum(root / name) for name in scorer.CHECKSUM_FILES}
    write_json_utf8(root / 'micro_checksums.json', check)
    meta = read_json_utf8(root / 'micro_meta.json')
    return replace(grant, dataset_sha256=sweep._digest(check),
                   cost_evidence_sha256=sweep._digest(meta['execution_cost_evidence']))


@pytest.fixture
def case(tmp_path):
    java, _, _ = _case(tmp_path)
    root = tmp_path / 'synthetic'
    materialize_micro_tables(java, root)
    f = root / 'micro_meta.json'
    meta = read_json_utf8(f)
    meta['holdout_window'] = {'start_ms': BASE, 'end_ms': BASE + 25 * DAY}
    meta['plan'].update(delayMs=250, maxAgeMs=5_000)
    meta['execution_cost_evidence'] = {'status': 'SYNTHETIC_COST_FIXTURE'}
    write_json_utf8(f, meta)
    grant = scorer.BlindScoreGrant(
        mode='SYNTHETIC_FIXTURE', task_id=str(uuid4()), claim_receipt_sha256='0'*64,
        plan_sha256='1'*64, dataset_sha256='2'*64, start_ms=BASE, end_ms=BASE + 25*DAY,
        freeze_sha256='3'*64, selection_sha256=sha256_file(Path(sweep.__file__)),
        strategy_sha256=sweep.sha256_text(getsource(proto_sweep_reversal)), cost_evidence_sha256='f'*64,
        frozen_rule=sweep.FrozenRule(.60),
    )
    return root, _repin(root, grant)


def test_cli_scores_fixed_fixture_and_reports_only_aggregate(case, tmp_path, capsys):
    root, grant = case
    path = tmp_path / 'grant.json'
    write_json_utf8(path, asdict(grant))
    with pytest.raises(SystemExit):
        scorer.main(['--partition', str(root), '--fixture-grant', str(path)])
    capsys.readouterr()
    assert scorer.main(['--synthetic-fixture', '--partition', str(root), '--fixture-grant', str(path)]) == 0
    result = json.loads(capsys.readouterr().out)
    assert result == scorer.score_claimed_partition(root, grant)
    assert result['stress_bps']['trades'] > 0
    assert result['status'] == 'SYNTHETIC_DIAGNOSTIC_ONLY'
    assert result['evidence_sufficient_for_review'] is False
    assert 'dropped_best_utc_days' not in result['stress_bps']
    assert 'entry_ms' not in json.dumps(result)
    assert 'row_id' not in json.dumps(result)


def test_hash_detects_parquet_modification_before_decoder(case, monkeypatch):
    root, grant = case
    path = root / 'micro_features.parquet'
    path.write_bytes(path.read_bytes() + b'tamper')
    monkeypatch.setattr(scorer.pq, 'ParquetFile', lambda *_: pytest.fail('opened mutated Parquet'))
    with pytest.raises(ValueError, match='Parquet checksum'):
        scorer.score_claimed_partition(root, grant)


def test_real_default_denies_before_file_reads_and_cli_never_accepts_real_mode(case, tmp_path, capsys):
    root, grant = case
    privileged = replace(grant, mode='PRIVILEGED_CLAIM')
    with pytest.raises(PermissionError, match='disabled'):
        scorer.score_claimed_partition(tmp_path / 'must-not-read', privileged)
    path = tmp_path / 'grant.json'
    write_json_utf8(path, asdict(privileged))
    with pytest.raises(SystemExit) as refused:
        scorer.main(['--synthetic-fixture', '--partition', str(root), '--fixture-grant', str(path)])
    assert refused.value.code == 2
    assert 'never accepts' in capsys.readouterr().err


def test_only_injected_privileged_adapter_can_score_mock_holdout(case):
    root, grant = case
    f = root / 'micro_meta.json'
    meta = read_json_utf8(f)
    meta['classification'] = 'HOLDOUT'
    meta['frozen_strategy_sha256'] = grant.strategy_sha256
    meta['execution_cost_evidence'] = {'status': 'PINNED_SCOPE_MATCHED', 'coverage_start_ms': grant.start_ms,
                                       'coverage_end_ms': grant.end_ms}
    write_json_utf8(f, meta)
    pinned = _repin(root, grant)
    with pytest.raises(PermissionError, match='Unexpected partition class'):
        scorer.score_claimed_partition(root, pinned)
    with pytest.raises(PermissionError, match='No blind grant'):
        scorer.score_claimed_partition(root, pinned, enable_real_holdout=True)
    privileged = replace(pinned, mode='PRIVILEGED_CLAIM')
    result = scorer.score_claimed_partition(root, privileged, enable_real_holdout=True)
    assert result['status'] == 'AGGREGATE_AWAITING_INDEPENDENT_REVIEW'
    assert result['stress_bps']['trades'] > 0
    meta['frozen_strategy_sha256'] = '0'*64
    write_json_utf8(f, meta)
    with pytest.raises(ValueError, match='pinned cost evidence'):
        scorer.score_claimed_partition(root, _repin(root, privileged), enable_real_holdout=True)
    meta['frozen_strategy_sha256'] = grant.strategy_sha256
    meta['execution_cost_evidence']['coverage_end_ms'] -= 1
    write_json_utf8(f, meta)
    with pytest.raises(ValueError, match='pinned cost evidence'):
        scorer.score_claimed_partition(root, _repin(root, privileged), enable_real_holdout=True)


def test_rejects_wrong_claim_contract_and_code(case):
    root, grant = case
    with pytest.raises(ValueError, match='frozen candidate'):
        scorer.score_claimed_partition(root, replace(grant, selection_sha256='f'*64))
    with pytest.raises(ValueError, match='outside the predeclared'):
        scorer.score_claimed_partition(root, replace(grant, frozen_rule=sweep.FrozenRule(.3)))
    with pytest.raises(ValueError, match='inventory does not match'):
        scorer.score_claimed_partition(root, replace(grant, dataset_sha256='f'*64))
    with pytest.raises(ValueError, match='cost evidence differs'):
        scorer.score_claimed_partition(root, replace(grant, cost_evidence_sha256='f'*64))
    with pytest.raises(ValueError, match='authorized instrument and window'):
        scorer.score_claimed_partition(root, replace(grant, end_ms=grant.end_ms-1))


def test_interval_discards_labels_unavailable_at_cutoff(case):
    root, grant = case
    before = scorer.score_claimed_partition(root, grant)
    path = root / 'micro_labels.parquet'
    table = pq.read_table(path)
    labels = table.to_pylist()
    for label in labels:
        if label['row_id'] == 'r_0000' and label['direction'] == 1:
            label['label_available_ms'] = grant.end_ms
            label['normal_bps'] = label['stress_bps'] = 12345.0
    pq.write_table(pa.Table.from_pylist(labels, schema=table.schema), path)
    after = scorer.score_claimed_partition(root, _repin(root, grant))
    assert after['stress_bps']['trades'] == before['stress_bps']['trades'] - 1
    assert after['stress_bps']['sum_bps'] < before['stress_bps']['sum_bps']
