"""Freeze an offline, normalized existing-EA replay for the XAUUSD development pilot.

This is not an MT5 statement parser or a live execution connector. The source
operator must attest the replay input, EA revision, costs and test coverage.
"""
from __future__ import annotations

import argparse
import csv
import hashlib
import io
import json
import math
import re
from decimal import Decimal, InvalidOperation, localcontext
from pathlib import Path

from alpharsix_research.evaluation.sweep_validation import SYMBOL, _digest, _execution_assumptions, _folds, _int_ms, _read_export_contract

COLUMNS = ('entry_ms', 'exit_ms', 'entry_notional_usd', 'normal_net_usd', 'stress_net_usd')
SOURCE_FIELDS = ('ea_sha256', 'settings_sha256', 'deals_csv_sha256', 'source_report_sha256')
SHA256_RE = re.compile(r'[0-9a-f]{64}')
MAX_INPUT = 16 * 1024 * 1024
MAX_TRADES = 100_000


def _bytes(path: Path, limit: int) -> bytes:
    if path.is_symlink() or not path.is_file():
        raise ValueError('Expected a regular local input file')
    with path.open('rb') as source:
        snapshot = source.read(limit + 1)
    if not 0 < len(snapshot) <= limit:
        raise ValueError('Input size outside the offline limit')
    return snapshot


def _sha(snapshot: bytes) -> str:
    return hashlib.sha256(snapshot).hexdigest()


def describe(parquet_dir: Path, fold_plan: Path) -> dict:
    folds = _folds(json.loads(_bytes(fold_plan, 128 * 1024)))
    meta, data_hash, _ = _read_export_contract(parquet_dir)
    if meta['classification'] == 'TRAIN':
        window = meta.get('training_window')
        if (not isinstance(window, dict) or not _int_ms(window.get('start_ms')) or
                not _int_ms(window.get('end_ms')) or
                any(not window['start_ms'] <= f.train_start_ms < f.test_end_ms <= window['end_ms'] for f in folds)):
            raise ValueError('Replay coverage must stay inside the declared TRAIN partition')
    cost = _execution_assumptions(meta, folds, meta['plan'].get('delayMs', 250 if meta['classification'] == 'SYNTHETIC' else None))
    result = {
        'classification': meta['classification'],
        'instrument_id': SYMBOL,
        'dataset_sha256': data_hash,
        'cost_evidence_sha256': _digest(cost),
        'coverage': [[f.test_start_ms, f.test_end_ms] for f in folds],
    }
    if isinstance(cost, dict) and cost.get('status') == 'PINNED_SCOPE_MATCHED':
        broker = cost.get('broker_symbol')
        if not isinstance(broker, str) or not broker:
            raise ValueError('Pinned cost scope must declare the exact broker symbol')
        result['broker_symbol'] = broker
    return result


def _decimal(value: str) -> Decimal:
    if not isinstance(value, str) or len(value) > 36 or not re.fullmatch(r'-?[0-9]+(?:\.[0-9]+)?', value):
        raise ValueError('Use plain finite decimal USD amounts')
    return Decimal(value)


def _normalize(snapshot: bytes, coverage: list) -> list[dict]:
    reader = csv.DictReader(io.StringIO(snapshot.decode('utf-8-sig'), newline=''), strict=True)
    if tuple(reader.fieldnames or ()) != COLUMNS:
        raise ValueError('Unexpected normalized replay CSV header')
    trades = []
    previous = 0
    for i, row in enumerate(reader, 2):
        if len(trades) >= MAX_TRADES:
            raise ValueError('Too many replay trades for one offline baseline')
        try:
            if set(row) != set(COLUMNS):
                raise ValueError('Unrecognized or missing replay fields')
            if not all(re.fullmatch(r'[0-9]{1,15}', row[name] or '') for name in COLUMNS[:2]):
                raise ValueError('Expected UTC epoch milliseconds')
            entry, exit_ms = (int(row[name]) for name in COLUMNS[:2])
            if not previous < entry <= exit_ms or not any(a <= entry <= exit_ms < b for a, b in coverage):
                raise ValueError('Overlapping, unordered or out-of-window trade')
            notional, normal, stress = (_decimal(row[name]) for name in COLUMNS[2:])
            if notional <= 0 or stress > normal:
                raise ValueError('Require positive entry notional and stress net no better than normal')
            with localcontext() as ctx:
                ctx.prec = 50
                returns = [float((net * 10_000 / notional).quantize(Decimal('0.000001')))
                           for net in (normal, stress)]
            if not all(math.isfinite(x) and abs(x) <= 1_000_000 for x in returns):
                raise ValueError('Return outside the supported baseline range')
            trades.append(dict(entry_ms=entry, exit_ms=exit_ms, normal_bps=returns[0], stress_bps=returns[1]))
            previous = exit_ms
        except (ValueError, InvalidOperation) as error:
            raise ValueError(f'Invalid replay CSV line {i}: {error}') from error
    return trades


def freeze(parquet_dir: Path, fold_plan: Path, source_manifest: Path, manifest_sha: str,
           deals_csv: Path, output: Path) -> str:
    expected = describe(parquet_dir, fold_plan)
    raw = _bytes(source_manifest, 128 * 1024)
    if _sha(raw) != manifest_sha:
        raise ValueError('Offline replay manifest SHA-256 mismatch')
    manifest = json.loads(raw)
    if not isinstance(manifest, dict) or manifest.get('schema') != 1 or manifest.get('source_kind') != 'OFFLINE_TESTER_NORMALIZED':
        raise ValueError('Expected offline normalized tester replay manifest schema 1')
    if any(manifest.get(key) != expected[key] for key in expected):
        raise ValueError('Replay claim does not match development data, costs, broker symbol or test coverage')
    for key in SOURCE_FIELDS:
        if not isinstance(manifest.get(key), str) or not SHA256_RE.fullmatch(manifest[key]):
            raise ValueError(f'Missing or invalid {key}')
    snapshot = _bytes(deals_csv, MAX_INPUT)
    if _sha(snapshot) != manifest['deals_csv_sha256']:
        raise ValueError('Normalized replay CSV SHA-256 mismatch')
    trades = _normalize(snapshot, expected['coverage'])
    payload = {
        'schema': 1, 'kind': 'FROZEN_EA_COMPARABLE_REPLAY', 'pnl_unit': 'RETURN_BPS',
        **expected, 'trades': trades,
        'provenance': {
            'status': 'OPERATOR_DECLARED_OFFLINE_NOT_INDEPENDENTLY_VERIFIED',
            'source_manifest_sha256': manifest_sha,
            **{key: manifest[key] for key in SOURCE_FIELDS},
        },
    }
    packed = (json.dumps(payload, sort_keys=True, indent=2, allow_nan=False) + '\n').encode()
    if len(packed) > MAX_INPUT:
        raise ValueError('Frozen baseline exceeds the offline input limit')
    with output.open('xb') as handle:
        handle.write(packed)
    return _sha(packed)


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest='action', required=True)
    for action in ('describe', 'freeze'):
        p = sub.add_parser(action)
        p.add_argument('parquet_dir', type=Path)
        p.add_argument('fold_plan', type=Path)
        if action == 'freeze':
            p.add_argument('source_manifest', type=Path)
            p.add_argument('source_manifest_sha256')
            p.add_argument('deals_csv', type=Path)
            p.add_argument('output', type=Path)
    args = parser.parse_args(argv)
    if args.action == 'describe':
        print(json.dumps(describe(args.parquet_dir, args.fold_plan), sort_keys=True, indent=2))
    else:
        print(freeze(args.parquet_dir, args.fold_plan, args.source_manifest, args.source_manifest_sha256,
                     args.deals_csv, args.output))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
