"""Synthetic-only preflight for an independent blind review; never reads a blind partition.

The custodian pins the Ed25519 key hash and owns a fresh local fixture ledger.
Success records one handoff claim, not execution, evidence, publication, or a pass.
Production authorization still belongs to the independent registry and its executor.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import sqlite3
import subprocess
import tempfile
import time
from uuid import UUID

DOMAIN = b'AlphaRsiX/SYNTHETIC-BLIND-HANDOFF/v1\n'
ED25519_SPKI_PREFIX = bytes.fromhex('302a300506032b6570032100')
KIND = 'SYNTHETIC_BLIND_HANDOFF'
MAX_VALID_MS = 3_600_000
MAX_META = 1 << 20
MAX_I64 = (1 << 63) - 1
APP_ID = 0x41525853
AUTH_FIELDS = {
    'schema', 'kind', 'request_id', 'authority_id', 'audience',
    'issued_at_ms', 'expires_at_ms', 'candidate', 'split',
}
CANDIDATE_HASHES = {
    'report_sha256', 'ledger_sha256', 'freeze_sha256',
    'development_dataset_sha256', 'strategy_sha256', 'selection_sha256', 'cost_evidence_sha256',
}
SPLIT_FIELDS = {'kind', 'family_id', 'dataset_sha256', 'start_ms', 'end_ms'}


def _sha(raw):
    return hashlib.sha256(raw).hexdigest()


def _digest(value):
    return _sha(json.dumps(value, sort_keys=True, separators=(',', ':'), allow_nan=False).encode())


def _load(raw):
    def pairs(items):
        result = {}
        for name, value in items:
            if name in result:
                raise ValueError('Duplicate JSON field')
            result[name] = value
        return result
    return json.loads(raw, object_pairs_hook=pairs, parse_constant=lambda _: _fail('Invalid JSON number'))


def _fail(msg):
    raise ValueError(msg)


def _read(path, limit):
    if path.is_symlink() or not path.is_file():
        raise ValueError('Expected a local regular metadata file')
    with path.open('rb') as file:
        raw = file.read(limit + 1)
    if not 0 < len(raw) <= limit:
        raise ValueError('Metadata size outside fixture limits')
    return raw


def _is_sha(val):
    return isinstance(val, str) and re.fullmatch('[0-9a-f]{64}', val) is not None


def _is_id(val):
    return isinstance(val, str) and re.fullmatch('[a-zA-Z0-9_-]{1,64}', val) is not None


def _is_uuid(val):
    try:
        return isinstance(val, str) and str(UUID(val)) == val and val != '00000000-0000-0000-0000-000000000000'
    except ValueError:
        return False


def _is_ms(val):
    return type(val) is int and 0 < val <= MAX_I64


def _dict_with(value, fields):
    return isinstance(value, dict) and set(value) == fields


def _verify(raw, detached, pubkey, key_sha256):
    if not _is_sha(key_sha256) or _sha(pubkey) != key_sha256:
        raise ValueError('Pinned authority key checksum mismatch')
    if len(pubkey) != 44 or not pubkey.startswith(ED25519_SPKI_PREFIX) or len(detached) != 64:
        raise ValueError('Expected Ed25519 DER public key and detached signature')
    with tempfile.TemporaryDirectory(prefix='alpha-blind-signature-') as tmp:
        d = Path(tmp)
        (d / 'key.der').write_bytes(pubkey)
        (d / 'message').write_bytes(DOMAIN + raw)
        (d / 'signature').write_bytes(detached)
        checked = subprocess.run(
            ['openssl', 'pkeyutl', '-verify', '-pubin', '-keyform', 'DER', '-inkey', str(d / 'key.der'),
             '-rawin', '-in', str(d / 'message'), '-sigfile', str(d / 'signature')],
            capture_output=True, timeout=10, check=False,
        )
    if checked.returncode:
        raise ValueError('Invalid authorization signature')


def _candidate(report_raw, ledger_raw, expected):
    if _sha(report_raw) != expected['report_sha256'] or _sha(ledger_raw) != expected['ledger_sha256']:
        raise ValueError('Frozen candidate artifacts differ from authorization')
    report = _load(report_raw)
    if (not isinstance(report, dict) or report.get('classification') != 'SYNTHETIC' or
            report.get('scope') != 'DEVELOPMENT_OOS_ONLY' or report.get('family') != 'sweep_reversal' or
            report.get('status') != 'INSUFFICIENT_EVIDENCE' or
            report.get('dataset_sha256') != expected['development_dataset_sha256'] or
            not isinstance(report.get('execution_cost_evidence'), dict) or
            _digest(report['execution_cost_evidence']) != expected['cost_evidence_sha256']):
        raise ValueError('Expected matching synthetic development report and cost identity')
    folds = report.get('development_folds')
    entries = [_load(line) for line in ledger_raw.splitlines() if line.strip()]
    if (not isinstance(folds, list) or not 2 <= len(folds) == len(entries) <= 12 or
            any(not isinstance(f, dict) for f in folds) or any(not isinstance(e, dict) for e in entries)):
        raise ValueError('Development report and freeze ledger disagree')
    selected = []
    dev_end_ms = 0
    for score, entry in zip(folds, entries):
        freeze = entry.pop('freeze_sha256', None)
        if (not _is_sha(freeze) or _digest(entry) != freeze or score.get('freeze_sha256') != freeze or
                not isinstance(entry.get('fold'), dict) or score.get('fold') != entry['fold'] or
                entry.get('dataset_sha256') != expected['development_dataset_sha256']):
            raise ValueError('Freeze ledger hash, fold or dataset mismatch')
        end = entry['fold'].get('test_end_ms')
        if not _is_ms(end):
            raise ValueError('Invalid development fold cutoff')
        dev_end_ms = max(dev_end_ms, end)
        if freeze == expected['freeze_sha256']:
            if entry.get('status') != 'RULE_FROZEN' or not isinstance(entry.get('frozen_rule'), dict) or not entry['frozen_rule']:
                raise ValueError('No selected frozen rule')
            if (entry.get('strategy_sha256') != expected['strategy_sha256'] or
                    entry.get('selection_sha256') != expected['selection_sha256']):
                raise ValueError('Frozen code identity mismatch')
            selected.append(entry['frozen_rule'])
    if len(selected) != 1:
        raise ValueError('Expected exactly one named candidate freeze')
    return dev_end_ms


def preflight(*, authorization, signature, public_key, key_sha256, authority_id, audience, report, ledger):
    raw = _read(authorization, MAX_META)
    _verify(raw, _read(signature, 64), _read(public_key, 44), key_sha256)
    doc = _load(raw)
    now = time.time_ns() // 1_000_000
    if (not _dict_with(doc, AUTH_FIELDS) or type(doc['schema']) is not int or doc['schema'] != 1 or
            doc['kind'] != KIND or not _is_id(authority_id) or not _is_id(audience) or
            doc['authority_id'] != authority_id or doc['audience'] != audience or not _is_uuid(doc['request_id'])):
        raise ValueError('Invalid synthetic handoff authorization scope')
    issued, expiry = doc['issued_at_ms'], doc['expires_at_ms']
    if not (_is_ms(issued) and _is_ms(expiry) and issued <= now < expiry <= issued + MAX_VALID_MS):
        raise ValueError('Authorization expired, not yet valid, or too long lived')
    c, s = doc['candidate'], doc['split']
    if not _dict_with(c, CANDIDATE_HASHES) or not all(_is_sha(x) for x in c.values()):
        raise ValueError('Invalid candidate hash bindings')
    if (not _dict_with(s, SPLIT_FIELDS) or s['kind'] != 'SYNTHETIC_BLIND_FIXTURE' or
            not _is_uuid(s['family_id']) or not _is_sha(s['dataset_sha256']) or
            not _is_ms(s['start_ms']) or not _is_ms(s['end_ms']) or s['start_ms'] >= s['end_ms'] or
            s['dataset_sha256'] == c['development_dataset_sha256']):
        raise ValueError('Invalid opaque synthetic split reference')
    if _candidate(_read(report, MAX_META), _read(ledger, MAX_META), c) > s['start_ms']:
        raise ValueError('Synthetic split overlaps the development period')
    return doc, _sha(raw)


def init(path):
    # The fixture custodian holds exclusive ownership of this path and its parent.
    with path.open('xb'):
        pass
    with sqlite3.connect(path) as db:
        db.executescript(f"""
            PRAGMA application_id={APP_ID};
            CREATE TABLE claimed(
                request_id TEXT PRIMARY KEY,
                authorization_sha256 TEXT NOT NULL UNIQUE,
                family_id TEXT NOT NULL,
                split_sha256 TEXT NOT NULL UNIQUE,
                start_ms INTEGER NOT NULL,
                end_ms INTEGER NOT NULL,
                receipt TEXT NOT NULL
            );
        """)


def claim(path, doc, authorization_sha256, key_sha256):
    if path.is_symlink() or not path.is_file():
        raise ValueError('Fixture claim ledger must already exist')
    c, s = doc['candidate'], doc['split']
    with sqlite3.connect(path.resolve().as_uri() + '?mode=rw', uri=True, timeout=5) as db:
        if db.execute('PRAGMA application_id').fetchone()[0] != APP_ID:
            raise ValueError('Not a synthetic claim ledger')
        # BEGIN IMMEDIATE serializes all processes sharing this one trusted ledger.
        db.execute('BEGIN IMMEDIATE')
        now = time.time_ns() // 1_000_000
        if not doc['issued_at_ms'] <= now < doc['expires_at_ms']:
            raise ValueError('Authorization expired before claim')
        if db.execute('''SELECT 1 FROM claimed
            WHERE request_id=? OR authorization_sha256=? OR split_sha256=?
               OR (family_id=? AND start_ms<? AND end_ms>?)''',
            (doc['request_id'], authorization_sha256, s['dataset_sha256'], s['family_id'], s['end_ms'], s['start_ms'])
        ).fetchone():
            raise ValueError('Synthetic request or split was already claimed')
        receipt = {
            'schema': 1, 'status': 'SYNTHETIC_HANDOFF_CLAIMED_NO_EXECUTION',
            'authorization_sha256': authorization_sha256, 'key_sha256': key_sha256,
            'authority_id': doc['authority_id'], 'audience': doc['audience'],
            'request_id': doc['request_id'], 'candidate': c, 'split': s,
            'claimed_at_ms': now, 'authorization_expires_at_ms': doc['expires_at_ms'],
            'evidence': 'NOT_EVALUATED',
        }
        db.execute('INSERT INTO claimed VALUES (?,?,?,?,?,?,?)',
                   (doc['request_id'], authorization_sha256, s['family_id'], s['dataset_sha256'],
                    s['start_ms'], s['end_ms'], json.dumps(receipt, sort_keys=True)))
    return receipt


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest='action', required=True)
    sub.add_parser('init-fixture-ledger').add_argument('claim_db', type=Path)
    both = {'preflight': sub.add_parser('preflight'), 'claim': sub.add_parser('claim')}
    for entry in both.values():
        for option in ('authorization', 'signature', 'public-key', 'report', 'ledger'):
            entry.add_argument('--' + option, type=Path, required=True)
        for option in ('key-sha256', 'authority-id', 'audience'):
            entry.add_argument('--' + option, required=True)
    both['claim'].add_argument('--claim-db', type=Path, required=True)
    args = vars(parser.parse_args(argv))
    action = args.pop('action')
    db_path = args.pop('claim_db', None)
    try:
        if action == 'init-fixture-ledger':
            init(db_path)
        else:
            doc, digest = preflight(**args)
            receipt = (claim(db_path, doc, digest, args['key_sha256']) if action == 'claim'
                       else {'status': 'SYNTHETIC_PREFLIGHT_ONLY', 'authorization_sha256': digest})
            print(json.dumps(receipt, sort_keys=True))
    except (ValueError, OSError, sqlite3.Error, subprocess.TimeoutExpired) as error:
        parser.exit(2, f'{error}\n')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
