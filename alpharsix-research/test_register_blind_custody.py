"""Custody checks use generated partitions and throwaway signatures, never a real mount."""
import hashlib
import json

import pytest

import register_blind_custody as custody
from io_utils import read_json_utf8, write_json_utf8
from run_claimed_blind import run
from test_frozen_blind_scorer import case, _repin
from test_run_claimed_blind import _files
from test_verify_blind_attestation import _sign

FAMILY = '00000000-0000-0000-0000-000000000016'


def _real_shaped_fixture(case, tmp_path, monkeypatch):
    root, grant = case
    path = root / 'micro_meta.json'
    meta = read_json_utf8(path)
    meta['classification'] = 'HOLDOUT'
    meta['holdout_registration_sha256'] = 'f'*64
    meta['holdout_custodian_key_sha256'] = 'e'*64
    meta['frozen_strategy_sha256'] = grant.strategy_sha256
    meta['execution_cost_evidence'] = {'status':'PINNED_SCOPE_MATCHED',
                                      'coverage_start_ms':grant.start_ms, 'coverage_end_ms':grant.end_ms}
    write_json_utf8(path, meta)
    grant = _repin(root, grant)
    declaration = tmp_path / 'custody.json'
    with pytest.raises(ValueError, match='disabled'):
        custody.prepare(root, FAMILY, 'operator', 'f'*64, declaration, env={})
    monkeypatch.setattr(custody, '_readonly_partition', lambda _path: None)
    assert custody.prepare(root, FAMILY, 'operator', 'f'*64, declaration,
                           env={'ALPHARSIX_BLIND_CUSTODY_ENABLED':'true'}) == grant.dataset_sha256
    return root, grant, declaration


def test_claim_only_after_custody_signature_and_exact_scope(case, tmp_path, monkeypatch):
    root, grant, descriptor = _real_shaped_fixture(case, tmp_path, monkeypatch)
    approval, plan, env, receipt = _files(tmp_path)
    doc = dict(read_json_utf8(plan), start_ms=grant.start_ms, end_ms=grant.end_ms,
               input_sha256=grant.dataset_sha256, cost_evidence_sha256=grant.cost_evidence_sha256)
    write_json_utf8(plan, doc)
    receipt.update(plan_sha256=hashlib.sha256(plan.read_bytes()).hexdigest(), input_sha256=grant.dataset_sha256)
    write_json_utf8(approval, dict(read_json_utf8(approval), plan_sha256=receipt['plan_sha256'],
                                  input_sha256=grant.dataset_sha256))
    env['ALPHARSIX_BLIND_APPROVAL_SHA256'] = receipt['approval_sha256'] = hashlib.sha256(approval.read_bytes()).hexdigest()
    monkeypatch.setattr('test_verify_blind_attestation.DOMAIN', custody.DOMAIN)
    sig, pub = _sign(tmp_path, descriptor)
    env.update(ALPHARSIX_BLIND_CUSTODIAN_ID='operator',
               ALPHARSIX_BLIND_CUSTODIAN_KEY_SHA256=hashlib.sha256(pub.read_bytes()).hexdigest(),
               ALPHARSIX_BLIND_CUSTODY_FAMILY_ID='caller override will be ignored')
    def fake_claim(_path, settings):
        assert settings['ALPHARSIX_BLIND_CUSTODY_FAMILY_ID'] == FAMILY
        assert settings['ALPHARSIX_BLIND_CUSTODY_START_MS'] == str(grant.start_ms)
        assert settings['ALPHARSIX_BLIND_CUSTODY_END_MS'] == str(grant.end_ms)
        return json.dumps(receipt).encode()

    result = run(approval, plan, root, env=env, custody_files=(descriptor,sig,pub), claim=fake_claim,
                 readonly=lambda _:None, scorer=lambda *_:{'status':'fixture'})
    assert result['publishable'] is False
    descriptor.write_bytes(descriptor.read_bytes() + b'\n')
    def should_not_claim(*_):
        pytest.fail('Accessed database before the custody signature was checked')
    with pytest.raises(ValueError, match='signature invalid'):
        run(approval, plan, root, env=env, custody_files=(descriptor,sig,pub), claim=should_not_claim)


def test_never_relabels_and_rejects_changed_partition(case, tmp_path, monkeypatch):
    root, grant = case
    target = tmp_path / 'not-registered'
    monkeypatch.setattr(custody, '_readonly_partition', lambda _path: None)
    with pytest.raises(ValueError, match='never relabels'):
        custody.prepare(root, FAMILY, 'operator', 'f'*64, target,
                        env={'ALPHARSIX_BLIND_CUSTODY_ENABLED':'true'})
    path = root / custody.CHECKSUM_FILES[1]
    path.write_bytes(path.read_bytes() + b'tamper')
    with pytest.raises(ValueError, match='SHA-256 mismatch'):
        custody.prepare(root, FAMILY, 'operator', 'f'*64, target, synthetic_fixture=True)
    assert not target.exists()
