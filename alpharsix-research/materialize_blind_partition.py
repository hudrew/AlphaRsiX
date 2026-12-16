"""Private bounded conversion of custodian micro JSONL into frozen-sweep Parquet."""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import stat
import sys

import pyarrow as pa
import pyarrow.parquet as pq

from frozen_blind_scorer import (CHECKSUM_FILES, MAX_PARQUET_BYTES, MAX_FEATURE_ROWS, MAX_LABEL_ROWS,
                                 FEATURE_COLUMNS, FEATURE_NUMBERS, LABEL_COLUMNS, LABEL_NUMBERS, HORIZONS)
from io_utils import sha256_file, write_json_utf8
from run_claimed_blind import _is_sha, _read, _readonly_partition, _sha, _strict_json
from sweep_validation import _digest

SOURCES = ('micro_features.jsonl', 'micro_labels.jsonl')
TRACE_FIELDS = ('holdout_registration_sha256','holdout_custodian_key_sha256','frozen_strategy_sha256')
BYTE_LIMIT = 512 << 20
LINE_LIMIT = 32 << 10
BATCH_ROWS = 2048


def _column_type(name, numbers):
    if name in numbers:
        return pa.float64()
    if name.endswith('_ms') or name in {'decision_seq', 'direction'}:
        return pa.int64()
    if name in {'execution_halt', 'warmup_ready', 'filled'}:
        return pa.bool_()
    return pa.string()


def _project(row, schema):
    if not isinstance(row, dict) or not set(schema.names) <= set(row):
        raise ValueError('Private JSONL row lacks required fields')
    out = {}
    for f in schema:
        v = row[f.name]
        if v is not None and (
                (pa.types.is_integer(f.type) and (type(v) is not int or not -(2**63) <= v < 2**63))
                or (pa.types.is_boolean(f.type) and type(v) is not bool)
                or (pa.types.is_floating(f.type) and (type(v) not in (int, float) or not math.isfinite(v)))
                or (pa.types.is_string(f.type) and (not isinstance(v, str) or len(v) > 256))):
            raise ValueError('Invalid typed value in private JSONL row')
        out[f.name] = v
    return out


def _convert(path, output, expected_hash, expected_rows, columns, numbers, interval, *, labels=False):
    schema = pa.schema([(name, _column_type(name, numbers)) for name in columns])
    digest, rows, emitted, count_bytes, batch = hashlib.sha256(), 0, 0, 0, []
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, 'rb') as source:
        info = os.fstat(source.fileno())
        if not stat.S_ISREG(info.st_mode) or not 0 <= info.st_size <= BYTE_LIMIT:
            raise ValueError('Expected bounded regular private JSONL input')
        with pq.ParquetWriter(output, schema, compression='zstd') as writer:
            while chunk := source.readline(LINE_LIMIT + 1):
                count_bytes += len(chunk)
                if len(chunk) > LINE_LIMIT or count_bytes > BYTE_LIMIT:
                    raise ValueError('Private JSONL byte budget exceeded')
                digest.update(chunk)
                if not chunk.strip():
                    continue
                rows += 1
                if rows > expected_rows:
                    raise ValueError('Private JSONL row budget exceeded')
                raw = _strict_json(chunk)
                if not isinstance(raw, dict) or raw.get('instrument_id') != 'XAUUSD':
                    raise ValueError('Unexpected instrument in private JSONL')
                if labels and raw.get('horizon') not in HORIZONS:
                    continue
                row = _project(raw, schema)
                if not labels:
                    signal, seen = row['signal_available_ms'], row['max_input_available_ms']
                    if (type(signal) is not int or type(seen) is not int or not 0 < seen <= signal
                            or not interval['start_ms'] <= signal < interval['end_ms']):
                        raise ValueError('Feature outside the authorized or causal interval')
                batch.append(row)
                emitted += 1
                if len(batch) == BATCH_ROWS:
                    writer.write_table(pa.Table.from_pylist(batch, schema=schema))
                    batch.clear()
            if batch:
                writer.write_table(pa.Table.from_pylist(batch, schema=schema))
    if digest.hexdigest() != expected_hash or rows != expected_rows or count_bytes != info.st_size:
        raise ValueError('Private export SHA-256, byte count or row count mismatch')
    if output.stat().st_size > MAX_PARQUET_BYTES:
        raise ValueError('Private Parquet exceeds scorer byte limit')
    return emitted


def _contract(raw, expected_pin, fixture):
    if not _is_sha(expected_pin) or _sha(raw) != expected_pin:
        raise ValueError('Private export manifest differs from independent pin')
    m = _strict_json(raw)
    kinds = {'PRIVATE_HOLDOUT_MICRO_WIDE_TABLES'} | ({'MICRO_WIDE_TABLES'} if fixture else set())
    cls = 'SYNTHETIC' if fixture else 'HOLDOUT'
    if (not isinstance(m, dict) or type(m.get('schema')) is not int or m['schema'] != 1
            or m.get('kind') not in kinds or m.get('classification') != cls
            or not isinstance(m.get('plan'), dict) or m['plan'].get('symbols') != ['XAUUSD']):
        raise ValueError('Expected exact authorized export, never relabels TRAIN or SYNTHETIC')
    delay, age = m['plan'].get('delayMs'), m['plan'].get('maxAgeMs')
    if (type(delay) is not int or not 0 <= delay <= 300_000 or
            type(age) is not int or not 0 < age <= 300_000):
        raise ValueError('Missing or invalid execution delay/quote max age')
    if not fixture and not all(_is_sha(m.get(key)) for key in TRACE_FIELDS):
        raise ValueError('Missing signed upstream registration or strategy binding')
    span, cost, inventory = m.get('holdout_window'), m.get('execution_cost_evidence'), m.get('files')
    if (not isinstance(span, dict) or set(span) != {'start_ms','end_ms'}
            or not all(type(v) is int for v in span.values()) or not 0 < span['start_ms'] < span['end_ms']
            or not isinstance(cost, dict) or not isinstance(inventory, dict)
            or set(inventory) != set(SOURCES) or not all(_is_sha(v) for v in inventory.values())):
        raise ValueError('Private export scope, costs or byte inventory invalid')
    if not fixture and (cost.get('status') != 'PINNED_SCOPE_MATCHED'
                        or type(cost.get('coverage_start_ms')) is not int
                        or type(cost.get('coverage_end_ms')) is not int
                        or not cost['coverage_start_ms'] <= span['start_ms'] < span['end_ms'] <= cost['coverage_end_ms']):
        raise ValueError('Private export lacks pinned execution costs over the interval')
    for k, cap in [('feature_rows', MAX_FEATURE_ROWS), ('label_rows', MAX_LABEL_ROWS)]:
        if type(m.get(k)) is not int or not 0 <= m[k] <= cap:
            raise ValueError('Private export row budget exceeded')
    return m


def materialize(source, dest, *, manifest_sha256, synthetic_fixture=False, env=None):
    env = os.environ if env is None else env
    if sys.platform != 'linux' or source.is_symlink() or not source.is_dir() or dest.exists() or dest.is_symlink():
        raise ValueError('Expected isolated Linux source and unused destination')
    if not synthetic_fixture:
        if env.get('ALPHARSIX_BLIND_MATERIALIZE_ENABLED') != 'true':
            raise ValueError('Private HOLDOUT materialization is disabled')
        _readonly_partition(source)
    m = _contract(_read(source / 'micro_manifest.json'), manifest_sha256, synthetic_fixture)
    dest.mkdir(mode=0o700, exist_ok=False)
    features, labels = (dest / name for name in CHECKSUM_FILES[1:])
    count_f = _convert(source / SOURCES[0], features, m['files'][SOURCES[0]], m['feature_rows'],
                       FEATURE_COLUMNS, FEATURE_NUMBERS, m['holdout_window'])
    count_l = _convert(source / SOURCES[1], labels, m['files'][SOURCES[1]], m['label_rows'],
                       LABEL_COLUMNS, LABEL_NUMBERS, m['holdout_window'], labels=True)
    # Opaque properties only; do not copy day lists, prices, tick paths or raw hashes by filename.
    meta = {'schema':1, 'kind':'MICRO_WIDE_TABLES_PARQUET', 'classification':m['classification'],
            'plan':{k:m['plan'][k] for k in ('symbols','delayMs','maxAgeMs')},
            'holdout_window':m['holdout_window'], 'execution_cost_evidence':m['execution_cost_evidence'],
            'feature_rows':count_f, 'label_rows':count_l, 'source_manifest_sha256':manifest_sha256}
    for key in TRACE_FIELDS:
        if key in m:
            meta[key] = m[key]
    write_json_utf8(dest / CHECKSUM_FILES[0], meta)
    inv = {name: sha256_file(dest / name) for name in CHECKSUM_FILES}
    # An interrupted output is not a usable partition. Publish the checksum marker last and inside the private dir.
    target = dest / 'checksums.tmp'
    write_json_utf8(target, inv)
    target.rename(dest / 'micro_checksums.json')
    return _digest(inv)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('source', type=Path)
    p.add_argument('new_destination', type=Path)
    p.add_argument('manifest_sha256')
    p.add_argument('--synthetic-fixture', action='store_true')
    a = p.parse_args(argv)
    print(materialize(a.source, a.new_destination, manifest_sha256=a.manifest_sha256,
                      synthetic_fixture=a.synthetic_fixture))
    return 0


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except Exception as e:
        print(f'Private partition materialization refused ({type(e).__name__})', file=sys.stderr)
        raise SystemExit(2)
