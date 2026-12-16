"""Create and verify digest-only custody registrations for independently prepared blind partitions."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import stat
import sys
from pathlib import Path

from frozen_blind_scorer import CHECKSUM_FILES, MAX_META_BYTES, MAX_PARQUET_BYTES
from run_claimed_blind import _is_sha, _is_uuid, _readonly_partition, _strict_json, _read
from verify_blind_attestation import _verify_signature
from sweep_validation import _digest

DOMAIN = b'AlphaRsiX/BLIND-PARTITION-CUSTODY/v1\n'
FIELDS = {'schema', 'kind', 'classification', 'custodian', 'family_id', 'start_ms', 'end_ms', 'symbol',
          'dataset_sha256', 'cost_evidence_sha256', 'inventory', 'source_proof_sha256'}


def _custodian(value):
    return isinstance(value, str) and re.fullmatch(r'[A-Za-z0-9_-]{1,64}', value) is not None


def _snapshot(path, limit, *, content=False):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, 'rb') as handle:
        info = os.fstat(handle.fileno())
        if not stat.S_ISREG(info.st_mode) or not 0 < info.st_size <= limit:
            raise ValueError('Expected a bounded regular partition file')
        digest = hashlib.sha256()
        raw = bytearray() if content else None
        count = 0
        for chunk in iter(lambda: handle.read(1024 * 1024), b''):
            count += len(chunk)
            if count > limit:
                raise ValueError('Partition file exceeds custody limit')
            digest.update(chunk)
            if raw is not None:
                raw.extend(chunk)
        if count != info.st_size:
            raise ValueError('Partition size changed while verifying')
        return digest.hexdigest(), bytes(raw) if raw is not None else None


def prepare(root, family_id, custodian, source_proof_sha256, output, *, synthetic_fixture=False,
            env=None):
    env = os.environ if env is None else env
    if sys.platform != 'linux' or root.is_symlink() or not root.is_dir():
        raise ValueError('Require isolated Linux custody directory')
    if not synthetic_fixture:
        if env.get('ALPHARSIX_BLIND_CUSTODY_ENABLED') != 'true':
            raise ValueError('Real custody registration is disabled')
        _readonly_partition(root)
    _, inventory_raw = _snapshot(root / 'micro_checksums.json', MAX_META_BYTES, content=True)
    inventory = _strict_json(inventory_raw)
    if (not isinstance(inventory, dict) or set(inventory) != set(CHECKSUM_FILES)
            or not all(_is_sha(x) for x in inventory.values())):
        raise ValueError('Invalid exact custody inventory')
    meta_hash, raw = _snapshot(root / CHECKSUM_FILES[0], MAX_META_BYTES, content=True)
    if meta_hash != inventory[CHECKSUM_FILES[0]]:
        raise ValueError('Custody metadata bytes changed')
    meta = _strict_json(raw)
    expected_class = 'SYNTHETIC' if synthetic_fixture else 'HOLDOUT'
    if (not isinstance(meta, dict) or type(meta.get('schema')) is not int or meta['schema'] != 1
            or meta.get('classification') != expected_class or meta.get('kind') != 'MICRO_WIDE_TABLES_PARQUET'
            or not isinstance(meta.get('plan'), dict) or meta['plan'].get('symbols') != ['XAUUSD']):
        raise ValueError('Requires untouched eligible partition, never relabels TRAIN or SYNTHETIC')
    if not synthetic_fixture and (not _is_sha(meta.get('holdout_registration_sha256'))
                                  or meta['holdout_registration_sha256'] != source_proof_sha256
                                  or not _is_sha(meta.get('holdout_custodian_key_sha256'))
                                  or not _is_sha(meta.get('frozen_strategy_sha256'))):
        raise ValueError('Partition not bound to the signed raw registration and frozen code')
    w, cost = meta.get('holdout_window'), meta.get('execution_cost_evidence')
    if (not isinstance(w, dict) or set(w) != {'start_ms','end_ms'}
            or not all(type(x) is int for x in w.values()) or not 0 < w['start_ms'] < w['end_ms']
            or not isinstance(cost, dict)):
        raise ValueError('Custody UTC scope is missing or invalid')
    if not synthetic_fixture and (cost.get('status') != 'PINNED_SCOPE_MATCHED'
                                  or type(cost.get('coverage_start_ms')) is not int
                                  or type(cost.get('coverage_end_ms')) is not int
                                  or not cost['coverage_start_ms'] <= w['start_ms'] < w['end_ms'] <= cost['coverage_end_ms']):
        raise ValueError('Independent cost evidence must cover the registered interval')
    for name in CHECKSUM_FILES[1:]:
        checksum, _ = _snapshot(root / name, MAX_PARQUET_BYTES)
        if checksum != inventory[name]:
            raise ValueError('Custody partition SHA-256 mismatch')
    if not _is_uuid(family_id) or not _custodian(custodian) or not _is_sha(source_proof_sha256):
        raise ValueError('Invalid independent family, authority or source proof ID')
    doc = {'schema':1, 'kind':'BLIND_PARTITION_CUSTODY', 'classification':expected_class,
           'custodian':custodian, 'family_id':family_id, 'symbol':'XAUUSD', **w,
           'dataset_sha256':_digest(inventory), 'cost_evidence_sha256':_digest(cost),
           'inventory':inventory,'source_proof_sha256':source_proof_sha256}
    payload = (json.dumps(doc, sort_keys=True, allow_nan=False) + '\n').encode()
    fd = os.open(output, os.O_WRONLY | os.O_EXCL | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, 'wb') as h:
        h.write(payload)
    return doc['dataset_sha256']


def verify(declaration, signature, public_key, *, custodian, key_pin, plan, synthetic_fixture=False):
    raw = _read(declaration)
    _verify_signature(DOMAIN + raw, _read(signature), _read(public_key), key_pin)
    d = _strict_json(raw)
    expected_class = 'SYNTHETIC' if synthetic_fixture else 'HOLDOUT'
    if (not isinstance(d, dict) or set(d) != FIELDS or type(d['schema']) is not int or d['schema'] != 1
            or d['kind'] != 'BLIND_PARTITION_CUSTODY' or d['symbol'] != 'XAUUSD'
            or d['classification'] != expected_class or not _custodian(custodian) or custodian != d['custodian']
            or not _is_uuid(d['family_id']) or not _is_sha(d['source_proof_sha256'])
            or not isinstance(d['inventory'], dict) or set(d['inventory']) != set(CHECKSUM_FILES)
            or not all(_is_sha(x) for x in d['inventory'].values()) or _digest(d['inventory']) != d['dataset_sha256']
            or not all(type(d[k]) is int for k in ('start_ms','end_ms')) or not 0 < d['start_ms'] < d['end_ms']
            or any(d[k] != plan[p] for k,p in (
                ('start_ms','start_ms'), ('end_ms','end_ms'), ('dataset_sha256','input_sha256'),
                ('cost_evidence_sha256','cost_evidence_sha256')))):
        raise ValueError('Signed custody scope does not match exact frozen plan')
    return d


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('partition', type=Path)
    p.add_argument('family_id')
    p.add_argument('custodian')
    p.add_argument('source_proof_sha256')
    p.add_argument('new_declaration', type=Path)
    p.add_argument('--synthetic-fixture', action='store_true')
    a = p.parse_args(argv)
    print(prepare(a.partition, a.family_id, a.custodian, a.source_proof_sha256,
                  a.new_declaration, synthetic_fixture=a.synthetic_fixture))
    return 0


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except Exception as e:
        print(f'Blind custody preparation refused ({type(e).__name__})', file=sys.stderr)
        raise SystemExit(2)
