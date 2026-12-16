"""The private materialization chain never reads broker or user data."""
from dataclasses import replace
from pathlib import Path

import pytest

from frozen_blind_scorer import score_claimed_partition
from io_utils import read_json_utf8, sha256_file, write_json_utf8
import materialize_blind_partition as materializer
from register_blind_custody import prepare
from strategy_miner import materialize_micro_tables
from sweep_validation import _digest
from test_frozen_blind_scorer import case
from test_sweep_validation import _case, BASE, DAY

FAMILY = '00000000-0000-0000-0000-000000000016'


def _staged(tmp, private=False):
    java, _, _ = _case(tmp)
    p = java / 'micro_manifest.json'
    m = read_json_utf8(p)
    m['holdout_window'] = dict(start_ms=BASE, end_ms=BASE + 25*DAY)
    m['plan'].update(delayMs=250, maxAgeMs=5000)
    if private:
        m.update(classification='HOLDOUT', kind='PRIVATE_HOLDOUT_MICRO_WIDE_TABLES',
                 holdout_registration_sha256='1'*64, holdout_custodian_key_sha256='2'*64,
                 frozen_strategy_sha256='3'*64,
                 execution_cost_evidence=dict(status='PINNED_SCOPE_MATCHED',
                                              coverage_start_ms=BASE, coverage_end_ms=BASE+25*DAY))
    else:
        m['execution_cost_evidence'] = dict(status='SYNTHETIC_COST_FIXTURE')
    write_json_utf8(p, m)
    return java, sha256_file(p)


def test_stream_to_custody_and_score_generated_fixture(tmp_path, case):
    _, fixture_grant = case
    java, expected = _staged(tmp_path / 'b')
    dst = tmp_path / 'partition'
    digest = materializer.materialize(java, dst, manifest_sha256=expected, synthetic_fixture=True)
    meta = read_json_utf8(dst / 'micro_meta.json')
    assert meta['classification'] == 'SYNTHETIC'
    assert 'trading_days' not in meta
    assert prepare(dst, FAMILY, 'fixture', 'c'*64, tmp_path / 'signed-input.json',
                   synthetic_fixture=True) == digest
    grant = replace(fixture_grant, dataset_sha256=digest,
                    cost_evidence_sha256=_digest(meta['execution_cost_evidence']))
    out = score_claimed_partition(dst, grant)
    assert out['status'] == 'SYNTHETIC_DIAGNOSTIC_ONLY'


def test_no_development_relabeled_and_private_path_default_off(tmp_path, monkeypatch):
    java, expected = _staged(tmp_path, private=True)
    with pytest.raises(ValueError, match='disabled'):
        materializer.materialize(java, tmp_path / 'off', manifest_sha256=expected, env={})
    with pytest.raises(ValueError, match='never relabels'):
        materializer.materialize(java, tmp_path / 'fixture', manifest_sha256=expected, synthetic_fixture=True)
    with pytest.raises(ValueError, match='schema or kind'):
        materialize_micro_tables(java, tmp_path / 'public_dev')
    monkeypatch.setattr(materializer, '_readonly_partition', lambda _:None)
    out = tmp_path / 'private_mock'
    digest = materializer.materialize(java, out, manifest_sha256=expected,
                                      env={'ALPHARSIX_BLIND_MATERIALIZE_ENABLED':'true'})
    meta = read_json_utf8(out / 'micro_meta.json')
    assert meta['classification'] == 'HOLDOUT'
    assert meta['frozen_strategy_sha256'] == '3'*64
    assert digest == _digest(read_json_utf8(out / 'micro_checksums.json'))


def test_corrupt_export_never_finalizes_marker(tmp_path):
    java, expected = _staged(tmp_path)
    with (java / 'micro_labels.jsonl').open('ab') as f:
        f.write(b'\n')
    dst = tmp_path / 'partition'
    with pytest.raises(ValueError, match='SHA-256'):
        materializer.materialize(java, dst, manifest_sha256=expected, synthetic_fixture=True)
    assert not (dst / 'micro_checksums.json').exists()
