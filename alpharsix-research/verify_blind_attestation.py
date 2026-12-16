"""Prepare and verify an independent signature over private BLIND aggregates. Never publishes."""
from __future__ import annotations

import argparse
import json
import math
import os
import re
import subprocess
import tempfile
import time
from pathlib import Path

from run_claimed_blind import _is_sha, _is_uuid, _read, _sha, _strict_json

DOMAIN = b"AlphaRsiX/PRIVATE-BLIND-AGGREGATE-REVIEW/v1\n"
SPKI_HEADER = bytes.fromhex('302a300506032b6570032100')
ARCHIVE_FIELDS = {'kind', 'publishable', 'task', 'claim_receipt_sha256', 'review'}
CLAIM_FIELDS = {'kind', 'classification', 'queue', 'workspace', 'task', 'epoch', 'plan_sha256',
                'input_sha256', 'approval_sha256'}
HASH_FIELDS = {'claim_receipt_sha256', 'plan_sha256', 'dataset_sha256', 'freeze_sha256', 'cost_evidence_sha256'}
SCORE_FIELDS = {'schema', 'family', 'status', 'task_id', 'signals', 'e_ratio', 'normal_bps', 'stress_bps',
                'evidence_sufficient_for_review'} | HASH_FIELDS
AGG_FIELDS = {'trades', 'active_utc_days', 'sum_bps', 'mean_bps', 'max_trade_path_drawdown_bps',
              'mean_bps_excluding_best_5pct_utc_days'}
RATIO_FIELDS = {'samples', 'mean_mfe_atr', 'mean_mae_atr', 'e_ratio'}
DECISIONS = {'REVIEWED_PRIVATE_ONLY', 'REJECTED_PRIVATE_ONLY'}


def _exact(value, fields):
    return isinstance(value, dict) and set(value) == fields


def _count(value):
    return type(value) is int and 0 <= value <= 100_000


def _number(value):
    return value is None or (type(value) in (int, float) and math.isfinite(value) and abs(value) <= 1e16)


def _request(archive_raw, claim_raw, approval_pin, reviewer, decision, issued_ms):
    a, c = _strict_json(archive_raw), _strict_json(claim_raw)
    if not isinstance(reviewer, str) or not re.fullmatch(r'[A-Za-z0-9_-]{1,64}', reviewer):
        raise ValueError('Expected independently configured reviewer ID')
    if decision not in DECISIONS or type(issued_ms) is not int or issued_ms <= 0:
        raise ValueError('Invalid private reviewer decision or time')
    if (not _exact(c, CLAIM_FIELDS) or c['kind'] != 'DB_BLIND_FROZEN_SWEEP_CLAIM'
            or c['classification'] != 'HOLDOUT' or c['queue'] != 'BLIND'
            or type(c['epoch']) is not int or c['epoch'] != 1
            or not all(_is_uuid(c[k]) for k in ('task','workspace'))
            or not all(_is_sha(c[k]) for k in ('approval_sha256','plan_sha256','input_sha256'))
            or not _is_sha(approval_pin) or c['approval_sha256'] != approval_pin):
        raise ValueError('Claim does not match pinned independent approval')
    if (not _exact(a, ARCHIVE_FIELDS) or a['kind'] != 'PRIVATE_BLIND_REVIEW_ONLY'
            or a['publishable'] is not False or a['task'] != c['task']
            or a['claim_receipt_sha256'] != _sha(claim_raw)):
        raise ValueError('Summary does not match claim bytes')
    score = a['review']
    if (not _exact(score, SCORE_FIELDS) or type(score['schema']) is not int or score['schema'] != 1
            or score['family'] != 'sweep_reversal' or score['status'] != 'AGGREGATE_AWAITING_INDEPENDENT_REVIEW'
            or score['task_id'] != c['task'] or score['claim_receipt_sha256'] != a['claim_receipt_sha256']
            or score['plan_sha256'] != c['plan_sha256'] or score['dataset_sha256'] != c['input_sha256']
            or not all(_is_sha(score[k]) for k in HASH_FIELDS)
            or type(score['evidence_sufficient_for_review']) is not bool or not _count(score['signals'])):
        raise ValueError('Invalid or unbound private aggregate')
    for k in ('normal_bps', 'stress_bps', 'e_ratio'):
        v = score[k]
        fields = AGG_FIELDS if k.endswith('_bps') else RATIO_FIELDS
        counts = {'trades', 'active_utc_days'} if k.endswith('_bps') else {'samples'}
        if not _exact(v, fields) or not all(_number(v[key]) for key in fields - counts):
            raise ValueError('Unexpected field or nonscalar result in private aggregate')
        if not all(_count(v[key]) and v[key] <= score['signals'] for key in counts):
            raise ValueError('Invalid count in aggregate')
        if k.endswith('_bps') and v['active_utc_days'] > v['trades']:
            raise ValueError('Aggregate day count exceeds trade count')
    return {
        'schema': 1, 'kind': 'PRIVATE_BLIND_AGGREGATE_ATTESTATION', 'reviewer': reviewer, 'decision': decision,
        'issued_at_ms': issued_ms, 'publishable': False,
        'workspace': c['workspace'], 'task': c['task'], 'approval_sha256': approval_pin,
        'claim_receipt_sha256': _sha(claim_raw), 'private_aggregate_sha256': _sha(archive_raw),
        'plan_sha256': c['plan_sha256'], 'input_sha256': c['input_sha256'], 'freeze_sha256': score['freeze_sha256'],
        'cost_evidence_sha256': score['cost_evidence_sha256'],
    }


def prepare(summary, claim, approval_pin, reviewer, decision, output, *, now_ms=None):
    now_ms = time.time_ns() // 1_000_000 if now_ms is None else now_ms
    doc = _request(_read(summary), _read(claim), approval_pin, reviewer, decision, now_ms)
    raw = (json.dumps(doc, sort_keys=True, indent=2, allow_nan=False) + '\n').encode()
    with output.open('xb') as handle:
        handle.write(raw)
    return _sha(raw)


def _verify_signature(message, detached, public_key, key_pin):
    if len(detached) != 64 or len(public_key) != 44 or not public_key.startswith(SPKI_HEADER):
        raise ValueError('Expected detached Ed25519 signature and DER public key')
    if not _is_sha(key_pin) or _sha(public_key) != key_pin:
        raise ValueError('Independent reviewer key does not match configured pin')
    with tempfile.TemporaryDirectory(prefix='alpha-private-review-') as temp:
        p = Path(temp)
        for name, content in [('message', message), ('sign', detached), ('public.der', public_key)]:
            (p / name).write_bytes(content)
        r = subprocess.run(['openssl', 'pkeyutl', '-verify', '-pubin', '-keyform', 'DER',
                            '-inkey', str(p / 'public.der'), '-rawin', '-in', str(p / 'message'),
                            '-sigfile', str(p / 'sign')], capture_output=True, check=False, timeout=10)
        if r.returncode:
            raise ValueError('Independent reviewer signature invalid')


def verify(summary, claim, envelope, signature, public_key, *, approval_pin, reviewer, key_pin):
    raw = _read(envelope)
    _verify_signature(DOMAIN + raw, _read(signature), _read(public_key), key_pin)
    doc = _strict_json(raw)
    if not isinstance(doc, dict):
        raise ValueError('Malformed private attestation')
    claimed = _request(_read(summary), _read(claim), approval_pin, reviewer, doc.get('decision'),
                       doc.get('issued_at_ms'))
    if (type(doc.get('schema')) is not int or doc.get('publishable') is not False or
            claimed != doc or doc['issued_at_ms'] > time.time_ns() // 1_000_000 + 300_000):
        raise ValueError('Signed review content or time does not match the expected private result')
    return {'status': 'INDEPENDENT_PRIVATE_SIGNATURE_VERIFIED', 'decision': claimed['decision'],
            'attestation_sha256': _sha(raw), 'publishable': False}


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    subs = ap.add_subparsers(dest='action', required=True)
    for name in ('prepare', 'verify'):
        p = subs.add_parser(name)
        p.add_argument('summary', type=Path)
        p.add_argument('claim', type=Path)
        p.add_argument('attestation', type=Path)
        if name == 'prepare':
            p.add_argument('decision', choices=sorted(DECISIONS))
        else:
            p.add_argument('signature', type=Path)
            p.add_argument('public_key', type=Path)
    a = ap.parse_args(argv)
    pin = os.environ.get('ALPHARSIX_BLIND_APPROVAL_SHA256')
    reviewer = os.environ.get('ALPHARSIX_BLIND_REVIEWER_ID')
    if a.action == 'prepare':
        print(prepare(a.summary, a.claim, pin, reviewer, a.decision, a.attestation))
    else:
        print(json.dumps(verify(a.summary, a.claim, a.attestation, a.signature, a.public_key,
                                approval_pin=pin, reviewer=reviewer,
                                key_pin=os.environ.get('ALPHARSIX_BLIND_REVIEWER_KEY_SHA256')), sort_keys=True))
    return 0


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except Exception as e:
        import sys
        print(f'Private attestation unavailable ({type(e).__name__})', file=sys.stderr)
        raise SystemExit(2)
