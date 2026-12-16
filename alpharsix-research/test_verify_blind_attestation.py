"""Independent review uses generated artifacts and throwaway Ed25519 keys only."""
from hashlib import sha256
import json
import os
import subprocess

import pytest

from verify_blind_attestation import DOMAIN, prepare, verify
from test_run_claimed_blind import _files
from run_claimed_blind import run


def _fixture(tmp):
    approval, plan, env, c = _files(tmp)
    claim = json.dumps(c).encode()
    agg = dict(trades=2, active_utc_days=2, sum_bps=4., mean_bps=2.,
               max_trade_path_drawdown_bps=1., mean_bps_excluding_best_5pct_utc_days=1.)
    score = dict(schema=1, family='sweep_reversal', status='AGGREGATE_AWAITING_INDEPENDENT_REVIEW',
                 task_id=c['task'], claim_receipt_sha256=sha256(claim).hexdigest(),
                 plan_sha256=c['plan_sha256'], dataset_sha256=c['input_sha256'], freeze_sha256='a'*64,
                 cost_evidence_sha256='f'*64, signals=3, normal_bps=agg, stress_bps=agg,
                 e_ratio=dict(samples=3, mean_mfe_atr=1., mean_mae_atr=.5, e_ratio=2.),
                 evidence_sufficient_for_review=False)
    dest = tmp / 'private'
    result = run(approval, plan, tmp / 'no-real-data', env=env, claim=lambda *_:claim,
                 readonly=lambda *_:None, scorer=lambda *_:score, archive_dir=dest)
    assert result['publishable'] is False
    assert os.stat(dest).st_mode & 0o777 == 0o700
    files = (dest / 'private_review.json', dest / 'claim.json')
    assert all(os.stat(f).st_mode & 0o777 == 0o600 for f in files)
    return *files, env['ALPHARSIX_BLIND_APPROVAL_SHA256']


def _sign(tmp, attestation):
    priv, pub, msg, sig = [tmp / x for x in ('fixture.pem','fixture.der','message','fixture.sig')]
    subprocess.run(['openssl','genpkey','-algorithm','ed25519','-out',str(priv)], check=True, capture_output=True)
    subprocess.run(['openssl','pkey','-in',str(priv),'-pubout','-outform','DER','-out',str(pub)],
                   check=True, capture_output=True)
    msg.write_bytes(DOMAIN + attestation.read_bytes())
    subprocess.run(['openssl','pkeyutl','-sign','-rawin','-inkey',str(priv),'-in',str(msg),'-out',str(sig)],
                   check=True, capture_output=True)
    return sig, pub


def test_independent_signature_validates_exact_archive_without_publishing(tmp_path):
    summary, claim, pin = _fixture(tmp_path)
    att = tmp_path / 'attestation.json'
    prepare(summary, claim, pin, 'fixture-reviewer', 'REVIEWED_PRIVATE_ONLY', att)
    sig, pub = _sign(tmp_path, att)
    args = dict(approval_pin=pin, reviewer='fixture-reviewer', key_pin=sha256(pub.read_bytes()).hexdigest())
    result = verify(summary, claim, att, sig, pub, **args)
    assert result['status'] == 'INDEPENDENT_PRIVATE_SIGNATURE_VERIFIED'
    assert result['publishable'] is False
    assert 'normal_bps' not in result
    with pytest.raises(ValueError, match='configured pin'):
        verify(summary, claim, att, sig, pub, **dict(args, key_pin='0'*64))
    with pytest.raises(ValueError, match='Signed review content'):
        verify(summary, claim, att, sig, pub, **dict(args, reviewer='another-reviewer'))
    summary.write_bytes(summary.read_bytes() + b'\n')
    with pytest.raises(ValueError, match='Signed review content'):
        verify(summary, claim, att, sig, pub, **args)
    att.write_bytes(att.read_bytes() + b'\n')
    with pytest.raises(ValueError, match='signature invalid'):
        verify(summary, claim, att, sig, pub, **args)


def test_wrong_approval_and_raw_fields_do_not_produce_signing_request(tmp_path):
    summary, claim, pin = _fixture(tmp_path)
    target = tmp_path / 'absent.json'
    with pytest.raises(ValueError, match='independent approval'):
        prepare(summary, claim, '0'*64, 'fixture-reviewer', 'REVIEWED_PRIVATE_ONLY', target)
    doc = json.loads(summary.read_bytes())
    doc['review']['normal_bps']['row_id'] = 'must-not-appear'
    summary.write_text(json.dumps(doc), encoding='utf-8')
    with pytest.raises(ValueError, match='Unexpected field'):
        prepare(summary, claim, pin, 'fixture-reviewer', 'REVIEWED_PRIVATE_ONLY', target)
    assert not target.exists()
