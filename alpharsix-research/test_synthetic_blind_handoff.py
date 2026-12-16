"""CLI verification against actual synthetic development outputs and one fixture ledger."""
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import time
from uuid import uuid4

import pytest

from strategy_miner import materialize_micro_tables
from sweep_validation import run
from synthetic_blind_handoff import DOMAIN, _digest, _sha
from test_sweep_validation import _case

pytestmark = pytest.mark.skipif(not shutil.which('openssl'), reason='OpenSSL is required for fixture signing')
CLI = Path(__file__).with_name('synthetic_blind_handoff.py')


@pytest.fixture
def case(tmp_path):
    java, plan, folds = _case(tmp_path)
    table = tmp_path / 'parquet'
    materialize_micro_tables(java, table)
    result = tmp_path / 'development'
    report = run(table, plan, result)
    ledger_path = result / 'fold_ledger.jsonl'
    freeze = json.loads(ledger_path.read_text(encoding='utf-8').splitlines()[0])
    assert freeze['status'] == 'RULE_FROZEN'
    end = folds[-1]['test_end_ms']
    now = time.time_ns() // 1_000_000
    doc = {
        'schema': 1, 'kind': 'SYNTHETIC_BLIND_HANDOFF', 'request_id': str(uuid4()),
        'authority_id': 'fixture-registrar', 'audience': 'fixture-custodian',
        'issued_at_ms': now - 5_000, 'expires_at_ms': now + 300_000,
        'candidate': {
            'report_sha256': _sha((result / 'report.json').read_bytes()),
            'ledger_sha256': _sha(ledger_path.read_bytes()),
            'freeze_sha256': freeze['freeze_sha256'],
            'development_dataset_sha256': report['dataset_sha256'],
            'strategy_sha256': freeze['strategy_sha256'],
            'selection_sha256': freeze['selection_sha256'],
            'cost_evidence_sha256': _digest(report['execution_cost_evidence']),
        },
        'split': {
            'kind': 'SYNTHETIC_BLIND_FIXTURE', 'family_id': str(uuid4()), 'dataset_sha256': 'f' * 64,
            'start_ms': end, 'end_ms': end + 86_400_000,
        },
    }
    key = tmp_path / 'test-key.pem'
    pub = tmp_path / 'test-public.der'
    subprocess.run(['openssl', 'genpkey', '-algorithm', 'ED25519', '-out', str(key)],
                   check=True, capture_output=True)
    subprocess.run(['openssl', 'pkey', '-in', str(key), '-pubout', '-outform', 'DER', '-out', str(pub)],
                   check=True, capture_output=True)
    return tmp_path, result, doc, key, pub


def _signed(case, doc, tag='approval'):
    tmp, result, _, key, pub = case
    raw = json.dumps(doc, sort_keys=True).encode()
    auth, message, sig = (tmp / (tag + suffix) for suffix in ('.json', '.msg', '.sig'))
    auth.write_bytes(raw)
    message.write_bytes(DOMAIN + raw)
    subprocess.run(
        ['openssl', 'pkeyutl', '-sign', '-inkey', str(key), '-rawin', '-in', str(message), '-out', str(sig)],
        check=True, capture_output=True,
    )
    return [
        '--authorization', str(auth), '--signature', str(sig), '--public-key', str(pub),
        '--key-sha256', _sha(pub.read_bytes()), '--authority-id', 'fixture-registrar',
        '--audience', 'fixture-custodian', '--report', str(result / 'report.json'),
        '--ledger', str(result / 'fold_ledger.jsonl'),
    ]


def _cli(*args):
    return subprocess.run([sys.executable, '-B', str(CLI), *args], capture_output=True, text=True, timeout=15)


def _init(case):
    db = case[0] / 'fixture.sqlite'
    info = _cli('init-fixture-ledger', str(db))
    assert info.returncode == 0, info.stderr
    return db


def test_signed_preflight_is_read_only_and_claim_is_atomic(case):
    _, _, doc, _, _ = case
    args = _signed(case, doc)
    db = _init(case)
    preview = _cli('preflight', *args)
    assert preview.returncode == 0, preview.stderr
    assert json.loads(preview.stdout)['status'] == 'SYNTHETIC_PREFLIGHT_ONLY'
    with sqlite3.connect(db) as con:
        assert con.execute('SELECT COUNT(*) FROM claimed').fetchone()[0] == 0
    with ThreadPoolExecutor(max_workers=2) as pool:
        requests = [pool.submit(_cli, 'claim', '--claim-db', str(db), *args) for _ in range(2)]
        ok, refused = sorted((p.result() for p in requests), key=lambda p: p.returncode)
    assert ok.returncode == 0, ok.stderr
    assert refused.returncode == 2
    receipt = json.loads(ok.stdout)
    assert receipt['status'] == 'SYNTHETIC_HANDOFF_CLAIMED_NO_EXECUTION'
    assert receipt['evidence'] == 'NOT_EVALUATED'
    with sqlite3.connect(db) as con:
        assert [json.loads(row) for (row,) in con.execute('SELECT receipt FROM claimed')] == [receipt]


def test_reissue_same_digest_or_adjacent_overlap_cannot_reset_consumption(case):
    _, _, doc, _, _ = case
    db = _init(case)
    initial = _cli('claim', '--claim-db', str(db), *_signed(case, doc))
    assert initial.returncode == 0, initial.stderr
    for value in [
        dict(doc['split'], family_id=str(uuid4())),
        dict(doc['split'], dataset_sha256='e' * 64, end_ms=doc['split']['end_ms'] + 1000),
    ]:
        reissued = dict(doc, request_id=str(uuid4()), split=value)
        denied = _cli('claim', '--claim-db', str(db), *_signed(case, reissued))
        assert denied.returncode == 2 and 'already claimed' in denied.stderr


def test_changes_to_signed_bytes_or_pinned_key_are_refused(case):
    _, _, doc, _, _ = case
    args = _signed(case, doc)
    auth = Path(args[1])
    auth.write_bytes(auth.read_bytes() + b' ')
    bad = _cli('preflight', *args)
    assert bad.returncode == 2 and 'signature' in bad.stderr
    args = _signed(case, doc)
    args[args.index('--key-sha256') + 1] = '0' * 64
    bad = _cli('preflight', *args)
    assert bad.returncode == 2 and 'authority key checksum' in bad.stderr


@pytest.mark.parametrize('mutation,msg', [
    ('real', 'opaque synthetic split'),
    ('cost', 'cost identity'),
    ('expiry', 'expired'),
    ('cutoff', 'overlaps the development period'),
    ('audience', 'authorization scope'),
])
def test_refuses_wrong_scope_expiry_cost_or_split(case, mutation, msg):
    _, _, doc, _, _ = case
    if mutation == 'real':
        doc['split']['kind'] = 'HOLDOUT'
    elif mutation == 'cost':
        doc['candidate']['cost_evidence_sha256'] = '0' * 64
    elif mutation == 'expiry':
        doc['expires_at_ms'] = doc['issued_at_ms'] + 1
    elif mutation == 'cutoff':
        doc['split']['start_ms'] -= 1
    elif mutation == 'audience':
        doc['audience'] = 'wrong-reviewer'
    denied = _cli('preflight', *_signed(case, doc))
    assert denied.returncode == 2 and msg in denied.stderr


def test_candidate_report_binding_is_exact_bytes(case):
    _, result, doc, _, _ = case
    args = _signed(case, doc)
    path = result / 'report.json'
    path.write_bytes(path.read_bytes() + b'\n')
    denied = _cli('preflight', *args)
    assert denied.returncode == 2 and 'artifacts differ' in denied.stderr
